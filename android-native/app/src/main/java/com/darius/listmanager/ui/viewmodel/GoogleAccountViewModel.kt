package com.darius.listmanager.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.darius.listmanager.network.GoogleLinkDTO
import com.darius.listmanager.network.GoogleLinkRequest
import com.darius.listmanager.network.GoogleOutcome
import com.darius.listmanager.network.ListManagerApi
import com.darius.listmanager.network.RetrofitClient
import com.darius.listmanager.network.googleCall
import com.darius.listmanager.util.GoogleToken
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class GoogleAccountState(
    /** Unknown until the server answers, and on a server without Google sign-in. */
    val link: GoogleLinkDTO? = null,
    val busy: Boolean = false,
    /** The Google account selected for linking, kept until the password is confirmed. */
    val tokenAwaitingPassword: GoogleToken.Received? = null,
    /** Shown where the password is typed. */
    val passwordError: String? = null,
    /** Shown once on the account screen. */
    val message: String? = null,
)

/** Whether the signed-in account can be opened with Google, and changing that. */
class GoogleAccountViewModel(
    private val api: ListManagerApi = RetrofitClient.api,
) : ViewModel() {

    private val _state = MutableStateFlow(GoogleAccountState())
    val state: StateFlow<GoogleAccountState> = _state.asStateFlow()

    fun load() {
        viewModelScope.launch {
            val outcome = googleCall { api.getGoogleLink() }
            // Without an answer the section stays as it was; the rest of the screen works.
            if (outcome is GoogleOutcome.Done) _state.update { it.copy(link = outcome.value) }
        }
    }

    fun askPassword(token: GoogleToken.Received) {
        _state.update { it.copy(tokenAwaitingPassword = token, passwordError = null) }
    }

    fun cancelPassword() {
        if (_state.value.busy) return
        _state.update { it.copy(tokenAwaitingPassword = null, passwordError = null) }
    }

    fun connect(password: String) {
        val idToken = _state.value.tokenAwaitingPassword?.idToken ?: return
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, passwordError = null) }
        viewModelScope.launch {
            val outcome = googleCall { api.linkGoogle(GoogleLinkRequest(idToken, password)) }
            _state.update { state ->
                when {
                    outcome is GoogleOutcome.Done -> GoogleAccountState(
                        link = outcome.value, message = "Cont Google conectat.",
                    )
                    outcome is GoogleOutcome.Refused && outcome.code == "wrong_password" ->
                        state.copy(busy = false, passwordError = outcome.message)
                    else -> state.copy(
                        busy = false,
                        tokenAwaitingPassword = null,
                        message = (outcome as? GoogleOutcome.Refused)?.message,
                    )
                }
            }
        }
    }

    fun disconnect() {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val outcome = googleCall { api.unlinkGoogle() }
            _state.update { state ->
                if (outcome is GoogleOutcome.Done) {
                    GoogleAccountState(link = outcome.value, message = "Cont Google deconectat.")
                } else {
                    state.copy(busy = false, message = (outcome as? GoogleOutcome.Refused)?.message)
                }
            }
        }
    }

    fun showMessage(message: String) {
        _state.update { it.copy(message = message) }
    }

    fun clearMessage() {
        _state.update { it.copy(message = null) }
    }
}
