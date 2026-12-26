package com.darius.listmanager.data.websocket

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A product without aliases used to get the alias "null" from a live update. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class JsonTextTest {
    @Test
    fun aNullOrMissingTextIsNull() {
        val data = JSONObject("""{"aliases": null, "other": "lapte"}""")

        assertNull(data.textOrNull("aliases"))
        assertNull(data.textOrNull("missing"))
        assertEquals("lapte", data.textOrNull("other"))
    }
}
