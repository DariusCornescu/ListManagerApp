package com.darius.listmanager.data.websocket

import com.darius.listmanager.data.workspace.InventoryEvents
import com.darius.listmanager.data.workspace.SessionEvents

/** Re-reads everything live messages keep up to date, after some may have been missed. */
internal suspend fun pullMissedState(
    loggedIn: Boolean,
    syncNow: () -> Unit,
    pullSession: suspend () -> Unit,
) {
    if (!loggedIn) return
    // Replays queued edits and refreshes the catalog.
    syncNow()
    // Asked for directly too: a sync held back by a queued edit requests no refresh.
    InventoryEvents.requestRefresh()
    // The session screen re-resolves by itself. Elsewhere nobody listens, so pull here.
    if (SessionEvents.refreshRequests.subscriptionCount.value > 0) SessionEvents.requestRefresh()
    else pullSession()
}
