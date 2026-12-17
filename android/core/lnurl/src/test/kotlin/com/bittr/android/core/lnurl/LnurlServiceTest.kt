package com.bittr.android.core.lnurl

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class LnurlServiceTest {

    @Test
    fun `a pay request with a range reads its callback, limits and last text description`() {
        val body = """{"tag":"payRequest","callback":"https://spiritedlizard2.lnbits.com/lnurlp/api/v1/lnurl/cb/FRV7Uj",
            "minSendable":1000,"maxSendable":100000000,
            "metadata":"[[\"text/plain\", \"Payment to tom\"], [\"text/identifier\", \"tom@spiritedlizard2.lnbits.com\"]]"}"""
        assertEquals(
            LnurlServiceResponse.Pay(
                callback = "https://spiritedlizard2.lnbits.com/lnurlp/api/v1/lnurl/cb/FRV7Uj",
                minSendableMsat = 1000,
                maxSendableMsat = 100_000_000,
                description = "Payment to tom",
                metadata = """[["text/plain", "Payment to tom"], ["text/identifier", "tom@spiritedlizard2.lnbits.com"]]""",
            ),
            LnurlService.parse(body),
        )
    }

    @Test
    fun `iOS keeps the last text-plain entry when there are two`() {
        assertEquals("second", LnurlService.description("""[["text/plain","first"],["text/plain","second"]]"""))
        assertEquals(null, LnurlService.description("not json"))
    }

    @Test
    fun `the metadata is kept exactly as the service wrote it, once unescaped`() {
        val body = """{"tag":"payRequest","callback":"https://x.com","minSendable":1,"maxSendable":1,""" +
            """"metadata":"[[\"text/plain\",  \"Caf\u00e9 \\n\"]]"}"""
        val pay = LnurlService.parse(body) as LnurlServiceResponse.Pay
        assertEquals("[[\"text/plain\",  \"Caf\u00e9 \\n\"]]", pay.metadata)
    }

    @Test
    fun `an invoice matches only for the exact amount, and a description hash only for the metadata's`() {
        // SHA-256 of "abc", from FIPS 180-2.
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(true, LnurlService.invoiceMatches(1_500, "abc", 1_500, hash))
        assertEquals(true, LnurlService.invoiceMatches(1_500, "abc", 1_500, hash.uppercase()))
        assertEquals(false, LnurlService.invoiceMatches(1_500, "abc", 1_000, hash))
        assertEquals(false, LnurlService.invoiceMatches(1_500, "abc", null, hash))
        assertEquals(false, LnurlService.invoiceMatches(1_500, "abd", 1_500, hash))
        assertEquals(true, LnurlService.invoiceMatches(1_500, "abc", 1_500, null))
        assertEquals(true, LnurlService.invoiceMatches(1_500, null, 1_500, null))
        assertEquals(false, LnurlService.invoiceMatches(1_500, null, 1_500, hash))
        assertEquals(false, LnurlService.invoiceMatches(1_500, null, 1_000, null))
    }

    @Test
    fun `added values are encoded down to the unreserved characters`() {
        assertEquals(
            "https://x.com/cb?a=b%20c&k1=a%20%2B%2A%23%25~-._",
            LnurlService.withQuery("https://x.com/cb?a=b%20c", "k1" to "a +*#%~-._"),
        )
    }

    @Test
    fun `withdraw, login, unknown tags and garbage are told apart`() {
        assertEquals(
            LnurlServiceResponse.Withdraw("https://x.com/cb", "abc", 10_000, 10_000),
            LnurlService.parse("""{"tag":"withdrawRequest","callback":"https://x.com/cb","k1":"abc","minWithdrawable":10000,"maxWithdrawable":10000}"""),
        )
        assertEquals(
            LnurlServiceResponse.Login("https://x.com/auth", "k", "login"),
            LnurlService.parse("""{"tag":"login","callback":"https://x.com/auth","k1":"k","action":"login"}"""),
        )
        assertEquals(LnurlServiceResponse.Unsupported, LnurlService.parse("""{"tag":"channelRequest"}"""))
        assertEquals(LnurlServiceResponse.Unsupported, LnurlService.parse("""{"tag":"payRequest","callback":"https://x.com"}"""))
        assertEquals(LnurlServiceResponse.Unreadable, LnurlService.parse("<html>"))
    }

    @Test
    fun `the pay callback gives an invoice or the service's detail`() {
        assertEquals(LnurlPayCallback.Invoice("lnbc1"), LnurlService.parsePayCallback("""{"pr":" lnbc1 ","routes":[]}"""))
        assertEquals(
            LnurlPayCallback.Refused("Unable to connect to https://api.getalby.com."),
            LnurlService.parsePayCallback("""{"detail":"Unable to connect to https://api.getalby.com.","status":"pending"}"""),
        )
        assertEquals(LnurlPayCallback.Unreadable, LnurlService.parsePayCallback("<html>"))
    }

    @Test
    fun `status OK is the only success`() {
        assertEquals(true, LnurlService.parseStatus("""{"status":"OK"}""")?.ok)
        val refused = LnurlService.parseStatus("""{"status":"ERROR","reason":"expired"}""")
        assertEquals(false, refused?.ok)
        assertEquals("expired", refused?.reason)
        assertEquals(null, LnurlService.parseStatus("<html>"))
    }

    @Test
    fun `callback parameters are appended to an existing query and encoded`() {
        assertEquals("https://x.com/cb?amount=1500000", LnurlService.withQuery("https://x.com/cb", "amount" to "1500000"))
        assertEquals(
            "https://x.com/cb?id=7&k1=a%2Bb&pr=lnbc1",
            LnurlService.withQuery("https://x.com/cb?id=7&k1=old", "k1" to "a+b", "pr" to "lnbc1"),
        )
    }

    @Test
    fun `the auth seed and linking key are HMAC-SHA256 as on iOS`() {
        val seed = LnurlAuthKeys.seed("  Attack urge ACROSS  ")
        assertArrayEquals(seed, LnurlAuthKeys.seed("attack urge across"))
        assertEquals(32, seed.size)
        // Host case never changes the key.
        assertArrayEquals(LnurlAuthKeys.linkingPrivateKey(seed, "Site.com"), LnurlAuthKeys.linkingPrivateKey(seed, "site.com"))
        assertEquals("Log in", LnurlAuthKeys.actionText("LOGIN"))
        assertEquals("Authenticate", LnurlAuthKeys.actionText(null))
    }
}
