package com.btprinter

import java.io.Closeable
import java.io.IOException

/**
 * A raw byte pipe to a printer. All calls block, so never use one on the main thread
 * ([PrinterManager] takes care of that). Failures throw [IOException].
 */
interface PrinterTransport : Closeable {
    /** Called at most once, from any thread, if an open connection drops by itself. */
    var onDisconnected: (() -> Unit)?

    fun connect()

    /**
     * Returns once the data was handed over (BLE: once the printer acknowledged every chunk).
     * [onProgress] gets the number of bytes handed over so far.
     */
    fun write(data: ByteArray, onProgress: (sent: Int) -> Unit = {})

    /** Next bytes sent by the printer, or null if nothing arrives in time. */
    fun read(timeoutMs: Long): ByteArray?

    /** Throws away replies nobody has read. */
    fun clearInput()

    /** Safe from any thread. Also cancels a [connect] that is still running. */
    override fun close()
}

enum class ConnectionType { BLE, CLASSIC }
