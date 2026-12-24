package usdot.v2x.app.api.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import usdot.v2x.app.api.GlobalExceptionHandler;
import usdot.v2x.app.api.models.broker.BrokerAclAction;
import usdot.v2x.app.api.models.dto.broker.BrokerAclRuleDto;
import usdot.v2x.app.api.models.dto.broker.BrokerDeniedSubjectRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRetainedPolicyRequest;
import usdot.v2x.app.api.models.dto.broker.BrokerRoleRequest;
import usdot.v2x.app.api.repositories.broker.MqttBrokerDeniedSubjectRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerRetainedPolicyRepository;
import usdot.v2x.app.api.repositories.broker.MqttBrokerRoleRepository;
import usdot.v2x.app.api.services.ErrorLoggingService;
import usdot.v2x.app.api.utils.SecurityContextUtils;

/** Overlapping admin requests, each in its own transaction (H2). */
@DataJpaTest
@ActiveProfiles("test")
@Import(BrokerAdminService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class BrokerAdminConcurrencyTest {

    @Autowired
    private BrokerAdminService service;
    @Autowired
    private MqttBrokerRoleRepository roles;
    @Autowired
    private MqttBrokerDeniedSubjectRepository deniedSubjects;
    @Autowired
    private MqttBrokerRetainedPolicyRepository policies;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private final ErrorLoggingService errorLog = mock(ErrorLoggingService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        GlobalExceptionHandler globalHandler = new GlobalExceptionHandler(errorLog);
        mvc = MockMvcBuilders
                .standaloneSetup(
                        new BrokerAdminRestController(service, mock(SecurityContextUtils.class), globalHandler))
                .setControllerAdvice(globalHandler)
                .build();
    }

    @AfterEach
    void cleanUp() {
        deniedSubjects.deleteAll();
        roles.deleteAll();
        policies.deleteAll();
    }

    /** Starts second while first is written but not yet committed, and returns second's result. */
    private <T> T overlap(Runnable first, Callable<T> second) throws Exception {
        return overlap(first, second, () -> {
        });
    }

    /** As above, but first's transaction also runs rest, while second is waiting or done. */
    private <T> T overlap(Runnable first, Callable<T> second, Runnable rest) throws Exception {
        CompletableFuture<T> result = new CompletableFuture<>();
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            first.run();
            Thread.ofPlatform().start(() -> {
                try {
                    result.complete(second.call());
                } catch (Throwable e) {
                    result.completeExceptionally(e);
                }
            });
            try {
                result.get(500, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                // second is waiting for first to commit
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            rest.run();
        });
        return result.get(10, TimeUnit.SECONDS);
    }

    private static BrokerRoleRequest role(String... filters) {
        BrokerRoleRequest r = new BrokerRoleRequest();
        r.setName("vehicle");
        r.setRules(List.of(filters).stream().map(f -> new BrokerAclRuleDto(f, BrokerAclAction.ALL, null)).toList());
        return r;
    }

    private int postStatus(String path, String body) throws Exception {
        return mvc.perform(post("/prd/v3/admin/broker" + path).contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn().getResponse().getStatus();
    }

    private int deleteStatus(String path) throws Exception {
        return mvc.perform(delete("/prd/v3/admin/broker" + path)).andReturn().getResponse().getStatus();
    }

    @Test
    void overlappingRuleReplacementsDontMerge() throws Exception {
        service.upsertRole(role(), "admin");

        overlap(() -> service.upsertRole(role("a/#"), "admin"), () -> service.upsertRole(role("b/#"), "admin"));
        assertEquals(List.of("b/#"), service.getRole("vehicle").rules().stream()
                .map(BrokerAclRuleDto::getTopicFilter).toList());

        overlap(() -> service.upsertRole(role("c/#"), "admin"), () -> service.upsertRole(role("d/#"), "admin"));
        assertEquals(List.of("d/#"), service.getRole("vehicle").rules().stream()
                .map(BrokerAclRuleDto::getTopicFilter).toList());
    }

    @Test
    void losingACreateRaceIsAConflict() throws Exception {
        Instant expiresAt = Instant.parse("2100-01-01T00:00:00Z");
        BrokerDeniedSubjectRequest denied = new BrokerDeniedSubjectRequest();
        denied.setSubject("abc");
        denied.setExpiresAt(expiresAt);
        assertEquals(409, overlap(() -> service.upsertDeniedSubject(denied, "a"),
                () -> postStatus("/denylist", "{\"subject\":\"abc\",\"expiresAt\":\"" + expiresAt + "\"}")));
        assertEquals(409, overlap(() -> service.upsertRole(role("a/#"), "a"),
                () -> postStatus("/roles", "{\"name\":\"vehicle\"}")));
        verify(errorLog, never()).logCriticalErrorFromRequest(any(), any());
    }

    @Test
    void losingADeleteRaceIsAConflict() throws Exception {
        BrokerRetainedPolicyRequest request = new BrokerRetainedPolicyRequest();
        request.setTopicFilter("a/#");
        request.setTtlSeconds(60L);
        long id = service.upsertRetainedPolicy(request, "admin").id();

        assertEquals(409, overlap(() -> {
            service.deleteRetainedPolicy(id, "a");
            policies.flush();
        }, () -> deleteStatus("/retained-policies/" + id)));
        verify(errorLog, never()).logCriticalErrorFromRequest(any(), any());
    }

    @Test
    void overlappingEditsAndDeletesDontDeadlock() throws Exception {
        service.upsertRole(role("a/#"), "admin");

        // The edit has locked the role, but not yet changed its rules.
        assertEquals(200, overlap(() -> roles.findForUpdateByName("vehicle"), () -> deleteStatus("/roles/vehicle"),
                () -> service.upsertRole(role("b/#"), "a")));
        assertEquals(0, roles.count());
    }
}
