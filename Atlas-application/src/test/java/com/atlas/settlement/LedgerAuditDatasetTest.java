package com.atlas.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.settlement.dto.response.LedgerAuditResponse.Finding;
import java.util.ArrayList;
import java.util.Collections;
import org.junit.jupiter.api.Test;

class LedgerAuditDatasetTest {
    @Test
    void exactCheckOrderComesFromTheProductionFile() {
        var names = LedgerAuditOracle.names();
        assertThat(LedgerAuditOracle.QUERIES).hasSize(18);
        for (int i = 0; i < names.size(); i++) {
            assertThat(LedgerAuditOracle.QUERIES.get(i)).startsWith("SELECT '" + names.get(i) + "' AS check_name,");
            assertThat(LedgerAuditOracle.expected(names.get(i)).get(i).violations()).isPositive();
        }
    }

    @Test
    void sameSumIsNotProofOfTheRightVector() {
        var values = new ArrayList<>(LedgerAuditOracle.expected("clean"));
        LedgerAuditOracle.assertVector("clean", values);
        Collections.swap(values, 0, 1);
        assertThatThrownBy(() -> LedgerAuditOracle.assertVector("clean", values)).isInstanceOf(AssertionError.class);
        values.set(0, values.get(1));
        assertThatThrownBy(() -> LedgerAuditOracle.assertVector("clean", values)).isInstanceOf(AssertionError.class);
        values.set(0, new Finding(values.get(0).check(), -1));
        assertThatThrownBy(() -> LedgerAuditOracle.assertVector("clean", values)).isInstanceOf(AssertionError.class);
        values.removeLast();
        assertThatThrownBy(() -> LedgerAuditOracle.assertVector("clean", values)).isInstanceOf(AssertionError.class);
    }

    @Test
    void replayKeepsIdsUniqueAndWarmupInsideTargetCount() {
        var a = new LedgerAuditDataset(LedgerAuditDataset.SEED, 22_000, 40, 30, 65, false);
        var b = new LedgerAuditDataset(LedgerAuditDataset.SEED, 22_000, 40, 30, 65, false);
        assertThat(a.input).isEqualTo(b.input);
        assertThat(a.jobs).isEqualTo(b.jobs).hasSize(3800);
        assertThat(a.jobs).extracting(LedgerAuditDataset.Job::orderId).doesNotHaveDuplicates();
        assertThat(a.jobs).extracting(LedgerAuditDataset.Job::attemptId).doesNotHaveDuplicates();
        assertThat(a.singles + a.refunds + a.warm + 2420).isEqualTo(22_000);
        assertThat(a.jobs.get(a.warm).dueOffsetNanos()).isEqualTo(30 * LedgerAuditDataset.SECOND);
        var skew = new LedgerAuditDataset(LedgerAuditDataset.SEED, 22_000, 40, 30, 65, true);
        assertThat(skew.input.inputDigest()).isNotEqualTo(a.input.inputDigest());
    }
}
