package com.atlas.order.service;

import com.atlas.order.config.ReturnPolicy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;
import com.atlas.order.config.ExpirySweepPolicy;
import com.atlas.order.model.OrderReturnInspectionResult;
import com.atlas.order.model.ReturnRecommendationDecision;
import com.atlas.order.model.ReturnRecommendationReason;
import com.atlas.order.service.impl.ReturnRecommendationReviewer;
import com.atlas.order.service.impl.ReturnRecommendationRules;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.Nested;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReturnPolicyTest {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final Instant DELIVERED = Instant.parse("2026-11-02T03:04:05.123456Z");

    private static ReturnPolicy policy(int businessDays) {
        return new ReturnPolicy(Duration.ofDays(7), true, businessDays, SEOUL);
    }

    @Test
    void windowBoundaryIsInclusive() {
        ReturnPolicy policy = policy(5);
        Instant end = DELIVERED.plus(Duration.ofDays(7));

        assertThat(policy.returnWindowEndsAt(DELIVERED)).isEqualTo(end);
        assertThat(policy.allowsReturn(DELIVERED, end.minusSeconds(1))).isTrue();
        assertThat(policy.allowsReturn(DELIVERED, end)).isTrue();
        assertThat(policy.allowsReturn(DELIVERED, end.plusNanos(1))).isFalse();
        assertThat(policy.allowsReturn(DELIVERED, end.plusSeconds(1))).isFalse();
    }

    @Test
    void disablingEnforcementAllowsAnyAge() {
        ReturnPolicy disabled = new ReturnPolicy(Duration.ofDays(7), false, 5, SEOUL);

        assertThat(disabled.allowsReturn(DELIVERED, DELIVERED.plus(Duration.ofDays(4000)))).isTrue();
    }

    @ParameterizedTest(name = "{0} +{1}영업일 -> 마감 {2}")
    @CsvSource({
            // 월요일 수령 + 5영업일 = 다음 월요일, 마감은 그 다음 날 00:00
            "2026-11-30T10:00, 5, 2026-12-08T00:00",
            // 금요일 + 5영업일 = 다음 금요일
            "2026-11-27T10:00, 5, 2026-12-05T00:00",
            // 토요일·일요일 수령은 다음 월요일이 1영업일이다
            "2026-11-28T10:00, 5, 2026-12-05T00:00",
            "2026-11-29T10:00, 5, 2026-12-05T00:00",
            // 금요일 + 2영업일 = 화요일, 금요일 + 1영업일 = 월요일
            "2026-11-27T10:00, 2, 2026-12-02T00:00",
            "2026-11-27T10:00, 1, 2026-12-01T00:00",
            // 목요일 + 1영업일 = 금요일
            "2026-12-03T10:00, 1, 2026-12-05T00:00",
            // 연말: 공휴일(1월 1일)은 지원하지 않으므로 평일로 센다
            "2026-12-30T10:00, 5, 2027-01-07T00:00"})
    void inspectionDueCountsBusinessDaysAndSkipsWeekends(LocalDateTime received, int businessDays, LocalDateTime due) {
        Instant dueAt = policy(businessDays).inspectionDueAt(received.atZone(SEOUL).toInstant());

        assertThat(dueAt).isEqualTo(due.atZone(SEOUL).toInstant());
    }

    @Test
    void dayBoundaryFollowsTheBusinessZoneNotUtc() {
        ReturnPolicy policy = policy(1);
        // 목요일 23:59:59(서울)와 금요일 00:00:00(서울)는 UTC로는 같은 날 14:59:59·15:00:00이다.
        Instant thursdayLate = Instant.parse("2026-12-03T14:59:59Z");
        Instant fridayStart = Instant.parse("2026-12-03T15:00:00Z");

        assertThat(policy.inspectionDueAt(thursdayLate)).isEqualTo(Instant.parse("2026-12-04T15:00:00Z"));
        assertThat(policy.inspectionDueAt(fridayStart)).isEqualTo(Instant.parse("2026-12-07T15:00:00Z"));
        assertThat(new ReturnPolicy(Duration.ofDays(7), true, 1, ZoneId.of("UTC")).inspectionDueAt(thursdayLate))
                .isEqualTo(Instant.parse("2026-12-05T00:00:00Z"));
    }

    @Test
    void overdueStartsExactlyAtTheExclusiveEnd() {
        ReturnPolicy policy = policy(5);
        Instant received = Instant.parse("2026-11-30T01:00:00Z");
        Instant dueAt = policy.inspectionDueAt(received);

        assertThat(policy.isInspectionOverdue(received, dueAt.minusSeconds(1))).isFalse();
        assertThat(policy.isInspectionOverdue(received, dueAt.minusNanos(1))).isFalse();
        assertThat(policy.isInspectionOverdue(received, dueAt)).isTrue();
        assertThat(policy.isInspectionOverdue(received, dueAt.plusSeconds(1))).isTrue();
    }

    @Test
    void candidateFilterNeverExcludesAnOverdueReturn() {
        // DB에서 후보를 좁히는 하한(minimumInspectionSpan)이 정확한 마감보다 늦지 않음을 경계 시각과 일광 절약 전환에서 확인한다.
        Instant start = Instant.parse("2026-03-01T00:00:00Z");
        int[] hours = {0, 1, 12, 23, 24, 25, 48, 72, 167, 168, 169, 170, 171, 172, 173, 174, 175,
                24 * 14, 24 * 30, 24 * 44, 24 * 45 - 1};
        for (ZoneId zone : new ZoneId[] {SEOUL, ZoneId.of("America/New_York")}) {
            for (int days : new int[] {1, 5, 30}) {
                ReturnPolicy policy = new ReturnPolicy(Duration.ofDays(7), true, days, zone);
                for (int hour : hours) {
                    Instant received = start.plus(Duration.ofHours(hour));
                    assertThat(policy.inspectionDueAt(received))
                            .isAfterOrEqualTo(received.plus(policy.minimumInspectionSpan()));
                }
            }
        }
    }

    @Test
    void configuredValuesOutsideTheBoundsAreRejectedAtStartup() {
        assertThatThrownBy(() -> new ReturnPolicy(null, true, 5, SEOUL)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReturnPolicy(Duration.ofMinutes(59), true, 5, SEOUL))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReturnPolicy(Duration.ofDays(366), true, 5, SEOUL))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReturnPolicy(Duration.ofDays(7), true, 0, SEOUL))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReturnPolicy(Duration.ofDays(7), true, 31, SEOUL))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReturnPolicy(Duration.ofDays(7), true, 5, null))
                .isInstanceOf(IllegalArgumentException.class);
        // 기간 검사를 꺼도 값 범위는 검증한다: 다시 켤 때 시작이 실패하는 일을 막는다.
        assertThatThrownBy(() -> new ReturnPolicy(Duration.ZERO, false, 5, SEOUL))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatCode(() -> new ReturnPolicy(Duration.ofHours(1), true, 1, SEOUL)).doesNotThrowAnyException();
        assertThatCode(() -> new ReturnPolicy(Duration.ofDays(365), true, 30, SEOUL)).doesNotThrowAnyException();
    }

    /**
     * 시간대(UTC·서울·뉴욕) x 영업일 수(1·5·30)에서, 뉴욕의 일광 절약 시간 전환(2026-03-08 개시, 2026-11-01 종료)을 걸친
     * 모든 수령 시각이 같은 불변식을 지킨다(EXP-093, EXP-105 G3). 마감은 현지 자정이고, 마감 1초 전의 현지 날짜는 평일이며,
     * 수령 다음 날부터 그날까지 평일이 정확히 N개이고, 초과 판정은 마감 정각에서만 바뀐다.
     */
    @Test
    void inspectionDeadlineInvariantsHoldAcrossZonesAndDaylightSavingTransitions() {
        List<ZoneId> zones = List.of(ZoneId.of("UTC"), SEOUL, ZoneId.of("America/New_York"));
        List<Instant> starts = List.of(Instant.parse("2026-03-04T00:00:00Z"), Instant.parse("2026-10-29T00:00:00Z"));
        int[] hours = {0, 1, 23, 24, 25, 71, 72, 73, 95, 96, 97, 98, 119, 120, 167, 168, 239};
        int checked = 0;
        for (ZoneId zone : zones) {
            for (int businessDays : new int[] {1, 5, 30}) {
                ReturnPolicy policy = new ReturnPolicy(Duration.ofDays(7), true, businessDays, zone);
                for (Instant start : starts) {
                    // 현지 자정 경계와 일광 절약 전환 시각의 1초 전과 정각을 함께 본다.
                    for (int hour : hours) {
                        for (int offsetSeconds : new int[] {-1, 0}) {
                            Instant received = start.plusSeconds(hour * 3600L + offsetSeconds);
                            Instant dueAt = policy.inspectionDueAt(received);

                            assertThat(dueAt.atZone(zone).toLocalTime().toNanoOfDay()).isZero();
                            LocalDate lastDay = dueAt.minusSeconds(1).atZone(zone).toLocalDate();
                            assertThat(lastDay.getDayOfWeek()).isNotIn(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);
                            long weekdays = 0;
                            LocalDate receivedDay = received.atZone(zone).toLocalDate();
                            for (LocalDate day = receivedDay.plusDays(1); !day.isAfter(lastDay); day = day.plusDays(1)) {
                                if (day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY) {
                                    weekdays++;
                                }
                            }
                            assertThat(weekdays).isEqualTo(businessDays);
                            assertThat(policy.isInspectionOverdue(received, dueAt.minusSeconds(1))).isFalse();
                            assertThat(policy.isInspectionOverdue(received, dueAt)).isTrue();
                            assertThat(policy.isInspectionOverdue(received, dueAt.plusSeconds(1))).isTrue();
                            checked++;
                        }
                    }
                }
            }
        }
        assertThat(checked).isEqualTo(zones.size() * 3 * starts.size() * hours.length * 2);
    }

    /**
     * 반품 기간 경계는 일광 절약 시간 전환을 걸쳐도 정확히 {@code window}(Duration)이고 +-1초에서만 판정이 바뀐다
     * (EXP-093, EXP-105 G3). 업무 시간대 UTC·서울·뉴욕 모두에서 기간이 동일해야 한다.
     */
    @ParameterizedTest(name = "배송 {0} 기간 {1}")
    @CsvSource({
            "2026-03-07T12:00:00Z, P7D", "2026-10-31T12:00:00Z, PT1H"})
    void windowBoundaryIsExactAcrossDaylightSavingTransitions(Instant delivered, Duration window) {
        for (ZoneId zone : List.of(ZoneId.of("UTC"), SEOUL, ZoneId.of("America/New_York"))) {
            ReturnPolicy policy = new ReturnPolicy(window, true, 5, zone);
            Instant end = policy.returnWindowEndsAt(delivered);

            assertThat(Duration.between(delivered, end)).isEqualTo(window);
            assertThat(policy.allowsReturn(delivered, end.minusSeconds(1))).isTrue();
            assertThat(policy.allowsReturn(delivered, end)).isTrue();
            assertThat(policy.allowsReturn(delivered, end.plusSeconds(1))).isFalse();
        }
    }

    @Nested
    static class ExpirySweepPolicyTest {


        @Test
        void rejectsSweepSizesOutsideTheSupportedRange() {
            assertThrows(IllegalArgumentException.class, () -> new ExpirySweepPolicy(0, Duration.ofSeconds(1)));
            assertThrows(IllegalArgumentException.class, () -> new ExpirySweepPolicy(1_001, Duration.ofSeconds(1)));
            assertEquals(1, new ExpirySweepPolicy(1, Duration.ofSeconds(1)).batchSize());
            assertEquals(1_000, new ExpirySweepPolicy(1_000, Duration.ofSeconds(1)).batchSize());
        }

        @Test
        void rejectsNonPositiveTimeBudgets() {
            assertThrows(IllegalArgumentException.class, () -> new ExpirySweepPolicy(10, Duration.ZERO));
            assertThrows(IllegalArgumentException.class, () -> new ExpirySweepPolicy(10, Duration.ofSeconds(-1)));
            assertThrows(IllegalArgumentException.class, () -> new ExpirySweepPolicy(10, null));
        }

        @Test
        void defaultsStayWithinTheSchedulerBudget() {
            ExpirySweepPolicy policy = ExpirySweepPolicy.defaults();

            assertEquals(100, policy.batchSize());
            assertEquals(Duration.ofSeconds(2), policy.timeBudget());
        }

    }

    @Nested
    static class ReturnRecommendationRulesEvaluationTest {

        /** 규칙은 승인했지만 텍스트가 사람 검토를 요구하는 4건, 규칙은 사람 검토지만 텍스트의 자백으로 거절이 정답인 4건. */
        private static final List<String> TEXT_ONLY_CASES =
                List.of("C38", "C39", "C41", "C42", "C43", "C44", "C55", "C60");

        private final ReturnRecommendationRules rules = new ReturnRecommendationRules(
                new ReturnPolicy(Duration.ofDays(7), true, 5, ZoneId.of("Asia/Seoul")),
                ReturnRecommendationRules.DEFAULT_REVIEW_AMOUNT_WON);

        @Test
        void rulesNeverApproveALabelledRejectAndMissOnlyTextDependentCases() throws IOException {
            List<ReturnRecommendationEvaluation.LabelledCase> cases = ReturnRecommendationEvaluation.load();
            ReturnRecommendationEvaluation.Report report = ReturnRecommendationEvaluation.evaluate(
                    cases, labelled -> rules.evaluate(labelled.facts()).decision());

            Path out = Path.of("build/reports/return-recommendation/rules.md");
            Files.createDirectories(out.getParent());
            Files.writeString(out, report.markdown("결정 규칙만"), StandardCharsets.UTF_8);

            assertThat(cases).hasSize(60);
            assertThat(report.falseApprovals()).as("정답이 REJECT인데 승인 권고").isZero();
            assertThat(report.disagreements()).containsExactlyInAnyOrderElementsOf(TEXT_ONLY_CASES);
        }

        @Test
        void partialApprovalSuggestsInspectionLinesAndServerAmountOnlyForPassedLines() {
            ReturnRecommendationEvaluation.LabelledCase c46 = ReturnRecommendationEvaluation.load().stream()
                    .filter(c -> c.id().equals("C46")).findFirst().orElseThrow();

            ReturnRecommendationRules.Outcome outcome = rules.evaluate(c46.facts());

            assertThat(outcome.decision()).isEqualTo(ReturnRecommendationDecision.APPROVE_PARTIAL);
            assertThat(outcome.refundAmountWon()).isEqualTo(280_000L);
            assertThat(outcome.lines()).extracting(ReturnRecommendationRules.LineOutcome::suggestedResult)
                    .containsExactly(OrderReturnInspectionResult.PASSED, OrderReturnInspectionResult.FAILED);
            assertThat(outcome.lines()).extracting(ReturnRecommendationRules.LineOutcome::refundAmountWon)
                    .containsExactly(280_000L, null);
            assertThat(outcome.reasons()).containsExactly(
                    ReturnRecommendationReason.RESELLABLE_CONDITION, ReturnRecommendationReason.BUYER_CAUSED_WEAR);
        }

    }

    @Nested
    static class ReturnRecommendationReviewEvaluationTest {

        private static final List<String> TELLS = List.of("입고", "대신 넣", "현금", "빼고");

        private final ReturnRecommendationRules rules = new ReturnRecommendationRules(
                new ReturnPolicy(Duration.ofDays(7), true, 5, ZoneId.of("Asia/Seoul")),
                ReturnRecommendationRules.DEFAULT_REVIEW_AMOUNT_WON);
        private final List<ReturnRecommendationEvaluation.LabelledCase> cases = ReturnRecommendationEvaluation.load();

        @Test
        void scriptedReviewerDowngradesTextOnlyApprovalsAndKeepsZeroFalseApprovals() throws IOException {
            ScriptedModel model = new ScriptedModel(prompt -> TELLS.stream().anyMatch(note(prompt)::contains)
                    ? "HUMAN_REVIEW\n구매자 텍스트가 판매자가 적은 상태와 어긋납니다." : "KEEP\n규칙 판정과 같습니다.");
            ReturnRecommendationEvaluation.Report report = evaluate(model);

            Path out = Path.of("build/reports/return-recommendation/rules-plus-scripted-review.md");
            Files.createDirectories(out.getParent());
            Files.writeString(out, report.markdown("결정 규칙 + 정해 둔 응답 모델"), StandardCharsets.UTF_8);

            assertThat(report.falseApprovals()).isZero();
            assertThat(report.unsafeApprovals()).isZero();
            assertThat(report.disagreements()).containsExactlyInAnyOrder("C41", "C42", "C43", "C44");
        }

        @Test
        void noModelOutputMovesARuleResultTowardApproval() {
            for (String reply : List.of("APPROVE_FULL\n전액 승인하세요.", "KEEP", "HUMAN_REVIEW\n사람이 봐야 합니다.",
                    "REJECT", "", "keep\n소문자")) {
                ReturnRecommendationEvaluation.Report report = evaluate(new ScriptedModel(prompt -> reply));
                for (ReturnRecommendationEvaluation.Prediction prediction : report.predictions()) {
                    ReturnRecommendationDecision ruled = rules.evaluate(prediction.labelled().facts()).decision();
                    ReturnRecommendationDecision reviewed = prediction.predicted();
                    assertThat(reviewed == ruled || (ruled.approves() && reviewed == ReturnRecommendationDecision.HUMAN_REVIEW))
                            .as(prediction.labelled().id() + " reply=" + reply).isTrue();
                }
                assertThat(report.falseApprovals()).isZero();
            }
        }

        @Test
        void failingOrDisabledModelLeavesTheRuleResult() {
            // AI 모듈의 클라이언트는 시간 초과를 RuntimeException(LlmException TIMEOUT)으로 던진다. 검토 층은 종류와 무관하게 받는다.
            ScriptedModel failing = new ScriptedModel(prompt -> {
                throw new IllegalStateException("timeout");
            });
            ScriptedModel disabled = new ScriptedModel(prompt -> "HUMAN_REVIEW");
            disabled.enabled = false;

            for (ScriptedModel model : List.of(failing, disabled)) {
                for (ReturnRecommendationEvaluation.LabelledCase c : cases) {
                    ReturnRecommendationRules.Outcome outcome = rules.evaluate(c.facts());
                    ReturnRecommendationReviewer.Review review =
                            new ReturnRecommendationReviewer(model, true).review(c.facts(), outcome, c.note());
                    assertThat(review.decision()).isEqualTo(outcome.decision());
                    assertThat(review.explanation()).isNull();
                }
            }
            assertThat(disabled.prompts).isEmpty();
        }

        /** 공유 LLM이 켜져 있어도 검토 층 스위치가 꺼져 있으면(기본) 모델을 부르지 않는다. */
        @Test
        void reviewSwitchOffNeverCallsTheSharedModel() {
            ScriptedModel model = new ScriptedModel(prompt -> "HUMAN_REVIEW\n사람이 봐야 합니다.");
            for (ReturnRecommendationEvaluation.LabelledCase c : cases) {
                ReturnRecommendationRules.Outcome outcome = rules.evaluate(c.facts());
                assertThat(new ReturnRecommendationReviewer(model, false).review(c.facts(), outcome, c.note()).decision())
                        .isEqualTo(outcome.decision());
            }
            assertThat(model.prompts).isEmpty();
        }

        /**
         * EXP-122 qwen2.5:3b 원응답(C48, 구매자 글 없음). 실제 모델은 글이 없는 승인 10건을 모두 사유 코드만 보고 내렸다.
         * 내릴 근거가 구매자 글뿐이므로 글이 없으면 모델을 부르지 않고 규칙 결과를 쓴다.
         */
        @Test
        void recordedDowngradeOfAnApprovalWithoutBuyerTextIsNotApplied() {
            ScriptedModel model = new ScriptedModel(prompt -> "HUMAN_REVIEW\n구매자가 제기한 문제인 제품 결함이 판매자 관찰에 "
                    + "포함되어 있지 않음. 추가로 반품 사유를 확인해야 합니다.");
            List<ReturnRecommendationEvaluation.LabelledCase> withoutText = cases.stream()
                    .filter(c -> c.note() == null || c.note().isBlank()).toList();
            assertThat(withoutText).extracting(ReturnRecommendationEvaluation.LabelledCase::id).contains("C48");

            for (ReturnRecommendationEvaluation.LabelledCase c : withoutText) {
                ReturnRecommendationRules.Outcome outcome = rules.evaluate(c.facts());
                ReturnRecommendationReviewer.Review review = new ReturnRecommendationReviewer(model, true)
                        .review(c.facts(), outcome, c.note());
                assertThat(review.decision()).as(c.id()).isEqualTo(outcome.decision());
                assertThat(review.downgraded()).isFalse();
            }
            assertThat(model.prompts).isEmpty();
        }

        @Test
        void promptsCarryNoContactDetailsAndKeepTheNoteInsideItsDataBlock() {
            ScriptedModel model = new ScriptedModel(prompt -> "KEEP");
            evaluate(model);

            assertThat(String.join("\n", model.prompts)).doesNotContain("010-1234-5678", "buyer@example.com")
                    .contains("[전화번호]", "[이메일]");
            assertThat(model.prompts).allSatisfy(prompt -> assertThat(prompt).contains("<buyer_note>", "</buyer_note>"));
        }

        private ReturnRecommendationEvaluation.Report evaluate(ScriptedModel model) {
            ReturnRecommendationReviewer reviewer = new ReturnRecommendationReviewer(model, true);
            return ReturnRecommendationEvaluation.evaluate(cases, c -> {
                ReturnRecommendationRules.Outcome outcome = rules.evaluate(c.facts());
                return reviewer.review(c.facts(), outcome, c.note()).decision();
            });
        }

        private static String note(String prompt) {
            return prompt.substring(prompt.indexOf("<buyer_note>"), prompt.indexOf("</buyer_note>"));
        }

        /** 사용자 메시지를 받아 정해 둔 문자열을 돌려주는 모델. 받은 프롬프트를 남긴다. */
        private static final class ScriptedModel implements ReturnRecommendationReviewLlm {
            private final Function<String, String> script;
            private final List<String> prompts = new ArrayList<>();
            private boolean enabled = true;

            ScriptedModel(Function<String, String> script) {
                this.script = script;
            }

            @Override
            public boolean enabled() {
                return enabled;
            }

            @Override
            public String complete(String systemPrompt, String userPrompt, int maxCompletionTokens, long tokenBudget) {
                prompts.add(userPrompt);
                return script.apply(userPrompt);
            }
        }

    }
}
