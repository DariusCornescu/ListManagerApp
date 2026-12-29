package com.darius.listmanager.ui.viewmodel

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileUpdateRequestTest {
    private val input = ProfileInput(email = " a@b.ro ", fullName = " Ana ", company = "", address = "Cluj")

    @Test fun trimsValues_andKeepsAnEmptyFieldSoTheServerClearsIt() {
        val request = input.toRequest(newPassword = "")
        assertEquals("a@b.ro", request.email)
        assertEquals("Ana", request.full_name)
        assertEquals("", request.company)
        assertEquals("Cluj", request.address)
    }

    @Test fun blankPassword_isNotSent() {
        assertNull(input.toRequest(newPassword = "").password)
        assertFalse(Gson().toJson(input.toRequest(newPassword = "")).contains("password"))
    }

    @Test fun blankEmail_isNotSent_soItCannotFailValidation() {
        assertNull(input.copy(email = "  ").toRequest(newPassword = "").email)
    }

    @Test fun newPassword_isSentAsTyped() {
        assertEquals(" pass word ", input.toRequest(newPassword = " pass word ").password)
    }

    @Test fun currentPasswordAndGoogleToken_areSentOnlyWhenGiven() {
        val plain = Gson().toJson(input.toRequest(newPassword = ""))
        assertFalse(plain.contains("current_password"))
        assertFalse(plain.contains("google_id_token"))

        val confirmed = input.toRequest(newPassword = "noua", currentPassword = " veche ", googleIdToken = "token")
        assertEquals(" veche ", confirmed.current_password)
        assertEquals("token", confirmed.google_id_token)
    }

    @Test fun onlyAnewEmailOrPasswordChangesAccess() {
        val saved = ProfileInput(email = "a@b.ro", fullName = "", company = "", address = "")
        assertFalse(input.changesAccess(saved, newPassword = ""))
        assertFalse(input.copy(email = "A@B.RO").changesAccess(saved, newPassword = ""))
        assertFalse(input.copy(email = " ").changesAccess(saved, newPassword = "  "))
        assertTrue(input.copy(email = "nou@b.ro").changesAccess(saved, newPassword = ""))
        assertTrue(input.changesAccess(saved, newPassword = "noua"))
    }

    @Test fun refusalsSayWhatToDo() {
        assertEquals("Parola actuală e greșită.", profileRefusal("wrong_password", 400))
        assertEquals("Date invalide", profileRefusal(null, 400))
        assertEquals("Prea multe încercări. Așteaptă un minut.", profileRefusal(null, 429))
    }
}
