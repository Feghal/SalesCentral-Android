package com.salescentral.sdk

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.security.MessageDigest

/**
 * What the SDK knows about one unfinished Google Play purchase — a purchase
 * Play lists as PURCHASED but not yet acknowledged / consumed — so the retry
 * loop in [PlayBillingConnector] survives process death (1.4.2, audit I3).
 *
 * Play's own purchase list is the durable queue (an unacknowledged purchase
 * stays listed until it is acknowledged, consumed or refunded); this record
 * adds what Play cannot know: whether the server already applied it, when to
 * try again, and whether it was rejected for good.
 */
internal data class PurchaseRecord(
    val productId: String,
    val state: State,
    /**
     * When the SDK first saw the purchase PURCHASED and unfinished — the start
     * of Play's 3-day acknowledgement window as far as the SDK can tell. (Google
     * starts the window at the PENDING → PURCHASED transition, which can only
     * be earlier, so a window measured from here never ends too soon.)
     */
    val firstSeenAtMs: Long,
    /** Attempts in a row that did not complete (sets the backoff). */
    val failures: Int = 0,
    /** No automatic retry before this time (backoff). 0 = due now. */
    val retryAtMs: Long = 0,
    /** The server's per-receipt code, or the failure, from the last attempt. */
    val lastError: String? = null,
    /** The last attempt failed on the network: retry as soon as connectivity returns. */
    val waitsForNetwork: Boolean = false,
    /**
     * 1.6.3: given up because the server rejected it for good ([ReceiptVerdict.TERMINAL]),
     * whatever its code — a server from 2026-10 can call `verification_failed`
     * final (`retryable: false`). Records from 1.6.2 and older lack it; their
     * [lastError] code decides ([isRejectedForGood]).
     */
    val terminal: Boolean = false,
) {
    /** Given up because the server rejected it for good (not because Play's window passed). */
    val isRejectedForGood: Boolean
        get() = state == State.GIVEN_UP && (terminal || lastError in ReceiptVerdict.TERMINAL_ERRORS)

    enum class State {
        /** The server has not applied it yet: the next attempt uploads it. */
        NOT_APPLIED,

        /** The server applied it but Play was not told yet: the next attempt only acknowledges / consumes. */
        APPLIED,

        /**
         * Never retried again: rejected for good ([lastError] is the server's
         * code — Google refunds it), or Play's window passed. Kept until pruned
         * so the sweep does not upload it again.
         */
        GIVEN_UP,

        /**
         * Acknowledged / consumed. Kept until pruned so a lagging Play cache
         * that still lists it as unfinished does not cause a second upload.
         */
        FINISHED,
    }

    /** Waiting for another attempt (upload or finish). */
    val isPending: Boolean get() = state == State.NOT_APPLIED || state == State.APPLIED

    internal fun toJson(): JSONObject = JSONObject().apply {
        put("productId", productId)
        put("state", state.name)
        put("firstSeenAtMs", firstSeenAtMs)
        put("failures", failures)
        put("retryAtMs", retryAtMs)
        lastError?.let { put("lastError", it) }
        put("waitsForNetwork", waitsForNetwork)
        if (terminal) put("terminal", true)
    }

    companion object {
        /** Null for anything unreadable (a record from a future SDK, a corrupt file): the purchase is then treated as new. */
        internal fun fromJson(o: JSONObject): PurchaseRecord? = try {
            PurchaseRecord(
                productId = o.getString("productId"),
                state = State.valueOf(o.getString("state")),
                firstSeenAtMs = o.getLong("firstSeenAtMs"),
                failures = o.optInt("failures", 0),
                retryAtMs = o.optLong("retryAtMs", 0),
                lastError = JsonUtil.optString(o, "lastError"),
                waitsForNetwork = o.optBoolean("waitsForNetwork", false),
                terminal = o.optBoolean("terminal", false),
            )
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * The [PurchaseRecord]s, keyed by [key] of the purchase token — the token
 * itself is never stored. Thread-safe implementations; the connector only
 * reads and writes under its own processing lock anyway.
 */
internal interface PurchaseLedger {
    fun get(key: String): PurchaseRecord?
    fun put(key: String, record: PurchaseRecord)
    fun remove(key: String)
    fun all(): Map<String, PurchaseRecord>

    companion object {
        /** SHA-256 of the purchase token, hex — what a record is filed under. */
        fun key(purchaseToken: String): String =
            MessageDigest.getInstance("SHA-256").digest(purchaseToken.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}

/** For tests, and for an app that configured no `Context`. */
internal class InMemoryPurchaseLedger : PurchaseLedger {
    private val records = LinkedHashMap<String, PurchaseRecord>()

    override fun get(key: String): PurchaseRecord? = synchronized(records) { records[key] }
    override fun put(key: String, record: PurchaseRecord) = synchronized(records) { records[key] = record }
    override fun remove(key: String) = synchronized(records) { records.remove(key); Unit }
    override fun all(): Map<String, PurchaseRecord> = synchronized(records) { LinkedHashMap(records) }
}

/**
 * The production ledger: app-private `SharedPreferences`
 * (`<package>.centralSales.purchases`), one JSON record per hashed token.
 * Small and short-lived — records are pruned four days after they were
 * created ([PlayBillingConnector] prunes on every sweep).
 */
internal class SharedPrefsPurchaseLedger(context: Context) : PurchaseLedger {

    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(
        "${context.packageName}.centralSales.purchases",
        Context.MODE_PRIVATE,
    )

    override fun get(key: String): PurchaseRecord? =
        prefs.getString(key, null)?.let { decode(it) }

    // apply(), like SharedPrefsTokenStore: purchase() can run on the main
    // thread. A write lost to a process death in the moment before it reaches
    // disk costs at most one extra upload — the server is idempotent on the
    // transaction id, and Play still lists the purchase.
    override fun put(key: String, record: PurchaseRecord) {
        prefs.edit().putString(key, record.toJson().toString()).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    override fun all(): Map<String, PurchaseRecord> =
        prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { decode(it) }?.let { k to it } }.toMap()

    private fun decode(json: String): PurchaseRecord? = try {
        PurchaseRecord.fromJson(JSONObject(json))
    } catch (_: Exception) {
        null
    }
}
