package com.atlas;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

class ServiceLayerBoundaryTest {
    @Test
    void controllersDoNotDependOnRepositoriesOrImplementations() {
        JavaClasses source = productionClasses();

        noClasses().that().resideInAPackage("com.atlas..controller..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.atlas..repository..", "com.atlas..persistence..", "com.atlas..service.impl..")
                .check(source);
    }

    @Test
    void serviceContractsDoNotDependOnRepositoriesOrImplementations() {
        JavaClasses source = productionClasses();

        noClasses().that().resideInAPackage("com.atlas..service")
                .and().areInterfaces()
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.atlas..repository..", "com.atlas..persistence..", "com.atlas..service.impl..")
                .check(source);
    }

    @Test
    void serviceContractsDoNotDependOnControllers() {
        JavaClasses source = productionClasses();

        noClasses().that().resideInAPackage("com.atlas..service")
                .and().areInterfaces()
                .should().dependOnClassesThat().resideInAPackage("com.atlas..controller..")
                .check(source);
    }

    @Test
    void serviceImplementationsDoNotDependOnControllers() {
        JavaClasses source = productionClasses();

        noClasses().that().resideInAPackage("com.atlas..service.impl..")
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
}