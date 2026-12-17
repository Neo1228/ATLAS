package com.atlas.application.service.payout;

import com.atlas.account.dto.response.AccountResponse;
import com.atlas.account.service.AccountService;
import com.atlas.application.dto.request.SettlementHttpRequest;
import com.atlas.application.config.PayoutRecipientCountryPolicy;
import com.atlas.application.dto.response.SettlementHttpResponse;
import com.atlas.settlement.exception.SettlementException;
import com.atlas.settlement.model.SellerPayoutProfile;
import com.atlas.settlement.model.SellerPayoutProfileActionType;
import com.atlas.settlement.service.SellerPayoutProfileStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

@Service
public class SellerPayoutProfileService {
    private static final String USD = "USD";
    private final SellerPayoutProfileStore profiles;
    private final AccountService accounts;
    private final PayoutRecipientCountryPolicy payoutCountries;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public SellerPayoutProfileService(SellerPayoutProfileStore profiles, AccountService accounts,
            PayoutRecipientCountryPolicy payoutCountries, PlatformTransactionManager transactionManager,
            Clock clock) {
        this.profiles = Objects.requireNonNull(profiles);
        this.accounts = Objects.requireNonNull(accounts);
        this.payoutCountries = Objects.requireNonNull(payoutCountries);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
    }

    /** account 사실은 settlement transaction 밖에서 먼저 읽고, profile 쓰기만 자기 transaction에서 실행한다. */
    public SettlementHttpResponse.SellerPayoutProfile configure(UUID accountId, UUID sellerId, String idempotencyKey,
            SettlementHttpRequest.SellerPayoutProfile request) {
        if (accountId == null || sellerId == null || request == null || !StringUtils.hasText(idempotencyKey)
                || idempotencyKey.length() > 128 || !request.usdWalletConfirmed()
                || !request.verifiedAccountEmailConfirmed()) {
            throw invalid("A verified Seller account, USD-recipient confirmation, and idempotency key are required");
        }
        String countryCode = normalizeCountry(request.countryCode());
        requireSupportedCountry(countryCode);
        AccountResponse.VerifiedSellerAccount account = accounts.findVerifiedSellerAccount(accountId, sellerId)
                .orElseThrow(() -> conflict("An active Seller account with a verified email is required"));
        return transactions.execute(status -> applyConfigure(account, sellerId, idempotencyKey, countryCode));
    }

    private SettlementHttpResponse.SellerPayoutProfile applyConfigure(AccountResponse.VerifiedSellerAccount account,
            UUID sellerId, String idempotencyKey, String countryCode) {
        String requestHash = hash("profile|" + account.accountId() + "|" + sellerId + "|" + countryCode + "|USD");
        Optional<String> priorHash = profiles.findRequestHash(sellerId, idempotencyKey);
        if (priorHash.isPresent()) {
            if (!priorHash.get().equals(requestHash)) throw conflict("Idempotency-Key was reused for different payout-profile facts");
            return toResponse(requireProfile(sellerId));
        }

        Instant now = clock.instant();
        Optional<SellerPayoutProfile> prior = profiles.find(sellerId);
        SellerPayoutProfile profile;
        SellerPayoutProfileActionType action;
        if (SellerPayoutProfile.decideConfigure(prior, account.accountId(), countryCode, USD)
                == SellerPayoutProfile.ConfigureDecision.CONFIRM) {
            profile = prior.orElseThrow();
            action = SellerPayoutProfileActionType.PROFILE_CONFIRMED;
        } else {
            profile = profiles.submit(sellerId, account.accountId(), countryCode, now);
            action = SellerPayoutProfileActionType.PROFILE_SUBMITTED;
        }
        if (!profiles.recordAction(sellerId, profile.profileVersion(), action, idempotencyKey,
                requestHash, account.accountId().toString(), "seller_confirmed_verified_email_and_usd_wallet", now)) {
            String existingHash = profiles.findRequestHash(sellerId, idempotencyKey).orElseThrow(
                    () -> new IllegalStateException("Payout profile idempotency action disappeared"));
            if (!existingHash.equals(requestHash)) throw conflict("Idempotency-Key was reused for different payout-profile facts");
            return toResponse(requireProfile(sellerId));
        }
        return toResponse(profile);
    }

    /** 연결된 Seller 계정은 settlement transaction 밖에서 먼저 읽고, 검증 쓰기만 자기 transaction에서 실행한다. */
    public SettlementHttpResponse.SellerPayoutProfile verify(UUID sellerId, String actor, String idempotencyKey,
            SettlementHttpRequest.VerifySellerPayoutProfile request) {
        if (sellerId == null || !StringUtils.hasText(actor) || actor.length() > 128
                || !StringUtils.hasText(idempotencyKey) || idempotencyKey.length() > 128 || request == null
                || request.profileVersion() < 1 || !StringUtils.hasText(request.evidenceReference())
                || request.evidenceReference().length() > 500
                || !request.evidenceReference().matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,499}")) {
            throw invalid("Seller, operator, profile version, evidence reference, and idempotency key are required");
        }
        Optional<AccountResponse.VerifiedSellerAccount> account = prefetchRecipientAccount(sellerId, idempotencyKey,
                request);
        return transactions.execute(status -> applyVerify(sellerId, actor, idempotencyKey, request, account));
    }

    /**
     * 재생(replay)이나 이미 활성인 profile은 account를 보지 않으므로 그 경우에는 읽지 않는다.
     * transaction 안에서 상태가 바뀌어 account가 필요해지면 applyVerify가 충돌로 거절한다.
     */
    private Optional<AccountResponse.VerifiedSellerAccount> prefetchRecipientAccount(UUID sellerId,
            String idempotencyKey, SettlementHttpRequest.VerifySellerPayoutProfile request) {
        if (profiles.findRequestHash(sellerId, idempotencyKey).isPresent()) return Optional.empty();
        Optional<SellerPayoutProfile> profile = profiles.find(sellerId);
        if (profile.isEmpty()
                || profile.get().decideVerify(request.profileVersion())
                == SellerPayoutProfile.VerifyDecision.ALREADY_ACTIVE
                || !payoutCountries.supports(profile.get().countryCode())) {
            return Optional.empty();
        }
        return accounts.findVerifiedSellerAccount(profile.get().recipientAccountId(), sellerId);
    }

    private SettlementHttpResponse.SellerPayoutProfile applyVerify(UUID sellerId, String actor,
            String idempotencyKey, SettlementHttpRequest.VerifySellerPayoutProfile request,
            Optional<AccountResponse.VerifiedSellerAccount> prefetchedAccount) {
        String requestHash = hash("verify|" + sellerId + "|" + request.profileVersion()
                + "|" + request.evidenceReference());
        Optional<String> priorHash = profiles.findRequestHash(sellerId, idempotencyKey);
        if (priorHash.isPresent()) {
            if (!priorHash.get().equals(requestHash)) throw conflict("Idempotency-Key was reused for different payout-profile facts");
            return toResponse(requireProfile(sellerId));
        }
        SellerPayoutProfile profile = requireProfile(sellerId);
        if (profile.decideVerify(request.profileVersion())
                == SellerPayoutProfile.VerifyDecision.ALREADY_ACTIVE) {
            return toResponse(profile);
        }
        requireSupportedCountry(profile.countryCode());
        AccountResponse.VerifiedSellerAccount account = prefetchedAccount
                .filter(found -> found.accountId().equals(profile.recipientAccountId()))
                .orElseThrow(() -> conflict("The linked Seller account is not active or email-verified"));
        Instant now = clock.instant();
        Optional<SellerPayoutProfile> verifiedProfile =
                profiles.verify(sellerId, request.profileVersion(), actor, now);
        if (verifiedProfile.isEmpty()) {
            Optional<String> concurrentHash = profiles.findRequestHash(sellerId, idempotencyKey);
            if (concurrentHash.isPresent() && concurrentHash.get().equals(requestHash)) {
                return toResponse(requireProfile(sellerId));
            }
            throw conflict("Payout profile changed during verification");
        }
        SellerPayoutProfile verified = verifiedProfile.get();
        if (!verified.recipientAccountId().equals(account.accountId())) {
            throw new IllegalStateException("Verified payout account mapping changed");
        }
        if (!profiles.recordAction(sellerId, verified.profileVersion(),
                SellerPayoutProfileActionType.PROFILE_VERIFIED, idempotencyKey,
                requestHash, actor, request.evidenceReference(), now)) {
            String existingHash = profiles.findRequestHash(sellerId, idempotencyKey).orElseThrow(
                    () -> new IllegalStateException("Payout profile verification action disappeared"));
            if (!existingHash.equals(requestHash)) throw conflict("Idempotency-Key was reused for different payout-profile facts");
            return toResponse(requireProfile(sellerId));
        }
        return toResponse(verified);
    }

    public SettlementHttpResponse.SellerPayoutProfile find(UUID accountId, UUID sellerId) {
        if (accountId == null || sellerId == null) throw invalid("Account and Seller are required");
        if (!accounts.ownsSeller(accountId, sellerId)) {
            throw notFound("Seller payout profile not found");
        }
        return toResponse(requireProfile(sellerId));
    }

    public ActiveRecipient requireActiveRecipient(UUID sellerId) {
        SellerPayoutProfile profile = requireProfile(sellerId);
        profile.requireDispatchable();
        requireSupportedCountry(profile.countryCode());
        AccountResponse.VerifiedSellerAccount account = accounts.findVerifiedSellerAccount(profile.recipientAccountId(), sellerId)
                .orElseThrow(() -> conflict("The linked Seller account is not active or email-verified"));
        return new ActiveRecipient(sellerId, profile.recipientAccountId(), profile.profileVersion(),
                profile.countryCode(), profile.payoutCurrency(), account.email());
    }

    private SellerPayoutProfile requireProfile(UUID sellerId) {
        if (sellerId == null) throw invalid("Seller is required");
        return profiles.find(sellerId).orElseThrow(() -> notFound("Seller payout profile not found"));
    }

    private void requireSupportedCountry(String countryCode) {
        if (!payoutCountries.supports(countryCode)) {
            throw conflict("PayPal Payouts is not enabled for the Seller recipient country");
        }
    }

    private static String normalizeCountry(String countryCode) {
        if (countryCode == null || !countryCode.matches("[A-Za-z]{2}")) {
            throw invalid("Country code must contain two letters");
        }
        return countryCode.toUpperCase(Locale.ROOT);
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static SettlementHttpResponse.SellerPayoutProfile toResponse(SellerPayoutProfile profile) {
        return new SettlementHttpResponse.SellerPayoutProfile(profile.sellerId(), profile.countryCode(), profile.payoutCurrency(),
                profile.state(), profile.profileVersion(), profile.updatedAt(), profile.verifiedAt());
    }

    private static SettlementException invalid(String message) {
        return new SettlementException(SettlementException.Code.INVALID_REQUEST, message);
    }

    private static SettlementException conflict(String message) {
        return new SettlementException(SettlementException.Code.CONFLICT, message);
    }

    private static SettlementException notFound(String message) {
        return new SettlementException(SettlementException.Code.NOT_FOUND, message);
    }

    public record ActiveRecipient(UUID sellerId, UUID accountId, int profileVersion,
            String countryCode, String currency, String verifiedEmail) {
        @Override
        public String toString() {
            return "ActiveRecipient[sellerId=" + sellerId + ", accountId=" + accountId
                    + ", profileVersion=" + profileVersion + ", verifiedEmail=[REDACTED]]";
        }
    }
}
