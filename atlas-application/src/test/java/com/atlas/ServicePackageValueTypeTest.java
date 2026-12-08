package com.atlas;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.Test;

class ServicePackageValueTypeTest {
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