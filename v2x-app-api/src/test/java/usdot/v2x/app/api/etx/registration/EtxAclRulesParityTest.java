package usdot.v2x.app.api.etx.registration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import reactor.core.publisher.Mono;
import usdot.v2x.app.api.config.etx.EtxProperties;
import usdot.v2x.app.api.models.provider.ConnectionSource;
import usdot.v2x.app.api.models.provider.MqttProvider;
import usdot.v2x.app.api.models.provider.ProviderRole;
import usdot.v2x.app.api.provider.TopicVariableService;
import usdot.v2x.app.api.provider.credentials.ProviderCredentialService;
import usdot.v2x.app.api.provider.mobile.MobileProviderService;
import usdot.v2x.app.api.repositories.provider.MqttProviderAclRuleRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRepository;
import usdot.v2x.app.api.repositories.provider.MqttProviderRestEndpointRepository;

/**
 * {@code GET /prd/v3/providers/etx/acl-rules} must return exactly what
 * {@code GET /prd/v2/acl-rules} returns, with and without the subscribe filter.
 */
class EtxAclRulesParityTest {

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void v3EtxAclRulesMatchV2(boolean subscribeFilterEnabled) throws Exception {
        RegistrationApi registrationApi = mock(RegistrationApi.class);
        when(registrationApi.getDeviceRoles()).thenAnswer(invocation -> Mono.fromSupplier(EtxAclRulesParityTest::thingspaceRules));
        EtxProperties etxProperties = new EtxProperties();
        etxProperties.getAclRules().getSubscribeFilter().setEnabled(subscribeFilterEnabled);

        RegistrationRestController v2 = new RegistrationRestController(registrationApi);
        Field field = RegistrationRestController.class.getDeclaredField("etxProperties");
        field.setAccessible(true);
        field.set(v2, etxProperties);

        MqttProvider etx = new MqttProvider();
        etx.setId(1L);
        etx.setProviderKey("etx");
        etx.setEnabled(true);
        etx.setConnectionSource(ConnectionSource.ETX_CONNECTION);
        MqttProviderRepository providers = mock(MqttProviderRepository.class);
        when(providers.findByProviderKeyAndIsActiveTrue("etx")).thenReturn(Optional.of(etx));
        MobileProviderService v3 = new MobileProviderService(providers, mock(MqttProviderAclRuleRepository.class),
                mock(MqttProviderRestEndpointRepository.class),
                mock(usdot.v2x.app.api.repositories.provider.MqttProviderMessageTopicRepository.class),
                mock(usdot.v2x.app.api.repositories.provider.J2735MessageIdRepository.class),
                mock(TopicVariableService.class),
                mock(ProviderCredentialService.class), registrationApi, etxProperties);

        Object v2Result = v2.getAcls().block();
        Object v3Result = v3.aclRules("etx", Set.of(ProviderRole.USER)).block();

        assertEquals(v2Result, v3Result);
        if (subscribeFilterEnabled) {
            assertNotEquals(thingspaceRules(), v3Result, "the subscribe filter should have changed the rules");
        } else {
            assertEquals(thingspaceRules(), v3Result);
        }
    }

    private static List<Map<String, Object>> thingspaceRules() {
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("name", "ts.device.mqtt.imp:${clientType}.${clientSubtype}.LeidosDevice");
        rule.put("subscribeLimit", 10);
        rule.put("publishRateLimit", 15);
        rule.put("publish", new ArrayList<>(List.of(
                "vzimp/1/GeoRelevance/${clientType}/${clientSubtype}/Public|LeidosDevice/j2735_gr/BSM|PSM|SPAT|MAP|TIM")));
        rule.put("subscribe", new ArrayList<>(List.of(
                "vzimp/1/Private/*/*/*/j2735|j2735_gr|JSON/*/*",
                "vzimp/1/GeoRelevance/*/*/Public|LeidosDevice/j2735_gr|j2735/BSM|PSM|TIM|EVA/*",
                "vzimp/1/GeoRelevance/*/*/*/j2735_gr|j2735/SPAT|MAP/*")));
        return new ArrayList<>(List.of(rule));
    }
}
