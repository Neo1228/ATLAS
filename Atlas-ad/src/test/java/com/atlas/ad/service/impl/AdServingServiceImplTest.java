package com.atlas.ad.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.ad.config.AdProperties;
import com.atlas.ad.dto.request.AdRequest;
import com.atlas.ad.model.AdCampaignStatus;
import com.atlas.ad.model.AdCreativeStatus;
import com.atlas.ad.model.AdPacing;
import com.atlas.ad.model.AdReservationStatus;
import com.atlas.ad.persistence.projection.AdProjections.AdBidReservation;
import com.atlas.ad.persistence.projection.AdProjections.AdCampaign;
import com.atlas.ad.persistence.projection.AdProjections.AdCreative;
import com.atlas.ad.repository.AdBidRepository;
import com.atlas.ad.repository.AdConversionAdjustmentRepository;
import com.atlas.ad.repository.AdBudgetRepository;
import com.atlas.ad.repository.AdCampaignRepository;
import com.atlas.ad.repository.AdEventRepository;
import com.atlas.ad.repository.AdLedgerRepository;
import com.atlas.ad.service.AdDailyCloseService;
import com.atlas.ad.service.AdFrequencyCap;
import com.atlas.order.service.OrderService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class AdServingServiceImplTest {
    private static final Instant NOW = Instant.parse("2026-12-15T00:00:00Z");
    private final UUID sellerId = UUID.randomUUID();
    private final UUID campaignId = UUID.randomUUID();
    private final UUID creativeId = UUID.randomUUID();
    private final AdCampaign campaign = new AdCampaign(campaignId.toString(), sellerId.toString(), "campaign",
            AdCampaignStatus.ACTIVE, 10_000, 1_000_000, NOW.minusSeconds(60), NOW.plusSeconds(3600),
            sellerId.toString(), "300", "250", NOW, AdPacing.ASAP, 1, 3600);
    private final AdCreative creative = new AdCreative(creativeId.toString(), campaignId.toString(), "hero", "headline",
            "https://img.example/ad.png", "sku-1", UUID.randomUUID().toString(), 300, 250,
            AdCreativeStatus.ACTIVE);

    @Test
    void frequencyCapRunsOutsideDatabaseTransactionOnBid() {
        AdCampaignRepository campaigns = mock(AdCampaignRepository.class);
        AdBudgetRepository budgets = mock(AdBudgetRepository.class);
        AdBidRepository bids = mock(AdBidRepository.class);
        AdFrequencyCap frequencyCap = mock(AdFrequencyCap.class);
        TrackingTransactionManager transactions = new TrackingTransactionManager();
        when(campaigns.findBiddableCampaigns(any(), anyString(), anyInt(), anyInt())).thenReturn(List.of(campaign));
        when(campaigns.findActiveCreatives(campaignId)).thenReturn(List.of(creative));
        when(budgets.reserve(any(), any(), anyInt(), anyLong(), any(), any())).thenReturn(true);
        AtomicBoolean frequencySawTransaction = new AtomicBoolean(true);
        AtomicBoolean insertSawTransaction = new AtomicBoolean(false);
        when(frequencyCap.tryReserve(anyString(), anyString(), any(), anyInt())).thenAnswer(invocation -> {
            frequencySawTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            return true;
        });
        when(bids.insertReservation(any(), any(), any(), any(), any(), any(), anyInt(), anyLong(), any(), any(),
                any(), any())).thenAnswer(invocation -> {
                    insertSawTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
                    return true;
                });
        AdServingServiceImpl service = service(campaigns, budgets, bids, frequencyCap, transactions);

        assertThat(service.bid(request("buyer-a"))).isNotNull();

        assertThat(frequencySawTransaction).isFalse();
        assertThat(insertSawTransaction).isTrue();
        verify(frequencyCap, never()).release(any(), any());
    }

    @Test
    void rollbackReleasesReservedFrequencySlotOutsideTransaction() {
        AdCampaignRepository campaigns = mock(AdCampaignRepository.class);
        AdBudgetRepository budgets = mock(AdBudgetRepository.class);
        AdBidRepository bids = mock(AdBidRepository.class);
        AdFrequencyCap frequencyCap = mock(AdFrequencyCap.class);
        TrackingTransactionManager transactions = new TrackingTransactionManager();
        when(campaigns.findBiddableCampaigns(any(), anyString(), anyInt(), anyInt())).thenReturn(List.of(campaign));
        when(campaigns.findActiveCreatives(campaignId)).thenReturn(List.of(creative));
        when(budgets.reserve(any(), any(), anyInt(), anyLong(), any(), any())).thenReturn(true);
        when(frequencyCap.tryReserve(anyString(), anyString(), any(), anyInt())).thenReturn(true);
        when(bids.insertReservation(any(), any(), any(), any(), any(), any(), anyInt(), anyLong(), any(), any(),
                any(), any())).thenThrow(new IllegalStateException("db write failed"));
        AtomicBoolean releaseSawTransaction = new AtomicBoolean(true);
        doAnswer(invocation -> {
            releaseSawTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            return null;
        }).when(frequencyCap).release(anyString(), anyString());
        AdServingServiceImpl service = service(campaigns, budgets, bids, frequencyCap, transactions);

        assertThatThrownBy(() -> service.bid(request("buyer-a"))).isInstanceOf(IllegalStateException.class);

        assertThat(transactions.rollbacks).isEqualTo(1);
        assertThat(releaseSawTransaction).isFalse();
        verify(frequencyCap).release(anyString(), anyString());
    }

    @Test
    void auctionLostReleasesFrequencySlotOnlyAfterCommit() {
        AdCampaignRepository campaigns = mock(AdCampaignRepository.class);
        AdBudgetRepository budgets = mock(AdBudgetRepository.class);
        AdBidRepository bids = mock(AdBidRepository.class);
        AdFrequencyCap frequencyCap = mock(AdFrequencyCap.class);
        TrackingTransactionManager transactions = new TrackingTransactionManager();
        UUID bidId = UUID.randomUUID();
        AdBidReservation reservation = new AdBidReservation(bidId.toString(), "req", "imp", campaignId.toString(),
                creativeId.toString(), LocalDate.ofInstant(NOW, ZoneOffset.UTC).toString(), 0, 1_000_000,
                AdReservationStatus.RESERVED, NOW.plusSeconds(300), NOW, "atlas:ad:freq:key", "token", null);
        when(bids.findReservationForUpdate(bidId)).thenReturn(Optional.of(reservation));
        when(bids.transitionReservation(bidId, AdReservationStatus.RESERVED, AdReservationStatus.RELEASED))
                .thenAnswer(invocation -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                    return true;
                });
        when(budgets.release(campaignId, LocalDate.ofInstant(NOW, ZoneOffset.UTC), 0, 1_000_000)).thenReturn(true);
        AtomicBoolean releaseSawTransaction = new AtomicBoolean(true);
        doAnswer(invocation -> {
            releaseSawTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            return null;
        }).when(frequencyCap).release(anyString(), anyString());
        AdServingServiceImpl service = service(campaigns, budgets, bids, frequencyCap, transactions);

        service.applyAuctionResults(new AdRequest.AuctionResults(List.of(
                new AdRequest.AuctionResults.Result(bidId.toString(), "LOST"))));

        assertThat(transactions.commits).isEqualTo(1);
        assertThat(releaseSawTransaction).isFalse();
        verify(frequencyCap).release("atlas:ad:freq:key", bidId.toString());
    }

    private AdServingServiceImpl service(AdCampaignRepository campaigns, AdBudgetRepository budgets,
            AdBidRepository bids, AdFrequencyCap frequencyCap, PlatformTransactionManager transactions) {
        return new AdServingServiceImpl(campaigns, budgets, bids, mock(AdEventRepository.class),
                mock(AdLedgerRepository.class), mock(AdConversionAdjustmentRepository.class),
                mock(AdDailyCloseService.class),
                new AdProperties(300_000, 1_000, 200, 30_000, 8, 604_800_000, 200, "legacy"),
                mock(OrderService.class), Optional.of(frequencyCap), Clock.fixed(NOW, ZoneOffset.UTC),
                new SimpleMeterRegistry(), transactions);
    }

    private AdRequest.OpenRtbBid request(String userId) {
        return new AdRequest.OpenRtbBid("req-1",
                List.of(new AdRequest.OpenRtbBid.Imp("imp-1", new AdRequest.OpenRtbBid.Banner(300, 250),
                        BigDecimal.ONE, "KRW")),
                new AdRequest.OpenRtbBid.Site(sellerId.toString(), "shop.example"), 500, List.of("KRW"),
                new AdRequest.OpenRtbBid.User(userId));
    }

    private static final class TrackingTransactionManager implements PlatformTransactionManager {
        private int commits;
        private int rollbacks;

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            TransactionSynchronizationManager.setActualTransactionActive(true);
            TransactionSynchronizationManager.setCurrentTransactionReadOnly(definition.isReadOnly());
            TransactionSynchronizationManager.setCurrentTransactionName(definition.getName());
            return new SimpleTransactionStatus(true);
        }

        @Override
        public void commit(TransactionStatus status) {
            commits++;
            TransactionSynchronizationManager.clear();
        }

        @Override
        public void rollback(TransactionStatus status) {
            rollbacks++;
            TransactionSynchronizationManager.clear();
        }
    }
}
