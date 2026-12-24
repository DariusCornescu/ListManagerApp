package com.darius.listmanager.sync

import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SyncWorkRequestTest {

    /** Why this class exists: this exact combination made every immediate sync throw. */
    @Test fun expeditedWithBatteryConstraint_isRejectedByWorkManager() {
        assertThrows(IllegalArgumentException::class.java) {
            OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
        }
    }

    @Test
    @Config(sdk = [31, 35])
    fun immediateRequest_fromAndroid12_isExpedited() {
        assertTrue(SyncWorker.immediateSyncRequest().workSpec.expedited)
    }

    /** Expedited there means a foreground service, and the worker has no notification for one. */
    @Test
    @Config(sdk = [26, 30])
    fun immediateRequest_beforeAndroid12_isNotExpedited() {
        assertFalse(SyncWorker.immediateSyncRequest().workSpec.expedited)
    }

    @Test fun immediateRequest_waitsForNetworkOnly() {
        val constraints = SyncWorker.immediateSyncRequest().workSpec.constraints
        assertEquals(NetworkType.CONNECTED, constraints.requiredNetworkType)
        assertFalse(constraints.requiresBatteryNotLow())
    }
}
