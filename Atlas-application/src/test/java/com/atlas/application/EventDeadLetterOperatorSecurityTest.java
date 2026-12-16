package com.atlas.application;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlas.account.config.AccountSecurityConfiguration;
import com.atlas.application.config.EventDeadLetterOperatorSecurityConfiguration;
import com.atlas.application.controller.settlement.EventDeadLetterOperatorController;
import com.atlas.application.dto.response.EventDeadLetterHttpResponse;
import com.atlas.application.security.AccountOwnershipInterceptor;
import com.atlas.application.service.EventDeadLetterOperatorService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = EventDeadLetterOperatorController.class)
@Import({EventDeadLetterOperatorSecurityConfiguration.class, AccountSecurityConfiguration.class})
@EnableWebSecurity
@TestPropertySource(properties = {
        "atlas.event-dlq.operator.enabled=true",
        "atlas.event-dlq.operator.username=dlq-operator",
        "atlas.event-dlq.operator.password=0123456789abcdef0123456789abcdef"
})
class EventDeadLetterOperatorSecurityTest {
    private static final String PATH = "/api/internal/event-dlq/atlas.settlement.ledger-entries";
    private static final String PASSWORD = "0123456789abcdef0123456789abcdef";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private EventDeadLetterOperatorService service;

    @MockitoBean
    private AccountOwnershipInterceptor ownership;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @BeforeEach
    void allowRequestsPastAccountOwnershipInterceptor() throws Exception {
        when(ownership.preHandle(any(), any(), any())).thenReturn(true);
    }

    @Test
    void anonymousAndWrongOperatorCannotInspectOrReplay() throws Exception {
        mockMvc.perform(get(PATH + "/records")).andExpect(status().isUnauthorized());
        mockMvc.perform(post(PATH + "/replay")
                        .with(httpBasic("dlq-operator", "wrong-password")))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void configuredOperatorCanInspectBoundedPage() throws Exception {
        when(service.inspect("atlas.settlement.ledger-entries", 20)).thenReturn(
                new EventDeadLetterHttpResponse.Page("atlas.settlement.ledger-entries.dlq", 20,
                        List.of(new EventDeadLetterHttpResponse.DlqEntry(
                                "atlas.settlement.ledger-entries.dlq", 0, 4, 1_700_000_000_000L, "key-1", "{not json",
                                List.of(new EventDeadLetterHttpResponse.Header("dlq-original-topic",
                                        "atlas.settlement.ledger-entries"))))));

        mockMvc.perform(get(PATH + "/records?limit=20").with(httpBasic("dlq-operator", PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dlqTopic").value("atlas.settlement.ledger-entries.dlq"))
                .andExpect(jsonPath("$.records[0].key").value("key-1"))
                .andExpect(jsonPath("$.records[0].headers[0].key").value("dlq-original-topic"));
        verify(service).inspect("atlas.settlement.ledger-entries", 20);
    }

    @Test
    void configuredOperatorCanReplayBoundedBatch() throws Exception {
        when(service.replay("atlas.settlement.ledger-entries", 5)).thenReturn(
                new EventDeadLetterHttpResponse.Replay("atlas.settlement.ledger-entries.dlq",
                        "atlas.settlement.ledger-entries", 5, 1,
                        List.of(new EventDeadLetterHttpResponse.ReplayedRecord(0, 4,
                                "atlas.settlement.ledger-entries:0:4"))));

        mockMvc.perform(post(PATH + "/replay?limit=5").with(httpBasic("dlq-operator", PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(1))
                .andExpect(jsonPath("$.records[0].replayId")
                        .value("atlas.settlement.ledger-entries:0:4"));
        verify(service).replay("atlas.settlement.ledger-entries", 5);
    }
}
