package com.darius.listmanager.util

import android.content.Context
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.darius.listmanager.BuildConfig
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.CancellationException

/** What came out of Google's account picker. */
sealed interface GoogleToken {
    /** The address is for display only. The server verifies the token to identify the account. */
    class Received(val idToken: String, val email: String) : GoogleToken

    /** The user closed the picker; nothing to say about it. */
    data object Cancelled : GoogleToken

    data class Unavailable(val message: String) : GoogleToken
}

object GoogleCredentials {
    private const val TAG = "GoogleCredentials"
    private const val FAILED = "Conectarea cu Google nu a reușit. Încearcă din nou."

    val isSetUp: Boolean get() = BuildConfig.GOOGLE_CLIENT_ID.isNotBlank()

    /** Shows Google's account picker. [activity] must be an activity's context. */
    suspend fun requestIdToken(activity: Context): GoogleToken = try {
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(GetSignInWithGoogleOption.Builder(BuildConfig.GOOGLE_CLIENT_ID).build())
            .build()
        val credential = CredentialManager.create(activity).getCredential(activity, request).credential
        if (credential is CustomCredential &&
            credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
        ) {
            val google = GoogleIdTokenCredential.createFrom(credential.data)
            GoogleToken.Received(google.idToken, google.id)
        } else {
            Log.w(TAG, "Unexpected credential type: ${credential.type}")
            GoogleToken.Unavailable(FAILED)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: GetCredentialCancellationException) {
        GoogleToken.Cancelled
    } catch (e: NoCredentialException) {
        GoogleToken.Unavailable("Nu am găsit un cont Google pe telefon.")
    } catch (e: GetCredentialException) {
        Log.w(TAG, "Google sign-in failed: ${e.type}")
        GoogleToken.Unavailable(FAILED)
    } catch (e: Exception) {
        Log.w(TAG, "Google sign-in failed", e)
        GoogleToken.Unavailable(FAILED)
    }

    /** Best effort: a phone without Google services has nothing to forget. */
    suspend fun forget(context: Context) {
        try {
            CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not clear the Google sign-in state")
        }
    }
}
