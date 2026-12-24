package com.darius.listmanager.sync

import android.content.Context
import android.util.Log
import com.darius.listmanager.BuildConfig
import com.darius.listmanager.data.learning.MatchCounter
import com.darius.listmanager.data.learning.MatchLearningStore
import com.darius.listmanager.data.learning.MetricsBatch
import com.darius.listmanager.data.repository.AuthState
import com.darius.listmanager.network.AliasSuggestionRequest
import com.darius.listmanager.network.ListManagerApi
import com.darius.listmanager.network.MatchMetricsRequest
import com.darius.listmanager.network.RetrofitClient
import com.darius.listmanager.util.NetworkHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import retrofit2.Response

/** Sends what [MatchLearningStore] holds for the signed-in account. Safe to call often. */
class MatchLearningUploader(
    private val store: MatchLearningStore,
    private val api: ListManagerApi = RetrofitClient.api,
    private val currentUserId: () -> Long? = { AuthState.userId.value },
    private val isOnline: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val appVersion: String = BuildConfig.VERSION_NAME,
) {
    suspend fun flush() {
        // A flush already running will send what this one would.
        if (!lock.tryLock()) return
        try {
            val userId = currentUserId() ?: return
            if (!isOnline()) return
            sendCounters(userId)
            sendAliases(userId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Upload failed: ${e.javaClass.simpleName}")
        } finally {
            lock.unlock()
        }
    }

    private suspend fun sendCounters(userId: Long) {
        val time = now()
        // A negative age means the clock was moved back, which must not hold the counts.
        if (time - store.read(userId).lastCounterAttemptAt in 0 until COUNTER_INTERVAL_MS) return
        val batch = store.closeBatch(userId, versionOf(appVersion)) ?: return
        store.markCounterAttempt(userId, time)
        if (finished(userId) { api.reportMatchMetrics(batch.toRequest()) }) {
            store.removeBatch(userId, batch.id)
        }
    }

    /** Oldest first. The first one that has to wait ends this round. */
    private suspend fun sendAliases(userId: Long) {
        for (alias in store.read(userId).aliases) {
            val request = AliasSuggestionRequest(alias.productId, alias.phrase)
            if (!finished(userId) { api.suggestAlias(request) }) return
            store.removeAlias(userId, alias)
        }
    }

    /**
     * True when the item is done with: accepted, or refused in a way no retry can change.
     * Nothing is sent once another account has taken over.
     */
    private suspend fun finished(userId: Long, send: suspend () -> Response<Unit>): Boolean {
        if (currentUserId() != userId) return false
        val response = try {
            send()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return false
        }
        if (response.isSuccessful) return true
        val code = response.code()
        // 401 means the token refresh failed too; the item waits for the next login.
        val dropped = code in 400..499 && code != 401 && code != 408 && code != 429 &&
            !(code == 404 && isMissingRoute(response))
        Log.w(TAG, "Upload answered $code, ${if (dropped) "dropped" else "kept"}")
        return dropped
    }

    /** A server older than this app has no such route. "Product not found" is a real refusal. */
    private fun isMissingRoute(response: Response<Unit>): Boolean =
        response.errorBody()?.string().orEmpty().contains("Not Found")

    private fun MetricsBatch.toRequest(): MatchMetricsRequest {
        fun of(counter: MatchCounter) = counts[counter.key] ?: 0
        return MatchMetricsRequest(
            batch_id = id,
            app_version = appVersion,
            auto_add = of(MatchCounter.AUTO_ADD),
            auto_add_undo = of(MatchCounter.AUTO_ADD_UNDO),
            review_shown = of(MatchCounter.REVIEW_SHOWN),
            review_selected_first = of(MatchCounter.REVIEW_SELECTED_FIRST),
            review_selected_second = of(MatchCounter.REVIEW_SELECTED_SECOND),
            review_selected_third = of(MatchCounter.REVIEW_SELECTED_THIRD),
            review_selected_other = of(MatchCounter.REVIEW_SELECTED_OTHER),
            review_dismissed = of(MatchCounter.REVIEW_DISMISSED),
            unknown_count = of(MatchCounter.UNKNOWN),
        )
    }

    companion object {
        private const val TAG = "MatchLearning"
        internal const val COUNTER_INTERVAL_MS = 15 * 60 * 1000L
        private val lock = Mutex()

        /** The server refuses anything but a plain version string. */
        internal fun versionOf(name: String): String? =
            name.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._+-" }
                .take(50)
                .ifEmpty { null }

        fun create(context: Context): MatchLearningUploader {
            val appContext = context.applicationContext
            return MatchLearningUploader(
                store = MatchLearningStore.create(appContext),
                isOnline = { NetworkHelper.isNetworkAvailable(appContext) },
            )
        }
    }
}
