package com.atlas;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.application.provider.admission.StockAdmissionGate;
import com.atlas.application.provider.event.ReservationEventBrokerPublisher;
import com.atlas.application.provider.location.RemoteLocationClient;
import com.atlas.order.service.LocationClient;
import com.atlas.order.service.ReservationEventPublisher;
import com.atlas.order.service.StockAdmissionControl;
import com.atlas.settlement.service.PayoutDispatchAgePolicyService;
import com.atlas.settlement.service.PayoutDispatchOutcomeService;
import com.atlas.settlement.service.PayoutFxService;
import com.atlas.settlement.service.PayoutManualOperatorService;
import com.atlas.settlement.service.impl.PayoutDispatchAgePolicyServiceImpl;
import com.atlas.settlement.service.impl.PayoutDispatchOutcomeServiceImpl;
import com.atlas.settlement.service.impl.PayoutFxServiceImpl;
import com.atlas.settlement.service.impl.PayoutManualOperatorServiceImpl;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProviderLayerContractTest {
    @Test
    void externalAdaptersLiveInProviderPackages() {
        assertThat(RemoteLocationClient.class.getPackageName())
                .isEqualTo("com.atlas.application.provider.location");
        assertThat(ReservationEventBrokerPublisher.class.getPackageName())
                .isEqualTo("com.atlas.application.provider.event");
        assertThat(StockAdmissionGate.class.getPackageName())
                .isEqualTo("com.atlas.application.provider.admission");
    }

    @Test
    void providerAdaptersImplementDomainPorts() {
        assertThat(LocationClient.class).isAssignableFrom(RemoteLocationClient.class);
        assertThat(ReservationEventPublisher.class).isAssignableFrom(ReservationEventBrokerPublisher.class);
        assertThat(StockAdmissionControl.class).isAssignableFrom(StockAdmissionGate.class);
    }

    @Test
    void settlementServiceImplementationsUseInterfaceImplNames() {
        assertContract(PayoutFxService.class, PayoutFxServiceImpl.class);
        assertContract(PayoutDispatchAgePolicyService.class, PayoutDispatchAgePolicyServiceImpl.class);
        assertContract(PayoutDispatchOutcomeService.class, PayoutDispatchOutcomeServiceImpl.class);
        assertContract(PayoutManualOperatorService.class, PayoutManualOperatorServiceImpl.class);
    }

    @Test
    void settlementServiceImplementationsHaveSingleContract() {
        for (Class<?> implementation : List.of(PayoutFxServiceImpl.class, PayoutDispatchAgePolicyServiceImpl.class,
                PayoutDispatchOutcomeServiceImpl.class, PayoutManualOperatorServiceImpl.class)) {
            assertThat(implementation.getInterfaces()).hasSize(1);
        }
    }

    private static void assertContract(Class<?> contract, Class<?> implementation) {
        assertThat(contract.isAssignableFrom(implementation)).isTrue();
        assertThat(implementation.getSimpleName()).isEqualTo(contract.getSimpleName() + "Impl");
        assertThat(implementation.getPackageName()).isEqualTo(contract.getPackageName() + ".impl");
    }
}
