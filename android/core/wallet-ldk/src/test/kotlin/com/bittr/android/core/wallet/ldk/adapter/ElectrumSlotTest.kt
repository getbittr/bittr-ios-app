package com.bittr.android.core.wallet.ldk.adapter

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ElectrumSlotTest {

    private class Client(val name: Int) : AutoCloseable {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    private val lock = Any()
    private var made = 0

    @Test
    fun `a connect that hangs does not hold the lock`() {
        val connecting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slot = ElectrumSlot(lock) {
            connecting.countDown()
            release.await()
            Client(++made)
        }
        val hung = thread { slot.get() }
        assertTrue(connecting.await(5, TimeUnit.SECONDS))

        val lockTaken = CountDownLatch(1)
        thread { synchronized(lock) { slot.closeLocked() }; lockTaken.countDown() }
        assertTrue(lockTaken.await(5, TimeUnit.SECONDS))

        release.countDown()
        hung.join(5_000)
    }

    @Test
    fun `get connects once and keeps the client`() {
        val slot = ElectrumSlot(lock) { Client(++made) }
        val first = slot.get()
        assertSame(first, slot.get())
        assertEquals(1, made)
    }

    @Test
    fun `a client connected while another went in is closed, and the one in place is used`() {
        lateinit var slot: ElectrumSlot<Client>
        var racing = true
        slot = ElectrumSlot(lock) {
            val client = Client(++made)
            if (racing) {
                racing = false
                assertTrue(slot.replace { true })
            }
            client
        }
        val got = slot.get()
        assertEquals(2, got.name)
        assertFalse(got.closed)
        assertEquals(2, made)
    }

    @Test
    fun `replace closes the previous client`() {
        val slot = ElectrumSlot(lock) { Client(++made) }
        val previous = slot.get()
        assertTrue(slot.replace { true })
        assertTrue(previous.closed)
        assertEquals(2, slot.get().name)
    }

    @Test
    fun `a client no longer wanted by the time it connects is closed, and the current one kept`() {
        val slot = ElectrumSlot(lock) { Client(++made) }
        val current = slot.get()
        assertFalse(slot.replace { false })
        assertFalse(current.closed)
        assertSame(current, slot.get())
        assertEquals(2, made)
    }

    @Test
    fun `a forgotten client is left open, and the next get connects a new one`() {
        val slot = ElectrumSlot(lock) { Client(++made) }
        val hung = slot.get()
        slot.forget()
        assertFalse(hung.closed)
        assertEquals(2, slot.get().name)
    }

    @Test
    fun `closing closes the client and the next get connects a new one`() {
        val slot = ElectrumSlot(lock) { Client(++made) }
        val first = slot.get()
        synchronized(lock) { slot.closeLocked() }
        assertTrue(first.closed)
        assertEquals(2, slot.get().name)
    }
}
