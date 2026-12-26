package com.darius.listmanager.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.Base64

/**
 * Reads the account id the server puts in its access tokens, so local work is filed under
 * the right account before the first request answers. The signature is not checked: the id
 * only picks local rows, and the server verifies the token on every request.
 */
object AccessToken {

    /** Null when the token is missing, malformed or carries no id. */
    fun userId(token: String?): Long? = runCatching {
        val payload = String(Base64.getUrlDecoder().decode(token!!.split('.')[1]), Charsets.UTF_8)
        Json.parseToJsonElement(payload).jsonObject["uid"]?.jsonPrimitive?.longOrNull
    }.getOrNull()
}
