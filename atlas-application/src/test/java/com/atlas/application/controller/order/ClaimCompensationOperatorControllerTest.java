package com.atlas.application.controller.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.atlas.application.service.ClaimCompensationOperatorService;
import com.atlas.order.dto.response.CheckoutResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class ClaimCompensationOperatorControllerTest {
    @Test
    void retryUsesAuthenticatedOperatorIdentity() {
        ClaimCompensationOperatorService service = mock(ClaimCompensationOperatorService.class);
        CheckoutResponse expected = mock(CheckoutResponse.class);
        UUID checkoutId = UUID.randomUUID();
        when(service.retry(checkoutId, "operator-7")).thenReturn(expected);
        CheckoutResponse response = new ClaimCompensationOperatorController(service)
                .retry("operator-7", checkoutId);

        assertThat(response).isSameAs(expected);
    }

    @Test
    void retryRejectsMissingOperatorIdentity() {
        ClaimCompensationOperatorController controller =
                new ClaimCompensationOperatorController(mock(ClaimCompensationOperatorService.class));

        assertThatThrownBy(() -> controller.retry(null, UUID.randomUUID()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("operator identity");
    }
}
