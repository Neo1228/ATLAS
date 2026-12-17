package com.atlas.payment.service.impl;


import com.atlas.payment.service.FxQuoteObserver.Snapshot;
import com.atlas.payment.dto.response.PaymentProviderResponse;
import com.atlas.payment.provider.PaymentOperation;
import com.atlas.payment.dto.request.PaymentRequest;
import com.atlas.payment.model.PaymentPhase;
import com.atlas.payment.service.PaymentService;
import com.atlas.payment.service.ApprovalObserver;
import com.atlas.payment.service.ApprovalObserver.Claim;
import com.atlas.payment.service.ApprovalObserver.Path;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.persistence.entity.PaymentAttempt;
import com.atlas.payment.provider.PaymentProvider;
import com.atlas.payment.repository.PaymentAttemptRepository;
import com.atlas.payment.dto.response.PaymentRefundResponse;
import com.atlas.payment.dto.response.PaymentDisputeHoldResponse;
import com.atlas.payment.dto.response.PaymentProviderAdjustmentResponse;
import com.atlas.payment.dto.response.PaymentProviderLossResponse;
import com.atlas.payment.dto.response.PaymentWebhookResponse;
import com.atlas.payment.dto.response.PaymentWebhookEventResponse;
import com.atlas.payment.dto.request.PaymentWebhookSignatureRequest;
import com.atlas.payment.repository.PaymentRecoveryRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.IdGenerator;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Service
public class PaymentServiceImpl implements PaymentService {

    private final OwnerLocks ownerLocks;
    private final PaymentRefunds refunds;
    private final PaymentWebhooks webhooks;

    private final PaymentAttemptRepository repository;
    private final PaymentRecoveryRepository recovery;
    private final TransactionTemplate transactions;
    private final PaymentProvider psp;
    private final FxConversionService fxConversionService;
    private final String publicBaseUrl;
    private final Duration recoveryInitialDelay;
    private final Duration approvalTtl;
    private final Duration providerCallClaimTtl;
    private final IdGenerator ids;
    private final Clock clock;
    private final ApprovalObserver approvals;

    // 기존 직접 조립 경로(순수 단위 시험과 별도 JVM 락을 흉내 내는 서비스).
    public PaymentServiceImpl(PaymentAttemptRepository repository, PaymentRecoveryRepository recovery,
            PlatformTransactionManager transactionManager, PaymentProvider psp,
            FxConversionService fxConversionService, OwnerLocks ownerLocks,
            PaymentRefunds refunds, PaymentWebhooks webhooks, IdGenerator ids, Clock clock,
            String publicBaseUrl, Duration recoveryInitialDelay, Duration approvalTtl,
            Duration providerConnectTimeout, Duration providerReadTimeout) {
        this(repository, recovery, transactionManager, psp, fxConversionService, ownerLocks,
                refunds, webhooks, ids, clock, publicBaseUrl, recoveryInitialDelay, approvalTtl,
                providerConnectTimeout, providerReadTimeout, new ApprovalObserver() { });
    }

    @Autowired
    public PaymentServiceImpl(PaymentAttemptRepository repository, PaymentRecoveryRepository recovery,
            PlatformTransactionManager transactionManager, PaymentProvider psp,
            FxConversionService fxConversionService, OwnerLocks ownerLocks,
            PaymentRefunds refunds, PaymentWebhooks webhooks, IdGenerator ids, Clock clock,
            @Value("${ATLAS_PUBLIC_BASE_URL:http://127.0.0.1:8080}") String publicBaseUrl,
            @Value("${atlas.payment.recovery.initial-delay:PT30S}") Duration recoveryInitialDelay,
            @Value("${atlas.payment.approval-ttl:PT30M}") Duration approvalTtl,
            @Value("${atlas.payment.paypal.connect-timeout:PT2S}") Duration providerConnectTimeout,
            @Value("${atlas.payment.paypal.read-timeout:PT10S}") Duration providerReadTimeout,
            ApprovalObserver approvals) {
        this.approvals = Objects.requireNonNull(approvals);
        this.repository = Objects.requireNonNull(repository);
        this.recovery = Objects.requireNonNull(recovery);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.psp = Objects.requireNonNull(psp);
        this.fxConversionService = Objects.requireNonNull(fxConversionService);
        this.ownerLocks = Objects.requireNonNull(ownerLocks);
        this.refunds = Objects.requireNonNull(refunds);
        this.webhooks = Objects.requireNonNull(webhooks);
        String baseUrl = Objects.requireNonNull(publicBaseUrl).trim();
        if (baseUrl.isBlank()) throw new IllegalStateException("ATLAS_PUBLIC_BASE_URL is required");
        this.publicBaseUrl = baseUrl.replaceAll("/+$", "");
        this.ids = Objects.requireNonNull(ids);
        this.clock = Objects.requireNonNull(clock);
        this.recoveryInitialDelay = Objects.requireNonNull(recoveryInitialDelay);
        if (this.recoveryInitialDelay.isNegative()) {
            throw new IllegalArgumentException("recoveryInitialDelay must not be negative");
        }
        this.approvalTtl = Objects.requireNonNull(approvalTtl);
        if (this.approvalTtl.isZero() || this.approvalTtl.isNegative()) {
            throw new IllegalArgumentException("approvalTtl must be positive");
        }
        this.providerCallClaimTtl = providerCallClaimTtl(providerConnectTimeout, providerReadTimeout);
    }

    /**
     * PayPal 요청 경로의 상한에 복구 여유 5초를 더한 lease.
     * 한 phase에서 token 요청 1회와 resource 요청 2회(예: 422 뒤 getOrder, 승인 조회 뒤 capture)까지 갈 수 있다.
     */
    static Duration providerCallClaimTtl(Duration connectTimeout, Duration readTimeout) {
        if (connectTimeout == null || connectTimeout.isZero() || connectTimeout.isNegative()
                || readTimeout == null || readTimeout.isZero() || readTimeout.isNegative()) {
            throw new IllegalArgumentException("PayPal connect and read timeouts must be positive");
        }
        return connectTimeout.plus(readTimeout).multipliedBy(3).plusSeconds(5);
    }

    @Override
    public PaymentResponse prepareInitial(UUID orderId, BigDecimal amount) {
        if (orderId == null) throw Preconditions.invalidRequest("orderId required");
        long amountWon = amountWon(amount);
        PaymentAttempt attempt = preparePaymentAttempt(orderId, null, amountWon);
        verifyPreparedAmount(attempt, amountWon);
        return toResponse(attempt);
    }

    @Override
    public PaymentResponse prepareCheckout(UUID checkoutId, BigDecimal amount) {
        if (checkoutId == null) throw Preconditions.invalidRequest("checkoutId required");
        long amountWon = amountWon(amount);
        PaymentAttempt attempt = preparePaymentAttempt(null, checkoutId, amountWon);
        verifyPreparedAmount(attempt, amountWon);
        return toResponse(attempt);
    }

    @Override
    public PaymentResponse submitInitial(UUID orderId, BigDecimal amount) {
        if (orderId == null) throw Preconditions.invalidRequest("orderId required");
        long amountWon = amountWon(amount);
        PaymentAttempt attempt = preparePaymentAttempt(orderId, null, amountWon);
        verifyPreparedAmount(attempt, amountWon);
        if (attempt.getState() != PaymentState.NOT_STARTED) return toResponse(attempt);
        return performPhase(attempt, "initial:" + attempt.getAttemptId());
    }

    @Override
    public PaymentResponse submitCheckout(UUID checkoutId, BigDecimal amount) {
        if (checkoutId == null) throw Preconditions.invalidRequest("checkoutId required");
        long amountWon = amountWon(amount);
        PaymentAttempt attempt = preparePaymentAttempt(null, checkoutId, amountWon);
        verifyPreparedAmount(attempt, amountWon);
        if (attempt.getState() != PaymentState.NOT_STARTED) return toResponse(attempt);
        return performPhase(attempt, "initial:" + attempt.getAttemptId());
    }

    private PaymentAttempt preparePaymentAttempt(UUID orderId, UUID checkoutId, long amountWon) {
        return Objects.requireNonNull(transactions.execute(status -> {
            if (orderId != null) repository.insertInitial(orderId, amountWon, ids.generateId());
            else repository.insertCheckoutInitial(checkoutId, amountWon, ids.generateId());
            PaymentAttempt attempt = orderId != null ? requireOrder(orderId) : requireCheckout(checkoutId);
            if (!attempt.getState().isTerminal()) {
                recovery.enqueueAttempt(attempt.getAttemptId(), recoveryInitialDelay);
            }
            return attempt;
        }));
    }

    private static void verifyPreparedAmount(PaymentAttempt attempt, long amountWon) {
        if (attempt.getTotalWon() == null || attempt.getTotalWon() != amountWon) {
            throw Preconditions.invalidRequest("PayPal amount does not match the stored payment attempt");
        }
    }

    @Override
    public PaymentResponse completeApproval(UUID orderId, String providerOrderId) {
        return completeApprovalForOwner(orderId, null, providerOrderId);
    }

    @Override
    public PaymentResponse completeCheckoutApproval(UUID checkoutId, String providerOrderId) {
        return completeApprovalForOwner(null, checkoutId, providerOrderId);
    }

    private PaymentResponse completeApprovalForOwner(UUID orderId, UUID checkoutId,
            String providerOrderId) {
        if ((orderId == null) == (checkoutId == null) || providerOrderId == null
                || providerOrderId.isBlank()) throw Preconditions.invalidRequest("A provider order ID is required");
        PhaseStart start = transactions.execute(status -> {
            PaymentAttempt current = orderId == null
                    ? repository.findWithLockByCheckoutId(checkoutId)
                            .orElseThrow(() -> Preconditions.notFound("No payment attempt for checkout: " + checkoutId))
                    : repository.findWithLockByOrderId(orderId)
                            .orElseThrow(() -> Preconditions.notFound("No payment attempt for order: " + orderId));
            if (!Objects.equals(current.getProviderOrderId(), providerOrderId)) {
                throw Preconditions.invalidRequest("PayPal approval does not match the payment attempt");
            }
            if (current.getPaymentPhase() != PaymentPhase.AUTHORIZATION
                    || current.getState() != PaymentState.AUTHORIZATION_PENDING) {
                return PhaseStart.skipped(current, PaymentPhase.AUTHORIZATION);
            }
            return claimLocked(current, PaymentPhase.AUTHORIZATION, Path.BUYER);
        });
        return dispatchApproval(Objects.requireNonNull(start));
    }

    private PaymentResponse dispatchApproval(PhaseStart start) {
        if (start.request() == null) return toResponse(start.attempt());
        PaymentProviderResponse result;
        try {
            result = psp.completeApproval(start.request(), start.request().providerOrderId());
        } catch (PaymentException exception) {
            return toResponse(providerFailure(start, exception));
        }
        // 별도 결과 트랜잭션이 실패하면 기존 점유를 그대로 둔다. provider 오류로 오인하지 않는다.
        return toResponse(finalizePhase(start, result, result.outcome()));
    }

    private PaymentAttempt providerFailure(PhaseStart start, PaymentException exception) {
        if (exception.code() == PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE) {
            return finalizePhase(start, null, PaymentProviderResponse.Outcome.UNKNOWN);
        }
        // 반환 token 불일치는 점유 전에 거절한다. 점유 후 응답 검증 실패는 결제 확정이 아니다.
        // 현재 실행자의 점유만 내려 재대조를 허용하고 기존 금액·환율·확정 상태를 보존한다.
        if (exception.code() == PaymentException.Code.INVALID_REQUEST && start.approval()) {
            finalizePhase(start, null, PaymentProviderResponse.Outcome.UNKNOWN);
        }
        throw exception;
    }

    @Override
    public PaymentResponse reconcile(UUID orderId, String idempotencyKey) {
        Preconditions.validateOwnerAndKey(orderId, idempotencyKey, "orderId");
        // owner lock은 webhook과 겹치는 짧은 조회 transaction만 보호한다. PayPal HTTP는 이 lock 밖에서
        // payment_attempt의 DB provider call claim으로 인스턴스 간 펜스한다.
        PaymentAttempt attempt = withOwnerLock(orderId, () -> transactions.execute(status -> requireOrder(orderId)));
        if (attempt.getState().isTerminal()) return toResponse(attempt);
        return performPhase(attempt, idempotencyKey);
    }

    @Override
    public PaymentResponse reconcileCheckout(UUID checkoutId, String idempotencyKey) {
        Preconditions.validateOwnerAndKey(checkoutId, idempotencyKey, "checkoutId");
        PaymentAttempt attempt = withOwnerLock(checkoutId,
                () -> transactions.execute(status -> requireCheckout(checkoutId)));
        if (attempt.getState().isTerminal()) return toResponse(attempt);
        return performPhase(attempt, idempotencyKey);
    }

    @Override
    public PaymentResponse submitCheckoutAuthorization(UUID checkoutId, BigDecimal amount) {
        if (checkoutId == null) throw Preconditions.invalidRequest("checkoutId required");
        long amountWon = amountWon(amount);
        PaymentAttempt attempt = preparePaymentAttempt(null, checkoutId, amountWon);
        verifyPreparedAmount(attempt, amountWon);
        if (attempt.getState() != PaymentState.NOT_STARTED) return toResponse(attempt);
        return performPhase(attempt, "initial:" + attempt.getAttemptId(), false);
    }

    @Override
    public PaymentResponse reconcileCheckoutAuthorization(UUID checkoutId, String idempotencyKey) {
        Preconditions.validateOwnerAndKey(checkoutId, idempotencyKey, "checkoutId");
        PaymentAttempt attempt = withOwnerLock(checkoutId,
                () -> transactions.execute(status -> requireCheckout(checkoutId)));
        if (attempt.getState().isTerminal()) return toResponse(attempt);
        return performPhase(attempt, idempotencyKey, false);
    }

    @Override
    public PaymentResponse reconcileForCancellation(UUID orderId, String idempotencyKey) {
        Preconditions.validateOwnerAndKey(orderId, idempotencyKey, "orderId");
        PaymentAttempt attempt = withOwnerLock(orderId, () -> transactions.execute(status -> requireOrder(orderId)));
        if (attempt.getState().isTerminal()) return toResponse(attempt);
        String phaseKey = attempt.getPaymentPhase() == PaymentPhase.VOID
                ? idempotencyKey + ":void" : idempotencyKey + ":cancel-reconcile";
        return performPhase(attempt, phaseKey, false);
    }

    @Override
    public PaymentResponse reconcileCheckoutForCancellation(UUID checkoutId, String idempotencyKey) {
        Preconditions.validateOwnerAndKey(checkoutId, idempotencyKey, "checkoutId");
        PaymentAttempt attempt = withOwnerLock(checkoutId,
                () -> transactions.execute(status -> requireCheckout(checkoutId)));
        if (attempt.getState().isTerminal()) return toResponse(attempt);
        String phaseKey = attempt.getPaymentPhase() == PaymentPhase.VOID
                ? idempotencyKey + ":void" : idempotencyKey + ":cancel-reconcile";
        return performPhase(attempt, phaseKey, false);
    }

    @Override
    public PaymentResponse resolveExpiredApproval(UUID attemptId, String idempotencyKey) {
        if (attemptId == null || idempotencyKey == null || idempotencyKey.isBlank()) {
            throw Preconditions.invalidRequest("attemptId and idempotencyKey required");
        }
        PhaseStart start = transactions.execute(status -> {
            PaymentAttempt current = repository.findWithLockByAttemptId(attemptId)
                    .orElseThrow(() -> Preconditions.notFound("No payment attempt: " + attemptId));
            if (current.getPaymentPhase() != PaymentPhase.AUTHORIZATION || current.getProviderOrderId() == null
                    || current.getState() != PaymentState.AUTHORIZATION_PENDING) {
                return PhaseStart.skipped(current, PaymentPhase.AUTHORIZATION);
            }
            return claimLocked(current, PaymentPhase.AUTHORIZATION, Path.EXPIRY);
        });
        // 승인까지만 진행한다. 취소 의사와 원격 재고 claim을 확인한 owner만 매입할 수 있다.
        return dispatchApproval(Objects.requireNonNull(start));
    }

    static boolean approvalDue(Instant deadline, Instant now) {
        return deadline == null || !now.isBefore(deadline);
    }

    static boolean claimLive(Instant until, Instant now) {
        return until != null && until.isAfter(now);
    }

    @Override
    public PaymentResponse voidAuthorization(UUID orderId, String idempotencyKey) {
        Preconditions.validateOwnerAndKey(orderId, idempotencyKey, "orderId");
        return voidAuthorizationForOwner(orderId, null, idempotencyKey);
    }

    @Override
    public PaymentResponse voidCheckoutAuthorization(UUID checkoutId, String idempotencyKey) {
        Preconditions.validateOwnerAndKey(checkoutId, idempotencyKey, "checkoutId");
        return voidAuthorizationForOwner(null, checkoutId, idempotencyKey);
    }

    private PaymentResponse voidAuthorizationForOwner(UUID orderId, UUID checkoutId, String idempotencyKey) {
        PaymentAttempt attempt = transactions.execute(status -> {
            PaymentAttempt current = orderId == null
                    ? repository.findWithLockByCheckoutId(checkoutId)
                            .orElseThrow(() -> Preconditions.notFound("No payment attempt for checkout: " + checkoutId))
                    : repository.findWithLockByOrderId(orderId)
                            .orElseThrow(() -> Preconditions.notFound("No payment attempt for order: " + orderId));
            if (!current.isAuthorizationActive() || current.getState() == PaymentState.VOIDED) {
                return current;
            }
            if (current.getState() == PaymentState.AUTHORIZED || current.getState() == PaymentState.DECLINED) {
                current.setState(PaymentState.VOID_PENDING);
                current.setPaymentPhase(PaymentPhase.VOID);
                current.setAuthorizationActive(true);
                repository.save(current);
            }
            return current;
        });
        if (attempt.getPaymentPhase() != PaymentPhase.VOID
                || (attempt.getState() != PaymentState.VOID_PENDING
                && attempt.getState() != PaymentState.UNKNOWN)) {
            return toResponse(attempt);
        }
        return performPhase(attempt, idempotencyKey);
    }
    @Override

    public PaymentResponse find(UUID orderId) {
        if (orderId == null) throw Preconditions.invalidRequest("orderId required");
        PaymentAttempt attempt = repository.findByOrderId(orderId).orElse(null);
        return attempt == null ? null : toResponse(attempt);
    }

    @Override

    public PaymentResponse findCheckout(UUID checkoutId) {
        if (checkoutId == null) throw Preconditions.invalidRequest("checkoutId required");
        PaymentAttempt attempt = repository.findByCheckoutId(checkoutId).orElse(null);
        return attempt == null ? null : toResponse(attempt);
    }
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void prohibitNewCheckoutCapture(UUID checkoutId) {
        if (checkoutId == null) throw Preconditions.invalidRequest("checkoutId is required");
        repository.findWithLockByCheckoutId(checkoutId).ifPresent(this::prohibitNewCapture);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void prohibitNewOrderCapture(UUID orderId) {
        if (orderId == null) throw Preconditions.invalidRequest("orderId is required");
        repository.findWithLockByOrderId(orderId).ifPresent(this::prohibitNewCapture);
    }

    private void prohibitNewCapture(PaymentAttempt attempt) {
        attempt.prohibitNewCapture();
        repository.save(attempt);
    }


    @Override
    public boolean abandonUnstartedCheckout(UUID checkoutId) {
        if (checkoutId == null) throw Preconditions.invalidRequest("checkoutId required");
        return Boolean.TRUE.equals(transactions.execute(status -> {
            PaymentAttempt attempt = repository.findWithLockByCheckoutId(checkoutId).orElse(null);
            if (attempt == null) return true;
            if (attempt.getState() != PaymentState.NOT_STARTED) return false;
            // provider 에 아무것도 보내지 않았으므로 승인도 없다. 되돌릴 PSP 작업 없이 종결한다.
            attempt.setState(PaymentState.VOIDED);
            attempt.setAuthorizationActive(false);
            repository.save(attempt);
            return true;
        }));
    }

    @Override
    public boolean abandonUnstartedOrder(UUID orderId) {
        if (orderId == null) throw Preconditions.invalidRequest("orderId required");
        return Boolean.TRUE.equals(transactions.execute(status -> {
            PaymentAttempt attempt = repository.findWithLockByOrderId(orderId).orElse(null);
            if (attempt == null) return true;
            if (attempt.getState() != PaymentState.NOT_STARTED) return false;
            // provider 에 아무것도 보내지 않았으므로 승인도 없다. 되돌릴 PSP 작업 없이 종결한다.
            attempt.setState(PaymentState.VOIDED);
            attempt.setAuthorizationActive(false);
            repository.save(attempt);
            return true;
        }));
    }

    @Override
    public boolean matchesCheckoutCancelToken(UUID checkoutId, String cancelToken) {
        if (checkoutId == null || cancelToken == null || cancelToken.isBlank()) return false;
        return repository.findByCheckoutId(checkoutId)
                .map(attempt -> cancelToken.equals(attempt.getCreateOrderRequestId()))
                .orElse(false);
    }

    @Override
    public boolean matchesOrderCancelToken(UUID orderId, String cancelToken) {
        if (orderId == null || cancelToken == null || cancelToken.isBlank()) return false;
        return repository.findByOrderId(orderId)
                .map(attempt -> cancelToken.equals(attempt.getCreateOrderRequestId()))
                .orElse(false);
    }

    @Override
    public PaymentResponse findByAttemptId(UUID attemptId) {
        if (attemptId == null) throw Preconditions.invalidRequest("attemptId required");
        PaymentAttempt attempt = repository.findById(attemptId).orElse(null);
        return attempt == null ? null : toResponse(attempt);
    }

    @Override
    public void markOwnerApplied(UUID attemptId) {
        if (attemptId == null) throw Preconditions.invalidRequest("attemptId required");
        transactions.execute(status -> {
            PaymentAttempt attempt = repository.findWithLockByAttemptId(attemptId)
                    .orElseThrow(() -> Preconditions.notFound("No payment attempt: " + attemptId));
            if (attempt.getState().isTerminal() && !attempt.isAuthorizationActive()) {
                recovery.markAttemptApplied(attemptId);
            }
            return null;
        });
    }


    private void ensureFxSnapshot(UUID attemptId) {
        if (!psp.requiresFxSnapshot()) return;
        PaymentAttempt attempt = Objects.requireNonNull(transactions.execute(status ->
                repository.findById(attemptId).orElseThrow(() -> Preconditions.notFound("No payment attempt: " + attemptId))));
        if (attempt.hasFxSnapshot()) {
            fxConversionService.recordSnapshot(Snapshot.REUSED);
            return;
        }
        requireInitialAttempt(attempt);

        try {
            // 외부 조회는 행 잠금 밖에서 끝낸다. 기다리는 동안 다른 요청이 고정한 금액이 우선이다.
            var prepared = prepareFxConversion(attempt.getTotalWon());
            var conversion = prepared.conversion();
            Snapshot result = transactions.execute(status -> {
                long start = System.nanoTime();
                PaymentAttempt current = repository.findWithLockByAttemptId(attemptId)
                        .orElseThrow(() -> Preconditions.notFound("No payment attempt: " + attemptId));
                fxConversionService.recordLockWait(start);
                if (current.hasFxSnapshot()) return Snapshot.REUSED;
                requireInitialAttempt(current);
                if (!Objects.equals(current.getTotalWon(), attempt.getTotalWon())) {
                    throw Preconditions.invalidRequest("Payment amount changed while preparing the FX snapshot");
                }
                prepared.requireValid();
                current.setFxSnapshot(conversion.quote().wonPerUsd(), conversion.quote().source(),
                        conversion.quote().asOfDate(), conversion.usdCents(), "USD");
                repository.saveAndFlush(current);
                // UPDATE 자체가 지연됐으면 같은 트랜잭션에서 예외를 던져 금액과 환율을 함께 되돌린다.
                prepared.requireValid();
                return Snapshot.FIXED;
            });
            fxConversionService.recordSnapshot(Objects.requireNonNull(result));
        } catch (PaymentException failure) {
            if (failure.code() == PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE) {
                fxConversionService.recordSnapshot(Snapshot.BLOCKED);
            }
            throw failure;
        }
    }

    private static void requireInitialAttempt(PaymentAttempt attempt) {
        if (attempt.getState() != PaymentState.NOT_STARTED || attempt.getPaymentPhase() != PaymentPhase.AUTHORIZATION
                || attempt.getProviderOrderId() != null || attempt.getTotalWon() == null || attempt.getTotalWon() <= 0) {
            throw Preconditions.invalidRequest("A saved FX snapshot is required for this PayPal operation");
        }
    }

    private FxConversionService.PreparedConversion prepareFxConversion(long totalWon) {
        try {
            return fxConversionService.prepareKrwToUsdCents(totalWon);
        } catch (IllegalArgumentException | ArithmeticException invalidAmount) {
            throw Preconditions.invalidRequest("PayPal 결제 금액이 허용 범위를 벗어났습니다");
        }
    }


    @Override
    public void markRefundApplied(UUID refundOperationId) {
        refunds.markRefundApplied(refundOperationId);
    }

    @Override
    public PaymentRefundResponse refundOrder(UUID orderId, String idempotencyKey, long amountWon) {
        return refunds.refundOrder(orderId, idempotencyKey, amountWon);
    }

    @Override
    public PaymentRefundResponse refundCheckout(UUID checkoutId, String idempotencyKey, long amountWon) {
        return refunds.refundCheckout(checkoutId, idempotencyKey, amountWon);
    }

    @Override
    public PaymentRefundResponse prepareRefundOrder(UUID orderId, String idempotencyKey, long amountWon) {
        return refunds.prepareRefundOrder(orderId, idempotencyKey, amountWon);
    }

    @Override
    public PaymentRefundResponse prepareRefundCheckout(UUID checkoutId, String idempotencyKey, long amountWon) {
        return refunds.prepareRefundCheckout(checkoutId, idempotencyKey, amountWon);
    }

    @Override
    public PaymentRefundResponse retryRefundOperation(UUID refundOperationId) {
        return refunds.retryRefundOperation(refundOperationId);
    }

    @Override
    public PaymentRefundResponse findRefundOperation(UUID refundOperationId) {
        return refunds.findRefundOperation(refundOperationId);
    }

    @Override
    public PaymentRefundResponse resolveExpiredRefund(UUID refundOperationId, PaymentRefundState outcome,
            String providerRefundId, String actor) {
        return refunds.resolveExpiredRefund(refundOperationId, outcome, providerRefundId, actor);
    }

    @Override
    public PaymentWebhookEventResponse verifyPayPalWebhook(PaymentWebhookSignatureRequest signature, String rawBody) {
        return webhooks.verifyPayPalWebhook(signature, rawBody);
    }

    @Override
    public <T> T withPayPalWebhookOwnerLock(PaymentWebhookEventResponse event, Supplier<T> action) {
        return webhooks.withPayPalWebhookOwnerLock(event, action);
    }

    @Override
    public PaymentWebhookResponse processVerifiedPayPalWebhook(PaymentWebhookEventResponse event) {
        return webhooks.processVerifiedPayPalWebhook(event);
    }

    @Override
    public PaymentProviderAdjustmentResponse findProviderAdjustment(UUID adjustmentId) {
        return webhooks.findProviderAdjustment(adjustmentId);
    }

    @Override
    public List<UUID> findPostingProviderAdjustmentIds(int limit) {
        return webhooks.findPostingProviderAdjustmentIds(limit);
    }

    @Override
    public List<PaymentProviderLossResponse> findPostedLosses(UUID orderId, UUID checkoutId) {
        return webhooks.findPostedLosses(orderId, checkoutId);
    }

    @Override
    public List<PaymentDisputeHoldResponse> heldDisputes() {
        return webhooks.heldDisputes();
    }

    @Override
    public void markProviderAdjustmentPosted(UUID adjustmentId) {
        webhooks.markProviderAdjustmentPosted(adjustmentId);
    }

    @Override
    public void markProviderAdjustmentForReview(UUID adjustmentId, String reason) {
        webhooks.markProviderAdjustmentForReview(adjustmentId, reason);
    }

    @Override
    public UUID recordReversalCreditBack(UUID reversalAdjustmentId, String providerTransactionId, String actor) {
        return webhooks.recordReversalCreditBack(reversalAdjustmentId, providerTransactionId, actor);
    }

    private record PhaseStart(PaymentAttempt attempt, PaymentRequest request,
            PaymentPhase phase, String requestId, UUID claimToken, Path path, long startedNanos) {
        static PhaseStart skipped(PaymentAttempt current, PaymentPhase phase) {
            return new PhaseStart(current, null, phase, null, null, null, 0);
        }

        boolean approval() {
            return phase == PaymentPhase.AUTHORIZATION && request != null && request.providerOrderId() != null;
        }
    }

    private PhaseStart reservePhase(UUID attemptId, PaymentPhase phase, boolean continueCapture) {
        return transactions.execute(status -> {
            PaymentAttempt current = repository.findWithLockByAttemptId(attemptId)
                    .orElseThrow(() -> Preconditions.notFound("No payment attempt: " + attemptId));
            // AUTHORIZED만 아직 매입을 예약하지 않은 상태다. PENDING과 UNKNOWN은 계속 복구한다.
            if (phase == PaymentPhase.CAPTURE && current.getState() == PaymentState.AUTHORIZED
                    && (!continueCapture || current.isCaptureProhibited())) {
                return PhaseStart.skipped(current, phase);
            }
            if (current.getState().isTerminal() || !canExecutePhase(current, phase)) {
                return PhaseStart.skipped(current, phase);
            }
            return claimLocked(current, phase, Path.RECONCILE);
        });
    }

    /** 호출자는 최신 attempt를 쓰기 잠금 상태로 넘긴다. 네트워크 작업은 이 커밋 뒤에만 한다. */
    private PhaseStart claimLocked(PaymentAttempt current, PaymentPhase phase, Path path) {
        Instant databaseNow = repository.databaseNow();
        if (path == Path.EXPIRY && !approvalDue(current.getApprovalExpiresAt(), databaseNow)) {
            return PhaseStart.skipped(current, phase);
        }
        boolean approval = phase == PaymentPhase.AUTHORIZATION && current.getProviderOrderId() != null;
        if (claimLive(current.getProviderCallClaimUntil(), databaseNow)) {
            if (approval) approvals.claim(Claim.BUSY);
            return PhaseStart.skipped(current, phase);
        }
        boolean takeover = current.getProviderCallClaimToken() != null;
        UUID claimToken = UUID.randomUUID();
        current.setProviderCallClaim(claimToken, databaseNow.plus(providerCallClaimTtl));
        switch (phase) {
            case AUTHORIZATION -> {
                if (approval && takeover) {
                    // 사라진 실행자가 이미 송신했을 수 있다. GET 대기 응답으로 이 사실을 지우지 않는다.
                    current.setState(PaymentState.UNKNOWN);
                } else if (current.getState() == PaymentState.NOT_STARTED) {
                    current.setState(PaymentState.AUTHORIZATION_PENDING);
                }
                // 과거에 기한을 잃은 기존 주문은 sweep 대상이다. 재전달로 기한을 연장하지 않는다.
                if (!approval && current.getApprovalExpiresAt() == null) {
                    current.setApprovalExpiresAt(clock.instant().plus(approvalTtl));
                }
            }
            case CAPTURE -> current.setState(PaymentState.CAPTURE_PENDING);
            case VOID -> current.setState(PaymentState.VOID_PENDING);
        }
        current.setAuthorizationActive(true);
        PaymentRequest request = providerRequest(current, phase);
        repository.save(current);
        if (path == Path.BUYER) {
            recovery.activateAttemptFromBuyer(current.getAttemptId(), recoveryInitialDelay);
        } else {
            recovery.resumeAttempt(current.getAttemptId(), recoveryInitialDelay);
        }
        if (approval) approvals.claim(takeover ? Claim.TAKEN_OVER : Claim.ACQUIRED);
        return new PhaseStart(current, request, phase, phaseRequestId(current, phase), claimToken,
                path, System.nanoTime());
    }

    private static boolean canExecutePhase(PaymentAttempt attempt, PaymentPhase phase) {
        if (attempt.getPaymentPhase() != phase) return false;
        return switch (phase) {
            case AUTHORIZATION -> attempt.getState() == PaymentState.NOT_STARTED
                    || attempt.getState() == PaymentState.AUTHORIZATION_PENDING
                    || attempt.getState() == PaymentState.UNKNOWN;
            case CAPTURE -> attempt.getState() == PaymentState.AUTHORIZED
                    || attempt.getState() == PaymentState.CAPTURE_PENDING
                    || attempt.getState() == PaymentState.UNKNOWN;
            case VOID -> attempt.getState() == PaymentState.VOID_PENDING
                    || attempt.getState() == PaymentState.UNKNOWN;
        };
    }

    /**
     * provider 결과를 기록한다. 이 커밋은 provider 호출 뒤에 일어난다(authorize·capture면 돈이 이미 움직였다).
     *
     * <p>인프라 전제(ADR-0106 C4): 결제 DB는 동기 정족수 복제({@code ANY 1 (s1, s2)})라 확인된 커밋은
     * failover에서 사라지지 않는다. 비동기 구성(단일 노드 개발)에서 이 커밋을 잃어도 앞선 단계 시작 커밋이
     * 같은 요청 ID와 복구 job을 쥐고 있어 복구가 provider 조회로 수렴한다(EXP-117 F2). {@code SyncRep}
     * 대기 중인 이 커밋을 운영자가 취소하면 성공으로 돌아오지만 failover에서 사라질 수 있다(운영 가이드).
     */
    private PaymentAttempt finalizePhase(PhaseStart start, PaymentProviderResponse result,
            PaymentProviderResponse.Outcome outcome) {
        PaymentAttempt settled = Objects.requireNonNull(transactions.execute(status -> {
            PaymentAttempt current = repository.findWithLockByAttemptId(start.attempt().getAttemptId())
                    .orElseThrow(() -> Preconditions.notFound("No payment attempt: " + start.attempt().getAttemptId()));
            if (start.claimToken() == null || !start.claimToken().equals(current.getProviderCallClaimToken())) {
                if (start.approval()) approvals.claim(Claim.FENCED);
                return current;
            }
            if (current.getState().isTerminal() || current.getPaymentPhase() != start.phase()
                    || !Objects.equals(start.requestId(), phaseRequestId(current, start.phase()))
                    || !Objects.equals(start.request().providerOrderId(), current.getProviderOrderId())) {
                current.setProviderCallClaim(null, null);
                repository.save(current);
                if (start.approval()) approvals.claim(Claim.FENCED);
                return current;
            }
            if (result != null && conflictingEvidence(current, result)) {
                // 다른 주문/승인/매입의 리소스로 현 결제를 덮지 않는다.
                if (start.phase() == PaymentPhase.AUTHORIZATION) {
                    authorizationResult(current, PaymentProviderResponse.Outcome.UNKNOWN);
                } else {
                    current.setState(PaymentState.UNKNOWN);
                }
            } else {
                if (result != null) applyProviderResult(current, result);
                switch (start.phase()) {
                    case AUTHORIZATION -> settleApproval(start, current, result, outcome);
                    case CAPTURE -> captureResult(current, outcome);
                    case VOID -> voidResult(current, outcome);
                }
            }
            current.setProviderCallClaim(null, null);
            repository.save(current);
            if (current.getState().isTerminal() && !current.isAuthorizationActive()) {
                recovery.markAttemptForApplication(current.getAttemptId());
            }
            return current;
        }));
        if (start.approval()) {
            approvals.dispatch(start.path(), settled.getState(), Duration.ofNanos(System.nanoTime() - start.startedNanos()));
        }
        return settled;
    }

    private static boolean conflictingEvidence(PaymentAttempt attempt, PaymentProviderResponse response) {
        return differentKnownId(attempt.getProviderOrderId(), response.orderId())
                || differentKnownId(attempt.getProviderAuthorizationId(), response.authorizationId())
                || differentKnownId(attempt.getProviderCaptureId(), response.captureId());
    }

    private static boolean differentKnownId(String stored, String received) {
        return stored != null && received != null && !stored.equals(received);
    }

    private void settleApproval(PhaseStart start, PaymentAttempt current, PaymentProviderResponse result,
            PaymentProviderResponse.Outcome outcome) {
        if (outcome == PaymentProviderResponse.Outcome.PENDING
                && (start.approval() || current.getProviderAuthorizationId() != null
                || current.getProviderCaptureId() != null)) {
            Instant databaseNow = repository.databaseNow();
            boolean confirmed = result != null && result.awaitingBuyerConfirmed()
                    && Objects.equals(current.getProviderOrderId(), result.orderId())
                    && current.getState() == PaymentState.AUTHORIZATION_PENDING
                    && current.getProviderAuthorizationId() == null && current.getProviderCaptureId() == null
                    && claimLive(current.getProviderCallClaimUntil(), databaseNow);
            if (!confirmed) {
                // 승인 POST의 PENDING, 인수 직전의 불명, 늦은 GET은 구매자 대기가 아니다.
                authorizationResult(current, PaymentProviderResponse.Outcome.UNKNOWN);
                return;
            }
            if (start.path() == Path.EXPIRY && approvalDue(current.getApprovalExpiresAt(), databaseNow)) {
                // 이번 조회로 미승인을 확인했고 아직 동일 실행자다. APPLY 전환도 같은 트랜잭션에 둔다.
                current.setApprovalExpiresAt(null);
                current.setState(PaymentState.VOIDED);
                current.setAuthorizationActive(false);
                return;
            }
        }
        authorizationResult(current, outcome);
    }

    private static String phaseRequestId(PaymentAttempt attempt, PaymentPhase phase) {
        return switch (phase) {
            case AUTHORIZATION -> attempt.getProviderOrderId() == null
                    ? attempt.getCreateOrderRequestId() : attempt.getAuthorizationRequestId();
            case CAPTURE -> attempt.getCaptureRequestId();
            case VOID -> attempt.getVoidRequestId();
        };
    }
    private PaymentResponse performPhase(PaymentAttempt attempt, String idempotencyKey) {
        return performPhase(attempt, idempotencyKey, true);
    }
    private PaymentResponse performPhase(PaymentAttempt attempt, String idempotencyKey, boolean continueCapture) {
        if (attempt.getPaymentPhase() == PaymentPhase.AUTHORIZATION && attempt.getProviderOrderId() == null) {
            ensureFxSnapshot(attempt.getAttemptId());
        }
        PhaseStart start = reservePhase(attempt.getAttemptId(), attempt.getPaymentPhase(), continueCapture);
        if (start.request() == null) return toResponse(start.attempt());
        boolean reconcileUnknownCapture = attempt.getPaymentPhase() == PaymentPhase.CAPTURE
                && attempt.getState() == PaymentState.UNKNOWN && psp.requiresFxSnapshot();
        PaymentProviderResponse result;
        try {
            if (reconcileUnknownCapture) {
                result = psp.completeApproval(start.request(), start.request().providerOrderId());
                if (result.outcome() == PaymentProviderResponse.Outcome.AUTHORIZED) {
                    result = psp.perform(start.request());
                }
            } else {
                result = psp.perform(start.request());
            }
        } catch (PaymentException exception) {
            return toResponse(providerFailure(start, exception));
        }
        PaymentAttempt current = finalizePhase(start, result, result.outcome());
        if (continueCapture && current.getPaymentPhase() == PaymentPhase.CAPTURE
                && current.getState() == PaymentState.AUTHORIZED) {
            return performPhase(current, idempotencyKey, true);
        }
        return toResponse(current);
    }
    private void authorizationResult(PaymentAttempt attempt, PaymentProviderResponse.Outcome result) {
        switch (result) {
            case AUTHORIZED -> {
                attempt.setState(PaymentState.AUTHORIZED);
                attempt.setPaymentPhase(PaymentPhase.CAPTURE);
                attempt.setAuthorizationActive(true);
            }
            case DECLINED -> {
                attempt.setState(PaymentState.DECLINED);
                attempt.setPaymentPhase(PaymentPhase.AUTHORIZATION);
                attempt.setAuthorizationActive(false);
            }
            case CAPTURED -> {
                attempt.setState(PaymentState.CAPTURED);
                attempt.setPaymentPhase(PaymentPhase.CAPTURE);
                attempt.setAuthorizationActive(false);
            }
            case VOIDED -> {
                attempt.setState(PaymentState.VOIDED);
                attempt.setPaymentPhase(PaymentPhase.VOID);
                attempt.setAuthorizationActive(false);
            }
            case PENDING -> {
                attempt.setState(PaymentState.AUTHORIZATION_PENDING);
                attempt.setPaymentPhase(PaymentPhase.AUTHORIZATION);
                attempt.setAuthorizationActive(true);
            }
            case UNKNOWN -> {
                attempt.setState(PaymentState.UNKNOWN);
                attempt.setPaymentPhase(PaymentPhase.AUTHORIZATION);
                attempt.setAuthorizationActive(true);
            }
            default -> throw invalidResult(PaymentPhase.AUTHORIZATION, result);
        }
    }

    private void captureResult(PaymentAttempt attempt, PaymentProviderResponse.Outcome result) {
        switch (result) {
            case CAPTURED -> {
                attempt.setState(PaymentState.CAPTURED);
                attempt.setPaymentPhase(PaymentPhase.CAPTURE);
                attempt.setAuthorizationActive(false);
            }
            case VOIDED -> {
                // authorization 이 void 되었거나 만료돼 capture 할 대상이 없다(provider 가 capture 없음을 확인한 경우).
                attempt.setState(PaymentState.VOIDED);
                attempt.setPaymentPhase(PaymentPhase.VOID);
                attempt.setAuthorizationActive(false);
            }
            case DECLINED -> {
                attempt.setState(PaymentState.DECLINED);
                attempt.setPaymentPhase(PaymentPhase.CAPTURE);
                attempt.setAuthorizationActive(true);
            }
            case PENDING -> {
                attempt.setState(PaymentState.CAPTURE_PENDING);
                attempt.setPaymentPhase(PaymentPhase.CAPTURE);
                attempt.setAuthorizationActive(true);
            }
            case UNKNOWN -> {
                attempt.setState(PaymentState.UNKNOWN);
                attempt.setPaymentPhase(PaymentPhase.CAPTURE);
                attempt.setAuthorizationActive(true);
            }
            default -> throw invalidResult(PaymentPhase.CAPTURE, result);
        }
    }

    private void voidResult(PaymentAttempt attempt, PaymentProviderResponse.Outcome result) {
        switch (result) {
            case VOIDED -> {
                attempt.setState(PaymentState.VOIDED);
                attempt.setPaymentPhase(PaymentPhase.VOID);
                attempt.setAuthorizationActive(false);
            }
            case PENDING -> {
                attempt.setState(PaymentState.VOID_PENDING);
                attempt.setPaymentPhase(PaymentPhase.VOID);
                attempt.setAuthorizationActive(true);
            }
            case UNKNOWN -> {
                attempt.setState(PaymentState.UNKNOWN);
                attempt.setPaymentPhase(PaymentPhase.VOID);
                attempt.setAuthorizationActive(true);
            }
            default -> throw invalidResult(PaymentPhase.VOID, result);
        }
    }

    private PaymentRequest providerRequest(PaymentAttempt attempt, PaymentPhase phase) {
        if (psp.requiresFxSnapshot() && !attempt.hasFxSnapshot()) {
            throw Preconditions.invalidRequest("A saved FX snapshot is required for this PayPal operation");
        }
        Long amount = psp.requiresFxSnapshot() ? attempt.getProviderAmountMinor() : attempt.getTotalWon();
        String providerCurrency = psp.requiresFxSnapshot() ? attempt.getProviderCurrency() : psp.providerCurrency();
        if (amount == null || amount <= 0 || providerCurrency == null || providerCurrency.isBlank()) {
            throw Preconditions.invalidRequest("저장된 결제 금액이 없어 결제를 진행할 수 없습니다");
        }
        String createId = stableRequestId(attempt, "create-order");
        String authorizeId = stableRequestId(attempt, "authorize");
        String captureId = stableRequestId(attempt, "capture");
        String voidId = stableRequestId(attempt, "void");
        attempt.setCreateOrderRequestId(createId);
        attempt.setAuthorizationRequestId(authorizeId);
        attempt.setCaptureRequestId(captureId);
        attempt.setVoidRequestId(voidId);
        UUID owner = attempt.getCheckoutId() == null ? attempt.getOrderId() : attempt.getCheckoutId();
        String ownerText = owner.toString();
        String base = publicBaseUrl;
        String returnPath = attempt.getCheckoutId() == null ? "/api/orders/" + ownerText + "/payment/return"
                : "/api/checkouts/" + ownerText + "/payment/return";
        String cancelPath = attempt.getCheckoutId() == null ? "/api/orders/" + ownerText + "/payment/cancel"
                : "/api/checkouts/" + ownerText + "/payment/cancel";
        PaymentOperation operation = switch (phase) {
            case AUTHORIZATION -> PaymentOperation.AUTHORIZATION;
            case CAPTURE -> PaymentOperation.CAPTURE;
            case VOID -> PaymentOperation.VOID;
        };
        String operationId = switch (phase) {
            case AUTHORIZATION -> attempt.getProviderOrderId() == null ? createId : authorizeId;
            case CAPTURE -> captureId;
            case VOID -> voidId;
        };
        String cancelUrl = base + cancelPath
                + (cancelPath.contains("?") ? "&" : "?") + "state=" + createId;
        return new PaymentRequest(operation, owner, attempt.getAttemptId(), amount, providerCurrency,
                attempt.getProviderOrderId(), attempt.getProviderAuthorizationId(),
                operationId, authorizeId, captureId, voidId, base + returnPath, cancelUrl,
                attempt.getProviderCaptureId());
    }

    private static String stableRequestId(PaymentAttempt attempt, String operation) {
        return UUID.nameUUIDFromBytes((attempt.getAttemptId() + ":" + operation)
                .getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static void applyProviderResult(PaymentAttempt attempt, PaymentProviderResponse result) {
        if (result.orderId() != null) attempt.setProviderOrderId(result.orderId());
        if (result.authorizationId() != null) attempt.setProviderAuthorizationId(result.authorizationId());
        if (result.captureId() != null) attempt.setProviderCaptureId(result.captureId());
        if (result.approvalUrl() != null) attempt.setApprovalUrl(result.approvalUrl());
        if (result.authorizationExpiresAt() != null) {
            attempt.setAuthorizationExpiresAt(result.authorizationExpiresAt());
        }
    }

    private static long amountWon(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) {
            throw Preconditions.invalidRequest("A positive payment amount is required");
        }
        try {
            return amount.setScale(0, RoundingMode.UNNECESSARY).longValueExact();
        } catch (ArithmeticException invalid) {
            throw Preconditions.invalidRequest("Payment amount must be a whole number of won");
        }
    }

    private <T> T withOwnerLock(UUID ownerId, Supplier<T> action) {
        return ownerLocks.withLock(ownerId, action);
    }

    private PaymentAttempt requireOrder(UUID orderId) {
        return Preconditions.requireOrder(repository, orderId);
    }

    private PaymentAttempt requireCheckout(UUID checkoutId) {
        return Preconditions.requireCheckout(repository, checkoutId);
    }

    private static PaymentResponse toResponse(PaymentAttempt attempt) {
        return new PaymentResponse(attempt.getOrderId(), attempt.getCheckoutId(), attempt.getAttemptId(),
                attempt.getState(), attempt.isAuthorizationActive(), attempt.getProviderOrderId(),
                attempt.getProviderCaptureId(), attempt.getApprovalUrl(), attempt.getApprovalExpiresAt());
    }


    private static IllegalStateException invalidResult(PaymentPhase phase, PaymentProviderResponse.Outcome result) {
        return new IllegalStateException("Provider result " + result + " is invalid for " + phase);
    }
    static final class Preconditions {

    private Preconditions() {
    }

    static PaymentException invalidRequest(String message) {
        return new PaymentException(PaymentException.Code.INVALID_REQUEST, message);
    }

    static PaymentException notFound(String message) {
        return new PaymentException(PaymentException.Code.ATTEMPT_NOT_FOUND, message);
    }

    static void validateOwnerAndKey(UUID ownerId, String idempotencyKey, String ownerName) {
        if (ownerId == null || idempotencyKey == null || idempotencyKey.isBlank()) {
            throw invalidRequest(ownerName + " and idempotencyKey required");
        }
    }

    static PaymentAttempt requireOrder(PaymentAttemptRepository repository, UUID orderId) {
        return repository.findByOrderId(orderId)
                .orElseThrow(() -> notFound("No payment attempt for order: " + orderId));
    }

    static PaymentAttempt requireCheckout(PaymentAttemptRepository repository, UUID checkoutId) {
        return repository.findByCheckoutId(checkoutId)
                .orElseThrow(() -> notFound("No payment attempt for checkout: " + checkoutId));
    }
    }


    @Component
    public static final class OwnerLocks {

    private final ConcurrentHashMap<UUID, Entry> entries = new ConcurrentHashMap<>();

    <T> T withLock(UUID ownerId, Supplier<T> action) {
        Entry entry = entries.compute(ownerId, (key, current) -> {
            Entry selected = current == null ? new Entry() : current;
            selected.references++;
            return selected;
        });
        try {
            synchronized (entry) {
                return action.get();
            }
        } finally {
            entries.compute(ownerId, (key, current) -> {
                if (current != entry) {
                    throw new IllegalStateException("소유자 잠금 항목이 예상과 다릅니다");
                }
                current.references--;
                return current.references == 0 ? null : current;
            });
        }
    }

    int registeredKeyCount() {
        return entries.size();
    }

    private static final class Entry {
        private int references;
    }
    }


}