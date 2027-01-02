package com.darius.listmanager.ui.viewmodel

import com.darius.listmanager.network.GoogleLinkDTO
import com.darius.listmanager.network.GoogleLinkRequest
import com.darius.listmanager.network.ListManagerApi
import com.darius.listmanager.util.GoogleToken
import kotlinx.coroutines.CompletableDeferred
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Response
import java.lang.reflect.Proxy

/** The fake answers at once, so each call has finished by the time it returns. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class GoogleAccountViewModelTest {

    private val open = GoogleLinkDTO(available = true, linked = false, email = null, has_password = true)
    private val connected = open.copy(linked = true, email = "ion@example.com")
    private val selected = GoogleToken.Received("token", "ion@example.com")

    private val sent = mutableListOf<GoogleLinkRequest>()
    private var answer: Response<GoogleLinkDTO> = Response.success(connected)
    private var status: Response<GoogleLinkDTO> = Response.success(open)
    /** Set to keep the next connect waiting for the server. */
    private var held: CompletableDeferred<Unit>? = null

    private val unused = Proxy.newProxyInstance(
        ListManagerApi::class.java.classLoader,
        arrayOf(ListManagerApi::class.java),
    ) { _, method, _ -> error("Unexpected API call: ${method.name}") } as ListManagerApi

    private val model = GoogleAccountViewModel(object : ListManagerApi by unused {
        override suspend fun getGoogleLink() = status
        override suspend fun linkGoogle(request: GoogleLinkRequest): Response<GoogleLinkDTO> {
            sent += request
            held?.await()
            return answer
        }

        override suspend fun unlinkGoogle() = answer
    })

    private val state get() = model.state.value

    private fun refusal(code: String, http: Int): Response<GoogleLinkDTO> = Response.error(
        http, """{"detail":{"code":"$code"}}""".toResponseBody("application/json".toMediaType()),
    )

    @Test
    fun `connecting sends the Google token with the password`() {
        model.askPassword(selected)
        model.connect("parola-mea")

        assertEquals(listOf(GoogleLinkRequest("token", "parola-mea")), sent)
        assertEquals(connected, state.link)
        assertNull(state.tokenAwaitingPassword)
        assertEquals("Cont Google conectat.", state.message)
    }

    @Test
    fun `a wrong password keeps the sheet open for another try`() {
        answer = refusal("wrong_password", 403)
        model.askPassword(selected)
        model.connect("gresita")

        assertEquals(selected, state.tokenAwaitingPassword)
        assertEquals("Parola ListManager este incorectă.", state.passwordError)
        assertEquals(false, state.busy)

        answer = Response.success(connected)
        model.connect("parola-mea")
        assertEquals(GoogleLinkRequest("token", "parola-mea"), sent.last())
        assertNull(state.passwordError)
        assertNull(state.tokenAwaitingPassword)
        assertEquals(connected, state.link)
    }

    @Test
    fun `any other refusal closes the sheet and says why`() {
        answer = refusal("google_account_in_use", 409)
        model.askPassword(selected)
        model.connect("parola-mea")

        assertNull(state.tokenAwaitingPassword)
        assertEquals("Acest cont Google deschide deja alt cont.", state.message)
    }

    @Test
    fun `the sheet cannot be cancelled while the server answers`() {
        val answered = CompletableDeferred<Unit>().also { held = it }
        model.askPassword(selected)
        model.connect("parola-mea")

        model.cancelPassword()
        model.connect("parola-mea")

        assertEquals(selected, state.tokenAwaitingPassword)
        assertEquals(1, sent.size)
        answered.complete(Unit)
        assertEquals(connected, state.link)
    }

    @Test
    fun `a server without Google sign-in leaves the state unknown`() {
        status = Response.error(404, "".toResponseBody())
        model.load()

        assertNull(state.link)
        assertNull(state.message)
    }

    @Test
    fun `disconnecting shows the account as not connected`() {
        answer = Response.success(open)
        model.disconnect()

        assertEquals(open, state.link)
        assertEquals("Cont Google deconectat.", state.message)
    }
}
