package com.atlas.inventorylocation;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;
import com.atlas.inventorylocation.exception.InventoryLocationException;
import com.atlas.inventorylocation.model.LocationReservationStatus;
import com.atlas.inventorylocation.service.InventoryReservationExpiryScheduler;
import com.atlas.inventorylocation.service.InventoryReservationService;
import com.atlas.order.exception.LocationClientException;
import com.atlas.order.model.RemoteReservationStatus;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Nested;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class InventoryLocationLayerBoundaryTest {
    @Test
    void controllerDoesNotDependOnRepository() {
        noClasses().that().resideInAPackage("com.atlas.inventorylocation.controller..")
                .should().dependOnClassesThat().resideInAPackage("com.atlas.inventorylocation.repository..")
                .check(productionClasses());
    }

    @Test
    void serviceDoesNotDependOnController() {
        noClasses().that().resideInAPackage("com.atlas.inventorylocation.service..")
                .should().dependOnClassesThat().resideInAPackage("com.atlas.inventorylocation.controller..")
                .check(productionClasses());
    }

    @Test
    void repositoryDoesNotDependOnHigherLayers() {
        noClasses().that().resideInAPackage("com.atlas.inventorylocation.repository..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.atlas.inventorylocation.controller..",
                        "com.atlas.inventorylocation.service..",
                        "com.atlas.inventorylocation.dto..")
                .check(productionClasses());
    }

    @Test
    void dtosDoNotDependOnRuntimeLayers() {
        noClasses().that().resideInAPackage("com.atlas.inventorylocation.dto..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.atlas.inventorylocation.controller..",
                        "com.atlas.inventorylocation.service..",
                        "com.atlas.inventorylocation.repository..")
                .check(productionClasses());
    }

    @Test
    void repositoryAndDtoLayersDoNotDependOnExceptionHandling() {
        noClasses().that().resideInAnyPackage(
                        "com.atlas.inventorylocation.repository..",
                        "com.atlas.inventorylocation.dto..")
                .should().dependOnClassesThat().resideInAPackage("com.atlas.inventorylocation.exception..")
                .check(productionClasses());
    }

    @Test
    void securityLayerDoesNotDependOnBusinessLayers() {
        noClasses().that().resideInAPackage("com.atlas.inventorylocation.security..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.atlas.inventorylocation.controller..",
                        "com.atlas.inventorylocation.service..",
                        "com.atlas.inventorylocation.repository..")
                .check(productionClasses());
    }

    private JavaClasses productionClasses() {
        return new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.atlas.inventorylocation");
    }

    @Nested
    static class OrderVocabularyTest {


        @Test
        void orderUnderstandsExactlyTheReservationStatusesThisServiceReturns() {
            assertThat(names(RemoteReservationStatus.values()))
                    .containsExactlyInAnyOrderElementsOf(names(LocationReservationStatus.values()));
        }

        @Test
        void errorCodesOrderBranchesOnAreCodesThisServiceDefines() {
            List<String> branchedOn = List.of(
                    LocationClientException.INSUFFICIENT_STOCK, LocationClientException.INVALID_STATE,
                    LocationClientException.RESERVATION_CANCELLED, LocationClientException.RESERVATION_EXPIRED);
            assertThat(names(InventoryLocationException.Code.values())).containsAll(branchedOn);
        }

        private static List<String> names(Enum<?>[] constants) {
            return Arrays.stream(constants).map(Enum::name).toList();
        }

    }

    @Nested
    static class InventoryReservationExpirySchedulerTest {

        @Test
        void repeatedServiceFailureIsContainedForTheNextFixedDelayPoll() {
            InventoryReservationService reservations = mock(InventoryReservationService.class);
            doThrow(new IllegalStateException("database unavailable"))
                    .when(reservations).expireDue(10);
            InventoryReservationExpiryScheduler worker = new InventoryReservationExpiryScheduler(reservations, 10);

            worker.poll();
            worker.poll();

            verify(reservations, times(2)).expireDue(10);
        }

    }
}
