package com.darius.listmanager.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import retrofit2.Response
import java.io.IOException

class GoogleCallTest {

    private fun refused(status: Int, body: String): GoogleOutcome<String> = runBlocking {
        googleCall { Response.error<String>(status, body.toResponseBody("application/json".toMediaType())) }
    }

    private fun detail(code: String) = """{"detail":{"code":"$code","message":"…"}}"""

    private fun GoogleOutcome<String>.message() = (this as GoogleOutcome.Refused).message

    @Test
    fun `an answer is handed back`() {
        assertEquals(GoogleOutcome.Done("ok"), runBlocking { googleCall { Response.success("ok") } })
    }

    @Test
    fun `an existing account asks for its password`() {
        assertEquals(GoogleOutcome.NeedsPassword, refused(409, detail("account_exists")))
    }

    @Test
    fun `a refusal keeps the server's code and says why in Romanian`() {
        assertEquals(
            GoogleOutcome.Refused("wrong_password", "Parola ListManager este incorectă."),
            refused(403, detail("wrong_password")),
        )
        assertEquals(
            "Conectarea cu Google nu este încă disponibilă.",
            refused(503, detail("google_not_configured")).message(),
        )
    }

    @Test
    fun `an answer without a code still gets a message`() {
        // FastAPI's validation errors, a proxy's page, and the rate limit.
        assertEquals("Eroare la conectarea cu Google (422)", refused(422, """{"detail":[{"msg":"x"}]}""").message())
        assertEquals("Eroare la conectarea cu Google (502)", refused(502, "<html>").message())
        assertEquals("Prea multe încercări. Așteaptă un minut.", refused(429, """{"error":"limit"}""").message())
    }

    @Test
    fun `no connection is not a crash`() {
        val outcome = runBlocking { googleCall<String> { throw IOException("offline") } }
        assertEquals("Nu mă pot conecta la server. Verifică conexiunea.", outcome.message())
    }

    @Test
    fun `a cancelled request stays cancelled`() {
        assertThrows(CancellationException::class.java) {
            runBlocking { googleCall<String> { throw CancellationException("screen closed") } }
        }
    }
}
