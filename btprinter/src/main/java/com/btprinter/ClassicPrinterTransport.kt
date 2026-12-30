package com.btprinter

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Classic Bluetooth serial port (SPP). Android may show a pairing window asking for a PIN
 * the first time; common printer defaults are 0000 and 1234.
 */
@SuppressLint("MissingPermission") // The app asks for BtPermissions.required first.
class ClassicPrinterTransport(private val device: BluetoothDevice) : PrinterTransport {
    override var onDisconnected: (() -> Unit)? = null
    private val input = LinkedBlockingQueue<ByteArray>()
    @Volatile private var socket: BluetoothSocket? = null

    override fun connect() {
        val s = device.createInsecureRfcommSocketToServiceRecord(SPP)
        socket = s
        try {
            s.connect()
        } catch (e: IOException) {
            close()
            throw IOException("Classic Bluetooth connection failed: ${e.message}", e)
        }
        thread(name = "printer-reader", isDaemon = true) {
            val buf = ByteArray(512)
            try {
                while (true) {
                    val n = s.inputStream.read(buf)
                    if (n < 0) break
                    input.offer(buf.copyOf(n))
                }
            } catch (_: IOException) {
                // Socket closed, by us or by the printer.
            }
            if (socket === s) { // still set, so close() was not called: the link dropped
                close()
                onDisconnected?.invoke()
            }
        }
    }

    override fun write(data: ByteArray, onProgress: (Int) -> Unit) {
        val out = (socket ?: throw IOException("Not connected")).outputStream
        var i = 0
        while (i < data.size) {
            val n = minOf(CHUNK, data.size - i)
            out.write(data, i, n)
            i += n
            onProgress(i)
        }
        out.flush()
    }

    override fun read(timeoutMs: Long): ByteArray? = input.poll(timeoutMs, TimeUnit.MILLISECONDS)

    override fun clearInput() = input.clear()

    override fun close() {
        val s = socket
        socket = null
        try { s?.close() } catch (_: IOException) { }
    }

    companion object {
        private const val CHUNK = 128
        val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
    }
}
