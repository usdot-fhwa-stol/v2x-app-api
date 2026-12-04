package usdot.v2x.app.api.provider.admin;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import usdot.v2x.app.api.GlobalExceptionHandler;
import usdot.v2x.app.api.models.dto.provider.MessageTopicResponse;
import usdot.v2x.app.api.models.dto.provider.TopicVariableResponse;
import usdot.v2x.app.api.models.provider.MessageTopicDirection;
import usdot.v2x.app.api.models.provider.PayloadEncoding;
import usdot.v2x.app.api.models.provider.PayloadFormat;
import usdot.v2x.app.api.provider.ProviderConfigurationConflictException;
import usdot.v2x.app.api.provider.ProviderNotFoundException;
import usdot.v2x.app.api.services.ErrorLoggingService;
import usdot.v2x.app.api.utils.SecurityContextUtils;

class ProviderAdminRestControllerTest {

    private ProviderAdminService service;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(ProviderAdminService.class);
        SecurityContextUtils security = mock(SecurityContextUtils.class);
        when(security.getCurrentUsername()).thenReturn("admin");
        mvc = MockMvcBuilders.standaloneSetup(new ProviderAdminRestController(service, security))
                .setControllerAdvice(new GlobalExceptionHandler(new ErrorLoggingService()))
                .build();
    }

    @Test
    void wholeControllerIsAdminOnly() {
        PreAuthorize authorization = ProviderAdminRestController.class.getAnnotation(PreAuthorize.class);
        assertNotNull(authorization);
        assertEquals("hasRole('ROLE_ADMIN')", authorization.value());
    }

    @Test
    void putTopicVariableTakesAJsonListOfValues() throws Exception {
        when(service.setVariable("av", "subscribeAgency", List.of("DDOT", "Raven"), "admin"))
                .thenReturn(new TopicVariableResponse("subscribeAgency", List.of("DDOT", "Raven"),
                        TopicVariableResponse.Source.OVERRIDE, List.of("DDOT", "Raven")));

        mvc.perform(put("/prd/v3/admin/providers/av/topic-variables/subscribeAgency")
                .contentType(MediaType.APPLICATION_JSON).content("[\"DDOT\",\"Raven\"]"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.values[1]").value("Raven"))
                .andExpect(jsonPath("$.source").value("OVERRIDE"));
    }

    @Test
    void ruleNamesWithDotsReachTheService() throws Exception {
        mvc.perform(delete("/prd/v3/admin/providers/av/acl-rules/av.mobile.default"))
                .andExpect(status().isOk());
        verify(service).deleteRule(eq("av"), eq("av.mobile.default"), eq("admin"));
    }

    @Test
    void mapsServiceErrorsToStatusCodes() throws Exception {
        when(service.getProvider("missing")).thenThrow(new ProviderNotFoundException("Provider 'missing' not found"));
        mvc.perform(get("/prd/v3/admin/providers/missing")).andExpect(status().isNotFound());

        when(service.setVariable("av", "subscribeAgency", List.of("A", "B", "C"), "admin"))
                .thenThrow(new ProviderConfigurationConflictException("would break rule"));
        mvc.perform(put("/prd/v3/admin/providers/av/topic-variables/subscribeAgency")
                .contentType(MediaType.APPLICATION_JSON).content("[\"A\",\"B\",\"C\"]"))
                .andExpect(status().isConflict())
                .andExpect(content().string("would break rule"));

        when(service.listRules("av")).thenThrow(new IllegalArgumentException("bad"));
        mvc.perform(get("/prd/v3/admin/providers/av/acl-rules")).andExpect(status().isBadRequest());
    }

    @Test
    void putMessageTopicPassesEncodingAndShowsInheritedFormat() throws Exception {
        MessageTopicResponse response = new MessageTopicResponse();
        response.setDirection(MessageTopicDirection.SUBSCRIBE);
        response.setMessageType("MAP");
        response.setMessageId(18);
        response.setTopic("MAP/unsigned/J2735/{subscribeAgency}/@");
        response.setEffectivePayloadFormat(PayloadFormat.UNSIGNED_UPER);
        response.setPayloadEncoding(PayloadEncoding.HEX);
        when(service.upsertMessageTopic(eq("av"), eq("SUBSCRIBE"), eq("MAP"),
                argThat(request -> request.getPayloadEncoding() == PayloadEncoding.HEX
                        && request.getPayloadFormat() == null),
                eq("admin"))).thenReturn(response);

        mvc.perform(put("/prd/v3/admin/providers/av/message-topics/SUBSCRIBE/MAP")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"topic\":\"MAP/unsigned/J2735/{subscribeAgency}/@\",\"payloadEncoding\":\"HEX\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.messageId").value(18))
                .andExpect(jsonPath("$.payloadEncoding").value("HEX"))
                .andExpect(jsonPath("$.payloadFormat").isEmpty())
                .andExpect(jsonPath("$.effectivePayloadFormat").value("UNSIGNED_UPER"));
    }

    @Test
    void unknownPayloadFormatIsABadRequest() throws Exception {
        mvc.perform(put("/prd/v3/admin/providers/av/message-topics/SUBSCRIBE/MAP")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"topic\":\"MAP/x/@\",\"payloadFormat\":\"UPER_HEX\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/prd/v3/admin/providers")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"key\":\"av\",\"displayName\":\"AV\",\"type\":\"AV\",\"payloadFormat\":\"UPER_HEX\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void unknownPayloadEncodingIsABadRequest() throws Exception {
        mvc.perform(put("/prd/v3/admin/providers/av/message-topics/SUBSCRIBE/MAP")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"topic\":\"MAP/x/@\",\"payloadEncoding\":\"BASE64\"}"))
                .andExpect(status().isBadRequest());
        verify(service, never()).upsertMessageTopic(any(), any(), any(), any(), any());
    }

    @Test
    void messageTopicListGetAndDeleteReachTheService() throws Exception {
        when(service.listMessageTopics("av")).thenReturn(List.of(new MessageTopicResponse()));
        mvc.perform(get("/prd/v3/admin/providers/av/message-topics"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));

        when(service.getMessageTopic("av", "PUBLISH", "PSM"))
                .thenThrow(new ProviderNotFoundException("No PUBLISH topic"));
        mvc.perform(get("/prd/v3/admin/providers/av/message-topics/PUBLISH/PSM")).andExpect(status().isNotFound());

        mvc.perform(delete("/prd/v3/admin/providers/av/message-topics/SUBSCRIBE/MAP")).andExpect(status().isOk());
        verify(service).deleteMessageTopic("av", "SUBSCRIBE", "MAP", "admin");
    }
}
