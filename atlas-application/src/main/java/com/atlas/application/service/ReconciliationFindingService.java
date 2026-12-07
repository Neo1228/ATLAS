package com.atlas.application.service;

import com.atlas.application.dto.response.ReconciliationFindingResponse;
import com.atlas.application.exception.ApplicationException;
import com.atlas.application.persistence.projection.ReconciliationFindingRow;
import com.atlas.application.repository.ReconciliationFindingRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 원장 드리프트 scan과 운영자 조회·해결. 자금 이동은 하지 않는다. */
@Service
public class ReconciliationFindingService {
    private static final int MAX_LIMIT = 100;
    private static final int MAX_NOTE_LENGTH = 512;

    private final ReconciliationFindingRepository findings;
    private final Clock clock;

    public ReconciliationFindingService(ReconciliationFindingRepository findings, Clock clock) {
        this.findings = Objects.requireNonNull(findings);
        this.clock = Objects.requireNonNull(clock);
    }

    /** 읽기 전용 SQL로 드리프트를 찾아 OPEN finding으로 upsert한다. 반복 실행해도 같은 unique key로 합쳐진다. */
    @Transactional
    public int scan() {
        Instant now = clock.instant();
        var drifts = findings.findDrifts();
        for (var drift : drifts) {
            findings.upsert(drift, now);
        }
        return drifts.size();
    }

    @Transactional(readOnly = true)
    public ReconciliationFindingResponse.Page list(int limit, int offset) {
        if (limit < 1 || limit > MAX_LIMIT || offset < 0) {
            throw new ApplicationException(ApplicationException.Code.INVALID_REQUEST,
                    "Reconciliation finding page is invalid");
        }
        var items = findings.findPage(limit, offset).stream().map(ReconciliationFindingService::toDto).toList();
        return new ReconciliationFindingResponse.Page(items, limit, offset, findings.count());
    }

    @Transactional
    public ReconciliationFindingResponse.Finding resolve(UUID findingId, String actor, String note) {
        if (findingId == null || actor == null || actor.isBlank() || actor.length() > 128
                || note == null || note.isBlank() || note.length() > MAX_NOTE_LENGTH) {
            throw new ApplicationException(ApplicationException.Code.INVALID_REQUEST,
                    "Finding, operator, and resolution note are required");
        }
        ReconciliationFindingRow finding = findings.findOpenForUpdate(findingId)
                .orElseThrow(() -> new ApplicationException(ApplicationException.Code.CONFLICT,
                        "Reconciliation finding is not open"));
        Instant now = clock.instant();
        if (!findings.resolve(findingId, actor.trim(), note.trim(), now)) {
            throw new ApplicationException(ApplicationException.Code.CONFLICT,
                    "Reconciliation finding was resolved concurrently");
        }
        findings.recordResolutionAudit(findingId, actor.trim(), note.trim(), now);
        return new ReconciliationFindingResponse.Finding(finding.findingId(), finding.checkName(),
                finding.sourceType(), finding.sourceId(), finding.firstSeenAt(), now, "RESOLVED",
                actor.trim(), now, note.trim());
    }

    private static ReconciliationFindingResponse.Finding toDto(ReconciliationFindingRow row) {
        return new ReconciliationFindingResponse.Finding(row.findingId(), row.checkName(), row.sourceType(),
                row.sourceId(), row.firstSeenAt(), row.lastSeenAt(), row.status(), row.resolvedBy(),
                row.resolvedAt(), row.resolutionNote());
    }
}
