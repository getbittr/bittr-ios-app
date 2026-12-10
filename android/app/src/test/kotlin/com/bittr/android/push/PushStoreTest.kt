package com.bittr.android.push

import com.bittr.android.core.push.PushEnvelope
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PushStoreTest {

    private val file = File(Files.createTempDirectory("bittr-pushes").toFile(), "pushes.json")

    @Test
    fun `waiting pushes, seen ids, answered payouts and invoices survive a relaunch`() {
        val pushes = listOf(
            WaitingPush("p1", 1, PushEnvelope.LightningPayout("n1", 5_000)),
            WaitingPush("a1", 2, PushEnvelope.LightningAddress(21_000, "[]", "7", "user", "https://pay.example.com")),
            WaitingPush("h1", 3, PushEnvelope.HtlcIncoming),
            WaitingPush("e1", 4, PushEnvelope.HtlcExpired("Expired", null, "9")),
            WaitingPush("i1", 5, PushEnvelope.Information("Hello", "World")),
            WaitingPush("s1", 6, PushEnvelope.Swap("swap", "invoice.settled")),
            WaitingPush("u1", 7, PushEnvelope.Unknown(PushEnvelope.Unknown.Reason.NOT_AN_OBJECT)),
        )
        val first = PushStore(file)
        pushes.forEach { assertTrue(first.storeWaitingPush(it)) }
        first.rememberAnsweredPayout("n0")
        first.rememberPayoutInvoice("ABC", "n1")

        val relaunched = PushStore(file)
        assertEquals(pushes, relaunched.waitingPushes())
        assertTrue(relaunched.payoutWasAnswered("n0"))
        assertEquals("n1", relaunched.payoutFor("abc"))
        assertFalse("an id already received", relaunched.storeWaitingPush(WaitingPush("p1", 50_000, PushEnvelope.Information("new", "content"))))
    }

    @Test
    fun `a push waiting with the same content is not stored twice, and an expired one clears only earlier payments`() {
        val store = PushStore()
        assertTrue(store.storeWaitingPush(WaitingPush("p1", 0, PushEnvelope.LightningPayout("n1", 5_000))))
        assertFalse(store.storeWaitingPush(WaitingPush("p2", 60_000, PushEnvelope.LightningPayout("n1", 5_000))))
        assertFalse(
            "confirmed on the Device screen, but still waiting",
            store.storeWaitingPush(WaitingPush("p3", 60_000, PushEnvelope.LightningPayout("n1", 5_000)), confirmedByUser = true),
        )

        store.storeWaitingPush(WaitingPush("h1", 10, PushEnvelope.HtlcIncoming))
        store.storeWaitingPush(WaitingPush("h2", 30, PushEnvelope.HtlcIncoming))
        store.forgetIncomingPaymentPushes(20)
        assertEquals(listOf("p1", "h2"), store.waitingPushes().map { it.id })

        store.clear()
        assertTrue(store.waitingPushes().isEmpty())
    }

    @Test
    fun `a file it cannot write or read the way it expects costs nothing but persistence`() {
        val unwritable = PushStore(File("/dev/null/pushes.json"))
        assertTrue(unwritable.storeWaitingPush(WaitingPush("p1", 0, PushEnvelope.HtlcIncoming)))
        assertEquals(1, unwritable.waitingPushes().size)

        file.writeText("""{"payoutInvoices":{"abc":{},"def":"n1"},"answeredPayouts":[{}]}""")
        val odd = PushStore(file)
        assertEquals("n1", odd.payoutFor("def"))
        assertEquals(null, odd.payoutFor("abc"))
    }
}
