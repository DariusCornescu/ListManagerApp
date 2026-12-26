package com.darius.listmanager.network

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import retrofit2.Response

/** The login of this device, as far as a password change needs to touch it. */
interface DeviceLogin {
    /** While held, a refused token fails its request like a lost connection and logs nobody out. */
    fun hold(held: Boolean)
    fun closeSocket()

    /** Reopens the live socket with the token in use, if there still is one. */
    fun openSocket()

    /** False once the user signed out, or someone else signed in. */
    fun isStillCurrent(): Boolean
    fun saveTokens(accessToken: String, refreshToken: String?)

    /** Sends the user to the login screen. */
    fun end()
}

/**
 * Changes the password without losing this device's login.
 *
 * The server answers by revoking every token, this device's included, and closing its live
 * socket. Any request in the gap before signing back in would be refused and end the login,
 * so that is held off until the new tokens are saved.
 */
class PasswordChange(
    private val api: ListManagerApi,
    private val login: DeviceLogin,
) {
    /** Runs to the end even if the screen closes: stopping halfway would leave dead tokens. */
    suspend fun run(request: UpdateUserRequest): Response<UserDTO> = withContext(NonCancellable) {
        val newPassword = requireNotNull(request.password) { "No new password" }
        login.hold(true)
        var signInFailed = false
        try {
            login.closeSocket()
            val response = api.updateCurrentUser(request)
            val user = response.body()
            if (response.isSuccessful && user != null) {
                signInFailed = !signBackIn(user.username, newPassword)
            }
            response
        } finally {
            login.hold(false)
            when {
                !login.isStillCurrent() -> Unit
                signInFailed -> login.end()
                else -> login.openSocket()
            }
        }
    }

    private suspend fun signBackIn(username: String, password: String): Boolean {
        val tokens = runCatching { api.login(LoginRequest(username, password)) }
            .getOrNull()?.takeIf { it.isSuccessful }?.body() ?: return false
        if (login.isStillCurrent()) {
            login.saveTokens(tokens.access_token, tokens.refresh_token)
        } else {
            // Signed out meanwhile, so nothing here may use the new login.
            tokens.refresh_token?.let { runCatching { api.logout(RefreshTokenRequest(it)) } }
        }
        return true
    }
}
