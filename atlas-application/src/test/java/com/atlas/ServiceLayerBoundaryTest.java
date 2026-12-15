package com.atlas;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;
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
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.util.List;
import org.junit.jupiter.api.Nested;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;

class ServiceLayerBoundaryTest {


    @Test
    void serviceContractsDoNotDependOnControllers() {
        JavaClasses source = productionClasses();

        noClasses().that().resideInAPackage("com.atlas..service")
                .and().areInterfaces()
                .should().dependOnClassesThat().resideInAPackage("com.atlas..controller..")
                .check(source);
    }


    @Test
    void repositoriesDoNotDependOnControllersOrServiceImplementations() {
        JavaClasses source = productionClasses();

        noClasses().that().resideInAPackage("com.atlas..repository..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.atlas..controller..", "com.atlas..service.impl..")
                .check(source);
    }

    @Test
    void providerAdaptersDoNotDependOnApplicationServiceImpl() {
        JavaClasses source = productionClasses();

        noClasses().that().resideInAPackage("com.atlas.application.provider..")
                .should().dependOnClassesThat().resideInAPackage("com.atlas..service.impl..")
                .check(source);
    }

    @Test
    void applicationServicesDoNotUseDomainRepositories() {
        JavaClasses source = productionClasses();

        noClasses().that().resideInAPackage("com.atlas.application.service..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.atlas.account.repository..", "com.atlas.admission.repository..",
                        "com.atlas.catalog.repository..", "com.atlas.inventory.repository..",
                        "com.atlas.order.repository..", "com.atlas.payment.repository..",
                        "com.atlas.settlement.repository..")
                .check(source);
    }

    @Test
    void controllersDoNotExecuteTransactionsDirectly() {
        JavaClasses source = productionClasses();

        ArchRule rule = noClasses().that().resideInAPackage("com.atlas..controller..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework.transaction..", "org.springframework.transaction.annotation..")
                .allowEmptyShould(true);
        rule.check(source);
    }

    @Test
    void serviceImplementationsDoNotDependOnApplicationProviders() {
        JavaClasses source = productionClasses();

        noClasses().that().resideInAPackage("com.atlas..service.impl..")
                .should().dependOnClassesThat().resideInAPackage("com.atlas.application.provider..")
                .check(source);
    }

    private static JavaClasses productionClasses() {
        return new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.atlas");
    }

    @Test
    void providerAdaptersDoNotDependOnRepositories() {
        JavaClasses source = productionClasses();

        noClasses().that().resideInAPackage("com.atlas.application.provider..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.atlas..repository..", "com.atlas..persistence..")
                .check(source);
    }


    @Test
    void applicationServicesDoNotDependOnProviderConcreteAdapters() {
        JavaClasses source = productionClasses();

        noClasses().that().resideInAPackage("com.atlas.application.service..")
                .should().dependOnClassesThat().resideInAPackage("com.atlas.application.provider..")
                .check(source);
    }

    @Test
    void domainServiceContractsDoNotDependOnApplication() {
        JavaClasses source = productionClasses();

        noClasses().that().resideInAPackage("com.atlas..service")
                .and().areInterfaces()
                .should().dependOnClassesThat().resideInAPackage("com.atlas.application..")
                .check(source);
    }

    @Nested
    static class ProviderLayerContractTest {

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

    @Nested
    static class ServicePackageValueTypeTest {

        @Test
        void domainServicePackagesContainNoTopLevelRecords() {
            JavaClasses source = new ClassFileImporter()
                    .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                    .importPackages("com.atlas");

            classes().that().resideInAnyPackage(
                            "com.atlas.ai.service", "com.atlas.admission.service", "com.atlas.catalog.service",
                            "com.atlas.inventory.service", "com.atlas.order.service", "com.atlas.payment.service",
                            "com.atlas.settlement.service", "com.atlas.account.service")
                    .and().areTopLevelClasses()
                    .should(new ArchCondition<JavaClass>("not be a record") {
                        @Override
                        public void check(JavaClass item, ConditionEvents events) {
                            if (item.isRecord()) {
                                events.add(SimpleConditionEvent.violated(item,
                                        item.getFullName() + " is a record in a service package"));
                            }
                        }
                    })
                    .check(source);
        }

        @Test
        void domainServicePackagesContainOnlyContracts() {
            JavaClasses source = new ClassFileImporter()
                    .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                    .importPackages("com.atlas");

            classes().that().resideInAnyPackage(
                            "com.atlas.ai.service", "com.atlas.admission.service", "com.atlas.catalog.service",
                            "com.atlas.inventory.service", "com.atlas.order.service", "com.atlas.payment.service",
                            "com.atlas.settlement.service", "com.atlas.account.service")
                    .and().areTopLevelClasses()
                    .should(new ArchCondition<JavaClass>("be an interface") {
                        @Override
                        public void check(JavaClass item, ConditionEvents events) {
                            if (!item.isInterface()) {
                                events.add(SimpleConditionEvent.violated(item,
                                        item.getFullName() + " is not an interface"));
                            }
                        }
                    })
                    .check(source);
        }

        @Test
        void providerValueTypesLiveOutsideServicePackages() {
            JavaClasses source = new ClassFileImporter()
                    .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                    .importPackages("com.atlas");

            classes().that().resideInAnyPackage(
                            "com.atlas.ai.model", "com.atlas.admission.model", "com.atlas.order.model")
                    .and().areTopLevelClasses()
                    .should(new ArchCondition<JavaClass>("be a model value type") {
                        @Override
                        public void check(JavaClass item, ConditionEvents events) {
                            if (!item.isRecord() && !item.isEnum()) {
                                events.add(SimpleConditionEvent.violated(item,
                                        item.getFullName() + " is not a record or enum"));
                            }
                        }
                    })
                    .check(source);
        }

    }
}