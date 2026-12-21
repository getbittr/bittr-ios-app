package com.bittr.android.core.lnurl

import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * What an LNURL service answered to the first GET — the `tag` switch in iOS's `handleLNURL(code:)`
 * (`SendLNURL.swift:165–219`).
 */
sealed interface LnurlServiceResponse {

    /** `payRequest`. Amounts in millisatoshis. [description] is the last `text/plain` of `metadata`. */
    data class Pay(
        val callback: String,
        val minSendableMsat: Long,
        val maxSendableMsat: Long,
        val description: String?,
        val metadata: String?,
    ) : LnurlServiceResponse

    /** `withdrawRequest`. Amounts in millisatoshis. */
    data class Withdraw(
        val callback: String,
        val k1: String,
        val minWithdrawableMsat: Long,
        val maxWithdrawableMsat: Long,
    ) : LnurlServiceResponse

    /** `login`. */
    data class Login(val callback: String, val k1: String, val action: String?) : LnurlServiceResponse

    /** A tag this wallet does not handle, or a pay/withdraw missing a field — `lnurlfail4`. */
    data object Unsupported : LnurlServiceResponse

    /** Not a JSON object at all — `lnurlfail3`. */
    data object Unreadable : LnurlServiceResponse
}

/** The pay callback's answer: an invoice, or the service's reason for not giving one. */
sealed interface LnurlPayCallback {
    data class Invoice(val pr: String) : LnurlPayCallback
    data class Refused(val detail: String?) : LnurlPayCallback

    /** Not a JSON object at all — iOS's decode failure, answered with Try again. */
    data object Unreadable : LnurlPayCallback
}

/** `{status, reason}` — the withdraw callback's and LNURL-auth's answer. */
data class LnurlStatus(val ok: Boolean, val reason: String?)

object LnurlService {

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(body: String): LnurlServiceResponse {
        val obj = objectOf(body) ?: return LnurlServiceResponse.Unreadable
        return when (obj.string("tag")) {
            "payRequest" -> {
                val callback = obj.string("callback")
                val min = obj.long("minSendable")
                val max = obj.long("maxSendable")
                if (callback == null || min == null || max == null) {
                    LnurlServiceResponse.Unsupported
                } else {
                    obj.string("metadata").let { metadata ->
                        LnurlServiceResponse.Pay(callback.sanitized(), min, max, description(metadata), metadata)
                    }
                }
            }
            "withdrawRequest" -> {
                val callback = obj.string("callback")
                val k1 = obj.string("k1")
                val min = obj.long("minWithdrawable")
                val max = obj.long("maxWithdrawable")
                if (callback == null || k1 == null || min == null || max == null) {
                    LnurlServiceResponse.Unsupported
                } else {
                    LnurlServiceResponse.Withdraw(callback.sanitized(), k1, min, max)
                }
            }
            "login" -> {
                val callback = obj.string("callback")
                val k1 = obj.string("k1")
                if (callback == null || k1 == null) LnurlServiceResponse.Unsupported
                else LnurlServiceResponse.Login(callback.sanitized(), k1, obj.string("action"))
            }
            else -> LnurlServiceResponse.Unsupported
        }
    }

    /** `sendPayRequest`'s check: `pr`, trimmed, or `detail`. */
    fun parsePayCallback(body: String): LnurlPayCallback {
        val obj = objectOf(body) ?: return LnurlPayCallback.Unreadable
        val pr = obj.string("pr")?.trim()
        return if (pr.isNullOrEmpty()) LnurlPayCallback.Refused(obj.string("detail") ?: obj.string("reason")) else LnurlPayCallback.Invoice(pr)
    }

    /** Null for a body that is not a JSON object. */
    fun parseStatus(body: String): LnurlStatus? {
        val obj = objectOf(body) ?: return null
        return LnurlStatus(ok = obj.string("status") == "OK", reason = obj.string("reason"))
    }

    /**
     * The callback with [params] added — `&` when the callback already has a query, values
     * URL-encoded, an existing parameter of the same name replaced (`upsertQueryItem`).
     *
     * LUD-06 says to keep a query the callback already has.
     */
    fun withQuery(callback: String, vararg params: Pair<String, String>): String {
        val fragment = callback.substringAfter('#', "")
        val withoutFragment = callback.substringBefore('#')
        val base = withoutFragment.substringBefore('?')
        val names = params.map { it.first }.toSet()
        val kept = withoutFragment.substringAfter('?', "")
            .split('&')
            .filter { it.isNotEmpty() && it.substringBefore('=') !in names }
        val added = params.map { (name, value) -> "$name=${encoded(value)}" }
        val query = (kept + added).joinToString("&")
        return buildString {
            append(base)
            if (query.isNotEmpty()) append('?').append(query)
            if (fragment.isNotEmpty()) append('#').append(fragment)
        }
    }

    /** The invoice is for exactly the requested amount, and a description hash it carries is that of [metadata]. */
    fun invoiceMatches(requestedMsat: Long, metadata: String?, invoiceMsat: Long?, descriptionHashHex: String?): Boolean {
        if (invoiceMsat != requestedMsat) return false
        if (descriptionHashHex == null) return true
        if (metadata == null) return false
        val metadataHash = MessageDigest.getInstance("SHA-256").digest(metadata.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return metadataHash.equals(descriptionHashHex, ignoreCase = true)
    }

    // Everything but RFC 3986's unreserved characters, where URLEncoder follows HTML forms.
    private fun encoded(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20").replace("*", "%2A").replace("%7E", "~")

    /**
     * `handlePayRequest`'s description: `metadata` is a JSON string holding `[[type, value], …]`,
     * and the last `text/plain` pair wins, as iOS's loop leaves it.
     */
    internal fun description(metadata: String?): String? {
        if (metadata.isNullOrBlank()) return null
        val pairs = runCatching { json.parseToJsonElement(metadata).jsonArray }.getOrNull() ?: return null
        return pairs.mapNotNull { pair ->
            val entries = (pair as? JsonArray)?.takeIf { it.size == 2 } ?: return@mapNotNull null
            val type = (entries[0] as? JsonPrimitive)?.contentOrNull
            val value = (entries[1] as? JsonPrimitive)?.contentOrNull
            if (type == "text/plain") value else null
        }.lastOrNull()
    }

    private fun objectOf(body: String): JsonObject? =
        runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.long(name: String): Long? =
        (this[name] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toDoubleOrNull()?.toLong() }

    /** `sanitizeLNURLString`: no NULs, no leading or trailing control characters. */
    private fun String.sanitized(): String = replace("\u0000", "").trim { it.isISOControl() }
}
