package com.atlas.application.exception;

import com.atlas.account.exception.AccountException;
import com.atlas.admission.exception.AdmissionException;
import com.atlas.admission.exception.CampaignException;
import com.atlas.ai.exception.AssistantException;
import com.atlas.ad.exception.AdException;
import com.atlas.catalog.exception.CatalogException;
import com.atlas.inventory.exception.InventoryException;
import com.atlas.order.exception.CartException;
import com.atlas.order.exception.OrderException;
import com.atlas.payment.exception.PaymentException;
import com.atlas.settlement.exception.SettlementException;
import com.atlas.order.exception.SubscriptionException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    /** 용량 부족 응답의 재시도 대기 힌트(초). 클라이언트가 같은 순간에 몰려 재시도하지 않도록 범위로 흩는다. */
    private static final int RETRY_AFTER_MIN_SECONDS = 1;
    private static final int RETRY_AFTER_MAX_SECONDS = 3;

    private static final String CHECK_VIOLATION = "23514";
    private static final String INTEGRITY_CONSTRAINT_VIOLATION = "23000";
    private static final String SEPARATION_OF_DUTIES_MARKER = "_separation_of_duties";
    private static final String REFUND_EXCEEDS_CAPTURE_MARKER = "payment_refund_exceeds_capture";

    private final SampledFailureLog capacityFailures = new SampledFailureLog(
            LOGGER, Clock.systemUTC(), Duration.ofMinutes(1));
    /** MeterRegistry 가 없는 MVC slice 시험에서는 null 이다. 운영에서는 시작 때 0으로 등록해 첫 증가가 알림 규칙에 보이게 한다. */
    private final Counter refundCapGuardViolations;

    public GlobalExceptionHandler(ObjectProvider<MeterRegistry> meters) {
        MeterRegistry registry = meters.getIfAvailable();
        this.refundCapGuardViolations = registry == null ? null
                : Counter.builder("atlas.payment.refund.cap.guard.violations")
                        .description("환불 합계 DB 가드(V40)가 거절한 요청 수. 앱 잠금이 지켜지면 0이다(ADR-0162)")
                        .register(registry);
    }

    @ExceptionHandler({
            ApplicationException.class,
            AccountException.class,
            AssistantException.class,
            AdException.class,
            CampaignException.class,
            AdmissionException.class,
            CartException.class,
            CatalogException.class,
            InventoryException.class,
            OrderException.class,
            PaymentException.class,
            SettlementException.class,
            SubscriptionException.class
    })
    ResponseEntity<ProblemDetail> moduleException(RuntimeException exception) {
        if (exception instanceof ApplicationException application) {
            return switch (application.code()) {
                case INVALID_REQUEST -> response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", application.getMessage());
                case NOT_FOUND -> response(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", application.getMessage());
                case CONFLICT -> response(HttpStatus.CONFLICT, "CONFLICT", application.getMessage());
            };
        }
        if (exception instanceof AccountException account) {
            return switch (account.code()) {
                case INVALID_CREDENTIALS, INVALID_REFRESH_TOKEN, REFRESH_TOKEN_REUSED, ACCOUNT_DISABLED ->
                        response(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_FAILED", account.getMessage());
                case INVALID_ACTION_TOKEN ->
                        response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", account.getMessage());
                case MFA_CONFLICT, IDEMPOTENCY_CONFLICT ->
                        response(HttpStatus.CONFLICT, "CONFLICT", account.getMessage());
                case RESOURCE_NOT_OWNED -> response(HttpStatus.FORBIDDEN, "FORBIDDEN", account.getMessage());
                case INVALID_REQUEST -> response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", account.getMessage());
            };
        }
        if (exception instanceof AssistantException assistant) {
            return switch (assistant.code()) {
                case INVALID_REQUEST -> response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", assistant.getMessage());
                case CONVERSATION_NOT_FOUND ->
                        response(HttpStatus.NOT_FOUND, "CONVERSATION_NOT_FOUND", assistant.getMessage());
                case DISABLED -> response(HttpStatus.SERVICE_UNAVAILABLE, "ASSISTANT_DISABLED", assistant.getMessage());
                case BUDGET_EXHAUSTED ->
                        response(HttpStatus.CONFLICT, "ASSISTANT_BUDGET_EXHAUSTED", assistant.getMessage());
                case UNAVAILABLE -> retryableUnavailable("ASSISTANT_UNAVAILABLE", assistant.getMessage());
            };
        }
        if (exception instanceof AdException ad) {
            return switch (ad.code()) {
                case ATTRIBUTION_PAUSED -> retryableUnavailable("AD_ATTRIBUTION_PAUSED", ad.getMessage());
                case CAMPAIGN_NOT_FOUND, CREATIVE_NOT_FOUND ->
                        response(HttpStatus.NOT_FOUND, "AD_CAMPAIGN_NOT_FOUND", ad.getMessage());
                case CAMPAIGN_NOT_ACTIVE, BUDGET_TOO_LOW, CAMPAIGN_ALREADY_STARTED, EVENT_CONFLICT ->
                        response(HttpStatus.CONFLICT, "AD_CONFLICT", ad.getMessage());
                case INVALID_REQUEST ->
                        response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", ad.getMessage());
            };
        }
        if (exception instanceof CampaignException campaign) {
            return switch (campaign.code()) {
                case NOT_FOUND -> response(HttpStatus.NOT_FOUND, "CAMPAIGN_NOT_FOUND", campaign.getMessage());
                case NOT_ELIGIBLE -> response(HttpStatus.CONFLICT, "CONFLICT", campaign.getMessage());
                case INVALID_CONFIGURATION -> response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", campaign.getMessage());
            };
        }
        if (exception instanceof AdmissionException admission) {
            return switch (admission.code()) {
                case TICKET_NOT_FOUND -> response(HttpStatus.NOT_FOUND, "TICKET_NOT_FOUND", admission.getMessage());
                case CHECKOUT_SLOT_UNAVAILABLE, IDEMPOTENCY_PAYLOAD_MISMATCH, LIVE_TICKET_LIMIT_REACHED ->
                        response(HttpStatus.CONFLICT, "CONFLICT", admission.getMessage());
                case QUEUE_FULL, QUEUE_REQUIRED, QUEUE_WAITING -> queueResponse(admission);
                case INVALID_REQUEST -> response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", admission.getMessage());
            };
        }

        if (exception instanceof CartException cart) {
            return switch (cart.code()) {
                case NOT_FOUND -> response(HttpStatus.NOT_FOUND, "CART_NOT_FOUND", cart.getMessage());
                case SKU_NOT_FOUND -> response(HttpStatus.NOT_FOUND, "SKU_NOT_FOUND", cart.getMessage());
                case CONFLICT -> response(HttpStatus.CONFLICT, "CONFLICT", cart.getMessage());
                case INVALID_REQUEST -> response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", cart.getMessage());
            };
        }
        if (exception instanceof CatalogException catalog) {
            return switch (catalog.code()) {
                case NOT_FOUND -> response(HttpStatus.NOT_FOUND, "CATALOG_RESOURCE_NOT_FOUND", catalog.getMessage());
                case CONFLICT -> response(HttpStatus.CONFLICT, "CONFLICT", catalog.getMessage());
                case PRODUCT_NOT_ORDERABLE -> response(HttpStatus.CONFLICT, "PRODUCT_NOT_ORDERABLE", catalog.getMessage());
                case INVALID_REQUEST -> response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", catalog.getMessage());
            };
        }
        if (exception instanceof InventoryException inventory) {
            return switch (inventory.code()) {
 case NOT_FOUND -> response(HttpStatus.NOT_FOUND, "INVENTORY_RESERVATION_NOT_FOUND", inventory.getMessage());
                case LOCATION_NOT_FOUND -> response(HttpStatus.NOT_FOUND, "INVENTORY_LOCATION_NOT_FOUND", inventory.getMessage());
 case POOL_NOT_FOUND -> response(HttpStatus.NOT_FOUND, "INVENTORY_POOL_NOT_FOUND", inventory.getMessage());
                case UNAVAILABLE, CONFLICT -> response(HttpStatus.CONFLICT, "CONFLICT", inventory.getMessage());
                case INSUFFICIENT_STOCK ->
                        response(HttpStatus.CONFLICT, "INSUFFICIENT_STOCK", inventory.getMessage());
                case INVALID_REQUEST -> response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", inventory.getMessage());
            };
        }
        if (exception instanceof OrderException order) {
            return switch (order.code()) {
                case SHIPMENT_NOT_FOUND -> response(HttpStatus.NOT_FOUND, "ORDER_SHIPMENT_NOT_FOUND", order.getMessage());
                case NOT_FOUND -> response(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", order.getMessage());
                case CONFLICT -> response(HttpStatus.CONFLICT, "CONFLICT", order.getMessage());
                case INVALID_REQUEST -> response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", order.getMessage());
                case RETURN_WINDOW_EXPIRED ->
                        response(HttpStatus.CONFLICT, "RETURN_WINDOW_EXPIRED", order.getMessage());
                case INVENTORY_UNAVAILABLE -> {
                    int retryAfter = ThreadLocalRandom.current().nextInt(
                            RETRY_AFTER_MIN_SECONDS, RETRY_AFTER_MAX_SECONDS + 1);
                    ResponseEntity<ProblemDetail> base = response(
                            HttpStatus.SERVICE_UNAVAILABLE, "INVENTORY_UNAVAILABLE", order.getMessage());
                    yield ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                            .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter))
                            .body(base.getBody());
                }
                case SPENDING_CAP_EXCEEDED ->
                        response(HttpStatus.CONFLICT, "SPENDING_CAP_EXCEEDED", order.getMessage());
            };
        }
        if (exception instanceof PaymentException payment) {
            return switch (payment.code()) {
                case ATTEMPT_NOT_FOUND ->
                        response(HttpStatus.NOT_FOUND, "PAYMENT_ATTEMPT_NOT_FOUND", payment.getMessage());
                case INVALID_REQUEST -> response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", payment.getMessage());
                case PAYMENT_PROVIDER_DISABLED ->
                        response(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_PROVIDER_DISABLED", payment.getMessage());
                case PAYMENT_PROVIDER_UNAVAILABLE ->
                        retryableUnavailable("PAYMENT_PROVIDER_UNAVAILABLE", payment.getMessage());
                case NOT_FOUND -> response(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", payment.getMessage());
                case CONFLICT -> response(HttpStatus.CONFLICT, "CONFLICT", payment.getMessage());
            };
        }

        if (exception instanceof SubscriptionException subscription) {
            return switch (subscription.code()) {
                case INVALID_REQUEST -> response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        subscription.getMessage());
                case NOT_FOUND -> response(HttpStatus.NOT_FOUND, "SUBSCRIPTION_NOT_FOUND",
                        subscription.getMessage());
                case CONFLICT -> response(HttpStatus.CONFLICT, "CONFLICT", subscription.getMessage());
            };
        }
        if (exception instanceof SettlementException settlement) {
            return switch (settlement.code()) {
                case INVALID_REQUEST ->
                        response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", settlement.getMessage());
                case CONFLICT -> response(HttpStatus.CONFLICT, "CONFLICT", settlement.getMessage());
                case NOT_FOUND -> response(HttpStatus.NOT_FOUND, "NOT_FOUND", settlement.getMessage());
            };
        }
        return internalError(exception);
    }

    /**
     * 인기 상품 대기열 응답. 대기 중이거나 대기열이 가득 찬 요청은 서버가 처리할 수 없는 것이 아니라 지금 처리하면
     * 안 되는 것이므로 429로 알리고 {@code Retry-After}로 재시도 간격을 준다(ADR-0124). ticket이 필요한데 없는
     * 요청도 같은 계약이다. 폴링 클라이언트는 이 값보다 자주 조회하지 않는다.
     */
    private static ResponseEntity<ProblemDetail> retryableUnavailable(String code, String message) {
        int retryAfter = ThreadLocalRandom.current().nextInt(RETRY_AFTER_MIN_SECONDS, RETRY_AFTER_MAX_SECONDS + 1);
        ResponseEntity<ProblemDetail> base = response(HttpStatus.SERVICE_UNAVAILABLE, code, message);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter))
                .body(base.getBody());
    }

    private static ResponseEntity<ProblemDetail> queueResponse(AdmissionException exception) {
        String code = switch (exception.code()) {
            case QUEUE_FULL -> "QUEUE_FULL";
            case QUEUE_REQUIRED -> "QUEUE_REQUIRED";
            default -> "QUEUE_WAITING";
        };
        long retryAfter = exception.retryAfterSeconds() > 0 ? exception.retryAfterSeconds() : 5;
        ResponseEntity<ProblemDetail> base = response(HttpStatus.TOO_MANY_REQUESTS, code, null);
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter))
                .body(base.getBody());
    }

    /**
     * DB 연결을 얻지 못하거나(풀 고갈), DB에 닿지 못하거나, 쿼리가 시간 제한을 넘긴 경우. 서버가 일시적으로 요청을
     * 처리할 수 없는 상태이므로 500이 아니라 503과 {@code Retry-After}로 알려 클라이언트와 중간 계층이 재시도 여부를
     * 판단하게 한다(RFC 9110 15.6.4). 원인이 코드 결함이 아니므로 요청마다 전체 스택을 남기지 않는다.
     */
    @ExceptionHandler({
            CannotCreateTransactionException.class,
            CannotGetJdbcConnectionException.class,
            QueryTimeoutException.class,
            DataAccessResourceFailureException.class,
            PessimisticLockingFailureException.class
    })
    ResponseEntity<ProblemDetail> capacityUnavailable(Exception exception) {
        capacityFailures.warn(MDC.get("requestId"), exception);
        int retryAfter = ThreadLocalRandom.current().nextInt(RETRY_AFTER_MIN_SECONDS, RETRY_AFTER_MAX_SECONDS + 1);
        ResponseEntity<ProblemDetail> base = response(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", null);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter))
                .body(base.getBody());
    }

    /**
     * PostgreSQL 잠금 대기 초과(55P03, {@code lock_timeout})와 교착(40P01)은 Spring JDBC 경로에서
     * {@link UncategorizedSQLException}으로 올라와 위 목록에 걸리지 않는다(JPA 경로는
     * {@link PessimisticLockingFailureException}). 둘 다 트랜잭션이 롤백돼 같은 Idempotency-Key로
     * 재시도해도 안전하므로 같은 503으로 알리고, 다른 SQL 오류는 500으로 둔다(ADR-0083).
     */
    @ExceptionHandler(UncategorizedSQLException.class)
    ResponseEntity<ProblemDetail> uncategorizedSql(UncategorizedSQLException exception) {
        String sqlState = exception.getSQLException() == null ? null : exception.getSQLException().getSQLState();
        if ("55P03".equals(sqlState) || "40P01".equals(sqlState)) {
            return capacityUnavailable(exception);
        }
        return internalError(exception);
    }

    /**
     * 지급 운영자 감사 행의 DB trigger가 같은 사람의 연속 단계를 거절한 경우(V5, ADR-0092). 승인 트랜잭션은 이미
     * 롤백됐고, 같은 사람이 다시 보내도 결과가 같으므로 409가 아니라 403으로 알린다.
     *
     * <p>환불 합계 DB 가드(V40, ADR-0162)가 거절한 경우는 환불 트랜잭션이 커밋 직전에 롤백돼 돈이 움직이지 않았고(PayPal 호출은
     * 커밋 뒤라 나가지 않는다), 같은 Idempotency-Key 로 다시 보내면 앱 검사가 현재 합계로 판단하므로 409 로 알린다. 앱이
     * 잠금과 합계 검사로 먼저 거절하므로 이 가드의 발동은 잠금 누락이나 합계 정의 불일치 같은 결함의 신호다. 409 는 5xx 가용성
     * 알림에 잡히지 않으므로 ERROR 로그와 counter({@code AtlasRefundCapGuardTriggered} 알림)로 따로 알린다. 다른 무결성 위반은
     * 코드 결함이라 500으로 둔다.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ProblemDetail> dataIntegrityViolation(DataIntegrityViolationException exception) {
        Throwable cause = exception.getMostSpecificCause();
        if (cause instanceof SQLException sql && CHECK_VIOLATION.equals(sql.getSQLState())
                && cause.getMessage() != null && cause.getMessage().contains(SEPARATION_OF_DUTIES_MARKER)) {
            return response(HttpStatus.FORBIDDEN, "SEPARATION_OF_DUTIES", null);
        }
        if (cause instanceof SQLException sql && INTEGRITY_CONSTRAINT_VIOLATION.equals(sql.getSQLState())
                && cause.getMessage() != null && cause.getMessage().contains(REFUND_EXCEEDS_CAPTURE_MARKER)) {
            if (refundCapGuardViolations != null) refundCapGuardViolations.increment();
            LOGGER.error("환불 합계 DB 가드가 거절했다. 앱 잠금 누락이나 합계 정의 불일치를 점검한다 (requestId={}) {}",
                    MDC.get("requestId"), cause.getMessage());
            return response(HttpStatus.CONFLICT, "REFUND_EXCEEDS_CAPTURE", null);
        }
        return internalError(exception);
    }

    /**
     * 경로·쿼리 변수 형식 오류와 읽을 수 없는 요청 본문(깨진 JSON, 알 수 없는 enum 값)은 모두 클라이언트 입력 오류다.
     * 이 둘이 {@link #handleUnexpected}로 떨어지면 500으로 응답하므로 따로 400으로 매핑한다.
     */
    @ExceptionHandler({MethodArgumentTypeMismatchException.class, HttpMessageNotReadableException.class})
    ResponseEntity<ProblemDetail> invalidArgument(Exception exception) {
        ResponseEntity<ProblemDetail> error = response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", null);
        String requestId = MDC.get("requestId");
        String instanceId = requestId == null ? UUID.randomUUID().toString() : requestId;
        error.getBody().setInstance(URI.create("urn:atlas:request:" + instanceId));
        return error;
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> handleUnexpected(Exception exception) {
        if (exception instanceof ErrorResponse errorResponse) {
            HttpStatusCode status = errorResponse.getStatusCode();
            if (status.is5xxServerError()) return internalError(exception);
            String code = codeFor(status);
            return response(status, code, null);
        }
        return internalError(exception);
    }

    private ResponseEntity<ProblemDetail> internalError(Exception exception) {
        LOGGER.error("처리되지 않은 HTTP 예외 (requestId={})", MDC.get("requestId"), exception);
        return response(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", null);
    }

    private static String codeFor(HttpStatusCode status) {
        return switch (status.value()) {
            case 400 -> "INVALID_REQUEST";
            case 404 -> "RESOURCE_NOT_FOUND";
            case 409 -> "CONFLICT";
            default -> "HTTP_ERROR";
        };
    }

    private static ResponseEntity<ProblemDetail> response(
            HttpStatusCode status, String code, String ignoredInternalDetail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, koreanDetail(status, code));
        problem.setProperty("code", code);
        String requestId = MDC.get("requestId");
        if (requestId != null) problem.setProperty("requestId", requestId);
        return ResponseEntity.status(status).body(problem);
    }

    private static String koreanDetail(HttpStatusCode status, String code) {
        return switch (code) {
            case "PAYMENT_PROVIDER_DISABLED" -> "현재 결제 서비스가 활성화되어 있지 않습니다.";
            case "PAYMENT_PROVIDER_UNAVAILABLE" -> "결제 서비스에 일시적으로 연결할 수 없습니다. 결제 상태를 확인한 뒤 같은 요청으로 다시 시도해 주세요.";
            case "INSUFFICIENT_STOCK" -> "요청한 수량의 재고를 확보할 수 없습니다.";
            case "PRODUCT_NOT_ORDERABLE" -> "현재 주문할 수 없는 상품입니다.";
            case "REFUND_EXCEEDS_CAPTURE" -> "환불 합계가 결제 금액을 넘어 처리하지 않았습니다. 이 요청으로 환불된 금액은 없습니다. 같은 Idempotency-Key 로 다시 요청하면 현재 환불 가능 금액으로 결과를 확인할 수 있습니다.";
            case "SEPARATION_OF_DUTIES" -> "이전 단계를 수행한 운영자는 이 단계를 수행할 수 없습니다. 다른 운영자가 처리해 주세요.";
            case "INTERNAL_ERROR" -> "서버에서 요청을 처리하지 못했습니다. 요청 ID를 고객 지원에 전달해 주세요.";
            case "SERVICE_UNAVAILABLE" -> "서버가 일시적으로 요청을 처리할 수 없습니다. 잠시 후 다시 시도해 주세요.";
            case "QUEUE_REQUIRED" -> "이 상품은 대기열 입장권이 필요합니다. 대기열에 입장한 뒤 다시 시도해 주세요.";
            case "QUEUE_WAITING" -> "대기 중입니다. 안내된 재시도 간격 뒤에 대기 순번을 확인해 주세요.";
            case "QUEUE_FULL" -> "지금은 대기열이 가득 찼습니다. 안내된 시간 뒤에 다시 입장해 주세요.";
            default -> switch (status.value()) {
                case 400 -> "요청 정보를 확인해 주세요.";
                case 401 -> "인증이 필요합니다.";
                case 403 -> "요청을 수행할 권한이 없습니다.";
                case 404 -> "요청한 정보를 찾을 수 없습니다.";
                case 409 -> "현재 상태에서는 요청을 처리할 수 없습니다.";
                case 503 -> "서비스를 일시적으로 사용할 수 없습니다.";
                default -> "요청을 처리할 수 없습니다.";
            };
        };
    }

    /**
     * 과부하 중 반복되는 인프라 실패를 요청마다 전체 스택으로 남기지 않도록 한 줄 로그와 표본 스택으로 나눈다.
     *
     * <p>연결 풀이 고갈되면 모든 요청이 같은 예외로 실패하는데, 요청마다 전체 스택 트레이스를 남기면 실패 요청 1건당
     * 약 25KB가 쌓여 이미 실패 중인 앱에 디스크와 CPU 부담을 더한다(EXP-051). 평소에는 요청 ID, 예외 종류, 메시지만
     * 한 줄로 남기고, 원인 분석용 전체 스택은 예외 종류마다 {@code stackInterval}에 한 번만 남긴다.
     */
    private static final class SampledFailureLog {
        private final Logger logger;
        private final Clock clock;
        private final long stackIntervalNanos;
        private final Map<String, Long> lastStackAt = new ConcurrentHashMap<>();

        private SampledFailureLog(Logger logger, Clock clock, Duration stackInterval) {
            this.logger = Objects.requireNonNull(logger);
            this.clock = Objects.requireNonNull(clock);
            this.stackIntervalNanos = Objects.requireNonNull(stackInterval).toNanos();
        }

        private void warn(String requestId, Exception exception) {
            String type = exception.getClass().getName();
            if (shouldLogStack(type)) {
                logger.warn("용량 부족으로 요청을 거절했습니다 (requestId={}, type={}). 이 종류의 전체 스택은 "
                        + "주기마다 한 번만 남깁니다.", requestId, type, exception);
            } else {
                logger.warn("용량 부족으로 요청을 거절했습니다 (requestId={}, type={}, message={})",
                        requestId, type, exception.getMessage());
            }
        }

        private boolean shouldLogStack(String type) {
            long now = clock.millis() * 1_000_000L;
            boolean[] logStack = {false};
            lastStackAt.compute(type, (key, last) -> {
                if (last == null || now - last >= stackIntervalNanos) {
                    logStack[0] = true;
                    return now;
                }
                return last;
            });
            return logStack[0];
        }
    }
}
