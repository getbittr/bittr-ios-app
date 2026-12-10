package com.bittr.android.push

import android.util.Log
import com.bittr.android.core.push.PushEnvelope
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

// A push kept until it has been acted on, as iOS's stored `BittrNotification`.
data class WaitingPush(val id: String, val arrivedAtMillis: Long, val envelope: PushEnvelope) {

    // iOS `BittrNotification.key`: the same push delivered twice has the same key.
    val key: String
        get() = when (envelope) {
            is PushEnvelope.LightningPayout -> "payout:${envelope.notificationId}"
            is PushEnvelope.Information -> "information:${envelope.headerText}:${envelope.bodyText}"
            is PushEnvelope.Swap -> "swap:${envelope.swapId}:${envelope.status}"
            is PushEnvelope.LightningAddress -> "lnurl:${envelope.username}:${envelope.timeSent}"
            PushEnvelope.HtlcIncoming -> "htlcincoming:$id"
            is PushEnvelope.HtlcExpired -> "htlcexpired:${envelope.timeSent}"
            is PushEnvelope.Unknown -> "unknown:${envelope.reason}"
        }

    // These share the coordinator's held push, so only one is handled at a time.
    val waitsForPushBeforeIt: Boolean
        get() = envelope is PushEnvelope.LightningPayout || envelope is PushEnvelope.Swap || envelope is PushEnvelope.LightningAddress
}

// Waiting pushes, seen push ids, answered payouts and payout invoices, kept across launches as on iOS.
class PushStore(private val file: File? = null) {

    private val lock = Any()
    private var waiting: List<WaitingPush>
    private var seenIds: List<String>
    private var answered: List<String>
    private var invoices: Map<String, String>

    // When each push key last arrived, for this process only.
    private val arrivals = mutableMapOf<String, Long>()

    init {
        val root = file?.let { runCatching { Json.parseToJsonElement(it.readText()) as? JsonObject }.getOrNull() }
        waiting = (root?.get("waiting") as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::decode) }
        seenIds = strings(root?.get("seenIds"))
        answered = strings(root?.get("answeredPayouts"))
        invoices = (root?.get("payoutInvoices") as? JsonObject).orEmpty()
            .mapNotNull { (hash, id) -> (id as? JsonPrimitive)?.let { hash to it.content } }
            .toMap()
    }

    // iOS `storeWaitingPush`: false for a push already received.
    fun storeWaitingPush(push: WaitingPush, confirmedByUser: Boolean = false): Boolean = synchronized(lock) {
        if (push.id in seenIds) return false
        seenIds = (seenIds + push.id).takeLast(KEPT)
        val arrival = arrivals[push.key]
        val fresh = (confirmedByUser || arrival == null || push.arrivedAtMillis - arrival >= DEDUP_WINDOW_MILLIS) &&
            waiting.none { it.key == push.key }
        if (fresh) {
            arrivals[push.key] = push.arrivedAtMillis
            waiting = waiting + push
        }
        write()
        fresh
    }

    fun waitingPushes(): List<WaitingPush> = synchronized(lock) { waiting }

    fun forgetPush(id: String) = keepWaiting { it.id != id }

    fun forgetPayoutPushes(notificationId: String) =
        keepWaiting { (it.envelope as? PushEnvelope.LightningPayout)?.notificationId != notificationId }

    fun forgetIncomingPaymentPushes(arrivedBeforeMillis: Long) =
        keepWaiting { it.envelope != PushEnvelope.HtlcIncoming || it.arrivedAtMillis >= arrivedBeforeMillis }

    fun rememberPayoutInvoice(paymentHash: String, notificationId: String) = synchronized(lock) {
        invoices = invoices + (paymentHash.lowercase() to notificationId)
        write()
    }

    fun payoutFor(paymentHash: String): String? = synchronized(lock) { invoices[paymentHash.lowercase()] }

    fun payoutInvoiceHashes(notificationId: String): List<String> =
        synchronized(lock) { invoices.filterValues { it == notificationId }.keys.toList() }

    fun rememberAnsweredPayout(notificationId: String) = synchronized(lock) {
        if (notificationId in answered) return
        answered = (answered + notificationId).takeLast(KEPT)
        write()
    }

    fun payoutWasAnswered(notificationId: String): Boolean = synchronized(lock) { notificationId in answered }

    fun answeredPayouts(): Set<String> = synchronized(lock) { answered.toSet() }

    // iOS `deleteClientInfo`: nothing of the old wallet's pushes or payouts is kept for the next one.
    fun clear() = synchronized(lock) {
        waiting = emptyList()
        answered = emptyList()
        invoices = emptyMap()
        write()
    }

    private fun keepWaiting(shouldKeep: (WaitingPush) -> Boolean) = synchronized(lock) {
        val kept = waiting.filter(shouldKeep)
        if (kept.size == waiting.size) return
        waiting = kept
        write()
    }

    // A failed write keeps what is in memory for this process.
    private fun write() {
        val file = file ?: return
        val root = JsonObject(
            mapOf(
                "waiting" to JsonArray(waiting.map(::encode)),
                "seenIds" to JsonArray(seenIds.map(::JsonPrimitive)),
                "answeredPayouts" to JsonArray(answered.map(::JsonPrimitive)),
                "payoutInvoices" to JsonObject(invoices.mapValues { JsonPrimitive(it.value) }),
            ),
        )
        runCatching {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, file.name + ".tmp")
            temp.writeText(root.toString())
            if (!temp.renameTo(file)) {
                file.writeText(root.toString())
                temp.delete()
            }
        }.onFailure { failure -> runCatching { Log.w("PushStore", "Could not save pushes: ${failure.javaClass.simpleName}") } }
    }

    private companion object {
        const val KEPT = 100
        const val DEDUP_WINDOW_MILLIS = 10_000L

        fun strings(element: JsonElement?): List<String> =
            (element as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }

        fun encode(push: WaitingPush): JsonObject {
            val fields: Map<String, Any?> = when (val envelope = push.envelope) {
                is PushEnvelope.LightningPayout -> mapOf("type" to "payout", "notificationId" to envelope.notificationId, "amountMsats" to envelope.amountMsats)
                is PushEnvelope.Information -> mapOf("type" to "information", "header" to envelope.headerText, "body" to envelope.bodyText)
                is PushEnvelope.Swap -> mapOf("type" to "swap", "swapId" to envelope.swapId, "status" to envelope.status)
                is PushEnvelope.LightningAddress -> mapOf(
                    "type" to "lnurl",
                    "amountMsats" to envelope.amountMsats,
                    "metadata" to envelope.metadata,
                    "timeSent" to envelope.timeSent,
                    "username" to envelope.username,
                    "endpoint" to envelope.endpoint,
                )
                PushEnvelope.HtlcIncoming -> mapOf("type" to "htlcIncoming")
                is PushEnvelope.HtlcExpired -> mapOf("type" to "htlcExpired", "header" to envelope.headerText, "body" to envelope.bodyText, "timeSent" to envelope.timeSent)
                is PushEnvelope.Unknown -> mapOf("type" to "unknown", "reason" to envelope.reason.name)
            }
            val all = fields + mapOf("id" to push.id, "arrivedAt" to push.arrivedAtMillis)
            return JsonObject(
                all.filterValues { it != null }.mapValues { (_, value) ->
                    if (value is Long) JsonPrimitive(value) else JsonPrimitive(value.toString())
                },
            )
        }

        fun decode(json: JsonObject): WaitingPush? {
            fun text(name: String) = (json[name] as? JsonPrimitive)?.content
            fun number(name: String) = (json[name] as? JsonPrimitive)?.longOrNull
            val envelope = when (text("type")) {
                "payout" -> PushEnvelope.LightningPayout(text("notificationId"), number("amountMsats") ?: 0L)
                "information" -> PushEnvelope.Information(text("header"), text("body"))
                "swap" -> PushEnvelope.Swap(text("swapId"), text("status"))
                "lnurl" -> PushEnvelope.LightningAddress(number("amountMsats"), text("metadata"), text("timeSent"), text("username"), text("endpoint"))
                "htlcIncoming" -> PushEnvelope.HtlcIncoming
                "htlcExpired" -> PushEnvelope.HtlcExpired(text("header"), text("body"), text("timeSent"))
                "unknown" -> PushEnvelope.Unknown(
                    PushEnvelope.Unknown.Reason.entries.firstOrNull { it.name == text("reason") } ?: PushEnvelope.Unknown.Reason.NO_DISCRIMINATOR,
                )
                else -> return null
            }
            return WaitingPush(text("id") ?: return null, number("arrivedAt") ?: return null, envelope)
        }
    }
}
