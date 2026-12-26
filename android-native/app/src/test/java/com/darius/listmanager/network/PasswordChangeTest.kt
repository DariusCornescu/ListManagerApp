package com.darius.listmanager.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import retrofit2.Response
import java.io.IOException
import java.lang.reflect.Proxy

class PasswordChangeTest {

    /** Everything that happened, in order. */
    private val log = mutableListOf<String>()

    private inner class FakeLogin : DeviceLogin {
        var token = "old"
        var current = true
        override fun hold(held: Boolean) { log += if (held) "hold" else "release" }
        override fun closeSocket() { log += "close socket" }
        override fun openSocket() { log += "open socket with $token" }
        override fun isStillCurrent() = current
        override fun saveTokens(accessToken: String, refreshToken: String?) {
            token = accessToken
            log += "save $accessToken $refreshToken"
        }
        override fun end() { log += "end login" }
    }

    private val login = FakeLogin()

    private fun api(
        change: suspend () -> Response<UserDTO> = { Response.success(ION) },
        signIn: suspend () -> Response<LoginResponse> = {
            Response.success(LoginResponse("new", "bearer", "new-refresh"))
        },
    ): ListManagerApi {
        val unused = Proxy.newProxyInstance(
            ListManagerApi::class.java.classLoader,
            arrayOf(ListManagerApi::class.java),
        ) { _, method, _ -> error("Unexpected API call: ${method.name}") } as ListManagerApi
        return object : ListManagerApi by unused {
            override suspend fun updateCurrentUser(request: UpdateUserRequest): Response<UserDTO> {
                log += "change"
                return change()
            }

            override suspend fun login(request: LoginRequest): Response<LoginResponse> {
                log += "sign in ${request.username} ${request.password}"
                return signIn()
            }

            override suspend fun logout(request: RefreshTokenRequest): Response<ResponseBody> {
                log += "revoke ${request.refresh_token}"
                return Response.success("".toResponseBody())
            }
        }
    }

    private fun run(api: ListManagerApi) = runBlocking { PasswordChange(api, login).run(REQUEST) }

    @Test
    fun `the login is held until the new tokens are saved, then the socket uses them`() {
        assertEquals(ION, run(api()).body())
        assertEquals(
            listOf(
                "hold", "close socket", "change", "sign in ion parola-noua", "save new new-refresh",
                "release", "open socket with new",
            ),
            log,
        )
    }

    @Test
    fun `a refused change keeps the old login`() {
        val refused = run(api(change = { Response.error(422, "".toResponseBody()) }))
        assertEquals(422, refused.code())
        assertEquals(listOf("hold", "close socket", "change", "release", "open socket with old"), log)
    }

    @Test
    fun `a lost connection keeps the old login and reaches the caller`() {
        assertThrows(IOException::class.java) { run(api(change = { throw IOException("offline") })) }
        assertEquals(listOf("hold", "close socket", "change", "release", "open socket with old"), log)
    }

    @Test
    fun `the login ends when signing back in fails, because its tokens are dead`() {
        listOf<suspend () -> Response<LoginResponse>>(
            { throw IOException("offline") },
            { Response.error(429, "".toResponseBody()) },
        ).forEach { signIn ->
            log.clear()
            assertEquals(ION, run(api(signIn = signIn)).body())
            assertEquals(listOf("release", "end login"), log.takeLast(2))
        }
    }

    @Test
    fun `signing out meanwhile leaves no login behind`() {
        val api = api(signIn = {
            login.current = false
            Response.success(LoginResponse("new", "bearer", "new-refresh"))
        })
        run(api)
        assertEquals("old", login.token)
        assertEquals(listOf("revoke new-refresh", "release"), log.takeLast(2))
    }

    @Test
    fun `closing the screen halfway still finishes`() = runBlocking {
        val answered = CompletableDeferred<Unit>()
        val change = PasswordChange(api(change = { answered.await(); Response.success(ION) }), login)
        val screen = launch { change.run(REQUEST) }
        while ("change" !in log) yield()

        launch { answered.complete(Unit) }
        screen.cancelAndJoin()

        assertEquals("open socket with new", log.last())
    }

    private companion object {
        val ION = UserDTO(1, "ion", "ion@example.com", "USER", true)
        val REQUEST = UpdateUserRequest(password = "parola-noua")
    }
}
