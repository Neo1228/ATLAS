package com.atlas.payment.service.impl;

import static com.atlas.payment.service.impl.PaymentPreconditions.invalidRequest;
import static com.atlas.payment.service.impl.PaymentPreconditions.notFound;

import com.atlas.payment.dto.request.PaymentRequest;
import com.atlas.payment.dto.response.FxResponse;
import com.atlas.payment.dto.response.PaymentProviderResponse;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.model.PaymentPhase;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.persistence.entity.PaymentAttempt;
import com.atlas.payment.provider.PaymentOperation;
import com.atlas.payment.provider.PaymentProvider;
import com.atlas.payment.repository.PaymentAttemptRepository;
import com.atlas.payment.repository.PaymentRecoveryRepository;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.transaction.support.TransactionTemplate;

/** 결제 attempt의 phase 예약, provider 호출, 결과 확정을 담당합니다. */
class PaymentPhaseExecutor {

    private final PaymentAttemptRepository repository;
    private final PaymentRecoveryRepository recovery;
    private final TransactionTemplate transactions;
    private final PaymentProvider psp;
    private final FxConversionService fxConversionService;
    private final Clock clock;
    private final String publicBaseUrl;
    private final Duration recoveryInitialDelay;
    private final Duration approvalTtl;
    private final Duration providerCallClaimTtl;

    PaymentPhaseExecutor(PaymentAttemptRepository repository, PaymentRecoveryRepository recovery,
            TransactionTemplate transactions, PaymentProvider psp, FxConversionService fxConversionService,
            String publicBaseUrl, Clock clock, Duration recoveryInitialDelay, Duration approvalTtl,
            Duration providerCallClaimTtl) {
        this.repository = repository;
        this.recovery = recovery;
        this.transactions = transactions;
        this.psp = psp;
        this.fxConversionService = fxConversionService;
        this.clock = clock;
        this.publicBaseUrl = publicBaseUrl;
        this.recoveryInitialDelay = recoveryInitialDelay;
        this.approvalTtl = approvalTtl;
        this.providerCallClaimTtl = providerCallClaimTtl;
    }

    PaymentAttempt completeApproval(UUID orderId, UUID checkoutId, String providerOrderId) {
        PhaseStart start = transactions.execute(status -> {
            PaymentAttempt current = orderId == null
                    ? repository.findWithLockByCheckoutId(checkoutId)
                            .orElseThrow(() -> notFound("No payment attempt for checkout: " + checkoutId))
                    : repository.findWithLockByOrderId(orderId)
                            .orElseThrow(() -> notFound("No payment attempt for order: " + orderId));
            if (!Objects.equals(current.getProviderOrderId(), providerOrderId)) {
                throw invalidRequest("PayPal approval does not match the payment attempt");
            }
            if (current.getPaymentPhase() != PaymentPhase.AUTHORIZATION
                    || current.getState() != PaymentState.AUTHORIZATION_PENDING) {
                return new PhaseStart(current, null, PaymentPhase.AUTHORIZATION, null, null);
            }
            PaymentRequest request = providerRequest(current, PaymentPhase.AUTHORIZATION);
            repository.save(current);
            recovery.activateAttemptFromBuyer(current.getAttemptId(), recoveryInitialDelay);
            return new PhaseStart(current, request, PaymentPhase.AUTHORIZATION,
                    phaseRequestId(current, PaymentPhase.AUTHORIZATION), null);
        });
        if (start.request() == null) return start.attempt();
        PaymentProviderResponse result;
        try {
            result = psp.completeApproval(start.request(), providerOrderId);
        } catch (PaymentException exception) {
            if (exception.code() != PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE) throw exception;
            return finalizePhase(start, null, PaymentProviderResponse.Outcome.UNKNOWN);
        }
        return finalizePhase(start, result, result.outcome());
    }

    private void ensureFxSnapshot(UUID attemptId) {
        if (!psp.requiresFxSnapshot()) return;
        PaymentAttempt attempt = Objects.requireNonNull(transactions.execute(status ->
                repository.findById(attemptId).orElseThrow(() -> notFound("No payment attempt: " + attemptId))));
        if (attempt.hasFxSnapshot()) return;
        if (attempt.getPaymentPhase() != PaymentPhase.AUTHORIZATION || attempt.getProviderOrderId() != null
                || attempt.getTotalWon() == null || attempt.getTotalWon() <= 0) {
            throw invalidRequest("A saved FX snapshot is required for this PayPal operation");
        }

        FxResponse.FxConversion conversion;
        try {
            conversion = fxConversionService.convertKrwToUsdCents(attempt.getTotalWon());
        } catch (IllegalArgumentException | ArithmeticException invalidAmount) {
            throw invalidRequest("PayPal 결제 금액이 허용 범위를 벗어났습니다");
        }
        long providerAmount = conversion.usdCents();
        if (providerAmount <= 0) throw invalidRequest("Payment amount is below the PayPal minimum");
        transactions.execute(status -> {
            PaymentAttempt current = repository.findWithLockByAttemptId(attemptId)
                    .orElseThrow(() -> notFound("No payment attempt: " + attemptId));
            if (!current.hasFxSnapshot()) {
                if (!Objects.equals(current.getTotalWon(), attempt.getTotalWon())) {
                    throw invalidRequest("Payment amount changed while preparing the FX snapshot");
                }
                current.setFxSnapshot(conversion.quote().wonPerUsd(), conversion.quote().source(),
                        conversion.quote().asOfDate(), providerAmount, "USD");
                repository.save(current);
            }
            return null;
        });
    }

    private record PhaseStart(PaymentAttempt attempt, PaymentRequest request,
            PaymentPhase phase, String requestId, UUID claimToken) {}

    private PhaseStart reservePhase(UUID attemptId, PaymentPhase phase, boolean continueCapture) {
        return transactions.execute(status -> {
            PaymentAttempt current = repository.findWithLockByAttemptId(attemptId)
                    .orElseThrow(() -> notFound("No payment attempt: " + attemptId));
            // AUTHORIZED만 아직 캡처를 예약하지 않은 상태다. PENDING과 UNKNOWN은
            // provider에 전달됐을 수 있으므로 계속 복구해야 한다.
            if (phase == PaymentPhase.CAPTURE && current.getState() == PaymentState.AUTHORIZED
                    && current.isCaptureProhibited()) {
                return new PhaseStart(current, null, phase, null, null);
            }
            if (current.getPaymentPhase() != phase || current.getState().isTerminal()
                    || (!continueCapture && phase == PaymentPhase.CAPTURE
                    && current.getState() == PaymentState.AUTHORIZED)
                    || !canExecutePhase(current, phase)) {
                return new PhaseStart(current, null, phase, null, null);
            }
            // DB 시각과 attempt 행 잠금으로 인스턴스 간 호출을 선점한다. provider HTTP는 이 transaction이 끝난 뒤 실행한다.
            Instant databaseNow = repository.databaseNow();
            if (current.getProviderCallClaimToken() != null
                    && current.getProviderCallClaimUntil().isAfter(databaseNow)) {
                return new PhaseStart(current, null, phase, null, null);
            }
            UUID claimToken = UUID.randomUUID();
            current.setProviderCallClaim(claimToken, databaseNow.plus(providerCallClaimTtl));
            switch (phase) {
                case AUTHORIZATION -> {
                    if (current.getState() == PaymentState.NOT_STARTED
                            || current.getState() == PaymentState.AUTHORIZATION_PENDING) {
                        current.setState(PaymentState.AUTHORIZATION_PENDING);
                        // 승인 화면 이탈 시에도 deadline이 남도록 대기 시작 시점에 기록한다.
                        // 구매자가 callback을 보내지 않아도 이 시각 이후 worker가 확정한다.
                        if (current.getApprovalExpiresAt() == null) {
                            current.setApprovalExpiresAt(clock.instant().plus(approvalTtl));
                        }
                    }
                    current.setAuthorizationActive(true);
                }
                case CAPTURE -> {
                    current.setState(PaymentState.CAPTURE_PENDING);
                    current.setAuthorizationActive(true);
                }
                case VOID -> {
                    current.setState(PaymentState.VOID_PENDING);
                    current.setAuthorizationActive(true);
                }
            }
            PaymentRequest request = providerRequest(current, phase);
            String requestId = phaseRequestId(current, phase);
            repository.save(current);
            recovery.resumeAttempt(current.getAttemptId(), recoveryInitialDelay);
            return new PhaseStart(current, request, phase, requestId, claimToken);
        });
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
        return transactions.execute(status -> {
            PaymentAttempt current = repository.findWithLockByAttemptId(start.attempt().getAttemptId())
                    .orElseThrow(() -> notFound("No payment attempt: " + start.attempt().getAttemptId()));
            if (start.claimToken() != null
                    && !Objects.equals(start.claimToken(), current.getProviderCallClaimToken())) {
                return current;
            }
            // claim을 잡지 않은 경로(승인 callback의 order 조회)는 다른 인스턴스가 provider phase를
            // 실행 중일 때만 쓰지 않는다. 만료된 claim은 reservePhase와 같은 기준으로 자유다.
            if (start.claimToken() == null && current.getProviderCallClaimUntil() != null
                    && current.getProviderCallClaimUntil().isAfter(repository.databaseNow())) {
                return current;
            }
            if (current.getState().isTerminal() || current.getPaymentPhase() != start.phase()
                    || !Objects.equals(start.requestId(), phaseRequestId(current, start.phase()))) {
                if (start.claimToken() != null) {
                    current.setProviderCallClaim(null, null);
                    repository.save(current);
                }
                return current;
            }
            if (result != null) applyProviderResult(current, result);
            switch (start.phase()) {
                case AUTHORIZATION -> authorizationResult(current, outcome);
                case CAPTURE -> captureResult(current, outcome);
                case VOID -> voidResult(current, outcome);
            }
            if (start.claimToken() != null) {
                current.setProviderCallClaim(null, null);
            }
            repository.save(current);
            if (current.getState().isTerminal() && !current.isAuthorizationActive()) {
                recovery.markAttemptForApplication(current.getAttemptId());
            }
            return current;
        });
    }

    private static String phaseRequestId(PaymentAttempt attempt, PaymentPhase phase) {
        return switch (phase) {
            case AUTHORIZATION -> attempt.getProviderOrderId() == null
                    ? attempt.getCreateOrderRequestId() : attempt.getAuthorizationRequestId();
            case CAPTURE -> attempt.getCaptureRequestId();
            case VOID -> attempt.getVoidRequestId();
        };
    }
    PaymentAttempt perform(PaymentAttempt attempt, String idempotencyKey) {
        return perform(attempt, idempotencyKey, true);
    }
    PaymentAttempt perform(PaymentAttempt attempt, String idempotencyKey, boolean continueCapture) {
        if (attempt.getPaymentPhase() == PaymentPhase.AUTHORIZATION && attempt.getProviderOrderId() == null) {
            ensureFxSnapshot(attempt.getAttemptId());
        }
        PhaseStart start = reservePhase(attempt.getAttemptId(), attempt.getPaymentPhase(), continueCapture);
        if (start.request() == null) return start.attempt();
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
            if (exception.code() != PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE) throw exception;
            return finalizePhase(start, null, PaymentProviderResponse.Outcome.UNKNOWN);
        }
        PaymentAttempt current = finalizePhase(start, result, result.outcome());
        if (continueCapture && current.getPaymentPhase() == PaymentPhase.CAPTURE
                && current.getState() == PaymentState.AUTHORIZED) {
            return perform(current, idempotencyKey, true);
        }
        return current;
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
            throw invalidRequest("A saved FX snapshot is required for this PayPal operation");
        }
        Long amount = psp.requiresFxSnapshot() ? attempt.getProviderAmountMinor() : attempt.getTotalWon();
        String providerCurrency = psp.requiresFxSnapshot() ? attempt.getProviderCurrency() : psp.providerCurrency();
        if (amount == null || amount <= 0 || providerCurrency == null || providerCurrency.isBlank()) {
            throw invalidRequest("저장된 결제 금액이 없어 결제를 진행할 수 없습니다");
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
                operationId, authorizeId, captureId, voidId, base + returnPath, cancelUrl);
    }

    private static String stableRequestId(PaymentAttempt attempt, String operation) {
        return UUID.nameUUIDFromBytes((attempt.getAttemptId() + ":" + operation)
                .getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static IllegalStateException invalidResult(PaymentPhase phase, PaymentProviderResponse.Outcome result) {
        return new IllegalStateException("Provider result " + result + " is invalid for " + phase);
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

}
