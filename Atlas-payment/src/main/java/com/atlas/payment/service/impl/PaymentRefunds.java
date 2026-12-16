package com.atlas.payment.service.impl;

import static com.atlas.payment.service.impl.PaymentServiceImpl.Preconditions.invalidRequest;
import static com.atlas.payment.service.impl.PaymentServiceImpl.Preconditions.notFound;
import static com.atlas.payment.service.impl.PaymentServiceImpl.Preconditions.validateOwnerAndKey;

import com.atlas.payment.persistence.projection.RefundedTotals;
import com.atlas.payment.dto.response.PaymentRefundResponse;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.persistence.entity.PaymentAttempt;
import com.atlas.payment.persistence.entity.PaymentRefundOperation;
import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.provider.PaymentProvider;
import com.atlas.payment.dto.response.PaymentRefundProviderResponse;
import com.atlas.payment.dto.request.PaymentRefundRequest;
import com.atlas.payment.repository.PaymentAttemptRepository;
import com.atlas.payment.repository.PaymentRecoveryRepository;
import com.atlas.payment.repository.PaymentRefundRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.IdGenerator;

/**
 * 환불 예약·실행·재시도. 환불 예약은 payment_attempt 행과 attempt/멱등 키 잠금으로 직렬화하고,
 * provider 호출은 payment_refund_operation의 DB claim lease로 인스턴스 간 펜스하며 transaction 밖에서 실행한다.
 * 결과가 모호하면 {@code UNKNOWN}으로 남겨 복구 worker가 같은 provider request ID로 이어 받는다.
 */
@Component
public final class PaymentRefunds {
    /** 운영자가 PayPal에서 그 환불을 찾지 못했다는 증거 표식. PayPal refund id 자리를 대신한다. */
    private static final String PROVIDER_REFUND_NOT_FOUND = "NOT_FOUND";
    /** {@code payment_refund_operation.provider_refund_id}(varchar 64)에 들어가는 PayPal 자원 id 모양. */
    private static final Pattern PROVIDER_REFUND_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final int MAX_ACTOR_LENGTH = 128;
    private final PaymentAttemptRepository repository;
    private final PaymentRefundRepository refunds;
    private final PaymentRecoveryRepository recovery;
    private final TransactionTemplate transactions;
    private final PaymentProvider psp;
    private final Duration recoveryInitialDelay;
    private final Duration providerCallClaimTtl;
    private final IdGenerator ids;
    private final Clock clock;

    public PaymentRefunds(PaymentAttemptRepository repository,
            PaymentRefundRepository refunds, PaymentRecoveryRepository recovery, TransactionTemplate transactions,
            PaymentProvider psp,
            @Value("${atlas.payment.recovery.initial-delay:PT30S}") Duration recoveryInitialDelay,
            @Value("${atlas.payment.paypal.connect-timeout:PT2S}") Duration providerConnectTimeout,
            @Value("${atlas.payment.paypal.read-timeout:PT10S}") Duration providerReadTimeout,
            IdGenerator ids, Clock clock) {
        this.repository = Objects.requireNonNull(repository);
        this.refunds = Objects.requireNonNull(refunds);
        this.recovery = Objects.requireNonNull(recovery);
        this.transactions = Objects.requireNonNull(transactions);
        this.psp = Objects.requireNonNull(psp);
        this.recoveryInitialDelay = Objects.requireNonNull(recoveryInitialDelay);
        if (recoveryInitialDelay.isNegative()) {
            throw new IllegalArgumentException("recoveryInitialDelay must not be negative");
        }
        this.providerCallClaimTtl = PaymentServiceImpl.providerCallClaimTtl(
                providerConnectTimeout, providerReadTimeout);
        this.ids = Objects.requireNonNull(ids);
        this.clock = Objects.requireNonNull(clock);
    }

    void markRefundApplied(UUID refundOperationId) {
        if (refundOperationId == null) throw invalidRequest("Refund operation id is required");
        transactions.execute(status -> {
            PaymentRefundOperation operation = refunds.findByOperationIdForUpdate(refundOperationId)
                    .orElseThrow(() -> notFound("Refund operation not found"));
            if (operation.state() == PaymentRefundState.COMPLETED
                    || operation.state() == PaymentRefundState.FAILED) {
                recovery.markRefundApplied(refundOperationId);
            }
            return null;
        });
    }

    PaymentRefundResponse refundOrder(UUID orderId, String idempotencyKey, long amountWon) {
        return refund(orderId, null, idempotencyKey, amountWon);
    }

    PaymentRefundResponse refundCheckout(UUID checkoutId, String idempotencyKey, long amountWon) {
        return refund(null, checkoutId, idempotencyKey, amountWon);
    }

    PaymentRefundResponse prepareRefundOrder(UUID orderId, String idempotencyKey, long amountWon) {
        return prepareRefund(orderId, null, idempotencyKey, amountWon);
    }

    PaymentRefundResponse prepareRefundCheckout(UUID checkoutId, String idempotencyKey, long amountWon) {
        return prepareRefund(null, checkoutId, idempotencyKey, amountWon);
    }

    private PaymentRefundResponse prepareRefund(
            UUID orderId, UUID checkoutId, String idempotencyKey, long amountWon) {
        validateRefundRequest(orderId, checkoutId, idempotencyKey, amountWon);
        PaymentRefundOperation operation = reserveRefundOperation(
                orderId, checkoutId, idempotencyKey, amountWon);
        return refundResponse(operation, operation.state(), operation.providerRefundId(), operation.updatedAt());
    }

    private PaymentRefundResponse refund(UUID orderId, UUID checkoutId, String idempotencyKey, long amountWon) {
        validateRefundRequest(orderId, checkoutId, idempotencyKey, amountWon);
        return executeRefundOperation(reserveRefundOperation(orderId, checkoutId, idempotencyKey, amountWon)
                .refundOperationId(), true);
    }

    private UUID validateRefundRequest(UUID orderId, UUID checkoutId, String idempotencyKey, long amountWon) {
        if ((orderId == null) == (checkoutId == null)) {
            throw invalidRequest("Exactly one payment owner is required");
        }
        UUID ownerId = orderId == null ? checkoutId : orderId;
        validateOwnerAndKey(ownerId, idempotencyKey, orderId == null ? "checkoutId" : "orderId");
        if (amountWon <= 0) throw invalidRequest("Refund amount must be positive");
        return ownerId;
    }

    private PaymentRefundOperation reserveRefundOperation(
            UUID orderId, UUID checkoutId, String idempotencyKey, long amountWon) {
        PaymentAttempt attempt = Objects.requireNonNull(transactions.execute(status ->
                orderId == null ? requireCheckout(checkoutId) : requireOrder(orderId)));
        if (attempt.getState() != PaymentState.CAPTURED || attempt.getProviderCaptureId() == null
                || attempt.getTotalWon() == null
                || (psp.requiresFxSnapshot() && !attempt.hasFxSnapshot())) {
            throw invalidRequest("Only a captured PayPal payment can be refunded");
        }
        Instant now = clock.instant();
        return Objects.requireNonNull(transactions.execute(status -> {
            // Provider 발 환불·역전(ProviderAdjustmentRecorder)과 같은 payment_attempt 행 잠금을 먼저 잡는다.
            // 한쪽만 refundedTotals를 읽고 cap을 검사하면 두 경로가 동시에 capture 전액을 환불할 수 있다(ADR-0133).
            PaymentAttempt locked = repository.findWithLockByAttemptId(attempt.getAttemptId())
                    .orElseThrow(() -> notFound("Payment attempt not found"));
            refunds.lockAttempt(attempt.getAttemptId());
            var existing = refunds.findByAttemptIdAndIdempotencyKeyForUpdate(
                    attempt.getAttemptId(), idempotencyKey);
            String providerCurrency = psp.requiresFxSnapshot()
                    ? attempt.getProviderCurrency() : psp.providerCurrency();
            if (providerCurrency == null || providerCurrency.isBlank()) {
                throw invalidRequest("Provider currency is unavailable for this refund");
            }
            if (existing.isPresent()) {
                PaymentRefundOperation prior = existing.get();
                if (prior.amountWon() != amountWon
                        || !Objects.equals(prior.captureId(), locked.getProviderCaptureId())
                        || !"KRW".equals(prior.currency()) || prior.providerAmountMinor() == null
                        || !providerCurrency.equals(prior.providerCurrency())) {
                    throw invalidRequest("Idempotency key was used for different refund facts");
                }
                if (prior.state() != PaymentRefundState.COMPLETED
                        && prior.state() != PaymentRefundState.FAILED) {
                    recovery.enqueueRefund(prior.refundOperationId(), recoveryInitialDelay);
                }
                return prior;
            }
            // 우리 환불과 provider 발 환불·역전(대시보드 환불, capture 역전)을 함께 뺀다. 한쪽만 보면 남은 capture를 넘겨 환불한다.
            RefundedTotals refunded = refunds.refundedTotalsForAttempt(locked.getAttemptId());
            long totalAfterRefund;
            try {
                totalAfterRefund = Math.addExact(refunded.amountWon(), amountWon);
            } catch (ArithmeticException overflow) {
                throw invalidRequest("Refund amount is too large");
            }
            if (totalAfterRefund > locked.getTotalWon()) {
                throw invalidRequest("Refund exceeds the captured payment amount");
            }
            if (refunds.hasUnpricedNonFailedRefunds(locked.getAttemptId())) {
                throw invalidRequest("An existing refund must be reconciled before another refund");
            }
            long providerRefundAmount = amountWon;
            if (psp.requiresFxSnapshot()) {
                long refundedProviderAmount = refunded.providerAmountMinor();
                long remainingProviderAmount = locked.getProviderAmountMinor() - refundedProviderAmount;
                if (remainingProviderAmount <= 0) {
                    throw invalidRequest("Refund exceeds the remaining PayPal capture amount");
                }
                try {
                    providerRefundAmount = FxConversionService.refundCents(totalAfterRefund, locked.getTotalWon(),
                            locked.getProviderAmountMinor(), refundedProviderAmount, locked.getFxRateWonPerUsd());
                } catch (IllegalArgumentException belowOneCent) {
                    throw invalidRequest("Refund amount is below the PayPal minimum");
                }
                if (providerRefundAmount <= 0) {
                    throw invalidRequest("Refund amount is below the PayPal minimum");
                }
            }
            PaymentRefundOperation created = refunds.reserve(ids.generateId(), locked.getAttemptId(),
                    locked.getProviderCaptureId(), idempotencyKey, amountWon,
                    providerRefundAmount, providerCurrency, ids.generateId(), now);
            recovery.enqueueRefund(created.refundOperationId(), recoveryInitialDelay);
            return created;
        }));
    }

    PaymentRefundResponse retryRefundOperation(UUID refundOperationId) {
        if (refundOperationId == null) throw invalidRequest("Refund operation id is required");
        return executeRefundOperation(refundOperationId, false);
    }

    private ProviderClaim claimProviderCall(UUID refundOperationId) {
        return Objects.requireNonNull(transactions.execute(status -> {
            PaymentRefundOperation current = refunds.findByOperationIdForUpdate(refundOperationId)
                    .orElseThrow(() -> notFound("Refund operation not found"));
            if (current.state() == PaymentRefundState.COMPLETED || current.state() == PaymentRefundState.FAILED) {
                return new ProviderClaim(current, null);
            }
            Instant databaseNow = refunds.databaseNow();
            if (current.providerCallClaimUntil() != null
                    && current.providerCallClaimUntil().isAfter(databaseNow)) {
                return new ProviderClaim(current, null);
            }
            UUID claimToken = UUID.randomUUID();
            refunds.setProviderCallClaim(refundOperationId, claimToken, databaseNow.plus(providerCallClaimTtl));
            return new ProviderClaim(current, claimToken);
        }));
    }

    private PaymentRefundResponse executeRefundOperation(UUID refundOperationId, boolean awaitConcurrent) {
        long deadlineNanos = awaitConcurrent ? System.nanoTime() + providerCallClaimTtl.toNanos() : 0L;
        ProviderClaim claim;
        PaymentRefundOperation operation;
        while (true) {
            claim = claimProviderCall(refundOperationId);
            operation = claim.operation();
            if (operation.state() == PaymentRefundState.COMPLETED
                    || operation.state() == PaymentRefundState.FAILED) {
                recovery.markRefundForApplication(operation.refundOperationId());
                return refundResponse(operation, operation.state(), operation.providerRefundId(),
                        operation.updatedAt());
            }
            if (claim.token() != null) break;
            // 같은 key의 동시 환불 요청은 진행 중인 요청의 결과를 기다린다. 다른 인스턴스가 죽어 claim이
            // 만료되면 이 루프가 이어받고, 살아 있으면 provider 중복 호출 없이 완료 결과를 돌려준다.
            if (!awaitConcurrent || System.nanoTime() >= deadlineNanos) {
                return refundResponse(operation, operation.state(), operation.providerRefundId(),
                        operation.updatedAt());
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return refundResponse(operation, operation.state(), operation.providerRefundId(),
                        operation.updatedAt());
            }
        }
        UUID claimToken = claim.token();
        PaymentRefundProviderResponse result;
        try {
            result = operation.providerRefundId() == null
                    ? psp.refund(new PaymentRefundRequest(operation.captureId(), operation.providerAmountMinor(),
                            operation.providerCurrency(), operation.providerRequestId().toString(),
                            operation.createdAt()))
                    : psp.getRefund(operation.providerRefundId());
        } catch (PaymentException exception) {
            if (exception.code() != PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE) throw exception;
            result = new PaymentRefundProviderResponse(PaymentRefundProviderResponse.Outcome.UNKNOWN,
                    operation.providerRefundId(), operation.providerStatus());
        }
        if (result.outcome() != PaymentRefundProviderResponse.Outcome.FAILED
                && (result.amount() == null
                || result.amount().compareTo(BigDecimal.valueOf(operation.providerAmountMinor(), 2)) != 0
                || !operation.providerCurrency().equalsIgnoreCase(result.currency()))) {
            result = new PaymentRefundProviderResponse(PaymentRefundProviderResponse.Outcome.UNKNOWN,
                    result.refundId(), result.providerStatus(), result.amount(), result.currency());
        }
        PaymentRefundProviderResponse recordedResult = result;
        PaymentRefundState state = switch (result.outcome()) {
            case COMPLETED -> PaymentRefundState.COMPLETED;
            case PENDING -> PaymentRefundState.PENDING;
            case FAILED -> PaymentRefundState.FAILED;
            case UNKNOWN -> PaymentRefundState.UNKNOWN;
        };
        Instant updatedAt = clock.instant();
        PaymentRefundOperation persisted = Objects.requireNonNull(transactions.execute(status -> {
            PaymentRefundOperation current = refunds.findByOperationIdForUpdate(refundOperationId)
                    .orElseThrow(() -> notFound("Refund operation not found"));
            if (!Objects.equals(claimToken, current.providerCallClaimToken())) {
                return current;
            }
            refunds.updateResult(refundOperationId, state, recordedResult.refundId(),
                    recordedResult.providerStatus(), updatedAt);
            refunds.clearProviderCallClaim(refundOperationId, claimToken);
            PaymentRefundOperation latest = refunds.findByOperationIdForUpdate(refundOperationId)
                    .orElseThrow(() -> notFound("Refund operation not found"));
            if (latest.state() == PaymentRefundState.COMPLETED || latest.state() == PaymentRefundState.FAILED) {
                recovery.markRefundForApplication(refundOperationId);
            }
            return latest;
        }));
        return refundResponse(persisted, persisted.state(), persisted.providerRefundId(), persisted.updatedAt());
    }

    /**
     * 같은 요청 id로 다시 보낼 수 없어 결과 불명으로 멈춘 환불을 운영자가 PayPal에서 확인한 결과로 닫는다(ADR-0108).
     *
     * <p>미확정이고 첫 요청이 provider 재전송 기한({@link PaymentProvider#refundRetryExpired})을 넘은 작업만 받는다.
     * 기한 안의 작업은 복구 worker가 같은 요청 id로 스스로 닫으므로 운영자가 앞질러 닫으면 결과가 둘이 될 수 있다.
     * 상태 변경, 주문 계층 적용 대기({@code APPLY}) 표시, 감사 행은 한 트랜잭션이다. 원장 반영은 웹훅 확정과 같은
     * 적용 경로(주문 계층 {@code reconcilePayPalRefund})가 맡는다. 같은 결과·증거의 재요청은 같은 작업을 돌려준다.
     */
    PaymentRefundResponse resolveExpiredRefund(UUID refundOperationId, PaymentRefundState outcome,
            String providerRefundId, String actor) {
        validateResolution(refundOperationId, outcome, providerRefundId, actor);
        String evidence = outcome == PaymentRefundState.COMPLETED ? providerRefundId : PROVIDER_REFUND_NOT_FOUND;
        PaymentRefundOperation resolved = Objects.requireNonNull(transactions.execute(status -> {
            // 환불 작업 행을 먼저 잠그고 그 아래에서 판단한다(ADR-0116 2절: 환불 작업 → 주문 환불 요청 → 주문). 같은 환불의
            // 웹훅도 이 행(그 refund id 의 작업이나 같은 capture 의 미확정 작업)을 먼저 잠그므로, 웹훅의 짝짓기 판정과 여기서
            // refund id 를 저장하는 것이 이 행에서 줄을 선다. 그래서 결제 시도 행은 잠그지 않는다.
            PaymentRefundOperation operation = refunds.findByOperationIdForUpdate(refundOperationId)
                    .orElseThrow(() -> notFound("Refund operation not found"));
            if (operation.state() == PaymentRefundState.COMPLETED || operation.state() == PaymentRefundState.FAILED) {
                if (operation.state() == outcome && refunds.hasOperatorResolution(refundOperationId, outcome, evidence, actor.trim())) {
                    return operation;
                }
                throw conflict("Refund operation is already resolved");
            }
            Instant now = clock.instant();
            if (!psp.refundRetryExpired(operation.createdAt(), now)) {
                throw conflict("Refund operation is still within the provider retry period");
            }
            // 이미 받은 PayPal refund id 가 있으면 그 환불만 완료로 닫을 수 있다. "PayPal에 없다"와는 모순이다.
            if (operation.providerRefundId() != null && !operation.providerRefundId().equals(providerRefundId)) {
                throw conflict("Refund evidence does not match the PayPal refund already recorded");
            }
            if (operation.providerRefundId() == null && outcome == PaymentRefundState.COMPLETED
                    && refunds.isProviderRefundIdRecorded(providerRefundId)) {
                throw conflict("PayPal refund id is already recorded for another refund");
            }
            refunds.updateResult(refundOperationId, outcome, providerRefundId, null, now);
            recovery.markRefundForApplication(refundOperationId);
            refunds.recordOperatorResolution(operation, outcome, evidence, actor.trim(), now);
            return refunds.findByOperationIdForUpdate(refundOperationId)
                    .orElseThrow(() -> notFound("Refund operation not found"));
        }));
        return refundResponse(resolved, resolved.state(), resolved.providerRefundId(), resolved.updatedAt());
    }

    private static void validateResolution(UUID refundOperationId, PaymentRefundState outcome,
            String providerRefundId, String actor) {
        if (refundOperationId == null) throw invalidRequest("Refund operation id is required");
        if (actor == null || actor.isBlank() || actor.length() > MAX_ACTOR_LENGTH) {
            throw invalidRequest("Operator identity is required");
        }
        if (outcome == PaymentRefundState.COMPLETED) {
            if (providerRefundId == null || !PROVIDER_REFUND_ID.matcher(providerRefundId).matches()) {
                throw invalidRequest("A completed refund requires its PayPal refund id");
            }
        } else if (outcome == PaymentRefundState.FAILED) {
            if (providerRefundId != null) {
                throw invalidRequest("A failed refund means PayPal has no such refund; omit the refund id");
            }
        } else {
            throw invalidRequest("Refund resolution must be COMPLETED or FAILED");
        }
    }

    private static PaymentException conflict(String message) {
        return new PaymentException(PaymentException.Code.CONFLICT, message);
    }

    PaymentRefundResponse findRefundOperation(UUID refundOperationId) {
        if (refundOperationId == null) throw invalidRequest("Refund operation id is required");
        PaymentRefundOperation operation = Objects.requireNonNull(transactions.execute(status ->
                refunds.findByOperationIdForUpdate(refundOperationId)
                        .orElseThrow(() -> new PaymentException(PaymentException.Code.ATTEMPT_NOT_FOUND,
                                "Refund operation not found"))));
        return refundResponse(operation, operation.state(), operation.providerRefundId(), operation.updatedAt());
    }

    private static PaymentRefundResponse refundResponse(PaymentRefundOperation operation, PaymentRefundState state,
            String providerRefundId, Instant updatedAt) {
        return new PaymentRefundResponse(operation.refundOperationId(), operation.attemptId(), operation.captureId(),
                operation.amountWon(), operation.currency(), providerRefundId, state, updatedAt);
    }

    private PaymentAttempt requireOrder(UUID orderId) {
        return PaymentServiceImpl.Preconditions.requireOrder(repository, orderId);
    }

    private PaymentAttempt requireCheckout(UUID checkoutId) {
        return PaymentServiceImpl.Preconditions.requireCheckout(repository, checkoutId);
    }

    private record ProviderClaim(PaymentRefundOperation operation, UUID token) {
    }
}
