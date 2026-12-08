package com.atlas.application.service.payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.atlas.application.security.PayoutRecipientCipher;
import com.atlas.settlement.dto.response.PayoutResponse;
import com.atlas.settlement.exception.SettlementException;
import com.atlas.settlement.model.PayoutDispatchPlan;
import com.atlas.settlement.model.PayoutDispatchRecord;
import com.atlas.settlement.model.PayoutDispatchState;
import com.atlas.settlement.model.PayoutOperatorActionType;
import com.atlas.settlement.model.SettlementPayoutState;
import com.atlas.settlement.service.PayoutDispatchAgePolicyService;
import com.atlas.settlement.service.PayoutDispatchStore;
import com.atlas.settlement.service.impl.PayoutDispatchAgePolicyServiceImpl;
import com.atlas.settlement.service.PayoutOperatorActionStore;
import com.atlas.settlement.service.SettlementPayoutService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;

class PayoutDispatchApprovalCommitServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-24T03:00:00Z");
    private static final String CIPHERTEXT = "v2:active:opaque-ciphertext";
    private static final String EMAIL = "seller@example.test";
    private static final long AMOUNT_WON = 130_000L;
    private static final String KEY = "key-1";
    private static final String ACTOR = "operator-1";
    private static final String REASON = "manual decision";

    private final SettlementPayoutService payouts = mock(SettlementPayoutService.class);
    private final SellerPayoutProfileService profiles = mock(SellerPayoutProfileService.class);
    private final PayoutRecipientCipher cipher = mock(PayoutRecipientCipher.class);
    private final PayoutDispatchStore dispatches = mock(PayoutDispatchStore.class);
    private final PayoutOperatorActionStore actions = mock(PayoutOperatorActionStore.class);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final PayoutDispatchApprovalCommitService service = new PayoutDispatchApprovalCommitService(
            payouts, profiles, cipher, dispatches, actions,
            new PayoutDispatchAgePolicyServiceImpl(Duration.ofDays(29), Duration.ofDays(60), Duration.ofDays(60)), clock);

    private final UUID payoutId = UUID.randomUUID();
    private final UUID sellerId = UUID.randomUUID();
    private final UUID accountId = UUID.randomUUID();

    @BeforeEach
    void candidateValidationDelegatesToPayoutFacts() {
        when(payouts.requireApprovalCandidate(any(), anyLong(), any())).thenAnswer(invocation -> {
            UUID id = invocation.getArgument(0);
            long expectedAmount = invocation.getArgument(1);
            UUID expectedSeller = invocation.getArgument(2);
            PayoutResponse.SellerPayout payout = payouts.find(id);
            if (payout == null) throw new SettlementException(SettlementException.Code.NOT_FOUND, "Payout not found");
            if (payout.state() != SettlementPayoutState.REQUESTED
                    && payout.state() != SettlementPayoutState.APPROVED) {
                throw new SettlementException(SettlementException.Code.CONFLICT,
                        "Only a requested payout can be approved for provider dispatch");
            }
            if (payout.amountWon() != expectedAmount || !payout.sellerId().equals(expectedSeller)) {
                throw new SettlementException(SettlementException.Code.CONFLICT,
                        "Payout changed while its provider dispatch plan was prepared");
            }
            return payout;
        });

        when(payouts.requireApprovedForReplay(any())).thenAnswer(invocation -> {
            PayoutResponse.SellerPayout payout = payouts.find(invocation.getArgument(0));
            if (payout == null) throw new SettlementException(SettlementException.Code.NOT_FOUND, "Payout not found");
            if (payout.state() != SettlementPayoutState.APPROVED) {
                throw new SettlementException(SettlementException.Code.CONFLICT,
                        "Payout approval is already terminal or in provider reconciliation");
            }
            return payout;
        });

    }

    @Test
    void approveRequestedPayoutApprovesThenEnqueuesThenRecordsAuditActionWithClockInstant() {
        PayoutDispatchPlan plan = plan();
        PayoutResponse.SellerPayout approved = payout(SettlementPayoutState.APPROVED);
        stubApprovable(SettlementPayoutState.REQUESTED, approved, plan);
        when(actions.record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_APPROVED, ACTOR, REASON, NOW)).thenReturn(true);

        PayoutResponse.SellerPayout result = service.approve(payoutId, plan, recipient(3, EMAIL), KEY, ACTOR, REASON);

        assertThat(result).isSameAs(approved);
        InOrder order = inOrder(payouts, dispatches, actions);
        order.verify(payouts).approve(payoutId);
        order.verify(dispatches).enqueue(plan);
        order.verify(actions).record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_APPROVED, ACTOR, REASON, NOW);
    }

    @Test
    void approveAlreadyApprovedPayoutNeverApprovesAgainButStillConvergesOnTheSameDispatch() {
        PayoutDispatchPlan plan = plan();
        PayoutResponse.SellerPayout approved = payout(SettlementPayoutState.APPROVED);
        when(payouts.find(payoutId)).thenReturn(approved);
        when(profiles.requireActiveRecipient(sellerId)).thenReturn(recipient(3, EMAIL));
        when(dispatches.enqueue(plan)).thenReturn(dispatchRecord(PayoutDispatchState.PENDING, plan.requestPayloadSha256()));
        when(cipher.decrypt(CIPHERTEXT)).thenReturn(EMAIL);
        when(actions.record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_APPROVED, ACTOR, REASON, NOW)).thenReturn(true);

        PayoutResponse.SellerPayout result = service.approve(payoutId, plan, recipient(3, EMAIL), KEY, ACTOR, REASON);

        assertThat(result).isSameAs(approved);
        verify(payouts, never()).approve(any());
        verify(dispatches).enqueue(plan);
    }

    @Test
    void approveAcceptsEnqueuedFactsWhoseFxRateDiffersOnlyByScale() {
        PayoutDispatchPlan plan = plan();
        stubApprovable(SettlementPayoutState.REQUESTED, payout(SettlementPayoutState.APPROVED), plan);
        when(actions.record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_APPROVED, ACTOR, REASON, NOW)).thenReturn(true);

        service.approve(payoutId, plan, recipient(3, EMAIL), KEY, ACTOR, REASON);

        verify(actions).record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_APPROVED, ACTOR, REASON, NOW);
    }

    @Test
    void approveRejectsPlanForAnotherPayoutBeforeTouchingAnyStore() {
        PayoutDispatchPlan plan = plan();

        assertThatThrownBy(() -> service.approve(UUID.randomUUID(), plan, recipient(3, EMAIL), KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.INVALID_REQUEST));

        verify(payouts, never()).find(any());
        verify(payouts, never()).approve(any());
        verify(dispatches, never()).enqueue(any());
        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    @ParameterizedTest
    @EnumSource(value = SettlementPayoutState.class, names = {"REQUESTED", "APPROVED"}, mode = EnumSource.Mode.EXCLUDE)
    void approveRejectsPayoutThatIsNeitherRequestedNorApproved(SettlementPayoutState state) {
        PayoutDispatchPlan plan = plan();
        when(payouts.find(payoutId)).thenReturn(payout(state));

        assertThatThrownBy(() -> service.approve(payoutId, plan, recipient(3, EMAIL), KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));

        verify(payouts, never()).approve(any());
        verify(dispatches, never()).enqueue(any());
        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void approveRejectsPlanWhoseAmountDiffersFromThePayoutAmount() {
        PayoutDispatchPlan plan = plan();
        when(payouts.find(payoutId)).thenReturn(payout(SettlementPayoutState.REQUESTED, AMOUNT_WON + 1, sellerId));

        assertThatThrownBy(() -> service.approve(payoutId, plan, recipient(3, EMAIL), KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));

        verify(profiles, never()).requireActiveRecipient(any());
        verify(payouts, never()).approve(any());
        verify(dispatches, never()).enqueue(any());
    }

    @Test
    void approveRejectsExpectedRecipientBelongingToAnotherSeller() {
        PayoutDispatchPlan plan = plan();
        when(payouts.find(payoutId)).thenReturn(payout(SettlementPayoutState.REQUESTED, AMOUNT_WON, UUID.randomUUID()));

        assertThatThrownBy(() -> service.approve(payoutId, plan, recipient(3, EMAIL), KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));

        verify(profiles, never()).requireActiveRecipient(any());
        verify(payouts, never()).approve(any());
        verify(dispatches, never()).enqueue(any());
    }

    @Test
    void approveRejectsWhenSellerProfileVersionChangedSincePlanWasPrepared() {
        PayoutDispatchPlan plan = plan();
        when(payouts.find(payoutId)).thenReturn(payout(SettlementPayoutState.REQUESTED));
        when(profiles.requireActiveRecipient(sellerId)).thenReturn(recipient(4, EMAIL));

        assertThatThrownBy(() -> service.approve(payoutId, plan, recipient(3, EMAIL), KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));

        verify(payouts, never()).approve(any());
        verify(dispatches, never()).enqueue(any());
    }

    @Test
    void approveRejectsWhenVerifiedEmailChangedSincePlanWasPrepared() {
        PayoutDispatchPlan plan = plan();
        when(payouts.find(payoutId)).thenReturn(payout(SettlementPayoutState.REQUESTED));
        when(profiles.requireActiveRecipient(sellerId)).thenReturn(recipient(3, "other@example.test"));

        assertThatThrownBy(() -> service.approve(payoutId, plan, recipient(3, EMAIL), KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));

        verify(payouts, never()).approve(any());
        verify(dispatches, never()).enqueue(any());
    }

    @Test
    void approveRejectsWhenPayoutDoesNotReachApprovedState() {
        PayoutDispatchPlan plan = plan();
        when(payouts.find(payoutId)).thenReturn(payout(SettlementPayoutState.REQUESTED));
        when(profiles.requireActiveRecipient(sellerId)).thenReturn(recipient(3, EMAIL));
        when(payouts.approve(payoutId)).thenReturn(payout(SettlementPayoutState.REQUESTED));

        assertThatThrownBy(() -> service.approve(payoutId, plan, recipient(3, EMAIL), KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));

        verify(dispatches, never()).enqueue(any());
        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void approveRejectsWhenExistingDispatchHasDifferentImmutableFacts() {
        PayoutDispatchPlan plan = plan();
        stubApprovable(SettlementPayoutState.REQUESTED, payout(SettlementPayoutState.APPROVED), plan);
        when(dispatches.enqueue(plan)).thenReturn(dispatchRecord(PayoutDispatchState.PENDING, "b".repeat(64)));

        assertThatThrownBy(() -> service.approve(payoutId, plan, recipient(3, EMAIL), KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));

        verify(cipher, never()).decrypt(anyString());
        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void approveRejectsWhenStoredRecipientCiphertextDecryptsToDifferentEmail() {
        PayoutDispatchPlan plan = plan();
        stubApprovable(SettlementPayoutState.REQUESTED, payout(SettlementPayoutState.APPROVED), plan);
        when(cipher.decrypt(CIPHERTEXT)).thenReturn("stale@example.test");

        assertThatThrownBy(() -> service.approve(payoutId, plan, recipient(3, EMAIL), KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));

        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void approveFailsWhenOperatorIdempotencyKeyWasReusedForDifferentFacts() {
        PayoutDispatchPlan plan = plan();
        stubApprovable(SettlementPayoutState.REQUESTED, payout(SettlementPayoutState.APPROVED), plan);
        when(actions.record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_APPROVED, ACTOR, REASON, NOW)).thenReturn(false);

        assertThatThrownBy(() -> service.approve(payoutId, plan, recipient(3, EMAIL), KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));
    }

    @Test
    void replayReturnsPayoutWithoutRecordingAgainWhenSameApprovalActionAlreadyExists() {
        PayoutResponse.SellerPayout approved = payout(SettlementPayoutState.APPROVED);
        when(payouts.find(payoutId)).thenReturn(approved);
        when(actions.matches(payoutId, KEY, PayoutOperatorActionType.PAYOUT_APPROVED, ACTOR, REASON)).thenReturn(true);

        PayoutResponse.SellerPayout result = service.replay(payoutId, KEY, ACTOR, REASON);

        assertThat(result).isSameAs(approved);
        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
        verify(dispatches, never()).enqueue(any());
        verify(payouts, never()).approve(any());
    }

    @Test
    void replayOfApprovedPayoutRecordsReplayActionWithClockInstant() {
        PayoutResponse.SellerPayout approved = payout(SettlementPayoutState.APPROVED);
        when(payouts.find(payoutId)).thenReturn(approved);
        when(actions.matches(payoutId, KEY, PayoutOperatorActionType.PAYOUT_APPROVED, ACTOR, REASON)).thenReturn(false);
        when(actions.record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_APPROVAL_REPLAYED, ACTOR, REASON, NOW)).thenReturn(true);

        PayoutResponse.SellerPayout result = service.replay(payoutId, KEY, ACTOR, REASON);

        assertThat(result).isSameAs(approved);
        verify(actions).record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_APPROVAL_REPLAYED, ACTOR, REASON, NOW);
        verify(dispatches, never()).enqueue(any());
    }

    @ParameterizedTest
    @EnumSource(value = SettlementPayoutState.class, names = "APPROVED", mode = EnumSource.Mode.EXCLUDE)
    void replayRejectsPayoutThatLeftApprovedStateWithoutMatchingApprovalAction(SettlementPayoutState state) {
        when(payouts.find(payoutId)).thenReturn(payout(state));
        when(actions.matches(payoutId, KEY, PayoutOperatorActionType.PAYOUT_APPROVED, ACTOR, REASON)).thenReturn(false);

        assertThatThrownBy(() -> service.replay(payoutId, KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));

        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void cancelCancelsPayoutBeforeDispatchThenCancelsPendingDispatchThenRecordsAction() {
        PayoutResponse.SellerPayout cancelled = payout(SettlementPayoutState.CANCELLED);
        when(payouts.cancelBeforeDispatch(payoutId, "OPERATOR_CANCELLED")).thenReturn(cancelled);
        when(dispatches.cancelPending(payoutId)).thenReturn(true);
        when(actions.record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_CANCELLED, ACTOR, REASON, NOW)).thenReturn(true);

        PayoutResponse.SellerPayout result = service.cancel(payoutId, KEY, ACTOR, REASON);

        assertThat(result).isSameAs(cancelled);
        InOrder order = inOrder(payouts, dispatches, actions);
        order.verify(payouts).cancelBeforeDispatch(payoutId, "OPERATOR_CANCELLED");
        order.verify(dispatches).cancelPending(payoutId);
        order.verify(actions).record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_CANCELLED, ACTOR, REASON, NOW);
    }

    @Test
    void cancelStopsBeforeTouchingDispatchOrAuditWhenPayoutCannotBeCancelled() {
        SettlementException conflict = new SettlementException(SettlementException.Code.CONFLICT, "already sent");
        when(payouts.cancelBeforeDispatch(payoutId, "OPERATOR_CANCELLED")).thenThrow(conflict);

        assertThatThrownBy(() -> service.cancel(payoutId, KEY, ACTOR, REASON)).isSameAs(conflict);

        verify(dispatches, never()).cancelPending(any());
        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void cancelFailsWhenOperatorIdempotencyKeyWasReusedForDifferentFacts() {
        when(payouts.cancelBeforeDispatch(payoutId, "OPERATOR_CANCELLED"))
                .thenReturn(payout(SettlementPayoutState.CANCELLED));
        when(actions.record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_CANCELLED, ACTOR, REASON, NOW)).thenReturn(false);

        assertThatThrownBy(() -> service.cancel(payoutId, KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));
    }

    @Test
    void requeueNeedsReviewRequeuesDispatchAndRecordsActionWhenNoActionWasRecordedYet() {
        PayoutResponse.SellerPayout review = payout(SettlementPayoutState.NEEDS_REVIEW);
        when(payouts.find(payoutId)).thenReturn(review);
        when(dispatches.find(payoutId)).thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.NEEDS_REVIEW, sha())));
        when(actions.matches(payoutId, KEY, PayoutOperatorActionType.PAYOUT_REQUEUED, ACTOR, REASON)).thenReturn(false);
        when(dispatches.requeueNeedsReview(payoutId)).thenReturn(true);
        when(actions.record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_REQUEUED, ACTOR, REASON, NOW)).thenReturn(true);

        PayoutResponse.SellerPayout result = service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON);

        assertThat(result).isSameAs(review);
        InOrder order = inOrder(dispatches, actions);
        order.verify(dispatches).requeueNeedsReview(payoutId);
        order.verify(actions).record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_REQUEUED, ACTOR, REASON, NOW);
    }

    @Test
    void requeueNeedsReviewIsIdempotentWhenSameRequeueActionAlreadyRecorded() {
        PayoutResponse.SellerPayout review = payout(SettlementPayoutState.NEEDS_REVIEW);
        when(payouts.find(payoutId)).thenReturn(review);
        when(dispatches.find(payoutId)).thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.NEEDS_REVIEW, sha())));
        when(actions.matches(payoutId, KEY, PayoutOperatorActionType.PAYOUT_REQUEUED, ACTOR, REASON)).thenReturn(true);

        PayoutResponse.SellerPayout result = service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON);

        assertThat(result).isSameAs(review);
        verify(dispatches, never()).requeueNeedsReview(any());
        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    /**
     * PayPal에 넘긴 적 없는 지급의 나이는 승인 때 고정한 환율 스냅샷의 나이다. max-hold-age(60일)를 넘긴 지급을 다시 넣으면
     * 낡은 스냅샷으로 송금하게 되므로 거절하고, 운영자를 NOT_PAID 종료와 새 지급 요청으로 안내한다(ADR-0030, ADR-0118 결정 7).
     */
    @Test
    void requeueNeedsReviewRefusesUnsentDispatchWhoseFxSnapshotIsPastTheHoldAgeLimit() {
        when(payouts.find(payoutId)).thenReturn(payout(SettlementPayoutState.NEEDS_REVIEW));
        when(dispatches.find(payoutId)).thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.NEEDS_REVIEW, sha(),
                NOW.minus(Duration.ofDays(61)), null, null)));

        assertThatThrownBy(() -> service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class, e -> {
                    assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT);
                    assertThat(e.getMessage()).contains("FX snapshot", "NOT_PAID", "new payout");
                });

        verify(dispatches, never()).requeueNeedsReview(any());
        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    /** 넘기기 전 지급은 29일 창이 아니라 60일 한도 안이면 requeue된다(PayPal이 본 적 없음). */
    @Test
    void requeueNeedsReviewRequeuesUnsentDispatchPastTheSenderBatchWindowButWithinTheHoldAgeLimit() {
        PayoutResponse.SellerPayout review = payout(SettlementPayoutState.NEEDS_REVIEW);
        when(payouts.find(payoutId)).thenReturn(review);
        when(dispatches.find(payoutId)).thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.NEEDS_REVIEW, sha(),
                NOW.minus(Duration.ofDays(40)), null, null)));
        when(dispatches.requeueNeedsReview(payoutId)).thenReturn(true);
        when(actions.record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_REQUEUED, ACTOR, REASON, NOW)).thenReturn(true);

        assertThat(service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON)).isSameAs(review);

        verify(dispatches).requeueNeedsReview(payoutId);
        verify(actions).record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_REQUEUED, ACTOR, REASON, NOW);
    }

    /**
     * PayPal이 봤을 수 있는 지급(생성 요청 직전 시각이 있거나 배치가 있음)은 sender_batch_id 창의 나이를 지키므로, 한도에
     * 닿았으면 requeue가 곧바로 검토로 돌아갈 뿐이라 거절한다. 감사 행도 남기지 않는다.
     */
    @ParameterizedTest
    @CsvSource({
            "29, false",
            "60, true"})
    void requeueNeedsReviewRefusesAgeExpiredDispatchThatMayHaveReachedPayPal(long ageDays, boolean hasBatch) {
        when(payouts.find(payoutId)).thenReturn(payout(SettlementPayoutState.NEEDS_REVIEW));
        when(dispatches.find(payoutId)).thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.NEEDS_REVIEW, sha(),
                NOW.minus(Duration.ofDays(ageDays)), hasBatch ? "PAYOUT-BATCH-1" : null, NOW.minus(Duration.ofDays(1)))));

        assertThatThrownBy(() -> service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class, e -> {
                    assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT);
                    assertThat(e.getMessage()).contains("may have reached PayPal", "resolve-provider-review");
                });

        verify(dispatches, never()).requeueNeedsReview(any());
        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    /** 넘겼을 수 있어도 한도 전이면 지금처럼 requeue된다(시도 한도로 검토에 간 UNKNOWN 지급). */
    @Test
    void requeueNeedsReviewStillRequeuesDispatchThatMayHaveReachedPayPalWithinItsAgeLimit() {
        when(payouts.find(payoutId)).thenReturn(payout(SettlementPayoutState.NEEDS_REVIEW));
        when(dispatches.find(payoutId)).thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.NEEDS_REVIEW, sha(),
                NOW.minus(Duration.ofDays(28)), null, NOW.minus(Duration.ofDays(28)))));
        when(dispatches.requeueNeedsReview(payoutId)).thenReturn(true);
        when(actions.record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_REQUEUED, ACTOR, REASON, NOW)).thenReturn(true);

        service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON);

        verify(dispatches).requeueNeedsReview(payoutId);
    }

    @Test
    void requeueNeedsReviewRejectsWhenDispatchHasNoRecord() {
        when(payouts.find(payoutId)).thenReturn(payout(SettlementPayoutState.NEEDS_REVIEW));
        when(dispatches.find(payoutId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));

        verify(dispatches, never()).requeueNeedsReview(any());
        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    @ParameterizedTest
    @EnumSource(value = SettlementPayoutState.class, names = "NEEDS_REVIEW", mode = EnumSource.Mode.EXCLUDE)
    void requeueNeedsReviewRejectsDispatchInReviewWhenPayoutIsNotInReviewState(SettlementPayoutState state) {
        when(payouts.find(payoutId)).thenReturn(payout(state));
        when(dispatches.find(payoutId)).thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.NEEDS_REVIEW, sha())));
        when(actions.matches(payoutId, KEY, PayoutOperatorActionType.PAYOUT_REQUEUED, ACTOR, REASON)).thenReturn(false);

        assertThatThrownBy(() -> service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));

        verify(dispatches, never()).requeueNeedsReview(any());
        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void requeueNeedsReviewReturnsPayoutWhenConcurrentRequeueMovedDispatchBackToPendingWithSameAction() {
        PayoutResponse.SellerPayout review = payout(SettlementPayoutState.NEEDS_REVIEW);
        when(payouts.find(payoutId)).thenReturn(review);
        when(dispatches.find(payoutId)).thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.NEEDS_REVIEW, sha())))
                .thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.PENDING, sha())));
        when(actions.matches(payoutId, KEY, PayoutOperatorActionType.PAYOUT_REQUEUED, ACTOR, REASON)).thenReturn(false, true);
        when(dispatches.requeueNeedsReview(payoutId)).thenReturn(false);

        PayoutResponse.SellerPayout result = service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON);

        assertThat(result).isSameAs(review);
        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void requeueNeedsReviewRejectsWhenRequeueLostRaceAndDispatchIsNoLongerWaiting() {
        when(payouts.find(payoutId)).thenReturn(payout(SettlementPayoutState.NEEDS_REVIEW));
        when(dispatches.find(payoutId)).thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.NEEDS_REVIEW, sha())))
                .thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.COMPLETED, sha())));
        when(actions.matches(payoutId, KEY, PayoutOperatorActionType.PAYOUT_REQUEUED, ACTOR, REASON)).thenReturn(false);
        when(dispatches.requeueNeedsReview(payoutId)).thenReturn(false);

        assertThatThrownBy(() -> service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));

        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void requeueNeedsReviewRejectsWhenRequeueLostRaceAndDispatchIsPendingWithoutMatchingAction() {
        when(payouts.find(payoutId)).thenReturn(payout(SettlementPayoutState.NEEDS_REVIEW));
        when(dispatches.find(payoutId)).thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.NEEDS_REVIEW, sha())))
                .thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.PENDING, sha())));
        when(actions.matches(payoutId, KEY, PayoutOperatorActionType.PAYOUT_REQUEUED, ACTOR, REASON)).thenReturn(false);
        when(dispatches.requeueNeedsReview(payoutId)).thenReturn(false);

        assertThatThrownBy(() -> service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));
    }

    @Test
    void requeueNeedsReviewRejectsWhenDispatchDisappearedDuringRequeue() {
        when(payouts.find(payoutId)).thenReturn(payout(SettlementPayoutState.NEEDS_REVIEW));
        when(dispatches.find(payoutId)).thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.NEEDS_REVIEW, sha())))
                .thenReturn(Optional.empty());
        when(actions.matches(payoutId, KEY, PayoutOperatorActionType.PAYOUT_REQUEUED, ACTOR, REASON)).thenReturn(false);
        when(dispatches.requeueNeedsReview(payoutId)).thenReturn(false);

        assertThatThrownBy(() -> service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));
    }

    @ParameterizedTest
    @EnumSource(value = SettlementPayoutState.class, names = {"APPROVED", "NEEDS_REVIEW"})
    void requeueNeedsReviewReturnsPayoutForAlreadyWaitingDispatchWhenSameActionWasRecorded(
            SettlementPayoutState state) {
        PayoutResponse.SellerPayout payout = payout(state);
        when(payouts.find(payoutId)).thenReturn(payout);
        when(dispatches.find(payoutId)).thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.WAITING_PROVIDER, sha())));
        when(actions.matches(payoutId, KEY, PayoutOperatorActionType.PAYOUT_REQUEUED, ACTOR, REASON)).thenReturn(true);

        PayoutResponse.SellerPayout result = service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON);

        assertThat(result).isSameAs(payout);
        verify(dispatches, never()).requeueNeedsReview(any());
    }

    @Test
    void requeueNeedsReviewRejectsPendingDispatchWhenNoRequeueActionWasRecorded() {
        when(payouts.find(payoutId)).thenReturn(payout(SettlementPayoutState.APPROVED));
        when(dispatches.find(payoutId)).thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.PENDING, sha())));
        when(actions.matches(payoutId, KEY, PayoutOperatorActionType.PAYOUT_REQUEUED, ACTOR, REASON)).thenReturn(false);

        assertThatThrownBy(() -> service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));

        verify(dispatches, never()).requeueNeedsReview(any());
        verify(actions, never()).record(any(), anyString(), any(), anyString(), anyString(), any());
    }

    @Test
    void requeueNeedsReviewRejectsDispatchInTerminalStatus() {
        when(payouts.find(payoutId)).thenReturn(payout(SettlementPayoutState.CONFIRMED));
        when(dispatches.find(payoutId)).thenReturn(Optional.of(dispatchRecord(PayoutDispatchState.COMPLETED, sha())));
        when(actions.matches(payoutId, KEY, PayoutOperatorActionType.PAYOUT_REQUEUED, ACTOR, REASON)).thenReturn(false);

        assertThatThrownBy(() -> service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON))
                .isInstanceOfSatisfying(SettlementException.class,
                        e -> assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT));

        verify(dispatches, never()).requeueNeedsReview(any());
    }

    private void stubApprovable(SettlementPayoutState currentState, PayoutResponse.SellerPayout approved,
            PayoutDispatchPlan plan) {
        when(payouts.find(payoutId)).thenReturn(payout(currentState));
        when(profiles.requireActiveRecipient(sellerId)).thenReturn(recipient(3, EMAIL));
        when(payouts.approve(payoutId)).thenReturn(approved);
        when(dispatches.enqueue(plan)).thenReturn(dispatchRecord(PayoutDispatchState.PENDING, plan.requestPayloadSha256()));
        when(cipher.decrypt(CIPHERTEXT)).thenReturn(EMAIL);
    }

    private PayoutResponse.SellerPayout payout(SettlementPayoutState state) {
        return payout(state, AMOUNT_WON, sellerId);
    }

    private PayoutResponse.SellerPayout payout(SettlementPayoutState state, long amountWon, UUID owner) {
        Instant requestedAt = Instant.parse("2026-11-22T00:00:00Z");
        return new PayoutResponse.SellerPayout(payoutId, owner, requestedAt, requestedAt.plusSeconds(60), amountWon, 0,
                state, requestedAt, null, null, null);
    }

    private SellerPayoutProfileService.ActiveRecipient recipient(int profileVersion, String email) {
        return new SellerPayoutProfileService.ActiveRecipient(sellerId, accountId, profileVersion, "US", "USD",
                email);
    }

    private String sha() {
        return "a".repeat(64);
    }

    private PayoutDispatchPlan plan() {
        return new PayoutDispatchPlan(payoutId, 3, CIPHERTEXT, "US", AMOUNT_WON, 9_500L,
                new BigDecimal("1368.4210"), "BOK_ECOS", LocalDate.parse("2026-11-21"), AMOUNT_WON + 10, 10,
                "batch-1", "item-1", "request-1", sha());
    }

    private PayoutDispatchRecord dispatchRecord(PayoutDispatchState status, String payloadSha256) {
        return dispatchRecord(status, payloadSha256, NOW, null, null);
    }

    private PayoutDispatchRecord dispatchRecord(PayoutDispatchState status, String payloadSha256,
            Instant firstEnqueuedAt, String providerBatchId, Instant providerHandoffAt) {
        return new PayoutDispatchRecord(payoutId, 3, CIPHERTEXT, "US", "USD", AMOUNT_WON, 9_500L,
                new BigDecimal("1368.421000"), "BOK_ECOS", LocalDate.parse("2026-11-21"), AMOUNT_WON + 10, 10,
                null, null, null, "batch-1", "item-1", "request-1", payloadSha256,
                providerBatchId, null, null, null, status, NOW, firstEnqueuedAt, 0, null, null, null, null,
                providerHandoffAt);
    }

    @Test
    void approveStopsAtSettlementCandidateConflictBeforeProfileLookup() {
        PayoutDispatchPlan plan = plan();
        doThrow(new SettlementException(SettlementException.Code.CONFLICT,
                        "Payout changed while its provider dispatch plan was prepared"))
                .when(payouts).requireApprovalCandidate(payoutId, AMOUNT_WON, sellerId);

        assertThatThrownBy(() -> service.approve(payoutId, plan, recipient(3, EMAIL), KEY, ACTOR, REASON))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("Payout changed");
        verifyNoInteractions(profiles);
        verify(dispatches, never()).enqueue(any());
    }

    @Test
    void replayDoesNotAskSettlementForApprovalCandidate() {
        PayoutResponse.SellerPayout approved = payout(SettlementPayoutState.APPROVED);
        when(payouts.find(payoutId)).thenReturn(approved);
        when(actions.matches(payoutId, KEY, PayoutOperatorActionType.PAYOUT_APPROVED, ACTOR, REASON)).thenReturn(true);

        assertThat(service.replay(payoutId, KEY, ACTOR, REASON)).isSameAs(approved);
        verify(payouts, never()).requireApprovalCandidate(any(), anyLong(), any());
    }

    @Test
    void cancelDoesNotAskSettlementForApprovalCandidate() {
        PayoutResponse.SellerPayout cancelled = payout(SettlementPayoutState.CANCELLED);
        when(payouts.cancelBeforeDispatch(payoutId, "OPERATOR_CANCELLED")).thenReturn(cancelled);
        when(actions.record(payoutId, KEY, PayoutOperatorActionType.PAYOUT_CANCELLED, ACTOR, REASON, NOW))
                .thenReturn(true);

        assertThat(service.cancel(payoutId, KEY, ACTOR, REASON)).isSameAs(cancelled);
        verify(payouts, never()).requireApprovalCandidate(any(), anyLong(), any());
    }

    @Test
    void requeueDoesNotAskSettlementForApprovalCandidateBeforeDispatchLookup() {
        when(dispatches.find(payoutId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.requeueNeedsReview(payoutId, KEY, ACTOR, REASON))
                .isInstanceOf(SettlementException.class)
                .hasMessageContaining("no provider dispatch record");
        verify(payouts, never()).requireApprovalCandidate(any(), anyLong(), any());
    }


}