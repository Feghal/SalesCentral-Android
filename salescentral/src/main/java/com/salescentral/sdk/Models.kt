package com.salescentral.sdk

import org.json.JSONObject
import java.math.BigDecimal
import java.time.Instant

// Models that mirror the SalesCentral response shapes. All parsing is
// tolerant — older / leaner server responses that omit optional blocks
// decode to empty defaults instead of failing (mirrors the Swift decoders).

data class SalesUser(
    val id: String,
    val premium: PremiumState,
    val credits: Credits,
    val entitlements: Map<String, Entitlement> = emptyMap(),
    val features: List<String> = emptyList(),
    /**
     * Caller-defined user properties — see [SalesClient.setUserProperty].
     * Values are scalar (string / number / bool). Empty when the user
     * has none set.
     */
    val properties: Map<String, SalesPropertyValue> = emptyMap(),
    val stats: Stats? = null,
) {
    /** Convenience: is the user on any paid tier right now? */
    val isPaid: Boolean get() = premium.isPaid

    /** Convenience: is the user currently in a free trial? (respects expiry) */
    val isInTrial: Boolean get() = premium.isInTrial

    companion object {
        internal fun fromJson(o: JSONObject): SalesUser {
            val premiumObj = o.optJSONObject("premium")
                ?: throw SalesError.Decoding("SalesUser: missing 'premium'")
            val creditsObj = o.optJSONObject("credits")
                ?: throw SalesError.Decoding("SalesUser: missing 'credits'")
            val id = JsonUtil.optString(o, "id")
                ?: throw SalesError.Decoding("SalesUser: missing 'id'")
            return SalesUser(
                id = id,
                premium = PremiumState.fromJson(premiumObj),
                credits = Credits.fromJson(creditsObj),
                entitlements = o.optJSONObject("entitlements")?.let { ents ->
                    ents.keys().asSequence().mapNotNull { key ->
                        ents.optJSONObject(key)?.let { key to Entitlement.fromJson(it) }
                    }.toMap()
                } ?: emptyMap(),
                features = o.optJSONArray("features")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optString(it, "").ifEmpty { null } }
                } ?: emptyList(),
                properties = o.optJSONObject("properties")?.let { props ->
                    props.keys().asSequence().mapNotNull { key ->
                        SalesPropertyValue.from(props.opt(key))?.let { key to it }
                    }.toMap()
                } ?: emptyMap(),
                stats = o.optJSONObject("stats")?.let { Stats.fromJson(it) },
            )
        }
    }
}

data class PremiumState(
    val tier: String,
    val expiresAt: Instant? = null,
    val source: String? = null,
    val isTrial: Boolean? = null,
    val trialEndsAt: Instant? = null,
) {
    /**
     * True when the user currently has paid (non-free) access. Respects
     * [expiresAt]: a lapsed premium reports false immediately — no server
     * round-trip — so a long-running app reflects expiry the moment it
     * passes. A null [expiresAt] means no expiry (e.g. lifetime grant).
     */
    val isPaid: Boolean
        get() {
            if (tier == "free") return false
            val exp = expiresAt ?: return true
            return exp.isAfter(Instant.now())
        }

    /**
     * The effective tier accounting for expiry: the raw [tier] while active,
     * otherwise `"free"`. Use this for tier-gated UI instead of raw [tier].
     */
    val effectiveTier: String get() = if (isPaid) tier else "free"

    /** True while a free trial is currently running (respects [trialEndsAt]). */
    val isInTrial: Boolean
        get() {
            if (isTrial != true) return false
            val ends = trialEndsAt ?: return true
            return ends.isAfter(Instant.now())
        }

    companion object {
        internal fun fromJson(o: JSONObject): PremiumState = PremiumState(
            tier = o.optString("tier", "free"),
            expiresAt = JsonUtil.optDate(o, "expiresAt"),
            source = JsonUtil.optString(o, "source"),
            isTrial = JsonUtil.optBool(o, "isTrial"),
            trialEndsAt = JsonUtil.optDate(o, "trialEndsAt"),
        )
    }
}

data class Credits(
    /** Spendable right now. */
    val balance: Int,
    /**
     * Purchased but still locked — released on the product's drip schedule
     * (e.g. 100/day). 0 when the product grants everything at once.
     */
    val locked: Int = 0,
    /** When the next locked tranche becomes spendable. Null when nothing is locked. */
    val nextUnlockAt: Instant? = null,
    /** Ledger row id of the debit. Present only on [SalesClient.spendCredits] responses. */
    val transactionId: String? = null,
    /**
     * Signed proof of the debit (compact HS256 JWS, ~10-minute expiry).
     * Present only on `spendCredits` responses. For server-delivered work,
     * forward it to YOUR backend, which verifies it offline with the
     * receipt signing secret from the admin panel — see the README's
     * "Charge credits" section.
     */
    val receipt: String? = null,
) {
    companion object {
        internal fun fromJson(o: JSONObject): Credits = Credits(
            balance = JsonUtil.optInt(o, "balance")
                ?: throw SalesError.Decoding("Credits: missing 'balance'"),
            // Tolerate older servers that only send `balance`.
            locked = JsonUtil.optInt(o, "locked") ?: 0,
            nextUnlockAt = JsonUtil.optDate(o, "nextUnlockAt"),
            transactionId = JsonUtil.optString(o, "transactionId"),
            receipt = JsonUtil.optString(o, "receipt"),
        )
    }
}

data class Entitlement(
    val active: Boolean,
    val expiresAt: Instant? = null,
) {
    companion object {
        internal fun fromJson(o: JSONObject): Entitlement = Entitlement(
            active = JsonUtil.optBool(o, "active") ?: false,
            expiresAt = JsonUtil.optDate(o, "expiresAt"),
        )
    }
}

data class Stats(
    val sessionCount: Int? = null,
    val totalSecondsInApp: Int? = null,
    val avgSessionDurationSec: Int? = null,
    val firstSessionAt: Instant? = null,
    val lastSessionAt: Instant? = null,
    val eventCount: Int? = null,
    val lifetimePurchaseCents: Int? = null,
    val lifetimeRefundedCents: Int? = null,
) {
    companion object {
        internal fun fromJson(o: JSONObject): Stats = Stats(
            sessionCount = JsonUtil.optInt(o, "sessionCount"),
            totalSecondsInApp = JsonUtil.optInt(o, "totalSecondsInApp"),
            avgSessionDurationSec = JsonUtil.optInt(o, "avgSessionDurationSec"),
            firstSessionAt = JsonUtil.optDate(o, "firstSessionAt"),
            lastSessionAt = JsonUtil.optDate(o, "lastSessionAt"),
            eventCount = JsonUtil.optInt(o, "eventCount"),
            lifetimePurchaseCents = JsonUtil.optInt(o, "lifetimePurchaseCents"),
            lifetimeRefundedCents = JsonUtil.optInt(o, "lifetimeRefundedCents"),
        )
    }
}

/**
 * Retention-reward claim status — configured per app in the admin
 * (App settings → Retention rewards) and refreshed on every `ensureUser`
 * / restore round-trip plus every [SalesClient.claimReward] call.
 */
data class RetentionStatus(
    /** Feature switched on for this app at all. */
    val enabled: Boolean = false,
    /** Whether [SalesClient.claimReward] would succeed right now. */
    val available: Boolean = false,
    /** Why not, when `available == false`: "disabled" / "audience" / "already_claimed". */
    val reason: String? = null,
    /** "daily" or "streak". */
    val mode: String? = null,
    /** Credits granted per successful claim. */
    val dailyAmount: Int? = null,
    /** Streak mode only — days in a full cycle. */
    val streakLength: Int? = null,
    /** Streak mode only — extra credits on the cycle's final day. */
    val streakBonusAmount: Int? = null,
    /** Consecutive days claimed (includes today once claimed). */
    val streak: Int? = null,
    /** 1-based day the NEXT claim lands on ("Day 3 of 7"). */
    val nextStreakDay: Int? = null,
    /** What the next claim grants, excluding any bonus. */
    val nextAmount: Int? = null,
    /** Bonus included in the next claim (0 when none). */
    val nextBonus: Int? = null,
    val claimedToday: Boolean? = null,
    /** When the user can claim again. Null = claimable now. */
    val nextClaimAt: Instant? = null,
) {
    companion object {
        internal fun fromJson(o: JSONObject): RetentionStatus = RetentionStatus(
            enabled = JsonUtil.optBool(o, "enabled") ?: false,
            available = JsonUtil.optBool(o, "available") ?: false,
            reason = JsonUtil.optString(o, "reason"),
            mode = JsonUtil.optString(o, "mode"),
            dailyAmount = JsonUtil.optInt(o, "dailyAmount"),
            streakLength = JsonUtil.optInt(o, "streakLength"),
            streakBonusAmount = JsonUtil.optInt(o, "streakBonusAmount"),
            streak = JsonUtil.optInt(o, "streak"),
            nextStreakDay = JsonUtil.optInt(o, "nextStreakDay"),
            nextAmount = JsonUtil.optInt(o, "nextAmount"),
            nextBonus = JsonUtil.optInt(o, "nextBonus"),
            claimedToday = JsonUtil.optBool(o, "claimedToday"),
            nextClaimAt = JsonUtil.optDate(o, "nextClaimAt"),
        )
    }
}

/** Result of a successful [SalesClient.claimReward] call. */
data class RetentionClaimResult(
    val granted: Granted,
    /** Post-claim status — `available` will be false until the next UTC day. */
    val retention: RetentionStatus?,
    /** Post-claim credit state (balance + any drip-locked pool). */
    val credits: Credits,
) {
    data class Granted(
        /** The daily reward portion. */
        val amount: Int,
        /** Streak-completion bonus included in this claim (0 when none). */
        val bonus: Int,
        /** amount + bonus — what actually landed on the balance. */
        val total: Int,
        /** 1-based streak position this claim landed on. */
        val streakDay: Int,
    )

    companion object {
        internal fun fromJson(o: JSONObject): RetentionClaimResult {
            val g = o.optJSONObject("granted")
                ?: throw SalesError.Decoding("RetentionClaimResult: missing 'granted'")
            return RetentionClaimResult(
                granted = Granted(
                    amount = JsonUtil.optInt(g, "amount") ?: 0,
                    bonus = JsonUtil.optInt(g, "bonus") ?: 0,
                    total = JsonUtil.optInt(g, "total") ?: 0,
                    streakDay = JsonUtil.optInt(g, "streakDay") ?: 0,
                ),
                retention = o.optJSONObject("retention")?.let { RetentionStatus.fromJson(it) },
                // The claim response carries balance / locked / nextUnlockAt flat
                // at the top level — same shape spendCredits returns.
                credits = Credits.fromJson(o),
            )
        }
    }
}

/** 1.7.0: premium a promo code granted — [tier] until [expiresAt]; a null [expiresAt] is lifetime. */
data class PromoPremiumGrant(val tier: String, val expiresAt: Instant?) {
    val isLifetime: Boolean get() = expiresAt == null

    companion object {
        internal fun fromJson(o: JSONObject): PromoPremiumGrant = PromoPremiumGrant(
            tier = JsonUtil.optString(o, "tier") ?: "pro",
            expiresAt = JsonUtil.optDate(o, "expiresAt"),
        )
    }
}

/** 1.7.0: why a code's premium was not applied — the user already had it. */
enum class PromoPremiumSkip(internal val wire: String) {
    SUBSCRIBER("subscriber"),
    LIFETIME("lifetime");

    companion object {
        internal fun fromWire(raw: String?): PromoPremiumSkip? = entries.firstOrNull { it.wire == raw }
    }
}

/** 1.7.0: one redemption — what it granted and when. */
data class PromoRedemption(
    val id: String,
    val code: String,
    val campaign: String?,
    val credits: Int,
    val premium: PromoPremiumGrant?,
    val premiumSkipped: PromoPremiumSkip?,
    val redeemedAt: Instant?,
) {
    companion object {
        internal fun fromJson(o: JSONObject): PromoRedemption = PromoRedemption(
            id = JsonUtil.optString(o, "id") ?: "",
            code = JsonUtil.optString(o, "code") ?: "",
            campaign = JsonUtil.optString(o, "campaign"),
            credits = JsonUtil.optInt(o, "credits") ?: 0,
            premium = o.optJSONObject("premium")?.let { PromoPremiumGrant.fromJson(it) },
            premiumSkipped = PromoPremiumSkip.fromWire(JsonUtil.optString(o, "premiumSkipped")),
            redeemedAt = JsonUtil.optDate(o, "redeemedAt"),
        )
    }
}

/** 1.7.0: why a code was not redeemed. [UNKNOWN] is a reason this SDK does not know yet — see `rawReason`. */
enum class PromoRejectReason(internal val wire: String) {
    INVALID_CODE("invalid_code"),
    NOT_STARTED("code_not_started"),
    EXPIRED("code_expired"),
    USED_UP("code_used_up"),
    ALREADY_REDEEMED("already_redeemed"),
    ALREADY_REDEEMED_BATCH("already_redeemed_batch"),
    ALREADY_PREMIUM("already_premium"),
    TOO_MANY_ATTEMPTS("too_many_attempts"),
    NOT_ELIGIBLE("not_eligible"),
    UNKNOWN("");

    companion object {
        internal fun fromWire(raw: String?): PromoRejectReason =
            entries.firstOrNull { it != UNKNOWN && it.wire == raw } ?: UNKNOWN
    }
}

/**
 * The answer of [SalesClient.linkAccount]. [switched] is true when the phone adopted the account
 * holder's session; [user] is that holder (or the phone's own user when not switched). The session
 * token the server returns is adopted inside the SDK and never exposed here.
 */
data class LinkAccountResult(val switched: Boolean, val user: SalesUser)

/**
 * 1.7.0: the answer of [SalesClient.redeemPromoCode]. Every business outcome is a value here; only
 * transport / server failures throw ([SalesError]).
 */
sealed interface PromoRedemptionResult {
    /** Redeemed: [user] is the server's fresh user (premium + credits already include the reward). */
    data class Redeemed(val redemption: PromoRedemption, val user: SalesUser?) : PromoRedemptionResult

    /** Not redeemed. [previous] is the earlier redemption for [PromoRejectReason.ALREADY_REDEEMED]. */
    data class Rejected(
        val reason: PromoRejectReason,
        val rawReason: String,
        val retryAfterSeconds: Long?,
        val previous: PromoRedemption?,
    ) : PromoRedemptionResult

    companion object {
        internal fun fromJson(o: JSONObject): PromoRedemptionResult =
            if (o.optBoolean("ok", false)) {
                val r = o.optJSONObject("redemption")
                    ?: throw SalesError.Decoding("PromoRedemptionResult: missing 'redemption'")
                Redeemed(PromoRedemption.fromJson(r), o.optJSONObject("user")?.let { SalesUser.fromJson(it) })
            } else {
                val raw = JsonUtil.optString(o, "error") ?: ""
                Rejected(
                    reason = PromoRejectReason.fromWire(raw),
                    rawReason = raw,
                    retryAfterSeconds = if (o.has("retryAfterSeconds") && !o.isNull("retryAfterSeconds")) o.optLong("retryAfterSeconds") else null,
                    previous = o.optJSONObject("redemption")?.let { PromoRedemption.fromJson(it) },
                )
            }
    }
}

/**
 * One subscription as `GET /subscriptions/current` reports it.
 *
 * [status] is the RENEWAL state: `active`, `cancelled` (renewal off, paid
 * through [expiresAt]), `billing_retry` (a renewal failed and the store is
 * retrying the charge — both Google Play's grace period AND its account hold
 * read this way), `expired`. Since 1.6.3 the billing-retry details the server
 * has always sent are here too, with explicit flags, so an app need not infer
 * a hold from the premium state:
 *  - [isInGracePeriod] — the renewal failed, access continues until
 *    [gracePeriodExpiresAt]: ask the user to fix their payment method;
 *  - [isOnHold] — the renewal failed and there is NO access, but the store is
 *    still retrying: fixing the payment method restores the subscription — no
 *    new purchase (Google Play's account hold; on Apple data, billing retry
 *    after the grace period). Never sell a second subscription over it;
 *  - [isPaused] — paused by the subscriber (Google Play): no access until
 *    [autoResumeAt]. A paused subscription is not
 *    [CurrentSubscriptionResponse.subscription] but its
 *    [CurrentSubscriptionResponse.pausedSubscription].
 * The flags read the clock, like [PremiumState.isPaid]. Against a server from
 * before 2026-10 [autoResumeAt] (and so [isPaused]) is never set.
 */
data class SubscriptionDetail(
    val id: String,
    val productId: String,
    val status: String,
    val isInTrial: Boolean? = null,
    val trialEndsAt: Instant? = null,
    val expiresAt: Instant? = null,
    val isAutoRenewing: Boolean = false,
    val environment: String = "",
    /** 1.6.3: when the renewal failed; non-null while the store is retrying the charge. */
    val billingIssueDetectedAt: Instant? = null,
    /** 1.6.3: end of the grace period — access continues until then. Null outside grace (and in account hold). */
    val gracePeriodExpiresAt: Instant? = null,
    /** 1.6.3: the server's own "still retrying the charge" (at most 60 days after the failure); null on older servers. */
    val isInBillingRetry: Boolean? = null,
    /** 1.6.3: Google Play only — when a PAUSED subscription resumes. Null unless paused. */
    val autoResumeAt: Instant? = null,
    /** `"freekassa"`, `"google_play"` or `"apple"`; null against a server from before the web payment. */
    val platform: String? = null,
    /** FreeKassa rows only: the product's display name. */
    val displayName: String? = null,
    /**
     * FreeKassa rows only: when the next charge is tried. Cancelling does not clear it (it stays
     * the period end), so hide it when [isAutoRenewing] is false.
     */
    val nextChargeAt: Instant? = null,
    /** FreeKassa rows only: what each renewal charges. */
    val price: WebPrice? = null,
    /** FreeKassa rows only: failed renewal charges so far (the server gives up at 3). */
    val failedAttempts: Int? = null,
) {
    /** This subscription is paid on the web (FreeKassa): cancel and resume go through [SalesClient.cancelWebSubscription] / [SalesClient.resumeWebSubscription]. */
    val isWeb: Boolean get() = platform == PLATFORM_FREEKASSA

    /** 1.6.3: the renewal failed and access continues until [gracePeriodExpiresAt] (respects the clock). */
    val isInGracePeriod: Boolean
        get() = status == STATUS_BILLING_RETRY && gracePeriodExpiresAt?.isAfter(Instant.now()) == true

    /**
     * 1.6.3: the renewal failed, there is no access, and the store is still
     * retrying the charge — Google Play's account hold (and a grace period whose
     * end has passed until the server reads Google again), or on Apple data a
     * billing retry after grace (`expired` while [isInBillingRetry]).
     */
    val isOnHold: Boolean
        get() = !isInGracePeriod && !isPaused && when (status) {
            STATUS_BILLING_RETRY -> true
            STATUS_EXPIRED -> isInBillingRetry ?: billingIssueStillOpen()
            else -> false
        }

    /** 1.6.3: paused by the subscriber (Google Play); resumes at [autoResumeAt]. */
    val isPaused: Boolean get() = autoResumeAt != null

    private fun billingIssueStillOpen(): Boolean =
        billingIssueDetectedAt?.isAfter(Instant.now().minus(java.time.Duration.ofDays(60))) == true

    companion object {
        private const val STATUS_BILLING_RETRY = "billing_retry"
        private const val STATUS_EXPIRED = "expired"
        private const val PLATFORM_FREEKASSA = "freekassa"

        internal fun fromJson(o: JSONObject): SubscriptionDetail = SubscriptionDetail(
            id = o.optString("id", ""),
            productId = o.optString("productId", ""),
            status = o.optString("status", ""),
            isInTrial = JsonUtil.optBool(o, "isInTrial"),
            trialEndsAt = JsonUtil.optDate(o, "trialEndsAt"),
            expiresAt = JsonUtil.optDate(o, "expiresAt"),
            isAutoRenewing = JsonUtil.optBool(o, "isAutoRenewing") ?: false,
            environment = o.optString("environment", ""),
            billingIssueDetectedAt = JsonUtil.optDate(o, "billingIssueDetectedAt"),
            gracePeriodExpiresAt = JsonUtil.optDate(o, "gracePeriodExpiresAt"),
            isInBillingRetry = JsonUtil.optBool(o, "isInBillingRetry"),
            autoResumeAt = JsonUtil.optDate(o, "autoResumeAt"),
            platform = JsonUtil.optString(o, "platform"),
            displayName = JsonUtil.optString(o, "displayName"),
            nextChargeAt = JsonUtil.optDate(o, "nextChargeAt"),
            price = o.optJSONObject("price")?.let { WebPrice.fromJson(it) },
            failedAttempts = JsonUtil.optInt(o, "failedAttempts"),
        )
    }
}

data class CurrentSubscriptionResponse(
    val subscription: SubscriptionDetail?,
    val premium: PremiumState,
    /**
     * 1.6.3: a Google Play subscription the user PAUSED — no access, not
     * [subscription] (null then, as before), resuming at its
     * [SubscriptionDetail.autoResumeAt]. Null otherwise, and on servers from
     * before 2026-10.
     */
    val pausedSubscription: SubscriptionDetail? = null,
) {
    companion object {
        internal fun fromJson(o: JSONObject): CurrentSubscriptionResponse = CurrentSubscriptionResponse(
            subscription = o.optJSONObject("subscription")?.let { SubscriptionDetail.fromJson(it) },
            premium = o.optJSONObject("premium")?.let { PremiumState.fromJson(it) }
                ?: throw SalesError.Decoding("CurrentSubscriptionResponse: missing 'premium'"),
            pausedSubscription = o.optJSONObject("pausedSubscription")?.let { SubscriptionDetail.fromJson(it) },
        )
    }
}

data class AppliedReceipt(
    val ok: Boolean,
    val transactionId: String? = null,
    val originalTransactionId: String? = null,
    val productId: String? = null,
    val alreadyProcessed: Boolean? = null,
    val effects: List<SalesAnyValue>? = null,
    val error: String? = null,
    /**
     * True when the server acknowledged this Google Play purchase itself
     * (its acknowledge backstop, added alongside SDK 1.4.2); null when it did
     * not say — then the SDK acknowledges it. A consumable is consumed either
     * way.
     */
    val acknowledged: Boolean? = null,
    /**
     * 1.6.3: on a receipt the server did NOT apply (`ok: false`), whether a
     * later upload of it could still be applied — the server's word
     * (2026-10). `false` for a purchase that is lapsed, refunded or unusable,
     * and for a purchase token Google does not know (`verification_failed`,
     * which used to cover transient failures too). Null on older servers: then
     * [error] decides ([ReceiptVerdict]).
     */
    val retryable: Boolean? = null,
) {
    companion object {
        internal fun fromJson(o: JSONObject): AppliedReceipt = AppliedReceipt(
            ok = JsonUtil.optBool(o, "ok") ?: false,
            transactionId = JsonUtil.optString(o, "transactionId"),
            originalTransactionId = JsonUtil.optString(o, "originalTransactionId"),
            productId = JsonUtil.optString(o, "productId"),
            alreadyProcessed = JsonUtil.optBool(o, "alreadyProcessed"),
            effects = o.optJSONArray("effects")?.let { arr ->
                (0 until arr.length()).map { SalesAnyValue.from(arr.opt(it)) }
            },
            error = JsonUtil.optString(o, "error"),
            acknowledged = JsonUtil.optBool(o, "acknowledged"),
            retryable = JsonUtil.optBool(o, "retryable"),
        )
    }
}

/** Response shape for the applyPurchases endpoint. */
data class ApplyResult(
    val applied: List<AppliedReceipt>,
    val user: SalesUser?,
) {
    companion object {
        internal fun fromJson(o: JSONObject): ApplyResult = ApplyResult(
            applied = o.optJSONArray("applied")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { AppliedReceipt.fromJson(it) }
                }
            } ?: emptyList(),
            user = o.optJSONObject("user")?.let { SalesUser.fromJson(it) },
        )
    }
}

/** Response shape for the restoreUser endpoint. */
data class RestoreResult(
    val token: String,
    val user: SalesUser,
    val restored: Boolean,
    val applied: List<AppliedReceipt>,
    /**
     * SKUs registered for this app in the admin. May be null on older
     * servers that don't ship the product-prefetch feature.
     */
    val products: List<SalesProduct>? = null,
    /**
     * Bundled paywalls / remote config / variant assignments. May be null
     * on older servers; the SDK then falls back to whatever it already had
     * cached.
     */
    val paywalls: List<SalesPaywall>? = null,
    val remoteConfig: Map<String, SalesAnyValue>? = null,
    val experimentAssignments: Map<String, String>? = null,
) {
    companion object {
        internal fun fromJson(o: JSONObject): RestoreResult = RestoreResult(
            token = o.optString("token", ""),
            user = o.optJSONObject("user")?.let { SalesUser.fromJson(it) }
                ?: throw SalesError.Decoding("RestoreResult: missing 'user'"),
            restored = JsonUtil.optBool(o, "restored") ?: false,
            applied = o.optJSONArray("applied")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { AppliedReceipt.fromJson(it) }
                }
            } ?: emptyList(),
            products = o.optJSONArray("products")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { SalesProduct.fromJson(it) }
                }
            },
            paywalls = o.optJSONArray("paywalls")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { SalesPaywall.fromJson(it) }
                }
            },
            remoteConfig = o.optJSONObject("remoteConfig")?.let { SalesAnyValue.mapFrom(it) },
            experimentAssignments = o.optJSONObject("experimentAssignments")?.let { ea ->
                ea.keys().asSequence().mapNotNull { key ->
                    JsonUtil.optString(ea, key)?.let { key to it }
                }.toMap()
            },
        )
    }
}

/** A web price: [amount] exactly as the server's JSON number was written, in ISO [currency]. */
data class WebPrice(val amount: BigDecimal, val currency: String) {
    companion object {
        /** Null without a numeric `amount`; the currency defaults to RUB like [WebProduct]'s. */
        internal fun fromJson(o: JSONObject): WebPrice? {
            val amount = (o.opt("amount") as? Number)?.let { runCatching { BigDecimal(it.toString()) }.getOrNull() }
                ?: return null
            return WebPrice(amount, JsonUtil.optString(o, "currency") ?: "RUB")
        }
    }
}

/**
 * The caller's FreeKassa subscription after [SalesClient.cancelWebSubscription] or
 * [SalesClient.resumeWebSubscription]: the server's answer, passed through unchanged. Cancelling an
 * `active` subscription gives `cancelled` with [isAutoRenewing] false; cancelling a `billing_retry`
 * one keeps that status and only stops the renewal. Neither clears [nextChargeAt]: it still names
 * the charge that will no longer happen, so callers must hide it when [isAutoRenewing] is false.
 */
data class WebSubscription(
    val productId: String,
    val displayName: String,
    val status: String,
    val isAutoRenewing: Boolean,
    val expiresAt: Instant?,
    val nextChargeAt: Instant?,
    val gracePeriodExpiresAt: Instant?,
    val price: WebPrice?,
    val failedAttempts: Int,
) {
    companion object {
        internal fun fromJson(o: JSONObject): WebSubscription = WebSubscription(
            productId = o.optString("productId", ""),
            displayName = JsonUtil.optString(o, "displayName") ?: o.optString("productId", ""),
            status = o.optString("status", ""),
            isAutoRenewing = JsonUtil.optBool(o, "isAutoRenewing") ?: false,
            expiresAt = JsonUtil.optDate(o, "expiresAt"),
            nextChargeAt = JsonUtil.optDate(o, "nextChargeAt"),
            gracePeriodExpiresAt = JsonUtil.optDate(o, "gracePeriodExpiresAt"),
            price = o.optJSONObject("price")?.let { WebPrice.fromJson(it) },
            failedAttempts = JsonUtil.optInt(o, "failedAttempts") ?: 0,
        )
    }
}

/**
 * A product sold on the web (FreeKassa), from the bootstrap's `webCheckout`.
 * [period] is the renewal period of an auto-renewing subscription (`"month"`),
 * [durationDays] the length of a pass; [androidOnly] marks a product that only
 * the Android app sells (a consumable).
 */
data class WebProduct(
    val productId: String,
    val type: String,
    val displayName: String,
    val description: String,
    val effects: List<ProductEffect>,
    val price: WebPrice,
    val period: String?,
    val durationDays: Int?,
    val androidOnly: Boolean,
) {
    val isSubscription: Boolean
        get() = type == SalesProduct.TYPE_AUTO_RENEWABLE_SUBSCRIPTION || type == SalesProduct.TYPE_LEGACY_SUBSCRIPTION

    /** A non-renewing subscription: a pass of [durationDays] paid once. */
    val isPass: Boolean get() = type == SalesProduct.TYPE_NON_RENEWING_SUBSCRIPTION

    val isConsumable: Boolean get() = type == SalesProduct.TYPE_CONSUMABLE

    companion object {
        /** Null for an entry without a `productId` or a numeric `price.amount`. */
        internal fun fromJson(o: JSONObject): WebProduct? {
            val productId = JsonUtil.optString(o, "productId")?.takeIf { it.isNotEmpty() } ?: return null
            val priceObj = o.optJSONObject("price") ?: return null
            val amount = (priceObj.opt("amount") as? Number)?.let { runCatching { BigDecimal(it.toString()) }.getOrNull() }
                ?: return null
            return WebProduct(
                productId = productId,
                type = o.optString("type", ""),
                displayName = o.optString("displayName", ""),
                description = o.optString("description", ""),
                effects = o.optJSONArray("effects")?.let { arr ->
                    (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { ProductEffect.fromJson(it) } }
                } ?: emptyList(),
                price = WebPrice(amount, JsonUtil.optString(priceObj, "currency") ?: "RUB"),
                period = JsonUtil.optString(o, "period"),
                durationDays = JsonUtil.optInt(o, "durationDays"),
                androidOnly = JsonUtil.optBool(o, "androidOnly") ?: false,
            )
        }
    }
}

/** The bootstrap's `webCheckout`: the web [provider] and what it sells. Absent when this user is not offered web payment. */
data class WebCheckout(val provider: String, val products: List<WebProduct>) {
    companion object {
        internal fun fromJson(o: JSONObject): WebCheckout = WebCheckout(
            provider = JsonUtil.optString(o, "provider") ?: "freekassa",
            products = o.optJSONArray("products")?.let { arr ->
                (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { WebProduct.fromJson(it) } }
            } ?: emptyList(),
        )
    }
}
