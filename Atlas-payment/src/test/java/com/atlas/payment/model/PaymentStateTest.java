package com.atlas.payment.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PaymentStateTest {

    @Test
    void onlyProviderSettledStatesAreTerminal() {
        Set<PaymentState> terminal = EnumSet.of(PaymentState.CAPTURED, PaymentState.DECLINED, PaymentState.VOIDED);

        for (PaymentState state : PaymentState.values()) {
            assertThat(state.isTerminal())
                    .as("%s terminal", state)
                    .isEqualTo(terminal.contains(state));
        }
    }


}
