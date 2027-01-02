package com.darius.listmanager.network

import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import retrofit2.Response

/** What the server said to a Google request. */
sealed interface GoogleOutcome<out T> {
    data class Done<T>(val value: T) : GoogleOutcome<T>

    /** An account with this email exists; its password, given once, connects it to Google. */
    data object NeedsPassword : GoogleOutcome<Nothing>

    /** [code] is the server's name for the reason, when it gave one. [message] is for the user. */
    data class Refused(val code: String?, val message: String) : GoogleOutcome<Nothing>
}

suspend fun <T> googleCall(call: suspend () -> Response<T>): GoogleOutcome<T> = try {
    val response = call()
    val body = response.body()
    if (response.isSuccessful && body != null) {
        GoogleOutcome.Done(body)
    } else {
        val code = errorCode(response.errorBody()?.string())
        if (code == "account_exists") {
            GoogleOutcome.NeedsPassword
        } else {
            GoogleOutcome.Refused(code, refusalMessage(code, response.code()))
        }
    }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    GoogleOutcome.Refused(null, "Nu mă pot conecta la server. Verifică conexiunea.")
}

/** The server sends `{"detail": {"code": …}}`; validation errors and proxies send something else. */
internal fun errorCode(body: String?): String? = runCatching {
    JsonParser.parseString(body).asJsonObject.getAsJsonObject("detail").get("code").asString
}.getOrNull()

private fun refusalMessage(code: String?, status: Int): String = when (code) {
    "invalid_google_token" -> "Google nu a confirmat contul. Încearcă din nou."
    "google_not_configured" -> "Conectarea cu Google nu este încă disponibilă."
    "google_unavailable" -> "Google nu răspunde acum. Încearcă din nou."
    "wrong_password" -> "Parola ListManager este incorectă."
    "inactive" -> "Contul este dezactivat."
    "other_google_account" -> "Contul este deja legat de alt cont Google."
    "google_account_in_use" -> "Acest cont Google deschide deja alt cont."
    "password_required" -> "Setează o parolă înainte să deconectezi Google."
    "email_too_long" -> "Adresa de email este prea lungă."
    "try_again" -> "Încearcă din nou."
    else -> if (status == 429) {
        "Prea multe încercări. Așteaptă un minut."
    } else {
        "Eroare la conectarea cu Google ($status)"
    }
}
