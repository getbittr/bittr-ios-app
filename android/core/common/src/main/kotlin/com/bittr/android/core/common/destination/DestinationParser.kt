package com.bittr.android.core.common.destination

import com.bittr.android.core.common.amount.wholeSatoshis
import java.math.BigDecimal
import java.net.URLDecoder

/**
 * The single entry point for anything the user scans or pastes into Send.
 *
 * This is the port of `SendViewController.handleScannedOrPastedString`
 * (`AddressParsing.swift:15`). iOS has exactly one of these and both the camera and
 * the paste control feed it; keeping that true on Android is the point of the
 * issue, because a second, subtly different parser behind the paste button is how
 * "it works when I scan but not when I paste" bugs are born.
 *
 * ## What it is not
 *
 * It makes no network calls and touches no node, so every case below is a unit test
 * rather than an emulator run. That is what let BIT-100 land in Wave 1 instead of
 * queueing behind the engine (BIT-6). Two decisions are consequently *deferred to
 * the caller* rather than made here, and both are visible in the returned type:
 *
 * - choosing on-chain over lightning when an invoice exceeds channel capacity
 *   ([Destination.Lightning.onChainFallback]);
 * - fetching an LNURL to find out what it wants ([LnurlTarget.Service]).
 */
object DestinationParser {

    private const val BITCOIN_SCHEME = "bitcoin:"
    private val LIGHTNING_SCHEMES = listOf("lightning:", "lnurl:")
    private const val MAXIMUM_BITCOIN_DECIMALS = 8

    /**
     * Resolves [input] to a [Destination], the port of iOS's `parsedPaymentCode`.
     *
     * A `bitcoin:` link is read as BIP21: its path, `amount` and `lightning`, and nothing else, so
     * a label can't name the recipient. Any other code is one invoice, LNURL or address on its own.
     */
    fun parse(input: String, network: BitcoinNetwork): Destination {
        val code = input.trim()
        if (code.startsWith(BITCOIN_SCHEME, ignoreCase = true)) {
            return parseBitcoinLink(code.substring(BITCOIN_SCHEME.length), network)
        }

        // The in-app browser hands over `lnurl:` links too.
        val scheme = LIGHTNING_SCHEMES.firstOrNull { code.startsWith(it, ignoreCase = true) }.orEmpty()
        // A `lightning://` link has the same code after the slashes.
        val single = code.substring(scheme.length).let { if (scheme.isEmpty()) it else it.removePrefix("//") }
        Bolt11.parse(single, network)?.let { return Destination.Lightning(it.invoice, it.amountSats) }
        Lnurl.parse(single)?.let { return Destination.Lnurl(it.raw, it.target) }
        lnurlInWebLink(code)?.let { return it }
        return BitcoinAddress.normalise(code, network)?.let { Destination.OnChain(it) } ?: Destination.Unrecognised
    }

    // LUD-01's fallback: a web link that carries its LNURL in a `lightning` parameter.
    private fun lnurlInWebLink(code: String): Destination? {
        if (!code.startsWith("https://", ignoreCase = true) && !code.startsWith("http://", ignoreCase = true)) return null
        val value = code.substringBefore('#').substringAfter('?', "").split('&')
            .firstOrNull { decoded(it.substringBefore('=')).lowercase() == "lightning" }
            ?.let { decoded(it.substringAfter('=', "")).trim() }
        if (value == null || !value.startsWith("lnurl", ignoreCase = true)) return null
        return Lnurl.parse(value)?.let { Destination.Lnurl(it.raw, it.target) }
    }

    private fun parseBitcoinLink(link: String, network: BitcoinNetwork): Destination {
        val withoutFragment = link.substringBefore('#')
        // A `bitcoin://` link puts the address in the host instead.
        val address = BitcoinAddress.normalise(decoded(withoutFragment.substringBefore('?').removePrefix("//")), network)

        var amountSats: Long? = null
        var lightning: String? = null
        for (parameter in withoutFragment.substringAfter('?', "").split('&')) {
            val name = decoded(parameter.substringBefore('=')).lowercase()
            // BIP21 makes a link invalid when it requires something the wallet doesn't understand.
            if (name.startsWith("req-")) return Destination.UnsupportedLink

            val value = decoded(parameter.substringAfter('=', "")).trim()
            if (value.isEmpty()) continue
            when (name) {
                "amount" -> {
                    if (amountSats != null) return Destination.InvalidLink
                    amountSats = bip21Satoshis(value) ?: return Destination.InvalidLink
                }
                "lightning" -> {
                    if (lightning != null) return Destination.InvalidLink
                    lightning = value
                }
            }
        }

        // `amount=0` is the same as no amount.
        val onChain = address?.let { Destination.OnChain(it, amountSats?.takeIf { sats -> sats != 0L }) }
        lightning?.let { value ->
            Bolt11.parse(value, network)?.let { return Destination.Lightning(it.invoice, it.amountSats, onChain) }
            if (value.startsWith("lnurl", ignoreCase = true)) {
                Lnurl.parse(value)?.let { return Destination.Lnurl(it.raw, it.target) }
            }
        }
        return onChain ?: Destination.Unrecognised
    }

    /** A BIP21 amount is bitcoin in ASCII digits with an optional "." and at most 8 decimals. */
    private fun bip21Satoshis(value: String): Long? {
        val whole = value.substringBefore('.')
        val fraction = value.substringAfter('.', "")
        val digits = whole + fraction
        if (digits.isEmpty() || digits.any { it !in '0'..'9' } || fraction.length > MAXIMUM_BITCOIN_DECIMALS) return null
        return wholeSatoshis(BigDecimal(digits).movePointRight(MAXIMUM_BITCOIN_DECIMALS - fraction.length))
    }

    // A "+" stays a "+", as in iOS's URLComponents.
    private fun decoded(value: String): String =
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)
}
