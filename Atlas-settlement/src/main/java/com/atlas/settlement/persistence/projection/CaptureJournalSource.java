package com.atlas.settlement.persistence.projection;

import java.util.UUID;

public record CaptureJournalSource(UUID journalId, UUID sourceAttemptId) {
}
