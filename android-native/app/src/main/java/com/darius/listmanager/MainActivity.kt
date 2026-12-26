package com.darius.listmanager

import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import com.darius.listmanager.data.local.AppDatabase
import com.darius.listmanager.data.local.entity.DistributorEntity
import com.darius.listmanager.data.local.entity.ProductEntity
import com.darius.listmanager.data.local.entity.SessionItemEntity
import com.darius.listmanager.data.repository.*
import com.darius.listmanager.data.websocket.CoalescedRefresh
import com.darius.listmanager.data.websocket.WebSocketService
import com.darius.listmanager.data.websocket.pullMissedState
import com.darius.listmanager.data.workspace.InventoryEvents
import com.darius.listmanager.data.workspace.SessionEvents
import com.darius.listmanager.data.websocket.WebSocketMessage
import com.darius.listmanager.data.websocket.WebSocketState
import com.darius.listmanager.network.RetrofitClient
import com.darius.listmanager.sync.SyncService
import com.darius.listmanager.sync.SyncWorkManager
import com.darius.listmanager.sync.SyncWorker
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.darius.listmanager.data.settings.AppSettings
import com.darius.listmanager.data.settings.usesDarkTheme
import com.darius.listmanager.ui.theme.AppTheme
import kotlinx.coroutines.Dispatchers
import com.darius.listmanager.data.repository.SessionWriteCoordinator
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    
    private val webSocketService = WebSocketService.getInstance()
    private lateinit var syncService: SyncService
    private lateinit var database: AppDatabase
    private val sessionPull = CoalescedRefresh(lifecycleScope, ::pullSessionItems)
    
    companion object { private const val TAG = "MainActivity"}
    
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Before Android 11 the keyboard reaches Compose's insets only when the window resizes.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        
        Log.d(TAG, "MainActivity starting...")
        database = AppDatabase.getInstance(applicationContext)
        syncService = SyncService(applicationContext)
        
        // Set auth token for Retrofit if available
        syncService.getAuthToken()?.let { token ->
            RetrofitClient.setAuthToken(token)
        }

        // Restore observable login state from persisted token
        if (syncService.isLoggedIn()) {
            val authPrefs = getSharedPreferences("auth", 0)
            com.darius.listmanager.data.repository.AuthState.setLoggedIn(
                true,
                authPrefs.getString("saved_username", null),
                syncService.getAuthenticatedUserId(),
            )
            // Last-known role so role-gated UI (catalog editing) works offline
            // too; the server refresh overwrites it as soon as we're reachable.
            // Guarded so a live in-memory role is never downgraded by disk.
            if (com.darius.listmanager.data.repository.AuthState.role.value == null) {
                com.darius.listmanager.data.repository.AuthState.setRole(
                    authPrefs.getString("saved_role", null)
                )
            }
        }

        // Handle token expiry (HTTP 401 on an authenticated request): clear session,
        // disconnect the WebSocket and signal the app to route to login.
        RetrofitClient.onUnauthorized = {
            Log.w(TAG, "Received 401 - session expired, clearing auth")
            syncService.clearAuthToken()
            webSocketService.disconnect()
            com.darius.listmanager.data.repository.AuthState.notifySessionExpired()
        }

        // A refresh on a cold start may follow a socket refused for its expired token.
        RetrofitClient.onTokenRefreshed = { token -> webSocketService.connect(token) }

        // A refused socket token says nothing about why. An authenticated request does:
        // its 401 either refreshes the token, which reconnects above, or ends the login.
        webSocketService.onTokenRejected = {
            lifecycleScope.launch {
                runCatching { RetrofitClient.api.getPresence() }
                    .onFailure { Log.d(TAG, "Token check after a refused socket failed: ${it.message}") }
            }
        }

        SyncWorkManager.initialize(applicationContext)
        Log.d(TAG, "SyncWorkManager initialized")
        
        setupWebSocket()

        setContent {
            val settings = remember { AppSettings.getInstance(this) }
            val themeMode by settings.themeMode.collectAsState()
            AppTheme(darkTheme = usesDarkTheme(themeMode, isSystemInDarkTheme())) {
                AppContent()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Messages still on their way to this activity are gone with it.
        webSocketService.requestResync()
    }

    override fun onResume() {
        super.onResume()
        // The SDK shows its dialog over a visible activity, so the check starts here.
        com.darius.listmanager.util.AppUpdates.checkIfDue(this)
    }

    private fun setupWebSocket() {
        lifecycleScope.launch {
            val token = getAuthToken()
            
            if (token != null) {
                Log.d(TAG, "Connecting WebSocket with token...")
                webSocketService.connect(token)
                webSocketService.connectionState.collect { state ->
                    when (state) {
                        is WebSocketState.Connected -> { Log.d(TAG, "WebSocket connected successfully") }
                        is WebSocketState.Connecting -> { Log.d(TAG, "WebSocket connecting...") }
                        is WebSocketState.Disconnected -> { Log.d(TAG, "WebSocket disconnected") }
                        is WebSocketState.Error -> { Log.e(TAG, "WebSocket error: ${state.message}") }
                    }
                }
            } else {
                Log.d(TAG, "No auth token found - WebSocket not started")
                Log.d(TAG, "WebSocket will connect after login")
            }
        }
        
        lifecycleScope.launch {
            webSocketService.collectResyncs {
                pullMissedState(
                    loggedIn = syncService.isLoggedIn(),
                    syncNow = {
                        // Directly too: the worker may be waiting out an earlier failure.
                        SessionWriteCoordinator.outbox.requestSend()
                        SyncWorker.scheduleImmediateSync(this@MainActivity)
                    },
                    pullSession = ::pullCurrentSession,
                )
            }
        }

        // Collect WebSocket messages and update local database
        lifecycleScope.launch {
            webSocketService.messages.collect { message ->
                when (message) {
                    is WebSocketMessage.CatalogChanged -> {
                        SyncWorker.scheduleImmediateSync(this@MainActivity)
                    }

                    is WebSocketMessage.DistributorCreated -> {
                        Log.d(TAG, "WS: Distributor created - ${message.distributorName}")
                        updateLocalDistributor(message.distributorId, message.distributorName)
                    }
                    
                    is WebSocketMessage.DistributorUpdated -> {
                        Log.d(TAG, "WS: Distributor updated - ${message.distributorName}")
                        updateLocalDistributor(message.distributorId, message.distributorName)
                    }
                    
                    is WebSocketMessage.DistributorDeleted -> {
                        Log.d(TAG, "WS: Distributor deleted - ID ${message.distributorId}")
                        deleteLocalDistributor(message.distributorId)
                    }
                    
                    is WebSocketMessage.ProductCreated -> {
                        Log.d(TAG, "WS: Product created - ${message.productName}")
                        updateLocalProduct( message.productId, message.productName, message.distributorId,  message.aliases )
                    }
                    
                    is WebSocketMessage.ProductUpdated -> {
                        Log.d(TAG, "WS: Product updated - ${message.productName}")
                        updateLocalProduct(message.productId, message.productName, message.distributorId, message.aliases )
                    }
                    
                    is WebSocketMessage.ProductDeleted -> {
                        Log.d(TAG, "WS: Product deleted - ID ${message.productId}")
                        deleteLocalProduct(message.productId)
                    }
                    
                    is WebSocketMessage.ConnectionStatus -> {
                        Log.d(TAG, "WS: ${message.message}")
                    }
                    
                    // ==== SESSION MESSAGES - Real-time sync pentru multi-device ====

                    is WebSocketMessage.SessionItemAdded -> {
                        Log.d(TAG, "WS: Session item added - ${message.productName} x${message.quantity}")
                        updateLocalSessionItem( message.sessionId, message.itemId, message.productId, message.quantity, message.version )
                    }
                    
                    is WebSocketMessage.SessionItemUpdated -> {
                        Log.d(TAG, "WS: Session item updated - ${message.productName}: ${message.oldQuantity} → ${message.newQuantity}")
                        updateLocalSessionItem( message.sessionId, message.itemId, message.productId, message.newQuantity, message.version )
                    }
                    
                    is WebSocketMessage.SessionItemDeleted -> {
                        Log.d(TAG, "WS: Session item deleted - ${message.productName}")
                        deleteLocalSessionItem(message.itemId)
                    }
                    
                    is WebSocketMessage.SessionCleared -> {
                        Log.d(TAG, "WS: Session cleared - ID ${message.sessionId}")
                        clearLocalSession(message.sessionId)
                    }
                    
                    is WebSocketMessage.SessionCompleted -> {
                        Log.d(TAG, "WS: Session completed - ID ${message.sessionId}")
                        completeLocalSession(message.sessionId)
                    }

                    is WebSocketMessage.InventoryChanged -> InventoryEvents.requestRefresh()

                    is WebSocketMessage.SessionCreated -> {
                        Log.d(TAG, "WS: Session created - ${message.sessionName}")
                        SessionEvents.requestRefresh()
                    }
                    else -> { }
                }
            }
        }
    }
    
    // ===== DATABASE UPDATE FUNCTIONS FOR WEBSOCKET MESSAGES =====
    
    private suspend fun updateLocalDistributor(id: Long, name: String) {
        withContext(Dispatchers.IO) {
            try {
                val entity = DistributorEntity(id = id, distributorName = name)
                database.distributorDao().upsert(entity)
                Log.d(TAG, "Local DB: Upserted distributor $id - $name")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to update local distributor: ${e.message}", e)
            }
        }
    }
    
    private suspend fun deleteLocalDistributor(id: Long) {
        withContext(Dispatchers.IO) {
            try {
                database.distributorDao().deleteById(id)
                Log.d(TAG, "Local DB: Deleted distributor $id")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete local distributor: ${e.message}", e)
            }
        }
    }
    
    private suspend fun updateLocalProduct(id: Long, name: String, distributorId: Long, aliases: String?) {
        withContext(Dispatchers.IO) {
            try {
                val entity = ProductEntity(
                    id = id, 
                    name = name, 
                    distributorId = distributorId, 
                    aliases = aliases
                )
                database.productDao().insert(entity)
                Log.d(TAG, "Local DB: Upserted product $id - $name")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to update local product: ${e.message}", e)
            }
        }
    }
    
    private suspend fun deleteLocalProduct(id: Long) {
        withContext(Dispatchers.IO) {
            try {
                database.productDao().deleteById(id)
                Log.d(TAG, "Local DB: Deleted product $id")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete local product: ${e.message}", e)
            }
        }
    }
    
    // ===== SESSION ITEM UPDATE FUNCTIONS FOR WEBSOCKET =====
    
    private fun updateLocalSessionItem(sessionId: Long, itemId: Long, productId: Long, quantity: Int, version: Int) {
        refreshSessionItems(sessionId)
    }

    private fun deleteLocalSessionItem(itemId: Long) {
        lifecycleScope.launch {
            database.sessionItemDao().getById(itemId)?.let { refreshSessionItems(it.sessionId) }
        }
    }

    /** A burst of item messages needs one more pull, not one each. */
    private fun refreshSessionItems(sessionId: Long) = sessionPull.request(sessionId)

    private suspend fun pullCurrentSession() {
        // Without the account id the pull would land in the guest's cache.
        if (com.darius.listmanager.data.repository.AuthState.userId.value == null) return
        val workspace = com.darius.listmanager.data.workspace.WorkspaceManager.getInstance(this).currentWorkspace.value
        com.darius.listmanager.data.workspace.WorkspaceSessionResolver(database).resolve(workspace)
    }

    private suspend fun pullSessionItems(sessionId: Long) {
        withContext(Dispatchers.IO) {
            try {
                com.darius.listmanager.data.workspace.SessionSnapshotStore(database).refresh(sessionId) {
                    com.darius.listmanager.network.RetrofitClient.api.getSessionItems(sessionId)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Session refresh deferred", e)
                // Usually an item for a product this phone hasn't received yet.
                SyncWorker.scheduleImmediateSync(this@MainActivity)
            }
        }
    }

    private fun completeLocalSession(sessionId: Long) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                try {
                    database.sessionDao().completeSession(sessionId)
                    Log.d(TAG, "Local DB: Marked session $sessionId completed")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to complete local session: ${e.message}", e)
                }
            }
            // Re-resolve after the local state is updated so the session
            // screen picks up the replacement active session.
            SessionEvents.requestRefresh()
        }
    }

    private fun clearLocalSession(sessionId: Long) {
        refreshSessionItems(sessionId)
    }

    private fun getAuthToken(): String? {        
        return syncService.getAuthToken()
    }
    
    private fun testDatabaseAccess(database: AppDatabase) {
        lifecycleScope.launch {
            try {
                val pendingOperationRepo = PendingOperationRepository(database.pendingOperationDao())
                val distributorRepo = DistributorRepository(
                    database.distributorDao(),
                    RetrofitClient.api,
                    pendingOperationRepo,
                    applicationContext
                )
                val productRepo = ProductRepository(
                    database.productDao(),
                    pendingOperationRepo,
                    applicationContext,
                    RetrofitClient.api
                )
                
                val distributors = distributorRepo.getAll()
                val products = productRepo.getAll()
                
                Log.d(TAG, "DATABASE TEST:")
                Log.d(TAG, "   Distributors: ${distributors.size}")
                Log.d(TAG, "   Products: ${products.size}")
                
                distributors.take(3).forEach {
                    Log.d(TAG, "   ${it.distributorName}")
                }
                products.take(5).forEach {
                    Log.d(TAG, "   ${it.name} (${it.aliases})")
                }
                
            } catch (e: Exception) {
                Log.e(TAG, "Database test failed: ${e.message}", e)
            }
        }
    }
}
