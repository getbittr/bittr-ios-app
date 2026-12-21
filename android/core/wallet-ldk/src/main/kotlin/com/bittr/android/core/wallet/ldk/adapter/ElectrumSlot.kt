package com.bittr.android.core.wallet.ldk.adapter

// Connects outside the lock, so a server that stalls the handshake never holds up a close or an open.
internal class ElectrumSlot<C : AutoCloseable>(
    private val lock: Any,
    private val connect: () -> C,
) {
    @Volatile
    private var client: C? = null

    fun get(): C {
        synchronized(lock) { client }?.let { return it }
        val fresh = connect()
        val kept = synchronized(lock) { client ?: fresh.also { client = it } }
        if (kept !== fresh) runCatching { fresh.close() }
        return kept
    }

    // Whether the new client went in: not when stillWanted, asked under the lock, says no.
    fun replace(stillWanted: () -> Boolean): Boolean {
        val fresh = connect()
        var previous: C? = null
        val installed = synchronized(lock) {
            stillWanted().also { wanted ->
                if (wanted) {
                    previous = client
                    client = fresh
                }
            }
        }
        // A call still inside the closed client keeps its handle until it returns.
        runCatching { (if (installed) previous else fresh)?.close() }
        return installed
    }

    fun forget() {
        client = null
    }

    fun closeLocked() {
        runCatching { client?.close() }
        client = null
    }
}
