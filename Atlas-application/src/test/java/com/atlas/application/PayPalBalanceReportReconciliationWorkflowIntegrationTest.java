package com.atlas.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.atlas.application.dto.response.SettlementHttpResponse;
import com.atlas.application.service.PayPalBalanceReportReconciliationService;
import com.atlas.application.service.PayPalBalanceReportRunIngestionService;
import com.atlas.payment.dto.response.PayPalReportMatchResponse;
import com.atlas.payment.service.PayPalReportMatchQueryService;
import com.atlas.schema.BaselineSchema;
import com.atlas.settlement.dto.response.PayPalBalanceReportResponse;
import com.atlas.settlement.exception.SettlementException;
import com.atlas.settlement.model.PayPalBalanceReportDispositionType;
import com.atlas.settlement.model.PayPalBalanceReportRowStatus;
import com.atlas.settlement.repository.PayPalBalanceReportRepository;
import com.atlas.settlement.service.PayPalBalanceReportOperatorService;
import com.atlas.settlement.service.PayPalBalanceReportParser;
import com.atlas.settlement.service.PayPalBalanceReportStore;
import com.atlas.settlement.service.impl.PayPalBalanceReportParserImpl;
import com.atlas.settlement.service.impl.PayPalBalanceReportOperatorServiceImpl;
import com.atlas.support.SharedPostgresContainer;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers(disabledWithoutDocker = true)
class PayPalBalanceReportReconciliationWorkflowIntegrationTest {

    private static final String REPORT = """
            RH,Report name,Report status,Report generated,Hierarchy,Timezone
            RH,BALANCE_TRANSACTIONAL_REPORT,Success,15/02/22,synthetic,UTC
            RS,Account ID,Balance,Currency,Available,Withheld,Total
            RD,Record ID,Related record ID,Original record ID,Record type,Record subtype,Record currency,Gross  amount,Total fees net billed,Net  amount,Transfer ID
            RD,capture-1,,capture-1,Sale,,USD,100.00,-3.00,97.00,
            RD,refund-1,capture-1,capture-1,Refund,Referenced,USD,-10.00,0,-10.00,
            RD,capture-mismatch,,capture-mismatch,Sale,,USD,49.99,-1.00,48.99,
            RD,capture-duplicate,,capture-duplicate,Sale,,USD,5.00,0,5.00,
            RD,capture-duplicate,,capture-duplicate,Sale,,USD,5.00,0,5.00,
            RD,missing-capture,,missing-capture,Sale,,USD,2.00,0,2.00,
            RD,withdrawal-1,,,Withdraw money,,USD,-90.00,0,-90.00,bank-transfer-1
            RF,File number,,Total records,Total files,,,,,Total records
            RF,1,,7,1,,,,,7
            """;

    @Container
    private static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    private JdbcTemplate jdbc;
    private PayPalBalanceReportReconciliationService reconciliation;
    private PayPalBalanceReportRunIngestionService ingestion;
    private PayPalBalanceReportOperatorService operator;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("DROP SCHEMA public CASCADE");
        jdbc.execute("CREATE SCHEMA public");
        jdbc.execute(BaselineSchema.script());

        PayPalReportMatchQueryService matchQuery = mock(PayPalReportMatchQueryService.class);
        when(matchQuery.findByRecordIds(any())).thenReturn(List.of(
                new PayPalReportMatchResponse.Candidate("capture-1", PayPalReportMatchResponse.Kind.CAPTURE,
                        true, "capture-1", 10_000L, "USD"),
                new PayPalReportMatchResponse.Candidate("refund-1", PayPalReportMatchResponse.Kind.REFUND,
                        true, "capture-1", 1_000L, "USD"),
                new PayPalReportMatchResponse.Candidate("capture-mismatch", PayPalReportMatchResponse.Kind.CAPTURE,
                        true, "capture-mismatch", 5_000L, "USD")));
        PayPalBalanceReportRepository store = new PayPalBalanceReportRepository(jdbc);
        reconciliation = new PayPalBalanceReportReconciliationService(matchQuery, new PayPalBalanceReportParserImpl());
        ingestion = new PayPalBalanceReportRunIngestionService(reconciliation, store);
        operator = new PayPalBalanceReportOperatorServiceImpl(store, Clock.systemUTC());
    }

    @Test
    void repeatedReportReturnsPersistedRunAndDoesNotCreateMoreRows() {
        var first = ingestion.reconcile(REPORT.getBytes(StandardCharsets.UTF_8));
        var replay = ingestion.reconcile(REPORT.getBytes(StandardCharsets.UTF_8));

        assertThat(first.runId()).isNotNull();
        assertThat(first.duplicateUpload()).isFalse();
        assertThat(replay.runId()).isEqualTo(first.runId());
        assertThat(replay.uploadedAt()).isEqualTo(first.uploadedAt());
        assertThat(replay.duplicateUpload()).isTrue();
        assertThat(replay.rows()).usingRecursiveComparison()
                .withComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .isEqualTo(first.rows());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM paypal_balance_report_run", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM paypal_balance_report_row", Integer.class))
                .isEqualTo(first.summary().totalRows());
    }

    /** 공식 샘플처럼 Record ID와 총액이 빈 Fees 행이 저장되고, 같은 보고서를 다시 올리면 그대로 복원된다. */
    @Test
    void persistsFeeRowsWithoutRecordIdOrGrossAndRestoresThemOnReplay() {
        String report = "RH,Report Name,Report Status\nRH,BALANCE_RECONCILIATION_REPORT,Success\n"
                + "RD,Merchant Account ID,Record ID,Record Type,Record Subtype,Transaction Currency,"
                + "Gross Transaction Amount,Total Net Fees\n"
                + "RD,MERCHANT0001,,Fees,Scheme Fees,GBP,,-0.02301\n"
                + "RD,MERCHANT0001,,Fees,Scheme Fees,USD,,-2.53386\n"
                + "RF,File Number,Total Records,Total Files\nRF,1,2,1\n";

        var first = ingestion.reconcile(report.getBytes(StandardCharsets.UTF_8));
        var replay = ingestion.reconcile(report.getBytes(StandardCharsets.UTF_8));

        assertThat(first.rows()).extracting(row -> row.status())
                .containsExactly(PayPalBalanceReportRowStatus.UNMATCHED, PayPalBalanceReportRowStatus.UNMATCHED);
        assertThat(first.rows()).extracting(row -> row.reasonCode()).containsOnly("UNSUPPORTED_PROVIDER_RECORD_TYPE");
        assertThat(replay.duplicateUpload()).isTrue();
        assertThat(replay.rows()).usingRecursiveComparison()
                .withComparatorForType(BigDecimal::compareTo, BigDecimal.class).isEqualTo(first.rows());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM paypal_balance_report_row WHERE record_id = '' AND gross_amount IS NULL",
                Integer.class)).isEqualTo(2);
    }

    @Test
    void exceptionSearchAndDispositionAreBoundedAuditedAndIdempotent() {
        var run = ingestion.reconcile(REPORT.getBytes(StandardCharsets.UTF_8));
        var exception = run.rows().stream()
                .filter(row -> row.status() == PayPalBalanceReportRowStatus.UNMATCHED)
                .findFirst().orElseThrow();

        var matched = run.rows().stream()
                .filter(row -> row.status() == PayPalBalanceReportRowStatus.MATCHED)
                .findFirst().orElseThrow();
        assertThatThrownBy(() -> operator.recordDisposition(run.runId(), matched.rowNumber(), PayPalBalanceReportDispositionType.DEFERRED,
                "settlement-operator", "not an exception", "matched-row-key"))
                .isInstanceOfSatisfying(SettlementException.class,
                        error -> assertThat(error.code()).isEqualTo(SettlementException.Code.CONFLICT));

        var first = operator.recordDisposition(run.runId(), exception.rowNumber(), PayPalBalanceReportDispositionType.DEFERRED,
                "settlement-operator", "Awaiting external evidence", "disposition-key-1");
        var replay = operator.recordDisposition(run.runId(), exception.rowNumber(), PayPalBalanceReportDispositionType.DEFERRED,
                "settlement-operator", "Awaiting external evidence", "disposition-key-1");
        assertThat(replay.dispositionId()).isEqualTo(first.dispositionId());
        assertThatThrownBy(() -> operator.recordDisposition(run.runId(), exception.rowNumber(), PayPalBalanceReportDispositionType.DEFERRED,
                "settlement-operator", "different reason", "disposition-key-1"))
                .isInstanceOfSatisfying(SettlementException.class,
                        error -> assertThat(error.code()).isEqualTo(SettlementException.Code.CONFLICT));

        var history = operator.dispositionHistory(run.runId(), exception.rowNumber());
        assertThat(history).hasSize(1);
        assertThat(Arrays.stream(PayPalBalanceReportResponse.Disposition.class.getRecordComponents())
                .map(component -> component.getName()).toList()).doesNotContain("idempotencyKey");
        assertThat(operator.summary().pendingDispositions()).isEqualTo(4);

        var page = operator.listExceptions(PayPalBalanceReportRowStatus.UNMATCHED, null, null, exception.recordId(), 20, 0);
        assertThat(page.items()).extracting(PayPalBalanceReportResponse.Row::recordId).contains(exception.recordId());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM paypal_balance_report_disposition", Integer.class))
                .isEqualTo(1);
    }

    /**
     * 운영은 {@code @Transactional} 프록시가 적용된 저장소를 쓴다. {@code new}로 만든 저장소에는 그 경계가 없어
     * 다른 시험은 원자성을 증명하지 못하므로 여기서는 Spring 트랜잭션 안에서 행 삽입 도중 실패시킨다.
     */
    @Test
    void midInsertFailureRollsBackTheRunAndItsRowsTogether() {
        jdbc.execute("""
                CREATE FUNCTION fail_third_row() RETURNS trigger AS $$
                BEGIN
                    IF NEW.row_number = 3 THEN RAISE EXCEPTION 'injected'; END IF;
                    RETURN NEW;
                END $$ LANGUAGE plpgsql""");
        jdbc.execute("CREATE TRIGGER fail_third_row BEFORE INSERT ON paypal_balance_report_row "
                + "FOR EACH ROW EXECUTE FUNCTION fail_third_row()");
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(PlatformTransactionManager.class,
                    () -> new DataSourceTransactionManager(jdbc.getDataSource()));
            context.register(TransactionConfiguration.class);
            context.registerBean(PayPalBalanceReportStore.class, () -> new PayPalBalanceReportRepository(jdbc));
            context.refresh();
            PayPalBalanceReportStore proxiedStore = context.getBean(PayPalBalanceReportStore.class);
            assertThat(AopUtils.isAopProxy(proxiedStore)).isTrue();
            var transactional = new PayPalBalanceReportRunIngestionService(reconciliation, proxiedStore);

            assertThatThrownBy(() -> transactional.reconcile(REPORT.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(DataAccessException.class);
        }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM paypal_balance_report_run", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM paypal_balance_report_row", Integer.class)).isZero();
    }

    @Test
    void concurrentDuplicateUploadsAndDispositionsPersistOnlyOnce() throws Exception {
        try (var executor = Executors.newFixedThreadPool(4)) {
            byte[] content = REPORT.getBytes(StandardCharsets.UTF_8);
            List<Callable<SettlementHttpResponse.PayPalBalanceReportReconciliation>> uploadTasks = List.of(
                    () -> ingestion.reconcile(content),
                    () -> ingestion.reconcile(content));
            var uploadResults = executor.invokeAll(uploadTasks);
            var firstRun = uploadResults.get(0).get();
            var replay = uploadResults.get(1).get();

            assertThat(firstRun.runId()).isEqualTo(replay.runId());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM paypal_balance_report_run", Integer.class))
                    .isEqualTo(1);

            var exception = firstRun.rows().stream()
                    .filter(row -> row.status() == PayPalBalanceReportRowStatus.UNMATCHED)
                    .findFirst().orElseThrow();
            List<Callable<PayPalBalanceReportResponse.Disposition>> dispositionTasks = List.of(
                    () -> operator.recordDisposition(firstRun.runId(), exception.rowNumber(), PayPalBalanceReportDispositionType.DEFERRED,
                            "settlement-operator", "Awaiting external evidence", "concurrent-key"),
                    () -> operator.recordDisposition(firstRun.runId(), exception.rowNumber(), PayPalBalanceReportDispositionType.DEFERRED,
                            "settlement-operator", "Awaiting external evidence", "concurrent-key"));
            var dispositionResults = executor.invokeAll(dispositionTasks);

            assertThat(dispositionResults.get(0).get().dispositionId())
                    .isEqualTo(dispositionResults.get(1).get().dispositionId());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM paypal_balance_report_disposition", Integer.class))
                    .isEqualTo(1);
        }
    }

    @Test
    void rejectsUnsupportedStatusAndClampsOperatorPages() {
        assertThat(operator.listRuns(101, 0).limit()).isEqualTo(100);
        assertThatThrownBy(() -> operator.listExceptions(PayPalBalanceReportRowStatus.MATCHED, null, null, null, 20, 0))
                .isInstanceOfSatisfying(SettlementException.class,
                        error -> assertThat(error.code()).isEqualTo(SettlementException.Code.INVALID_REQUEST));
        assertThat(operator.listExceptions(PayPalBalanceReportRowStatus.UNMATCHED, null, null, null, 101, 0).limit()).isEqualTo(100);
        assertThatThrownBy(() -> operator.listExceptions(PayPalBalanceReportRowStatus.UNMATCHED, null, null, null, 20, 10_001))
                .isInstanceOfSatisfying(SettlementException.class,
                        error -> assertThat(error.code()).isEqualTo(SettlementException.Code.INVALID_REQUEST));
    }

    @Configuration
    @EnableTransactionManagement
    static class TransactionConfiguration {
    }
}
