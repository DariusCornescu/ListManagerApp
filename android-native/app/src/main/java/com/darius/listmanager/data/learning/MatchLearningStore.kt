package com.darius.listmanager.data.learning

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.darius.listmanager.data.repository.AuthState
import com.darius.listmanager.util.AliasPhrase
import com.darius.listmanager.util.SensitiveLog
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/** How voice matching did. [key] is the field name in /api/match-metrics. */
enum class MatchCounter(val key: String) {
    AUTO_ADD("auto_add"),
    AUTO_ADD_UNDO("auto_add_undo"),
    REVIEW_SHOWN("review_shown"),
    REVIEW_SELECTED_FIRST("review_selected_first"),
    REVIEW_SELECTED_SECOND("review_selected_second"),
    REVIEW_SELECTED_THIRD("review_selected_third"),
    REVIEW_SELECTED_OTHER("review_selected_other"),
    REVIEW_DISMISSED("review_dismissed"),
    UNKNOWN("unknown_count");

    companion object {
        /** The counter for picking the suggestion at [index], in the order shown. */
        fun selected(index: Int): MatchCounter = when (index) {
            0 -> REVIEW_SELECTED_FIRST
            1 -> REVIEW_SELECTED_SECOND
            2 -> REVIEW_SELECTED_THIRD
            else -> REVIEW_SELECTED_OTHER
        }
    }
}

/** Counts closed for sending. Its id and numbers never change, so a retry is counted once. */
@Serializable
data class MetricsBatch(val id: String, val appVersion: String?, val counts: Map<String, Int>)

/** A phrase someone picked [productId] for, waiting to be suggested as its alias. */
@Serializable
data class PendingAlias(val productId: Long, val phrase: String)

@Serializable
data class AccountLearning(
    val counts: Map<String, Int> = emptyMap(),
    val batch: MetricsBatch? = null,
    val lastCounterAttemptAt: Long = 0,
    val aliases: List<PendingAlias> = emptyList(),
)

/**
 * What voice matching has to report, kept on disk until the server has it. Everything is
 * stored under the account that produced it and only ever sent while that account is signed
 * in. Its preferences file is left out of backups (res/xml).
 */
class MatchLearningStore(
    private val prefs: SharedPreferences,
    private val currentUserId: () -> Long? = { AuthState.userId.value },
    private val newBatchId: () -> String = { UUID.randomUUID().toString() },
) {
    /** Never throws: counting must not get in the way of adding a product. */
    fun count(counter: MatchCounter) {
        val userId = currentUserId() ?: return
        runCatching {
            update(userId) { data ->
                data.copy(counts = data.counts + (counter.key to (data.counts[counter.key] ?: 0) + 1))
            }
        }.onFailure { Log.w(TAG, "Counter not saved: ${it.javaClass.simpleName}") }
    }

    /** Never throws. Queues [phrase] once; past the limit the oldest is dropped. */
    fun suggestAlias(productId: Long, phrase: String) {
        val userId = currentUserId() ?: return
        runCatching {
            val key = AliasPhrase.key(phrase)
            update(userId) { data ->
                val queued = data.aliases.any {
                    it.productId == productId && AliasPhrase.key(it.phrase) == key
                }
                if (queued) data
                else data.copy(aliases = (data.aliases + PendingAlias(productId, phrase)).takeLast(MAX_ALIASES))
            }
            SensitiveLog.d(TAG, "Alias suggestion queued") {
                "Alias suggestion for product $productId: '$phrase'"
            }
        }.onFailure { Log.w(TAG, "Alias suggestion not saved: ${it.javaClass.simpleName}") }
    }

    fun removeAlias(userId: Long, alias: PendingAlias) =
        update(userId) { it.copy(aliases = it.aliases - alias) }

    fun read(userId: Long): AccountLearning = synchronized(lock) {
        val saved = prefs.getString(keyOf(userId), null) ?: return AccountLearning()
        runCatching { json.decodeFromString<AccountLearning>(saved) }.getOrDefault(AccountLearning())
    }

    /**
     * The batch waiting to be sent, or a new one made of what was counted since. Null when
     * there is nothing to report.
     */
    fun closeBatch(userId: Long, appVersion: String?): MetricsBatch? = synchronized(lock) {
        val data = read(userId)
        data.batch?.let { return it }
        if (data.counts.isEmpty()) return null
        val batch = MetricsBatch(
            id = newBatchId(),
            appVersion = appVersion,
            counts = data.counts.mapValues { minOf(it.value, MAX_PER_BATCH) },
        )
        // What doesn't fit the server's limit goes into the next batch.
        val rest = data.counts.mapValues { it.value - MAX_PER_BATCH }.filterValues { it > 0 }
        write(userId, data.copy(counts = rest, batch = batch))
        batch
    }

    fun removeBatch(userId: Long, batchId: String) = update(userId) {
        if (it.batch?.id == batchId) it.copy(batch = null) else it
    }

    fun markCounterAttempt(userId: Long, at: Long) = update(userId) { it.copy(lastCounterAttemptAt = at) }

    private fun update(userId: Long, change: (AccountLearning) -> AccountLearning) {
        synchronized(lock) { write(userId, change(read(userId))) }
    }

    private fun write(userId: Long, data: AccountLearning) {
        prefs.edit().putString(keyOf(userId), json.encodeToString(data)).apply()
    }

    private fun keyOf(userId: Long) = "account_$userId"

    companion object {
        /** Also named in res/xml, which keeps this file out of backups. */
        const val PREFS_NAME = "match_learning"
        private const val TAG = "MatchLearning"
        private const val MAX_PER_BATCH = 10_000
        internal const val MAX_ALIASES = 200
        private val json = Json { ignoreUnknownKeys = true }

        // Shared by every instance: they all read and rewrite the same file.
        private val lock = Any()

        fun create(context: Context) = MatchLearningStore(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        )
    }
}
