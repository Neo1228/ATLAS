package com.atlas;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.core.domain.properties.HasName.Predicates.nameMatching;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ModuleBoundaryTest {
    /**
     * AI 모듈 안의 LLM 클라이언트(OpenAI 호환 chat completions 호출, 설정, 요청·응답, 예외, 역할 enum). 병합 전 별도
     * 모듈(atlas-ai)이던 클래스들이라 이름과 위치로 함께 고른다. 쇼핑 비서와 반품 검토 구현은 여기에 들지 않는다.
     * 배열 타입(enum의 {@code values()})은 이름이 {@code [L...;}이므로 그 형태도 받는다.
     */
    private static final DescribedPredicate<JavaClass> LLM_CLIENT = resideInAPackage("com.atlas.ai..")
            .and(nameMatching("(\\[+L)?com\\.atlas\\.ai\\.[a-z.]+\\.(ChatCompletion|Llm|OpenAi|ChatRole)[A-Za-z0-9$]*;?"))
            .as("LLM client classes");
    /**
     * application이 쓸 수 있는 AI 모듈 클래스의 허용 목록(쇼핑 비서의 공개 계약). 중첩 타입과 배열도 받는다. 여기에 없는
     * {@code com.atlas.ai..} 클래스는 이름과 무관하게 application에서 쓸 수 없다. 새 클래스를 application에 노출하려면 이
     * 목록에 직접 더해야 한다.
     */
    private static final DescribedPredicate<JavaClass> SHOPPING_ASSISTANT_SURFACE = resideInAPackage("com.atlas.ai..")
            .and(nameMatching("(\\[+L)?com\\.atlas\\.ai\\.("
            + "service\\.(ShoppingAssistantService|LlmProviderObserver)"
            + "|dto\\.request\\.AssistantTurnRequest"
            + "|dto\\.response\\.(AssistantToolCallSummary|AssistantToolResponse|AssistantTurnResponse|SpendingCapResponse)"
            + "|exception\\.AssistantException"
            + ")(\\$[A-Za-z0-9$]*)?;?"))
            .as("shopping assistant surface of atlas-ai");

    @Test
    void dependenciesRespectLayeredModulePackages() {
        JavaClasses source = productionClasses();

        String[] javaAndFramework = {"java..", "javax..", "jakarta..", "org.springframework..", "org.slf4j.."};
        String[] javaAndPersistence = append(javaAndFramework, "org.hibernate.annotations..", "org.hibernate.id.uuid..");
        String[] applicationDependencies = {
                "com.atlas.application..", "com.atlas",
                "com.atlas.admission.service", "com.atlas.admission.dto.request",
                "com.atlas.admission.dto.response", "com.atlas.admission.model", "com.atlas.admission.exception",
                "com.atlas.admission.service", "com.atlas.admission.dto.request",
                "com.atlas.admission.dto.response", "com.atlas.admission.model", "com.atlas.admission.exception",
                "com.atlas.inventory.service", "com.atlas.inventory.dto.request",
                "com.atlas.inventory.dto.response", "com.atlas.inventory.model", "com.atlas.inventory.exception",
                "com.atlas.order.service", "com.atlas.order.dto.request",
                "com.atlas.order.dto.response", "com.atlas.order.model", "com.atlas.order.exception",
                "com.atlas.payment.service", "com.atlas.payment.dto.request",
                "com.atlas.payment.dto.response", "com.atlas.payment.model", "com.atlas.payment.exception",
                "com.atlas.payment.provider",
                "com.atlas.payment.provider.exchange",
                "com.atlas.payment.provider.paypal",
                "com.atlas.payment.provider.paypal.payouts",
                "com.atlas.settlement.service", "com.atlas.settlement.model", "com.atlas.settlement.dto.request",
                "com.atlas.settlement.dto.response", "com.atlas.settlement.exception",
                "com.atlas.catalog.service", "com.atlas.catalog.model", "com.atlas.catalog.dto.request",
                "com.atlas.catalog.dto.response", "com.atlas.catalog.exception",
                "com.atlas.order.service", "com.atlas.order.dto.request",
                "com.atlas.order.dto.response", "com.atlas.order.exception",
                "com.atlas.account.service", "com.atlas.account.dto.request",
                "com.atlas.account.dto.response", "com.atlas.account.exception",
                "com.atlas.account.security",
                "com.atlas.ai.service", "com.atlas.ai.dto.request",
                "com.atlas.ai.dto.response", "com.atlas.ai.exception",
                "com.atlas.ad.service", "com.atlas.ad.dto.request",
                "com.atlas.ad.dto.response", "com.atlas.ad.exception",
                "net.ttddyy.dsproxy..",
                "com.nimbusds..",
                "io.micrometer..",
            // Redis admission gate의 client. 이 모듈 밖으로 퍼지지 않도록 application 패키지에서만 허용한다.
            "io.lettuce..",
            // status polling 전용 read pool. application repository 구현체만 Hikari를 직접 소유한다.
            "com.zaxxer.hikari..",
            // 예약 이벤트 relay의 Kafka producer와 payload JSON. 이 모듈 밖으로 퍼지지 않도록 application 패키지에서만 허용한다.
            "org.apache.kafka..", "tools.jackson..",
                "java..", "javax..", "jakarta..", "org.springframework..", "org.slf4j.."
        };
        // application은 AI 모듈의 쇼핑 비서 계약(허용 목록)만 쓴다. LLM 클라이언트를 포함한 그 밖의 AI 모듈 클래스는 이름과
        // 무관하게 쓸 수 없다. 병합 전에는 LLM 클라이언트 모듈이 application의 운영 컴파일 경로에 없어서 지켜지던 경계다.
        noClasses().that().resideInAnyPackage("com.atlas.application..", "com.atlas")
                .should().dependOnClassesThat(resideInAPackage("com.atlas.ai..").and(not(SHOPPING_ASSISTANT_SURFACE)))
                .check(source);
        enforceAllowedDependencies(source, "com.atlas.application..", applicationDependencies);
        enforceAllowedDependencies(source, "com.atlas", applicationDependencies);

        enforceAllowedDependencies(source, "com.atlas.admission..",
                append(javaAndPersistence, "com.atlas.admission..",
                        "com.atlas.admission.service", "com.atlas.admission.dto.response",
                        "com.atlas.admission.model", "com.atlas.admission.exception",
                        "com.atlas.catalog.service", "com.atlas.catalog.model",
                        "com.atlas.catalog.dto.response"));
        enforceAllowedDependencies(source, "com.atlas.inventory..",
                append(javaAndPersistence, "com.atlas.inventory.."));
        // flyway와 tools.jackson은 상품 검색 read model(ADR-0168)의 별도 PostgreSQL schema 이력과 upsert·OpenSearch JSON용이다.
        enforceAllowedDependencies(source, "com.atlas.catalog..",
                append(javaAndPersistence, "com.atlas.catalog..", "org.flywaydb..", "tools.jackson..",
                        "com.atlas.inventory.service", "com.atlas.inventory.dto.request"));
        enforceAllowedDependencies(source, "com.atlas.order..",
                append(javaAndPersistence, "com.atlas.order..",
                        "com.atlas.admission.service", "com.atlas.admission.dto.request",
                        "com.atlas.admission.dto.response", "com.atlas.admission.model", "com.atlas.admission.exception",
                        "com.atlas.inventory.service", "com.atlas.inventory.dto.request",
                        "com.atlas.inventory.dto.response", "com.atlas.inventory.model", "com.atlas.inventory.exception",
                        "com.atlas.payment.service", "com.atlas.payment.dto.request",
                        "com.atlas.payment.dto.response", "com.atlas.payment.model", "com.atlas.payment.exception",
                        "com.atlas.settlement.service", "com.atlas.settlement.model", "com.atlas.settlement.dto.request",
                        "com.atlas.settlement.dto.response", "com.atlas.settlement.exception",
                        "com.atlas.catalog.service", "com.atlas.catalog.model",
                        "com.atlas.catalog.dto.request", "com.atlas.catalog.dto.response",
                        "com.atlas.catalog.exception",
                        "com.atlas.order.service", "com.atlas.order.dto.request", "com.atlas.order.dto.response"));
        enforceAllowedDependencies(source, "com.atlas.payment..",
                append(javaAndPersistence, "com.atlas.payment..", "tools.jackson.."));
        // flyway는 정산 조회 투영(ADR-0167)의 별도 PostgreSQL schema 이력용이다.
        enforceAllowedDependencies(source, "com.atlas.settlement..",
                append(javaAndPersistence, "com.atlas.settlement..", "org.apache.commons.csv..", "org.flywaydb.."));
        enforceAllowedDependencies(source, "com.atlas.ad..",
                append(javaAndPersistence, "com.atlas.ad..", "io.micrometer..",
                        "com.atlas.catalog.service", "com.atlas.catalog.dto.response",
                        "com.atlas.catalog.model", "com.atlas.catalog.exception",
                        "com.atlas.order.service", "com.atlas.order.dto.response",
                        "com.atlas.order.model", "com.atlas.order.exception"));
        enforceAllowedDependencies(source, "com.atlas.account..",
                append(javaAndPersistence, "com.atlas.account..", "com.bastiaanjansen.otp.."));
        // LLM 클라이언트는 어떤 도메인 모듈에도, 같은 모듈의 쇼핑 비서에도 의존하지 않는다(ADR-0109).
        classes().that(LLM_CLIENT)
                .should().onlyDependOnClassesThat(
                        resideInAnyPackage(append(javaAndFramework, "tools.jackson..")).or(LLM_CLIENT))
                .check(source);
        // 쇼핑 비서와 order 소유 계약의 구현은 다른 모듈의 공개 계약(service, dto, model, exception)만 쓴다.
        // 저장소·엔티티·구현에는 닿지 않는다. order가 소유한 반품 검토 계약(order.service)을 구현하므로 의존은 ai → order 한 방향이다.
        enforceAllowedDependencies(source, "com.atlas.ai..",
                append(javaAndFramework, "com.atlas.ai..", "tools.jackson..",
                        "com.atlas.catalog.service", "com.atlas.catalog.dto.response", "com.atlas.catalog.model",
                        "com.atlas.catalog.exception",
                        "com.atlas.order.service", "com.atlas.order.dto.response", "com.atlas.order.exception",
                        "com.atlas.payment.exception"));
        // 같은 모듈 안에서도 쇼핑 비서 쪽은 LLM 클라이언트의 공개 계약만 쓰고 provider·config·구현에는 닿지 않는다.
        noClasses().that().resideInAPackage("com.atlas.ai..").and(not(LLM_CLIENT))
                .should().dependOnClassesThat(LLM_CLIENT.and(not(resideInAnyPackage(
                        "com.atlas.ai.service", "com.atlas.ai.dto.request", "com.atlas.ai.dto.response",
                        "com.atlas.ai.model", "com.atlas.ai.exception"))))
                .check(source);
        noClasses().that().resideInAPackage("com.atlas..")
                .and().resideOutsideOfPackage("..persistence.entity..")
                .should().dependOnClassesThat()
                .resideInAnyPackage("org.hibernate.annotations..", "org.hibernate.id.uuid..")
                .check(source);

    }


    /** 기존 service.impl의 협력 class. 새 class는 ServiceImpl로만 추가한다. */
    private static final Set<String> EXISTING_SERVICE_COLLABORATORS = Set.of(
            "AccessTokenService", "AccountEmailSenderImpl", "AccountMfaSecretProtector", "ActionTokenIssuer",
            "AuthAttemptLimiterImpl", "BuyerHoldLimits", "FxConversionService",
            "GaugeSnapshot", "OrderHistoryReader",
            "OwnerLockRegistry", "PayPalBalanceReportParserImpl", "PaymentPreconditions", "PaymentRefunds",
            "PaymentWebhooks", "ProviderAdjustmentRecorder",
            "ReplyAmountGuard", "ReplyLanguageGuard", "ReservationEventBrokerPublisher",
            "ReservationRequestNormalizer", "ReservationTransitions",
            "ReturnRecommendationReviewLlmImpl", "ReturnRecommendationReviewer", "ReturnRecommendationRules", "SellerAccountStandingImpl",
            "SettlementPolicy", "SettlementReconciliationQueryImpl", "ShoppingTools", "StockAdmissionGate");

    @Test
    void repositoryPackageClassesUseRepositoryNames() {
        JavaClasses source = productionClasses();
        classes().that().resideInAPackage("com.atlas..repository..")
                .and().areTopLevelClasses()
                .should().haveSimpleNameEndingWith("Repository")
                .allowEmptyShould(true)
                .check(source);
    }

    @Test
    void controllerClassesUseControllerNames() {
        JavaClasses source = productionClasses();
        classes().that().resideInAnyPackage("..controller", "..controller..")
                .and().areTopLevelClasses()
                .and().haveSimpleNameNotEndingWith("Request")
                .and().haveSimpleNameNotEndingWith("Response")
                .and().haveSimpleNameNotEndingWith("Dto")
                .should().haveSimpleNameEndingWith("Controller")
                .allowEmptyShould(true)
                .check(source);
    }

    @Test
    void serviceImplTopLevelClassesAreServiceImplOrExistingCollaborators() {
        JavaClasses source = productionClasses();
        classes().that().resideInAPackage("com.atlas..service.impl")
                .and().areTopLevelClasses()
                .and().haveSimpleNameNotEndingWith("ServiceImpl")
                .and(not(nameMatching(".*\\.(" + String.join("|", EXISTING_SERVICE_COLLABORATORS) + ")")))
                .should().haveSimpleNameEndingWith("ServiceImpl")
                .allowEmptyShould(true)
                .check(source);
    }

    @Test
    void serviceClassesAvoidArtificialRoleSuffixes() {
        JavaClasses source = productionClasses();
        noClasses().that().resideInAPackage("com.atlas..service..")
                .and().areTopLevelClasses()
                .should().haveSimpleNameEndingWith("Applier")
                .orShould().haveSimpleNameEndingWith("Sweeper")
                .orShould().haveSimpleNameEndingWith("Executor")
                .orShould().haveSimpleNameEndingWith("Helper")
                .orShould().haveSimpleNameEndingWith("Util")
                .orShould().haveSimpleNameEndingWith("Manager")
                .orShould().haveSimpleNameEndingWith("Support")
                .orShould().haveSimpleNameEndingWith("Worker")
                .orShould().haveSimpleNameEndingWith("Processor")
                .orShould().haveSimpleNameEndingWith("Workflow")
                .check(source);
    }

    @Test
    void applicationControllersDoNotDependOnPersistenceOrServiceImplementations() {
        JavaClasses source = productionClasses();
        noClasses()
                .that().resideInAPackage("com.atlas.application.controller..")
                .should().dependOnClassesThat()
                .resideInAnyPackage("com.atlas..repository..", "com.atlas..persistence.entity..",
                        "com.atlas..persistence.projection..", "com.atlas..service.impl..",
                        "com.atlas..exception..")
                .check(source);
    }

    @Test
    void applicationServicesDoNotDependOnControllers() {
        // 서비스가 controller 패키지의 타입을 쓰면 계층이 거꾸로 의존한다. 서비스와 controller가 함께 쓰는 값은 application.dto에 둔다.
        JavaClasses source = productionClasses();
        noClasses()
                .that().resideInAPackage("com.atlas.application.service..")
                .should().dependOnClassesThat().resideInAPackage("com.atlas.application.controller..")
                .allowEmptyShould(true)
                .check(source);
    }

    @Test
    void controllersDeclareNoDataTypes() {
        // controller는 HTTP 매핑만 한다. 요청·응답 본문은 application.dto의 묶음 클래스(중첩 record)에 둔다.
        JavaClasses source = productionClasses();
        noClasses()
                .that().resideInAPackage("com.atlas.application.controller..")
                .should().beRecords()
                .orShould().beEnums()
                .orShould().beNestedClasses()
                .allowEmptyShould(true)
                .check(source);
    }

    @Test
    void repositoriesDoNotDependOnPublicDtosOrBusinessExceptions() {
        JavaClasses source = productionClasses();
        noClasses()
                .that().resideInAPackage("com.atlas..repository..")
                .should().dependOnClassesThat()
                .resideInAnyPackage("com.atlas..dto.request..", "com.atlas..dto.response..",
                        "com.atlas..exception..", "com.atlas.application.controller..")
                .check(source);
    }

    @Test
    void publicServiceContractsDoNotDependOnPersistenceAdaptersOrEntities() {
        JavaClasses source = productionClasses();
        noClasses()
                .that().resideInAPackage("..service")
                .and().areInterfaces()
                .should().dependOnClassesThat()
                .resideInAnyPackage("com.atlas..repository..", "com.atlas..persistence.entity..",
                        "com.atlas..persistence.projection..")
                .check(source);
    }

    private static JavaClasses productionClasses() {
        return new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.atlas");
    }

    @Test
    void domainModulesExposeServicesOnlyAsContracts() {
        // 다른 모듈이 소비하는 서비스는 interface + *Impl이다(구체 클래스를 노출하면 소비자가 구현에 묶이고 mock·교체가 어렵다).
        // 공개 service 패키지에 공개 구체 클래스가 있으면 이 규칙에 걸린다. 한 모듈 안에서만 쓰는 구체 클래스는 package-private으로 둔다.
        JavaClasses source = productionClasses();
        noClasses()
                .that().resideInAPackage("com.atlas..service")
                .and().resideOutsideOfPackage("com.atlas.application..")
                .and().arePublic()
                .and().areTopLevelClasses()
                .and().areNotInterfaces()
                .and().areNotRecords()
                .and().areNotEnums()
                .should().bePublic()
                .allowEmptyShould(true)
                .check(source);
    }

    private static void enforceAllowedDependencies(JavaClasses source, String packagePattern, String... allowedPackages) {
        ArchRule rule = classes().that().resideInAPackage(packagePattern)
                .should().onlyDependOnClassesThat().resideInAnyPackage(allowedPackages);
        rule.check(source);
    }

    private static String[] append(String[] first, String... rest) {
        String[] all = new String[first.length + rest.length];
        System.arraycopy(first, 0, all, 0, first.length);
        System.arraycopy(rest, 0, all, first.length, rest.length);
        return all;
    }
}
