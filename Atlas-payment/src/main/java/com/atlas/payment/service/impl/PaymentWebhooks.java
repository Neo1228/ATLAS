package com.atlas.payment.service.impl;

import static com.atlas.payment.service.impl.PaymentServiceImpl.Preconditions.invalidRequest;

import com.atlas.payment.dto.request.PaymentWebhookSignatureRequest;
import com.atlas.payment.dto.response.PaymentDisputeHoldResponse;
import com.atlas.payment.dto.response.PaymentProviderAdjustmentResponse;
import com.atlas.payment.dto.response.PaymentProviderLossResponse;
import com.atlas.payment.dto.response.PaymentWebhookEventResponse;
import com.atlas.payment.dto.response.PaymentWebhookResponse;
import com.atlas.payment.model.PaymentPhase;
import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.persistence.entity.PaymentAttempt;
import com.atlas.payment.persistence.entity.PaymentRefundOperation;
import com.atlas.payment.provider.PaymentProvider;
import com.atlas.payment.provider.paypal.PayPalCaptureStatus;
import com.atlas.payment.provider.paypal.PayPalRefundStatus;
import com.atlas.payment.model.ProviderAdjustmentKind;
import com.atlas.payment.repository.PaymentAttemptRepository;
import com.atlas.payment.repository.PaymentProviderAdjustmentRepository;
import com.atlas.payment.repository.PaymentRecoveryRepository;
import com.atlas.payment.repository.PaymentRefundRepository;
import com.atlas.payment.repository.PaymentWebhookEventRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.IdGenerator;

/**
 * PayPal webhook 검증과 처리. webhook은 provider가 보내는 사실 통지이므로, 저장된 결제·환불의 금액·통화·ID가
 * 일치할 때만 내부 상태에 반영하고 어긋나면 반영하지 않고 거절 기록만 남긴다.
 */
@Component
public final class PaymentWebhooks {
    private final PaymentServiceImpl.OwnerLocks ownerLocks;
    private final PaymentAttemptRepository repository;
    private final PaymentRefundRepository refunds;
    private final PaymentWebhookEventRepository webhookEvents;
    private final PaymentRecoveryRepository recovery;
    private final TransactionTemplate transactions;
    private final PaymentProvider psp;
    private final Clock clock;
    private final ProviderAdjustmentRecorder adjustments;

    public PaymentWebhooks(PaymentServiceImpl.OwnerLocks ownerLocks, PaymentAttemptRepository repository,
            PaymentRefundRepository refunds, PaymentWebhookEventRepository webhookEvents,
            PaymentRecoveryRepository recovery, PaymentProviderAdjustmentRepository providerAdjustments,
            TransactionTemplate transactions, PaymentProvider psp, IdGenerator ids, Clock clock) {
        this.ownerLocks = Objects.requireNonNull(ownerLocks);
        this.repository = Objects.requireNonNull(repository);
        this.refunds = Objects.requireNonNull(refunds);
        this.webhookEvents = Objects.requireNonNull(webhookEvents);
        this.recovery = Objects.requireNonNull(recovery);
        this.transactions = Objects.requireNonNull(transactions);
        this.psp = Objects.requireNonNull(psp);
        this.clock = Objects.requireNonNull(clock);
        this.adjustments = new ProviderAdjustmentRecorder(repository, refunds, providerAdjustments, webhookEvents, ids);
    }

    PaymentWebhookEventResponse verifyPayPalWebhook(PaymentWebhookSignatureRequest signature, String rawBody) {
        if (signature == null || rawBody == null || rawBody.isBlank()) {
            throw invalidRequest("PayPal webhook signature and body are required");
        }
        return psp.verifyWebhook(signature, rawBody);
    }

    <T> T withPayPalWebhookOwnerLock(PaymentWebhookEventResponse event, Supplier<T> action) {
        Objects.requireNonNull(event);
        Objects.requireNonNull(action);
        if (!"PAYMENT.CAPTURE.COMPLETED".equals(event.eventType())) {
            return action.get();
        }
        Optional<PaymentAttempt> mappedAttempt = event.providerOrderId() == null
                ? Optional.empty() : repository.findByProviderOrderId(event.providerOrderId());
        if (mappedAttempt.isEmpty() && event.resourceId() != null) {
            mappedAttempt = repository.findByProviderCaptureId(event.resourceId());
        }
        if (mappedAttempt.isEmpty()) {
            return action.get();
        }
        PaymentAttempt attempt = mappedAttempt.get();
        UUID ownerId = attempt.getOrderId() == null ? attempt.getCheckoutId() : attempt.getOrderId();
        return withOwnerLock(ownerId, action);
    }

    PaymentWebhookResponse processVerifiedPayPalWebhook(PaymentWebhookEventResponse event) {
        if (event == null) throw invalidRequest("Verified PayPal webhook event is required");
        Instant now = clock.instant();
        return Objects.requireNonNull(transactions.execute(status -> {
            if ("PAYMENT.CAPTURE.COMPLETED".equals(event.eventType())) {
                Optional<PaymentAttempt> attempt = event.providerOrderId() == null
                        ? Optional.empty() : repository.findWithLockByProviderOrderId(event.providerOrderId());
                if (attempt.isEmpty() && event.resourceId() != null) {
                    attempt = repository.findWithLockByProviderCaptureId(event.resourceId());
                }
                if (attempt.isEmpty()) {
                    return new PaymentWebhookResponse(false, false, null, null, null, false, true);
                }
                PaymentAttempt current = attempt.get();
                if (PayPalCaptureStatus.fromIgnoringCase(event.resourceStatus()) != PayPalCaptureStatus.COMPLETED
                        || event.resourceAmount() == null || current.getTotalWon() == null
                        || !current.hasFxSnapshot()
                        || event.resourceAmount().compareTo(
                                BigDecimal.valueOf(current.getProviderAmountMinor(), 2)) != 0
                        || !current.getProviderCurrency().equalsIgnoreCase(event.resourceCurrency())
                        || event.resourceId() == null
                        || (event.providerOrderId() != null
                        && !event.providerOrderId().equals(current.getProviderOrderId()))
                        || (current.getProviderCaptureId() != null
                        && !event.resourceId().equals(current.getProviderCaptureId()))) {
                    return rejectedWebhook(event, now);
                }
                if (!webhookEvents.insertReceived(event.eventId(), event.eventType(), event.resourceId(), now)) {
                    // 캡처 이벤트가 이미 commit된 경우에도 이전 주문 조정 실패 후 재시도 필요
                    return new PaymentWebhookResponse(true, true, null, null, current.getAttemptId(), true);
                }
                current.setProviderCaptureId(event.resourceId());
                current.setState(PaymentState.CAPTURED);
                current.setPaymentPhase(PaymentPhase.CAPTURE);
                current.setAuthorizationActive(false);
                repository.save(current);
                recovery.markAttemptForApplication(current.getAttemptId());
                webhookEvents.markProcessed(event.eventId(), now);
                return new PaymentWebhookResponse(false, true, null, null, current.getAttemptId(), true);
            }

            PaymentRefundState refundState = refundWebhookState(event.eventType());
            if (refundState != null) {
                if (event.resourceId() == null) {
                    return new PaymentWebhookResponse(false, false, null, null, null, false, true);
                }
                // 환불 작업 행을 먼저 잠근다(ADR-0116 2절: 환불 작업 → 주문 환불 요청 → 주문). 이 refund id 의 작업과 같은
                // capture 의 미확정 작업을 한 문장으로 잠그므로, 운영자 종료나 PayPal 응답 기록이 id 를 저장하는 것과 이 판정이
                // 그 행에서 줄을 선다. 주문 계층 반영도 이 행을 먼저 잡아, 서로의 행을 쥔 채 기다리지 않는다(40P01).
                List<PaymentRefundOperation> candidates =
                        refunds.lockRefundsMatchingEvent(event.resourceId(), event.relatedCaptureId());
                Optional<PaymentRefundOperation> operation = candidates.stream()
                        .filter(candidate -> event.resourceId().equals(candidate.providerRefundId()))
                        .findFirst();
                if (operation.isEmpty()) {
                    // 짝이 없다. 같은 capture 에 id 를 아직 저장하지 못한 우리 환불이 있으면 이 사건이 그 환불일 수 있어
                    // 재시도로 돌린다(id 가 저장되면 재시도가 짝짓기를 탄다). 없으면 PayPal 대시보드 등에서 낸 환불로 보고
                    // 판매자 원장 차감 대상으로 기록한다(ADR-0111).
                    if (!candidates.isEmpty()) {
                        return new PaymentWebhookResponse(false, false, null, null, null, false, true);
                    }
                    return adjustments.recordMoney(event, ProviderAdjustmentKind.REFUND, now);
                }
                PaymentRefundOperation current = operation.get();
                PayPalRefundStatus expectedStatus = switch (refundState) {
                    case COMPLETED -> PayPalRefundStatus.COMPLETED;
                    case PENDING, UNKNOWN -> PayPalRefundStatus.PENDING;
                    case FAILED -> PayPalRefundStatus.FAILED;
                };
                if (event.resourceAmount() == null || current.providerAmountMinor() == null
                        || event.resourceAmount().compareTo(
                                BigDecimal.valueOf(current.providerAmountMinor(), 2)) != 0
                        || current.providerCurrency() == null
                        || !current.providerCurrency().equalsIgnoreCase(event.resourceCurrency())
                        || PayPalRefundStatus.fromIgnoringCase(event.resourceStatus()) != expectedStatus
                        || (event.relatedCaptureId() != null
                        && !current.captureId().equals(event.relatedCaptureId()))) {
                    return rejectedWebhook(event, now);
                }
                if (!webhookEvents.insertReceived(event.eventId(), event.eventType(), event.resourceId(), now)) {
                    return new PaymentWebhookResponse(true, true, null, null, null, false);
                }
                refunds.updateResult(current.refundOperationId(), refundState, event.resourceId(),
                        event.resourceStatus(), now);
                if (refundState == PaymentRefundState.COMPLETED || refundState == PaymentRefundState.FAILED) {
                    recovery.markRefundForApplication(current.refundOperationId());
                }
                webhookEvents.markProcessed(event.eventId(), now);
                return new PaymentWebhookResponse(false, true, current.refundOperationId(),
                        refundState, null, false);
            }

            ProviderAdjustmentKind providerKind = ProviderAdjustmentRecorder.kindOf(event.eventType());
            if (providerKind != null) {
                if (providerKind.movesMoney()) return adjustments.recordMoney(event, providerKind, now);
                return providerKind == ProviderAdjustmentKind.DISPUTE
                        ? adjustments.recordDispute(event, now)
                        : adjustments.recordReview(event, providerKind, now);
            }

            if (!webhookEvents.insertReceived(event.eventId(), event.eventType(), event.resourceId(), now)) {
                return new PaymentWebhookResponse(true, true, null, null, null, false);
            }
            webhookEvents.markProcessed(event.eventId(), now);
            return new PaymentWebhookResponse(false, true, null, null, null, false);
        }));
    }

    List<PaymentProviderLossResponse> findPostedLosses(UUID orderId, UUID checkoutId) {
        return adjustments.findPostedLosses(orderId, checkoutId);
    }

    List<UUID> findPostingProviderAdjustmentIds(int limit) {
        return adjustments.findPostingIds(limit);
    }

    PaymentProviderAdjustmentResponse findProviderAdjustment(UUID adjustmentId) {
        if (adjustmentId == null) throw invalidRequest("Provider adjustment id is required");
        return adjustments.find(adjustmentId);
    }

    List<PaymentDisputeHoldResponse> heldDisputes() {
        return adjustments.heldDisputes();
    }

    void markProviderAdjustmentPosted(UUID adjustmentId) {
        adjustments.markPosted(Objects.requireNonNull(adjustmentId), clock.instant());
    }

    void markProviderAdjustmentForReview(UUID adjustmentId, String reason) {
        adjustments.markForReview(Objects.requireNonNull(adjustmentId), reason, clock.instant());
    }

    UUID recordReversalCreditBack(UUID reversalAdjustmentId, String providerTransactionId, String actor) {
        return Objects.requireNonNull(transactions.execute(status ->
                adjustments.recordCreditBack(reversalAdjustmentId, providerTransactionId, actor, clock.instant())));
    }

    private PaymentWebhookResponse rejectedWebhook(PaymentWebhookEventResponse event, Instant now) {
        if (!webhookEvents.insertReceived(event.eventId(), event.eventType(), event.resourceId(), now)) {
            return new PaymentWebhookResponse(true, true, null, null, null, false);
        }
        webhookEvents.markFailed(event.eventId(), now);
        return new PaymentWebhookResponse(false, false, null, null, null, false);
    }

    private static PaymentRefundState refundWebhookState(String eventType) {
        return switch (eventType) {
            case "PAYMENT.REFUND.COMPLETED", "PAYMENT.CAPTURE.REFUNDED" -> PaymentRefundState.COMPLETED;
            case "PAYMENT.REFUND.PENDING" -> PaymentRefundState.PENDING;
            case "PAYMENT.REFUND.FAILED" -> PaymentRefundState.FAILED;
            default -> null;
        };
    }

    private <T> T withOwnerLock(UUID ownerId, Supplier<T> action) {
        return ownerLocks.withLock(ownerId, action);
    }
}
