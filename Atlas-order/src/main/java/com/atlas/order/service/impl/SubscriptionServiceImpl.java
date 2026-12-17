package com.atlas.order.service.impl;

import com.atlas.catalog.model.ProductSalesChannel;
import com.atlas.catalog.service.SellerSkuService;
import com.atlas.order.dto.request.SubscriptionRequest;
import com.atlas.order.dto.response.SubscriptionResponse;
import com.atlas.order.exception.SubscriptionException;
import com.atlas.order.model.SubscriptionInvoiceAction;
import com.atlas.order.model.SubscriptionInvoiceStatus;
import com.atlas.order.model.SubscriptionPlanStatus;
import com.atlas.order.model.SubscriptionStatus;
import com.atlas.order.persistence.entity.Subscription;
import com.atlas.order.persistence.entity.SubscriptionInvoice;
import com.atlas.order.persistence.entity.SubscriptionPlan;
import com.atlas.order.persistence.projection.SubscriptionDunningSummary;
import com.atlas.order.persistence.projection.SubscriptionInvoiceAttemptRow;
import com.atlas.order.repository.SubscriptionInvoiceAttemptRepository;
import com.atlas.order.repository.SubscriptionInvoiceRepository;
import com.atlas.order.repository.SubscriptionPlanRepository;
import com.atlas.order.repository.SubscriptionRepository;
import com.atlas.order.service.SubscriptionService;
import com.atlas.order.service.SubscriptionTransitionObserver;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SubscriptionServiceImpl implements SubscriptionService {
    private static final int MAX_DUNNING_ATTEMPTS = 3;
    private static final Duration DUNNING_RETRY_DELAY = Duration.ofDays(1);

    private final SubscriptionPlanRepository plans;
    private final SubscriptionRepository subscriptions;
    private final SubscriptionInvoiceRepository invoices;
    private final SellerSkuService sellerSkus;
    private final Clock clock;
    private final SubscriptionInvoiceAttemptRepository attempts;
    private final SubscriptionTransitionObserver observer;
    private final boolean strictTransitions;

    public SubscriptionServiceImpl(SubscriptionPlanRepository plans, SubscriptionRepository subscriptions,
            SubscriptionInvoiceRepository invoices, SellerSkuService sellerSkus, Clock clock,
            SubscriptionInvoiceAttemptRepository attempts, SubscriptionTransitionObserver observer,
            @Value("${atlas.subscription.strict-transitions:false}") boolean strictTransitions) {
        this.plans = Objects.requireNonNull(plans);
        this.subscriptions = Objects.requireNonNull(subscriptions);
        this.invoices = Objects.requireNonNull(invoices);
        this.sellerSkus = Objects.requireNonNull(sellerSkus);
        this.clock = Objects.requireNonNull(clock);
        this.attempts = Objects.requireNonNull(attempts);
        this.observer = Objects.requireNonNull(observer);
        this.strictTransitions = strictTransitions;
    }

    @Override
    public SubscriptionResponse.Plan createPlan(UUID sellerId, SubscriptionRequest.CreatePlan request) {
        validateSeller(sellerId);
        if (request == null || blank(request.skuId()) || request.skuId().length() > 128
                || blank(request.name()) || request.name().length() > 120
                || request.amountWon() < 1 || request.billingIntervalDays() < 1
                || request.billingIntervalDays() > 366) {
            throw invalid("Invalid subscription plan");
        }
        // catalog 소유 SKU read는 subscription write transaction 밖에서 수행한다.
        sellerSkus.findOrderableSellerSku(sellerId, request.skuId(), ProductSalesChannel.ONLINE_STORE);
        SubscriptionPlan plan = plans.save(new SubscriptionPlan(sellerId, request.skuId(), request.name().trim(),
                request.amountWon(), request.billingIntervalDays(), clock.instant()));
        return toPlan(plan);
    }

    @Override
    @Transactional(readOnly = true)
    public List<SubscriptionResponse.Plan> listSellerPlans(UUID sellerId) {
        validateSeller(sellerId);
        return plans.findBySellerIdAndStatusOrderByCreatedAtDesc(sellerId, SubscriptionPlanStatus.ACTIVE)
                .stream().map(SubscriptionServiceImpl::toPlan).toList();
    }

    @Override
    @Transactional
    public SubscriptionResponse.Plan updatePlan(UUID sellerId, UUID planId, SubscriptionRequest.UpdatePlan request) {
        validateSeller(sellerId);
        SubscriptionPlan plan = requirePlan(sellerId, planId);
        if (request == null || request.amountWon() < 1 || request.billingIntervalDays() < 1
                || request.billingIntervalDays() > 366) {
            throw invalid("Invalid subscription plan update");
        }
        plan.update(request.amountWon(), request.billingIntervalDays(), clock.instant());
        return toPlan(plan);
    }

    @Override
    @Transactional
    public SubscriptionResponse.Plan deactivatePlan(UUID sellerId, UUID planId) {
        validateSeller(sellerId);
        SubscriptionPlan plan = requirePlan(sellerId, planId);
        plan.deactivate(clock.instant());
        return toPlan(plan);
    }

    @Override
    @Transactional
    public SubscriptionResponse.SubscriptionView subscribe(String buyerRef, SubscriptionRequest.Subscribe request) {
        validateBuyer(buyerRef);
        if (request == null || request.planId() == null || request.quantity() < 1 || request.quantity() > 1000) {
            throw invalid("Invalid subscription request");
        }
        SubscriptionPlan plan = plans.findById(request.planId())
                .orElseThrow(() -> notFound("Subscription plan not found"));
        if (plan.status() != SubscriptionPlanStatus.ACTIVE) {
            throw conflict("Subscription plan is not active");
        }
        Subscription subscription = subscriptions.save(new Subscription(plan.planId(), plan.sellerId(), plan.skuId(),
                buyerRef, request.quantity(), plan.amountWon(), plan.billingIntervalDays(), transitionTime()));
        return toSubscription(subscription);
    }

    @Override
    @Transactional(readOnly = true)
    public List<SubscriptionResponse.SubscriptionView> listBuyerSubscriptions(String buyerRef) {
        validateBuyer(buyerRef);
        return subscriptions.findByBuyerRefOrderByCreatedAtDesc(buyerRef).stream()
                .map(SubscriptionServiceImpl::toSubscription).toList();
    }

    @Override
    @Transactional
    public SubscriptionResponse.SubscriptionView pause(String buyerRef, UUID subscriptionId) {
        Subscription subscription = requireActiveForUpdate(buyerRef, subscriptionId);
        if (subscription.status() != SubscriptionStatus.ACTIVE) {
            throw conflict("Only an active subscription can be paused");
        }
        subscription.pause(transitionTime());
        observe("pause", "applied");
        return toSubscription(subscription);
    }

    @Override
    @Transactional
    public SubscriptionResponse.SubscriptionView resume(String buyerRef, UUID subscriptionId) {
        Subscription subscription = requireForUpdate(buyerRef, subscriptionId);
        if (subscription.status() != SubscriptionStatus.PAUSED) {
            throw conflict("Only a paused subscription can be resumed");
        }
        Instant now = transitionTime();
        if (strictTransitions) {
            SubscriptionDunningSummary summary = dunningSummary(subscriptionId);
            if (summary.hasFailed()) {
                throw conflict("Cannot resume with an unresolved failed invoice");
            }
            subscription.applyDunningSummary(summary.maxFailures(), false, now);
        }
        subscription.resume(now);
        observe("resume", "applied");
        return toSubscription(subscription);
    }

    @Override
    @Transactional
    public SubscriptionResponse.SubscriptionView skipNext(String buyerRef, UUID subscriptionId) {
        return skipNext(buyerRef, subscriptionId, null);
    }

    @Override
    @Transactional
    public SubscriptionResponse.SubscriptionView skipNext(String buyerRef, UUID subscriptionId,
            Instant expectedPeriodStart) {
        if (strictTransitions && expectedPeriodStart == null) {
            throw invalid("Expected billing period is required");
        }
        Subscription subscription = requireActiveForUpdate(buyerRef, subscriptionId);
        if (subscription.status() != SubscriptionStatus.ACTIVE) {
            throw conflict("Only an active subscription can skip a cycle");
        }
        if (strictTransitions && !subscription.currentPeriodStart().equals(expectedPeriodStart)) {
            throw conflict("Billing period has changed");
        }
        subscription.skipNext(transitionTime());
        observe("skip", "applied");
        return toSubscription(subscription);
    }

    @Override
    @Transactional
    public SubscriptionResponse.SubscriptionView cancel(String buyerRef, UUID subscriptionId) {
        Subscription subscription = requireForUpdate(buyerRef, subscriptionId);
        if (subscription.status() == SubscriptionStatus.CANCELLED) {
            return toSubscription(subscription);
        }
        subscription.cancel(transitionTime());
        observe("cancel", "applied");
        return toSubscription(subscription);
    }

    @Override
    @Transactional(readOnly = true)
    public SubscriptionResponse.InvoiceList listInvoices(String buyerRef, UUID subscriptionId) {
        requireOwnedSubscription(buyerRef, subscriptionId);
        return new SubscriptionResponse.InvoiceList(invoices
                .findBySubscriptionIdOrderByPeriodStartDesc(subscriptionId).stream()
                .map(SubscriptionServiceImpl::toInvoice).toList());
    }

    @Override
    @Transactional
    public int generateDueInvoices(int limit) {
        if (limit < 1 || limit > 100) {
            throw invalid("Invoice batch size must be between 1 and 100");
        }
        Instant now = transitionTime();
        long started = System.nanoTime();
        List<Subscription> due = subscriptions.findDueForBilling(SubscriptionStatus.ACTIVE, now, PageRequest.of(0, limit));
        if (strictTransitions && !due.isEmpty()) {
            observer.parentAcquired(System.nanoTime() - started);
        }
        for (Subscription subscription : due) {
            if (strictTransitions) {
                if (subscription.status() != SubscriptionStatus.ACTIVE || subscription.nextBillingAt().isAfter(now)) {
                    continue;
                }
                if (!subscription.currentPeriodEnd().equals(subscription.nextBillingAt())
                        || !subscription.currentPeriodStart().isBefore(subscription.currentPeriodEnd())) {
                    observer.mismatch();
                    throw conflict("Inconsistent subscription billing period");
                }
                if (dunningSummary(subscription.subscriptionId()).hasFailed()) {
                    observer.mismatch();
                    throw conflict("Active subscription has unresolved arrears");
                }
            }
            if (invoices.findBySubscriptionIdAndPeriodStart(
                    subscription.subscriptionId(), subscription.currentPeriodStart()).isEmpty()) {
                invoices.save(new SubscriptionInvoice(subscription.subscriptionId(),
                        subscription.currentPeriodStart(), subscription.currentPeriodEnd(),
                        Math.multiplyExact(subscription.unitAmountWon(), subscription.quantity()), now));
            }
            subscription.advanceBillingPeriod(now);
            observe("billing", "advanced");
        }
        return due.size();
    }

    @Override
    @Transactional
    public SubscriptionResponse.Invoice markInvoicePaid(UUID invoiceId) {
        return markInvoicePaid(invoiceId, null);
    }

    @Override
    @Transactional
    public SubscriptionResponse.Invoice markInvoicePaid(UUID invoiceId, String idempotencyKey) {
        if (strictTransitions) {
            return recordResult(invoiceId, idempotencyKey, SubscriptionInvoiceAction.PAID, null);
        }
        SubscriptionInvoice invoice = requireInvoice(invoiceId);
        if (invoice.status() != SubscriptionInvoiceStatus.OPEN) {
            throw conflict("Only an open invoice can be paid");
        }
        Instant now = clock.instant();
        invoice.markPaid(now);
        requireSubscription(invoice.subscriptionId()).markPaymentRecovered(now);
        return toInvoice(invoice);
    }

    @Override
    @Transactional
    public SubscriptionResponse.Invoice recordInvoiceFailure(UUID invoiceId, String failureCode) {
        return recordInvoiceFailure(invoiceId, failureCode, null);
    }

    @Override
    @Transactional
    public SubscriptionResponse.Invoice recordInvoiceFailure(UUID invoiceId, String failureCode, String idempotencyKey) {
        if (strictTransitions) {
            if (blank(failureCode) || failureCode.length() > 64 || failureCode.indexOf(0) >= 0
                    || failureCode.trim().isEmpty()) {
                throw invalid("Failure code is required");
            }
            return recordResult(invoiceId, idempotencyKey, SubscriptionInvoiceAction.FAILED, failureCode.trim());
        }
        SubscriptionInvoice invoice = requireInvoice(invoiceId);
        if (invoice.status() != SubscriptionInvoiceStatus.OPEN) {
            throw conflict("Only an open invoice can fail");
        }
        if (blank(failureCode) || failureCode.length() > 64) {
            throw invalid("Failure code is required");
        }
        Instant now = clock.instant();
        invoice.recordFailure(failureCode.trim(), now.plus(DUNNING_RETRY_DELAY), MAX_DUNNING_ATTEMPTS, now);
        requireSubscription(invoice.subscriptionId()).markPaymentFailed(MAX_DUNNING_ATTEMPTS, now);
        return toInvoice(invoice);
    }

    private SubscriptionResponse.Invoice recordResult(UUID invoiceId, String key,
            SubscriptionInvoiceAction action, String code) {
        if (invoiceId == null || blank(key) || key.length() > 128 || key.codePoints().anyMatch(c ->
                Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.isISOControl(c))) {
            throw invalid("Invoice id and a valid Idempotency-Key are required");
        }

        // 엔티티를 먼저 읽으면 잠금 대기 뒤에도 같은 영속성 컨텍스트의 이전 상태가 남을 수 있다.
        UUID parentId = invoices.findParentId(invoiceId)
                .orElseThrow(() -> notFound("Subscription invoice not found"));
        long started = System.nanoTime();
        Subscription parent = subscriptions.findForUpdate(parentId)
                .orElseThrow(() -> notFound("Subscription not found"));
        observer.parentAcquired(System.nanoTime() - started);
        SubscriptionInvoice invoice = invoices.findForUpdate(invoiceId, parentId)
                .orElseThrow(() -> notFound("Subscription invoice not found"));

        Optional<SubscriptionInvoiceAttemptRow> existing = attempts.find(invoiceId, key);
        if (existing.isPresent()) {
            return replay(invoice, existing.get(), action, code);
        }
        if (invoice.status() != SubscriptionInvoiceStatus.OPEN) {
            throw conflict("Only an open invoice can accept a new result");
        }
        if (invoice.attemptCount() >= MAX_DUNNING_ATTEMPTS) {
            observer.mismatch();
            throw conflict("Invalid open invoice attempt count");
        }
        Instant now = transitionTime();
        SubscriptionInvoiceAttemptRow result = action == SubscriptionInvoiceAction.PAID
                ? invoice.paidResult()
                : invoice.failureResult(code, now.plus(DUNNING_RETRY_DELAY), MAX_DUNNING_ATTEMPTS);
        if (!attempts.claim(invoiceId, key, result, now)) {
            return replay(invoice, attempts.find(invoiceId, key)
                    .orElseThrow(() -> conflict("Invoice result not available")), action, code);
        }

        invoice.applyResult(result, now);
        invoices.flush();
        SubscriptionDunningSummary summary = dunningSummary(parentId);
        parent.applyDunningSummary(summary.maxFailures(), summary.hasFailed(), now);
        observe(action.name(), "applied");
        return toInvoice(invoice);
    }

    private SubscriptionResponse.Invoice replay(SubscriptionInvoice invoice, SubscriptionInvoiceAttemptRow previous,
            SubscriptionInvoiceAction action, String code) {
        if (previous.action() != action || !Objects.equals(previous.requestFailureCode(), code)) {
            throw conflict("Idempotency-Key already used for another invoice result");
        }
        observe(action.name(), "replay");
        return new SubscriptionResponse.Invoice(invoice.invoiceId(), invoice.subscriptionId(),
                invoice.periodStart(), invoice.periodEnd(), invoice.amountWon(), previous.statusAfter(),
                previous.countAfter(), previous.nextAttemptAfter(), previous.failureCodeAfter());
    }

    private SubscriptionDunningSummary dunningSummary(UUID subscriptionId) {
        SubscriptionDunningSummary summary = attempts.summarize(subscriptionId, MAX_DUNNING_ATTEMPTS);
        if (summary.anomalous()) {
            observer.mismatch();
            throw conflict("Inconsistent invoice history");
        }
        return summary;
    }

    private Instant transitionTime() {
        Instant now = clock.instant();
        return strictTransitions ? now.truncatedTo(ChronoUnit.MICROS) : now;
    }

    private void observe(String operation, String outcome) {
        if (strictTransitions) {
            observer.transition(operation, outcome);
        }
    }

    private Subscription requireActiveForUpdate(String buyerRef, UUID subscriptionId) {
        Subscription parent = requireForUpdate(buyerRef, subscriptionId);
        if (parent.status() == SubscriptionStatus.CANCELLED) {
            throw conflict("Subscription is cancelled");
        }
        return parent;
    }

    private Subscription requireForUpdate(String buyerRef, UUID subscriptionId) {
        if (!strictTransitions) {
            return requireOwnedSubscription(buyerRef, subscriptionId);
        }
        validateOwnerInput(buyerRef, subscriptionId);
        long started = System.nanoTime();
        Subscription parent = subscriptions.findOwnedForUpdate(subscriptionId, buyerRef)
                .orElseThrow(() -> notFound("Subscription not found"));
        observer.parentAcquired(System.nanoTime() - started);
        return parent;
    }

    private static void validateOwnerInput(String buyerRef, UUID subscriptionId) {
        validateBuyer(buyerRef);
        if (subscriptionId == null) {
            throw invalid("Subscription id is required");
        }
    }

    private Subscription requireOwnedSubscription(String buyerRef, UUID subscriptionId) {
        validateOwnerInput(buyerRef, subscriptionId);
        return subscriptions.findBySubscriptionIdAndBuyerRef(subscriptionId, buyerRef)
                .orElseThrow(() -> notFound("Subscription not found"));
    }

    private Subscription requireSubscription(UUID subscriptionId) {
        return subscriptions.findById(subscriptionId)
                .orElseThrow(() -> notFound("Subscription not found"));
    }

    private SubscriptionInvoice requireInvoice(UUID invoiceId) {
        if (invoiceId == null) {
            throw invalid("Invoice id is required");
        }
        return invoices.findById(invoiceId)
                .orElseThrow(() -> notFound("Subscription invoice not found"));
    }

    private SubscriptionPlan requirePlan(UUID sellerId, UUID planId) {
        if (planId == null) {
            throw invalid("Plan id is required");
        }
        return plans.findByPlanIdAndSellerId(planId, sellerId)
                .orElseThrow(() -> notFound("Subscription plan not found"));
    }

    private static void validateSeller(UUID sellerId) {
        if (sellerId == null) {
            throw invalid("Seller is required");
        }
    }

    private static void validateBuyer(String buyerRef) {
        if (blank(buyerRef) || buyerRef.length() > 256) {
            throw invalid("Buyer is required");
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static SubscriptionException invalid(String message) {
        return new SubscriptionException(SubscriptionException.Code.INVALID_REQUEST, message);
    }

    private static SubscriptionException notFound(String message) {
        return new SubscriptionException(SubscriptionException.Code.NOT_FOUND, message);
    }

    private static SubscriptionException conflict(String message) {
        return new SubscriptionException(SubscriptionException.Code.CONFLICT, message);
    }

    private static SubscriptionResponse.Plan toPlan(SubscriptionPlan plan) {
        return new SubscriptionResponse.Plan(plan.planId(), plan.sellerId(), plan.skuId(), plan.name(),
                plan.amountWon(), plan.billingIntervalDays(), plan.status());
    }

    private static SubscriptionResponse.SubscriptionView toSubscription(Subscription subscription) {
        return new SubscriptionResponse.SubscriptionView(subscription.subscriptionId(), subscription.planId(),
                subscription.sellerId(), subscription.skuId(), subscription.buyerRef(), subscription.quantity(),
                subscription.unitAmountWon(), subscription.billingIntervalDays(), subscription.status(),
                subscription.currentPeriodStart(), subscription.currentPeriodEnd(),
                subscription.nextBillingAt(), subscription.failedPaymentCount());
    }

    private static SubscriptionResponse.Invoice toInvoice(SubscriptionInvoice invoice) {
        return new SubscriptionResponse.Invoice(invoice.invoiceId(), invoice.subscriptionId(),
                invoice.periodStart(), invoice.periodEnd(), invoice.amountWon(), invoice.status(),
                invoice.attemptCount(), invoice.nextAttemptAt(), invoice.failureCode());
    }
}
