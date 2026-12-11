package com.atlas.settlementprojection;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

/**
 * 투영 모듈의 계층 방향과 독립성. 이 모듈은 별도 JVM·DB 로 배포되므로 다른 atlas 모듈을 main 에서 참조하지 않는다.
 * 원본과의 계약은 topic 의 JSON 뿐이다.
 */
class SettlementProjectionLayerBoundaryTest {
    private static final String ROOT = "com.atlas.settlementprojection";

    @Test
    void controllerDoesNotDependOnRepository() {
        noClasses().that().resideInAPackage(ROOT + ".controller..")
                .should().dependOnClassesThat().resideInAPackage(ROOT + ".repository..")
                .check(productionClasses());
    }

    @Test
    void repositoryDoesNotDependOnHigherLayers() {
        noClasses().that().resideInAPackage(ROOT + ".repository..")
                .should().dependOnClassesThat().resideInAnyPackage(ROOT + ".controller..", ROOT + ".service..",
                        ROOT + ".dto..", ROOT + ".provider..")
                .check(productionClasses());
    }

    @Test
    void serviceDoesNotDependOnTheKafkaConsumerOrController() {
        noClasses().that().resideInAPackage(ROOT + ".service..")
                .should().dependOnClassesThat().resideInAnyPackage(ROOT + ".controller..", ROOT + ".provider..")
                .check(productionClasses());
    }

    @Test
    void doesNotDependOnOtherAtlasModules() {
        noClasses().that().resideInAPackage(ROOT + "..")
                .should().dependOnClassesThat().resideInAnyPackage("com.atlas.settlement..", "com.atlas.order..",
                        "com.atlas.application..", "com.atlas.payment..", "com.atlas.catalog..",
                        "com.atlas.inventory..", "com.atlas.account..", "com.atlas.admission..")
                .check(productionClasses());
    }

    private static JavaClasses productionClasses() {
        return new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages(ROOT);
    }
}
