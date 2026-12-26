package com.darius.listmanager.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

class AccessTokenTest {

    private fun token(payload: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        return listOf("{\"alg\":\"HS256\"}", payload, "signature")
            .joinToString(".") { encoder.encodeToString(it.toByteArray()) }
    }

    @Test
    fun `reads the account id the server signed in`() {
        assertEquals(42L, AccessToken.userId(token("""{"sub":"ion","uid":42,"ver":3,"exp":1}""")))
        // Characters that differ between the two Base64 alphabets.
        assertEquals(7L, AccessToken.userId(token("""{"sub":"ăîșț?>~ÿ","uid":7}""")))
    }

    @Test
    fun `an unreadable token has no account id`() {
        assertNull(AccessToken.userId(null))
        assertNull(AccessToken.userId(""))
        assertNull(AccessToken.userId("not-a-jwt"))
        assertNull(AccessToken.userId("a.%%%.c"))
        assertNull(AccessToken.userId(token("not json")))
        assertNull(AccessToken.userId(token("[1]")))
        assertNull(AccessToken.userId(token("""{"sub":"ion"}""")))
        assertNull(AccessToken.userId(token("""{"uid":null}""")))
    }
}
