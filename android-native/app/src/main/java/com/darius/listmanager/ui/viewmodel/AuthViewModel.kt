package com.darius.listmanager.ui.viewmodel

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.darius.listmanager.data.repository.AuthState
import com.darius.listmanager.data.websocket.WebSocketService
import com.darius.listmanager.data.workspace.WorkspaceManager
import com.darius.listmanager.network.DeviceLogin
import com.darius.listmanager.network.GoogleOutcome
import com.darius.listmanager.network.GoogleSignInRequest
import com.darius.listmanager.network.googleCall
import com.darius.listmanager.util.GoogleCredentials
import com.darius.listmanager.util.GoogleToken
import com.darius.listmanager.network.PasswordChange
import com.darius.listmanager.network.RefreshTokenRequest
import com.darius.listmanager.network.RetrofitClient
import com.darius.listmanager.network.UpdateUserRequest
import com.darius.listmanager.network.errorCode
import com.darius.listmanager.sync.SyncService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class AuthUiState(
    val isLoggedIn: Boolean = false,
    val isLoading: Boolean = false,
    val username: String? = null,
    val email: String? = null,
    val fullName: String? = null,
    val company: String? = null,
    val address: String? = null,
    val role: String? = null,
    val error: String? = null,
    val registrationSuccess: Boolean = false,
    /** Keep the selected address with its token through a password retry. */
    val googleTokenAwaitingPassword: GoogleToken.Received? = null,
    // ===== Profile (Task 6) =====
    val isProfileLoading: Boolean = false,
    val isSavingProfile: Boolean = false,
    val profileMessage: String? = null
)

/** What the profile form holds; passwords travel separately and are never stored. */
data class ProfileInput(
    val email: String,
    val fullName: String,
    val company: String,
    val address: String,
) {
    /** A blank profile field is sent so the server clears it; a blank email or password means no change. */
    fun toRequest(newPassword: String, currentPassword: String = "", googleIdToken: String? = null) =
        UpdateUserRequest(
            email = email.trim().ifBlank { null },
            password = newPassword.ifBlank { null },
            full_name = fullName.trim(),
            company = company.trim(),
            address = address.trim(),
            current_password = currentPassword.ifEmpty { null },
            google_id_token = googleIdToken,
        )

    /**
     * Whether saving these over [saved] changes who can open the account: the server then wants
     * the current password, or Google's confirmation for an account without one.
     */
    fun changesAccess(saved: ProfileInput, newPassword: String): Boolean {
        val newEmail = email.trim()
        return newPassword.isNotBlank() ||
            (newEmail.isNotEmpty() && !newEmail.equals(saved.email.trim(), ignoreCase = true))
    }
}

/** What to tell the user when the server does not save the profile. */
internal fun profileRefusal(code: String?, status: Int): String = when (code) {
    "current_password_required" -> "Scrie parola actuală."
    "wrong_password" -> "Parola actuală e greșită."
    "google_confirmation_required" -> "Confirmă cu contul tău Google."
    "wrong_google_account" -> "Alege contul Google conectat la acest cont."
    "invalid_google_token" -> "Google nu a confirmat contul. Încearcă din nou."
    "google_unavailable" -> "Google nu răspunde acum. Încearcă din nou."
    else -> when (status) {
        400, 422 -> "Date invalide"
        401, 403 -> "Sesiune expirată"
        429 -> "Prea multe încercări. Așteaptă un minut."
        else -> "Eroare la actualizare ($status)"
    }
}

class AuthViewModel(application: Application) : AndroidViewModel(application) {
    
    private val syncService = SyncService(application)
    
    private val _uiState = MutableStateFlow(AuthUiState())
    val uiState: StateFlow<AuthUiState> = _uiState.asStateFlow()

    /** Process-wide observable login state (single source of truth, not disk polling). */
    val isLoggedIn: StateFlow<Boolean> = AuthState.isLoggedIn

    companion object {
        private const val TAG = "AuthViewModel"
        private const val PREF_USERNAME = "saved_username"
        private const val PREF_ROLE = "saved_role"

        /** For account requests that must survive leaving the login screen. */
        private val accountScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    init {
        checkLoginStatus()
    }

    private fun checkLoginStatus() {
        val token = syncService.getAuthToken()
        if (token != null) {
            RetrofitClient.setAuthToken(token)
            val savedUsername = getSavedUsername()
            AuthState.setLoggedIn(true, savedUsername, syncService.getAuthenticatedUserId())
            // Last-known role so role-gated UI works offline; guarded so a role
            // already loaded from the server this process is never overwritten.
            if (AuthState.role.value == null) {
                AuthState.setRole(getSavedRole())
            }
            _uiState.value = _uiState.value.copy(
                isLoggedIn = true,
                username = savedUsername
            )
            // Refresh the real identity (incl. role) from the server in the background.
            loadCurrentUser()
        }
    }
    
    fun login(username: String, password: String) {
        if (username.isBlank() || password.isBlank()) {
            _uiState.value = _uiState.value.copy(
                error = "Completează toate câmpurile."
            )
            return
        }
        
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            
            try {
                val response = RetrofitClient.api.login(
                    com.darius.listmanager.network.LoginRequest(username, password)
                )
                
                if (response.isSuccessful && response.body() != null) {
                    val loginResponse = response.body()!!
                    
                    signedIn(username, loginResponse.access_token, loginResponse.refresh_token)
                } else {
                    val errorMsg = when (response.code()) {
                        401 -> "Utilizator sau parolă incorectă"
                        404 -> "Utilizatorul nu există"
                        else -> "Eroare la autentificare (${response.code()})"
                    }
                    Log.e(TAG, "Login failed: ${response.code()}")
                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        error = errorMsg
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Login exception", e)
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = "Nu mă pot conecta la server. Verifică conexiunea."
                )
            }
        }
    }
    
    /** Starts the session of [username] on this device, however the account proved itself. */
    private fun signedIn(username: String, accessToken: String, refreshToken: String?) {
        syncService.saveAuthToken(accessToken)
        syncService.saveRefreshToken(refreshToken)
        syncService.clearAuthenticatedUserId()
        // An expired login keeps the open team, and its list shows before the server
        // can say that someone else has no access to it.
        if (getSavedUsername() != username) {
            WorkspaceManager.getInstance(getApplication()).fallbackToPersonal()
        }
        saveUsername(username)
        // A different account may be logging in — drop the previous
        // account's role until loadCurrentUser() confirms the new one.
        clearSavedRole()

        Log.d(TAG, "Login successful for: $username")

        // Known before the first screen opens, so nothing is saved as a guest's.
        AuthState.setLoggedIn(true, username, syncService.getAuthenticatedUserId())

        _uiState.value = _uiState.value.copy(
            isLoggedIn = true,
            isLoading = false,
            username = username,
            error = null,
            googleTokenAwaitingPassword = null,
        )

        // Load the real account (incl. role) so role-gating works immediately.
        loadCurrentUser()
    }

    /** [password] is given on the second try, to connect the account that has this email. */
    fun loginWithGoogle(token: GoogleToken.Received, password: String? = null) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null, registrationSuccess = false)
            val outcome = googleCall {
                RetrofitClient.api.signInWithGoogle(GoogleSignInRequest(token.idToken, password))
            }
            when (outcome) {
                is GoogleOutcome.Done -> outcome.value.let {
                    signedIn(it.username, it.access_token, it.refresh_token)
                }
                GoogleOutcome.NeedsPassword -> _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    googleTokenAwaitingPassword = token,
                )
                is GoogleOutcome.Refused -> _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = outcome.message,
                    // A mistyped password is tried again with the same Google account.
                    googleTokenAwaitingPassword = token.takeIf { outcome.code == "wrong_password" },
                )
            }
        }
    }

    fun cancelGooglePassword() {
        if (_uiState.value.isLoading) return
        _uiState.value = _uiState.value.copy(googleTokenAwaitingPassword = null, error = null)
    }

    fun showError(message: String) {
        _uiState.value = _uiState.value.copy(error = message, registrationSuccess = false)
    }

    fun register(username: String, password: String, email: String) {
        if (username.isBlank() || password.isBlank() || email.isBlank()) {
            _uiState.value = _uiState.value.copy(
                error = "Completează toate câmpurile."
            )
            return
        }

        if (password.length < 6) {
            _uiState.value = _uiState.value.copy(
                error = "Parola trebuie să aibă cel puțin 6 caractere"
            )
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null, registrationSuccess = false)

            try {
                val response = RetrofitClient.api.register(
                    com.darius.listmanager.network.RegisterRequest(username, email, password)
                )
                
                if (response.isSuccessful && response.body() != null) {
                    Log.d(TAG, "Registration successful for: $username")
                    
                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        error = null,
                        registrationSuccess = true
                    )
                } else {
                    val errorMsg = when (response.code()) {
                        400 -> "Numele de utilizator există deja"
                        422 -> "Date invalide"
                        else -> "Eroare la înregistrare (${response.code()})"
                    }
                    Log.e(TAG, "Registration failed: ${response.code()}")
                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        error = errorMsg
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Registration exception", e)
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = "Nu mă pot conecta la server. Verifică conexiunea."
                )
            }
        }
    }
    
    fun logout() {
        revokeOnServer(syncService.getRefreshToken())
        syncService.clearAuthToken()
        clearSavedRole()
        AuthState.clear()
        // Persisted workspace must not survive a user switch on a shared device:
        // the next login always starts in the Personal workspace.
        WorkspaceManager.getInstance(getApplication()).fallbackToPersonal()
        _uiState.value = AuthUiState()
        // So the next "Continue with Google" asks which account, instead of reusing this one.
        accountScope.launch { GoogleCredentials.forget(getApplication()) }
        Log.d(TAG, "User logged out")
    }

    /**
     * Best effort, and outlives this ViewModel because logout navigates away. Offline
     * the local logout still stands; the token then simply expires on the server.
     */
    private fun revokeOnServer(refreshToken: String?) {
        if (refreshToken == null) return
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            runCatching { RetrofitClient.api.logout(RefreshTokenRequest(refreshToken)) }
                .onFailure { Log.w(TAG, "Server logout failed") }
        }
    }

    /** This device's login while its password changes. */
    private fun deviceLogin() = object : DeviceLogin {
        private val socket = WebSocketService.getInstance()
        private val accountUserId = AuthState.userId.value

        override fun hold(held: Boolean) { RetrofitClient.loginHeld = held }
        override fun closeSocket() = socket.disconnect()
        override fun openSocket() { syncService.getAuthToken()?.let(socket::connect) }
        override fun isStillCurrent() =
            AuthState.isLoggedIn.value &&
                (accountUserId == null || AuthState.userId.value == accountUserId)
        override fun saveTokens(accessToken: String, refreshToken: String?) {
            syncService.saveAuthToken(accessToken)
            syncService.saveRefreshToken(refreshToken)
        }
        override fun end() = RetrofitClient.endLogin()
    }

    fun clearError() {
        _uiState.value = _uiState.value.copy(error = null, registrationSuccess = false)
    }

    // ===== PROFILE (Task 6) =====

    /**
     * Loads the real account from the server (username/email/role). Outlives this ViewModel,
     * because a successful login navigates away before the answer arrives.
     */
    fun loadCurrentUser() {
        accountScope.launch {
            _uiState.value = _uiState.value.copy(isProfileLoading = true)
            try {
                val response = RetrofitClient.api.getCurrentUser()
                if (response.isSuccessful && response.body() != null) {
                    val user = response.body()!!
                    if (!isCurrentAccount(user.id)) return@launch
                    AuthState.setUserId(user.id)
                    syncService.saveAuthenticatedUserId(user.id)
                    AuthState.setRole(user.role)
                    AuthState.setUsername(user.username)
                    saveUsername(user.username)
                    saveRole(user.role)
                    _uiState.value = _uiState.value.copy(
                        isProfileLoading = false,
                        username = user.username,
                        email = user.email,
                        fullName = user.full_name,
                        company = user.company,
                        address = user.address,
                        role = user.role
                    )
                    Log.d(TAG, "Loaded current user: ${user.username} (role=${user.role})")
                } else {
                    _uiState.value = _uiState.value.copy(isProfileLoading = false)
                    Log.w(TAG, "getCurrentUser failed: ${response.code()}")
                }
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isProfileLoading = false)
                Log.e(TAG, "getCurrentUser exception", e)
            }
        }
    }

    /** False once the user signed out, or someone else signed in, while the answer travelled. */
    private fun isCurrentAccount(userId: Long): Boolean =
        AuthState.isLoggedIn.value && (AuthState.userId.value ?: userId) == userId

    /** Updates the current account. A blank [newPassword] leaves the password unchanged. */
    fun updateProfile(
        input: ProfileInput,
        newPassword: String,
        currentPassword: String = "",
        googleIdToken: String? = null,
    ) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSavingProfile = true, profileMessage = null)
            try {
                val request = input.toRequest(newPassword, currentPassword, googleIdToken)
                val response = if (request.password == null) {
                    RetrofitClient.api.updateCurrentUser(request)
                } else {
                    PasswordChange(RetrofitClient.api, deviceLogin()).run(request)
                }
                // Signed out meanwhile: nothing may be written back for this account.
                if (!AuthState.isLoggedIn.value) {
                    _uiState.value = _uiState.value.copy(isSavingProfile = false)
                    return@launch
                }
                if (response.isSuccessful && response.body() != null) {
                    val user = response.body()!!
                    AuthState.setRole(user.role)
                    AuthState.setUsername(user.username)
                    saveRole(user.role)
                    _uiState.value = _uiState.value.copy(
                        isSavingProfile = false,
                        username = user.username,
                        email = user.email,
                        fullName = user.full_name,
                        company = user.company,
                        address = user.address,
                        role = user.role,
                        profileMessage = "Profil actualizat cu succes"
                    )
                    Log.d(TAG, "Profile updated for ${user.username}")
                } else {
                    val msg = profileRefusal(errorCode(response.errorBody()?.string()), response.code())
                    _uiState.value = _uiState.value.copy(isSavingProfile = false, profileMessage = msg)
                    Log.e(TAG, "updateProfile failed: ${response.code()}")
                }
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isSavingProfile = false,
                    profileMessage = "Nu mă pot conecta la server."
                )
                Log.e(TAG, "updateProfile exception", e)
            }
        }
    }

    fun clearProfileMessage() {
        _uiState.value = _uiState.value.copy(profileMessage = null)
    }
    
    private fun saveUsername(username: String) {
        getApplication<Application>().getSharedPreferences("auth", 0)
            .edit()
            .putString(PREF_USERNAME, username)
            .apply()
    }
    
    private fun getSavedUsername(): String? {
        return getApplication<Application>().getSharedPreferences("auth", 0)
            .getString(PREF_USERNAME, null)
    }

    // Role persistence is UX-gating only (offline catalog editing); the server
    // still enforces authorization on every API call, so a stale or tampered
    // value can never grant real access.
    private fun saveRole(role: String) {
        getApplication<Application>().getSharedPreferences("auth", 0)
            .edit()
            .putString(PREF_ROLE, role)
            .apply()
    }

    private fun getSavedRole(): String? {
        return getApplication<Application>().getSharedPreferences("auth", 0)
            .getString(PREF_ROLE, null)
    }

    private fun clearSavedRole() {
        getApplication<Application>().getSharedPreferences("auth", 0)
            .edit()
            .remove(PREF_ROLE)
            .apply()
    }
}
