package com.atlas.admission.service.impl;

import com.atlas.admission.repository.TicketRepository;
import com.atlas.admission.service.AdmissionTombstoneService;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AdmissionTombstoneServiceImpl implements AdmissionTombstoneService {
    private final TicketRepository tickets;

    public AdmissionTombstoneServiceImpl(TicketRepository tickets) {
        this.tickets = tickets;
    }

    @Override
    @Transactional(readOnly = true)
    public List<UUID> candidates(Instant createdBefore, int limit) {
        if (limit < 1 || limit > 5_000) {
            throw new IllegalArgumentException("purge limit must be between 1 and 5000");
        }
        return tickets.findTombstoneCandidates(createdBefore, limit);
    }

    @Override
    @Transactional
    public int delete(Collection<UUID> ticketIds) {
        return ticketIds.isEmpty() ? 0 : tickets.deleteTombstones(ticketIds);
    }
}
