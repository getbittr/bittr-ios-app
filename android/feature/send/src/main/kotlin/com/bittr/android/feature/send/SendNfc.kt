package com.bittr.android.feature.send

import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect

@Composable
internal fun rememberNfcAdapter(): NfcAdapter? {
    val context = LocalContext.current
    return remember(context) { NfcAdapter.getDefaultAdapter(context) }
}

/** iOS's `NFCNDEFReaderSession`: reader mode while [reading], each tag's links and texts to [onCodes]. */
@Composable
internal fun NfcReader(adapter: NfcAdapter?, reading: Boolean, onCodes: (List<String>) -> Unit) {
    val activity = LocalActivity.current
    val latest by rememberUpdatedState(onCodes)
    if (adapter == null || activity == null || !reading) return
    LifecycleResumeEffect(adapter, activity) {
        val main = Handler(Looper.getMainLooper())
        adapter.enableReaderMode(activity, { tag -> ndefCodes(tag).let { codes -> main.post { latest(codes) } } }, READER_FLAGS, null)
        onPauseOrDispose { adapter.disableReaderMode(activity) }
    }
}

private fun ndefCodes(tag: Tag): List<String> {
    val ndef = Ndef.get(tag) ?: return emptyList()
    val message = ndef.cachedNdefMessage
        ?: runCatching { ndef.use { it.connect(); it.ndefMessage } }.getOrNull()
        ?: return emptyList()
    return message.records.mapNotNull { record -> record.toUri()?.toString() ?: record.text() }
}

// A well-known text record: a status byte with the language code's length, the language, then the text.
private fun NdefRecord.text(): String? {
    if (tnf != NdefRecord.TNF_WELL_KNOWN || !type.contentEquals(NdefRecord.RTD_TEXT) || payload.isEmpty()) return null
    val status = payload[0].toInt()
    val start = 1 + (status and 0x3F)
    val charset = if (status and 0x80 == 0) Charsets.UTF_8 else Charsets.UTF_16
    return runCatching { String(payload, start, payload.size - start, charset) }.getOrNull()
}

private const val READER_FLAGS =
    NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V
