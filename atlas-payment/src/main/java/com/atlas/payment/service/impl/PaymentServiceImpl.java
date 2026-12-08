package com.atlas.payment.service.impl;

import static com.atlas.payment.service.impl.PaymentPreconditions.invalidRequest;
import static com.atlas.payment.service.impl.PaymentPreconditions.notFound;
import static com.atlas.payment.service.impl.PaymentPreconditions.validateOwnerAndKey;

import com.atlas.payment.model.PaymentPhase;
import com.atlas.payment.service.PaymentService;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.persistence.entity.PaymentAttempt;
import com.atlas.payment.provider.PaymentProvider;
import com.atlas.payment.repository.PaymentAttemptRepository;
import com.atlas.payment.dto.response.PaymentRefundResponse;
import com.atlas.payment.dto.response.PaymentDisputeHoldResponse;
import com.atlas.payment.dto.response.PaymentProviderAdjustmentResponse;
import com.atlas.payment.dto.response.PaymentWebhookResponse;
import com.atlas.payment.dto.response.PaymentWebhookEventResponse;
import com.atlas.payment.dto.request.PaymentWebhookSignatureRequest;
import com.atlas.payment.repository.PaymentRecoveryRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.math.BigDecimal;
import java.math.RoundingMode;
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

@Service
public class PaymentServiceImpl implements PaymentService {

    private final OwnerLockRegistry ownerLocks;
    private final PaymentRefundWorkflow refundWorkflow;
    private final PaymentWebhookProcessor webhookProcessor;
    private final PaymentPhaseExecutor phaseExecutor;

    private final PaymentAttemptRepository repository;
    private final PaymentRecoveryRepository recovery;
    private final TransactionTemplate transactions;
    private final FxConversionService fxConversionService;
    private final String publicBaseUrl;
    private final Duration recoveryInitialDelay;
    private final Duration approvalTtl;
    private final Duration providerCallClaimTtl;
    private final IdGenerator ids;
    private final Clock clock;

    @Autowired
    public PaymentServiceImpl(PaymentAttemptRepository repository, PaymentRecoveryRepository recovery,
            PlatformTransactionManager transactionManager, PaymentProvider psp,
            FxConversionService fxConversionService, OwnerLockRegistry ownerLocks,
            PaymentRefundWorkflow refundWorkflow, PaymentWebhookProcessor webhookProcessor, IdGenerator ids, Clock clock,
            @Value("${ATLAS_PUBLIC_BASE_URL:http://127.0.0.1:8080}") String publicBaseUrl,
            @Value("${atlas.payment.recovery.initial-delay:PT30S}") Duration recoveryInitialDelay,
            @Value("${atlas.payment.approval-ttl:PT30M}") Duration approvalTtl,
            @Value("${atlas.payment.paypal.connect-timeout:PT2S}") Duration providerConnectTimeout,
            @Value("${atlas.payment.paypal.read-timeout:PT10S}") Duration providerReadTimeout) {
        this.repository = Objects.requireNonNull(repository);
        this.recovery = Objects.requireNonNull(recovery);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.fxConversionService = Objects.requireNonNull(fxConversionService);
        this.ownerLocks = Objects.requireNonNull(ownerLocks);
        this.refundWorkflow = Objects.requireNonNull(refundWorkflow);
        this.webhookProcessor = Objects.requireNonNull(webhookProcessor);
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
        this.providerCallClaimTtl = phaseCallClaimTtl(providerConnectTimeout, providerReadTimeout);
        this.phaseExecutor = new PaymentPhaseExecutor(repository, recovery, transactions, psp, fxConversionService,
                this.publicBaseUrl, clock, this.recoveryInitialDelay, this.approvalTtl, this.providerCallClaimTtl);
    }

    /**
     * PayPal 요청 경로의 상한에 복구 여유 5초를 더한 lease.
     * 한 phase에서 token 요청 1회와 resource 요청 2회(예: 422 뒤 getOrder, 승인 조회 뒤 capture)까지 갈 수 있다.
     */
    private static Duration phaseCallClaimTtl(Duration connectTimeout, Duration readTimeout) {
        if (connectTimeout == null || connectTimeout.isZero() || connectTimeout.isNegative()
                || readTimeout == null || readTimeout.isZero() || readTimeout.isNegative()) {
            throw new IllegalArgumentException("PayPal connect and read timeouts must be positive");
        }
        return connectTimeout.plus(readTimeout).multipliedBy(3).plusSeconds(5);
    }

    @Override
    public PaymentResponse prepareInitial(UUID orderId, BigDecimal amount) {
        if (orderId == null) throw invalidRequest("orderId required");
        long amountWon = amountWon(amount);
        return withOwnerLock(orderId, () -> {
            PaymentAttempt attempt = preparePaymentAttempt(orderId, null, amountWon);
            verifyPreparedAmount(attempt, amountWon);
            return toResponse(attempt);
        });
    }

    @Override
    public PaymentResponse prepareCheckout(UUID checkoutId, BigDecimal amount) {
        if (checkoutId == null) throw invalidRequest("checkoutId required");
        long amountWon = amountWon(amount);
        return withOwnerLock(checkoutId, () -> {
            PaymentAttempt attempt = preparePaymentAttempt(null, checkoutId, amountWon);
            verifyPreparedAmount(attempt, amountWon);
            return toResponse(attempt);
        });
    }

    @Override
    public PaymentResponse submitInitial(UUID orderId, BigDecimal amount) {
        if (orderId == null) throw invalidRequest("orderId required");
        long amountWon = amountWon(amount);
        return withOwnerLock(orderId, () -> {
            PaymentAttempt attempt = preparePaymentAttempt(orderId, null, amountWon);
            verifyPreparedAmount(attempt, amountWon);
            if (attempt.getState() != PaymentState.NOT_STARTED) return toResponse(attempt);
            return performPhase(attempt, "initial:" + attempt.getAttemptId());
        });
    }

    @Override
    public PaymentResponse submitCheckout(UUID checkoutId, BigDecimal amount) {
        if (checkoutId == null) throw invalidRequest("checkoutId required");
        long amountWon = amountWon(amount);
        return withOwnerLock(checkoutId, () -> {
            PaymentAttempt attempt = preparePaymentAttempt(null, checkoutId, amountWon);
            verifyPreparedAmount(attempt, amountWon);
            if (attempt.getState() != PaymentState.NOT_STARTED) return toResponse(attempt);
            return performPhase(attempt, "initial:" + attempt.getAttemptId());
        });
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
            throw invalidRequest("PayPal amount does not match the stored payment attempt");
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
                || providerOrderId.isBlank()) throw invalidRequest("A provider order ID is required");
        UUID ownerId = orderId == null ? checkoutId : orderId;
        return withOwnerLock(ownerId, () -> toResponse(
                phaseExecutor.completeApproval(orderId, checkoutId, providerOrderId)));
    }
    @Override
    public PaymentResponse reconcile(UUID orderId, String idempotencyKey) {
        validateOwnerAndKey(orderId, idempotencyKey, "orderId");
        return withOwnerLock(orderId, () -> {
            PaymentAttempt attempt = transactions.execute(status -> requireOrder(orderId));
            if (attempt.getState().isTerminal()) return toResponse(attempt);
            return performPhase(attempt, idempotencyKey);
        });
    }

    @Override
    public PaymentResponse reconcileCheckout(UUID checkoutId, String idempotencyKey) {
        validateOwnerAndKey(checkoutId, idempotencyKey, "checkoutId");
        return withOwnerLock(checkoutId, () -> {
            PaymentAttempt attempt = transactions.execute(status -> requireCheckout(checkoutId));
            if (attempt.getState().isTerminal()) return toResponse(attempt);
            return performPhase(attempt, idempotencyKey);
        });
    }

    @Override
    public PaymentResponse submitCheckoutAuthorization(UUID checkoutId, BigDecimal amount) {
        if (checkoutId == null) throw invalidRequest("checkoutId required");
        long amountWon = amountWon(amount);
        return withOwnerLock(checkoutId, () -> {
            PaymentAttempt attempt = preparePaymentAttempt(null, checkoutId, amountWon);
            verifyPreparedAmount(attempt, amountWon);
            if (attempt.getState() != PaymentState.NOT_STARTED) return toResponse(attempt);
            return performPhase(attempt, "initial:" + attempt.getAttemptId(), false);
        });
    }

    @Override
    public PaymentResponse reconcileCheckoutAuthorization(UUID checkoutId, String idempotencyKey) {
        validateOwnerAndKey(checkoutId, idempotencyKey, "checkoutId");
        return withOwnerLock(checkoutId, () -> {
            PaymentAttempt attempt = transactions.execute(status -> requireCheckout(checkoutId));
            if (attempt.getState().isTerminal()) return toResponse(attempt);
            return performPhase(attempt, idempotencyKey, false);
        });
    }

    @Override
    public PaymentResponse reconcileForCancellation(UUID orderId, String idempotencyKey) {
        validateOwnerAndKey(orderId, idempotencyKey, "orderId");
        return withOwnerLock(orderId, () -> {
            PaymentAttempt attempt = transactions.execute(status -> requireOrder(orderId));
            if (attempt.getState().isTerminal()) return toResponse(attempt);
            String phaseKey = attempt.getPaymentPhase() == PaymentPhase.VOID
                    ? idempotencyKey + ":void" : idempotencyKey + ":cancel-reconcile";
            return performPhase(attempt, phaseKey, false);
        });
    }

    @Override
    public PaymentResponse reconcileCheckoutForCancellation(UUID checkoutId, String idempotencyKey) {
        validateOwnerAndKey(checkoutId, idempotencyKey, "checkoutId");
        return withOwnerLock(checkoutId, () -> {
            PaymentAttempt attempt = transactions.execute(status -> requireCheckout(checkoutId));
            if (attempt.getState().isTerminal()) return toResponse(attempt);
            String phaseKey = attempt.getPaymentPhase() == PaymentPhase.VOID
                    ? idempotencyKey + ":void" : idempotencyKey + ":cancel-reconcile";
            return performPhase(attempt, phaseKey, false);
        });
    }

    @Override
    public PaymentResponse resolveExpiredApproval(UUID attemptId, String idempotencyKey) {
        if (attemptId == null || idempotencyKey == null || idempotencyKey.isBlank()) {
            throw invalidRequest("attemptId and idempotencyKey required");
        }
        PaymentAttempt loaded = Objects.requireNonNull(transactions.execute(status ->
                repository.findWithLockByAttemptId(attemptId)
                        .orElseThrow(() -> notFound("No payment attempt: " + attemptId))));
        UUID ownerId = loaded.getCheckoutId() == null ? loaded.getOrderId() : loaded.getCheckoutId();
        return withOwnerLock(ownerId, () -> {
            PaymentAttempt current = Objects.requireNonNull(transactions.execute(status ->
                    repository.findWithLockByAttemptId(attemptId)
                            .orElseThrow(() -> notFound("No payment attempt: " + attemptId))));
            // 이미 확정된 결과(capture/void/decline)는 뒤집지 않는다. owner 적용만 남았다.
            if (current.getState().isTerminal() || current.getProviderOrderId() == null
                    || current.getState() != PaymentState.AUTHORIZATION_PENDING) {
                return toResponse(current);
            }
            // 승인 화면 이탈 여부를 추정하지 않고 provider에 실제 상태를 확인한다. 승인 화면에서
            // 이탈했더라도 capture가 이미 확정됐을 수 있으므로, 조회 없이 void하면 자금 이동을
            // 놓친다.
            PaymentResponse reconciled = current.getCheckoutId() == null
                    ? reconcile(current.getOrderId(), idempotencyKey + ":get")
                    : reconcileCheckout(current.getCheckoutId(), idempotencyKey + ":get");
            if (reconciled.state().isTerminal() || !reconciled.authorizationActive()
                    || reconciled.state() != PaymentState.AUTHORIZATION_PENDING) {
                return reconciled;
            }
            // 아직 승인 전임이 provider 조회로 확인됐다. 이 시점에는 PayPal authorization이
            // 존재하지 않는다(승인 후 우리가 /authorize를 호출해야 생성된다). 따라서 취소할 자금이
            // 없고, order를 로컬에서 VOIDED로 닫으면 owner 적용이 재고·슬롯을 정리한다.
            // 승인 대기 flag를 함께 내려야 APPLY 단계로 넘어갈 수 있다.
            PaymentAttempt closed = Objects.requireNonNull(transactions.execute(status -> {
                PaymentAttempt latest = repository.findWithLockByAttemptId(attemptId)
                        .orElseThrow(() -> notFound("No payment attempt: " + attemptId));
                // 다른 인스턴스가 지금 authorization을 호출 중이면 위 pending은 "승인 전"의 증거가 아니다.
                // 이때 VOIDED로 닫으면 그 호출이 만든 authorization을 우리가 기록하지 못해 추적할 수 없게 된다.
                if (latest.getProviderCallClaimUntil() != null
                        && latest.getProviderCallClaimUntil().isAfter(repository.databaseNow())) {
                    return latest;
                }
                if (latest.getState().isTerminal()
                        || latest.getState() != PaymentState.AUTHORIZATION_PENDING) {
                    return latest;
                }
                latest.setApprovalExpiresAt(null);
                latest.setState(PaymentState.VOIDED);
                latest.setPaymentPhase(PaymentPhase.AUTHORIZATION);
                latest.setAuthorizationActive(false);
                repository.save(latest);
                recovery.markAttemptForApplication(attemptId);
                return latest;
            }));
            return toResponse(closed);
        });
    }

    @Override
    public PaymentResponse voidAuthorization(UUID orderId, String idempotencyKey) {
        validateOwnerAndKey(orderId, idempotencyKey, "orderId");
        return withOwnerLock(orderId, () -> voidAuthorizationForOwner(orderId, null, idempotencyKey));
    }

    @Override
    public PaymentResponse voidCheckoutAuthorization(UUID checkoutId, String idempotencyKey) {
        validateOwnerAndKey(checkoutId, idempotencyKey, "checkoutId");
        return withOwnerLock(checkoutId, () -> voidAuthorizationForOwner(null, checkoutId, idempotencyKey));
    }

    private PaymentResponse voidAuthorizationForOwner(UUID orderId, UUID checkoutId, String idempotencyKey) {
        PaymentAttempt attempt = transactions.execute(status -> {
            PaymentAttempt current = orderId == null
                    ? repository.findWithLockByCheckoutId(checkoutId)
                            .orElseThrow(() -> notFound("No payment attempt for checkout: " + checkoutId))
                    : repository.findWithLockByOrderId(orderId)
                            .orElseThrow(() -> notFound("No payment attempt for order: " + orderId));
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
        if (orderId == null) throw invalidRequest("orderId required");
        PaymentAttempt attempt = repository.findByOrderId(orderId).orElse(null);
        return attempt == null ? null : toResponse(attempt);
    }

    @Override

    public PaymentResponse findCheckout(UUID checkoutId) {
        if (checkoutId == null) throw invalidRequest("checkoutId required");
        PaymentAttempt attempt = repository.findByCheckoutId(checkoutId).orElse(null);
        return attempt == null ? null : toResponse(attempt);
    }
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void prohibitNewCheckoutCapture(UUID checkoutId) {
        if (checkoutId == null) throw invalidRequest("checkoutId is required");
        repository.findWithLockByCheckoutId(checkoutId).ifPresent(this::prohibitNewCapture);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void prohibitNewOrderCapture(UUID orderId) {
        if (orderId == null) throw invalidRequest("orderId is required");
        repository.findWithLockByOrderId(orderId).ifPresent(this::prohibitNewCapture);
    }

    private void prohibitNewCapture(PaymentAttempt attempt) {
        attempt.prohibitNewCapture();
        repository.save(attempt);
    }


    @Override
    public boolean abandonUnstartedCheckout(UUID checkoutId) {
        if (checkoutId == null) throw invalidRequest("checkoutId required");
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
        if (attemptId == null) throw invalidRequest("attemptId required");
        PaymentAttempt attempt = repository.findById(attemptId).orElse(null);
        return attempt == null ? null : toResponse(attempt);
    }

    @Override
    public void markOwnerApplied(UUID attemptId) {
        if (attemptId == null) throw invalidRequest("attemptId required");
        transactions.execute(status -> {
            PaymentAttempt attempt = repository.findWithLockByAttemptId(attemptId)
                    .orElseThrow(() -> notFound("No payment attempt: " + attemptId));
            if (attempt.getState().isTerminal() && !attempt.isAuthorizationActive()) {
                recovery.markAttemptApplied(attemptId);
            }
            return null;
        });
    }



    @Override
    public void markRefundApplied(UUID refundOperationId) {
        refundWorkflow.markRefundApplied(refundOperationId);
    }

    @Override
    public PaymentRefundResponse refundOrder(UUID orderId, String idempotencyKey, long amountWon) {
        return refundWorkflow.refundOrder(orderId, idempotencyKey, amountWon);
    }

    @Override
    public PaymentRefundResponse refundCheckout(UUID checkoutId, String idempotencyKey, long amountWon) {
        return refundWorkflow.refundCheckout(checkoutId, idempotencyKey, amountWon);
    }

    @Override
    public PaymentRefundResponse prepareRefundOrder(UUID orderId, String idempotencyKey, long amountWon) {
        return refundWorkflow.prepareRefundOrder(orderId, idempotencyKey, amountWon);
    }

    @Override
    public PaymentRefundResponse prepareRefundCheckout(UUID checkoutId, String idempotencyKey, long amountWon) {
        return refundWorkflow.prepareRefundCheckout(checkoutId, idempotencyKey, amountWon);
    }

    @Override
    public PaymentRefundResponse retryRefundOperation(UUID refundOperationId) {
        return refundWorkflow.retryRefundOperation(refundOperationId);
    }

    @Override
    public PaymentRefundResponse findRefundOperation(UUID refundOperationId) {
        return refundWorkflow.findRefundOperation(refundOperationId);
    }

    @Override
    public PaymentRefundResponse resolveExpiredRefund(UUID refundOperationId, PaymentRefundState outcome,
            String providerRefundId, String actor) {
        return refundWorkflow.resolveExpiredRefund(refundOperationId, outcome, providerRefundId, actor);
    }

    @Override
    public PaymentWebhookEventResponse verifyPayPalWebhook(PaymentWebhookSignatureRequest signature, String rawBody) {
        return webhookProcessor.verifyPayPalWebhook(signature, rawBody);
    }

    @Override
    public <T> T withPayPalWebhookOwnerLock(PaymentWebhookEventResponse event, Supplier<T> action) {
        return webhookProcessor.withPayPalWebhookOwnerLock(event, action);
    }

    @Override
    public PaymentWebhookResponse processVerifiedPayPalWebhook(PaymentWebhookEventResponse event) {
        return webhookProcessor.processVerifiedPayPalWebhook(event);
    }

    @Override
    public PaymentProviderAdjustmentResponse findProviderAdjustment(UUID adjustmentId) {
        return webhookProcessor.findProviderAdjustment(adjustmentId);
    }

    @Override
    public List<PaymentDisputeHoldResponse> heldDisputes() {
        return webhookProcessor.heldDisputes();
    }

    @Override
    public void markProviderAdjustmentPosted(UUID adjustmentId) {
        webhookProcessor.markProviderAdjustmentPosted(adjustmentId);
    }

    @Override
    public void markProviderAdjustmentForReview(UUID adjustmentId, String reason) {
        webhookProcessor.markProviderAdjustmentForReview(adjustmentId, reason);
    }

    @Override
    public UUID recordReversalCreditBack(UUID reversalAdjustmentId, String providerTransactionId, String actor) {
        return webhookProcessor.recordReversalCreditBack(reversalAdjustmentId, providerTransactionId, actor);
    }

    private PaymentResponse performPhase(PaymentAttempt attempt, String idempotencyKey) {
        return toResponse(phaseExecutor.perform(attempt, idempotencyKey));
    }

    private PaymentResponse performPhase(PaymentAttempt attempt, String idempotencyKey, boolean continueCapture) {
        return toResponse(phaseExecutor.perform(attempt, idempotencyKey, continueCapture));
    }

    private static long amountWon(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) {
            throw invalidRequest("A positive payment amount is required");
        }
        try {
            return amount.setScale(0, RoundingMode.UNNECESSARY).longValueExact();
        } catch (ArithmeticException invalid) {
            throw invalidRequest("Payment amount must be a whole number of won");
        }
    }

    private <T> T withOwnerLock(UUID ownerId, Supplier<T> action) {
        return ownerLocks.withLock(ownerId, action);
    }

    private PaymentAttempt requireOrder(UUID orderId) {
        return PaymentPreconditions.requireOrder(repository, orderId);
    }

    private PaymentAttempt requireCheckout(UUID checkoutId) {
        return PaymentPreconditions.requireCheckout(repository, checkoutId);
    }

    private static PaymentResponse toResponse(PaymentAttempt attempt) {
        return new PaymentResponse(attempt.getOrderId(), attempt.getCheckoutId(), attempt.getAttemptId(),
                attempt.getState(), attempt.isAuthorizationActive(), attempt.getProviderOrderId(),
                attempt.getProviderCaptureId(), attempt.getApprovalUrl(), attempt.getApprovalExpiresAt());
    }



}