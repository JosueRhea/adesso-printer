package com.btprinter

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Bluetooth Low Energy. No pairing and no PIN needed.
 *
 * Uses the 18F0 print service: 2AF1 = data to the printer, 2AF0 = replies from it.
 * For a printer with other UUIDs, pass them in the constructor.
 */
@SuppressLint("MissingPermission") // The app asks for BtPermissions.required first.
class BlePrinterTransport(
    private val context: Context,
    private val device: BluetoothDevice,
    private val serviceUuid: UUID = SERVICE,
    private val writeUuid: UUID = WRITE,
    private val notifyUuid: UUID = NOTIFY,
) : PrinterTransport {

    private sealed interface Event {
        data class Connection(val status: Int, val connected: Boolean) : Event
        data class Mtu(val mtu: Int, val status: Int) : Event
        data class Services(val status: Int) : Event
        data class DescriptorWritten(val status: Int) : Event
        data class Written(val status: Int) : Event
    }

    override var onDisconnected: (() -> Unit)? = null

    private val events = LinkedBlockingQueue<Event>()
    private val input = LinkedBlockingQueue<ByteArray>()
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var ready = false
    @Volatile private var closed = false
    private var writeChar: BluetoothGattCharacteristic? = null
    private var chunkSize = DEFAULT_MTU - ATT_HEADER

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            val connected = newState == BluetoothProfile.STATE_CONNECTED
            events.offer(Event.Connection(status, connected))
            if (!connected && ready) {
                ready = false
                onDisconnected?.invoke()
            }
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { events.offer(Event.Mtu(mtu, status)) }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { events.offer(Event.Services(status)) }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            events.offer(Event.DescriptorWritten(status))
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            events.offer(Event.Written(status))
        }
        // Android 13+
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            input.offer(value.copyOf())
        }
        // Android 12 and older
        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) c.value?.let { input.offer(it.copyOf()) }
        }
    }

    override fun connect() {
        try {
            val g = openLink()

            // Bigger packets are faster. The printer may refuse, then 20 bytes per write still works.
            if (g.requestMtu(WANTED_MTU)) {
                val m = await<Event.Mtu>(STEP_TIMEOUT_MS, "set packet size")
                if (m.status == BluetoothGatt.GATT_SUCCESS) chunkSize = (m.mtu - ATT_HEADER).coerceIn(20, 512)
            }

            if (!g.discoverServices()) throw IOException("Could not read the printer's services")
            val s = await<Event.Services>(STEP_TIMEOUT_MS, "find services")
            if (s.status != BluetoothGatt.GATT_SUCCESS) throw IOException("Service discovery failed (status ${s.status})")
            val service = g.getService(serviceUuid) ?: throw IOException("This device has no print service $serviceUuid")
            writeChar = service.getCharacteristic(writeUuid) ?: throw IOException("Print channel $writeUuid not found")
            service.getCharacteristic(notifyUuid)?.let { enableReplies(g, it) }
            ready = true
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    /**
     * Android sometimes fails at once (status 133), for example right after another connection closed,
     * so a quick failure gets a second try. A slow one means the printer is not there.
     */
    private fun openLink(): BluetoothGatt {
        var status = 0
        repeat(CONNECT_ATTEMPTS) { attempt ->
            if (attempt > 0) Thread.sleep(RETRY_DELAY_MS)
            events.clear()
            if (closed) throw IOException("Cancelled")
            // TRANSPORT_LE matters: these printers speak both kinds of Bluetooth on one address.
            val g = device.connectGatt(context.applicationContext, false, callback, BluetoothDevice.TRANSPORT_LE)
                ?: throw IOException("Bluetooth is off or unavailable")
            gatt = g
            val started = System.nanoTime()
            val c = await<Event.Connection>(CONNECT_TIMEOUT_MS, "connect")
            if (c.connected && c.status == BluetoothGatt.GATT_SUCCESS) return g
            status = c.status
            Log.w("BtPrinter", "BLE attempt ${attempt + 1} of $CONNECT_ATTEMPTS failed, status $status")
            dropLink()
            if (System.nanoTime() - started > QUICK_FAILURE_MS * 1_000_000) throw IOException("BLE connection failed (status $status)")
        }
        throw IOException("BLE connection failed (status $status). Is the printer on and free?")
    }

    private fun enableReplies(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
        val d = c.getDescriptor(CLIENT_CONFIG) ?: return
        g.setCharacteristicNotification(c, true)
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val started = if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run { d.value = value; g.writeDescriptor(d) }
        }
        if (!started) throw IOException("Could not turn on printer replies")
        val r = await<Event.DescriptorWritten>(STEP_TIMEOUT_MS, "turn on replies")
        if (r.status != BluetoothGatt.GATT_SUCCESS) throw IOException("Could not turn on printer replies (status ${r.status})")
    }

    override fun write(data: ByteArray, onProgress: (Int) -> Unit) {
        val g = gatt
        val c = writeChar
        if (!ready || g == null || c == null) throw IOException("Not connected")
        var i = 0
        while (i < data.size) {
            val end = minOf(i + chunkSize, data.size)
            val chunk = data.copyOfRange(i, end)
            val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT // with acknowledgement
            val started = if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, chunk, type) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run { c.writeType = type; c.value = chunk; g.writeCharacteristic(c) }
            }
            if (!started) throw IOException("Send failed at byte $i of ${data.size}")
            // Long timeout: the printer holds back the acknowledgement while its buffer is full.
            val w = await<Event.Written>(WRITE_TIMEOUT_MS, "send data")
            if (w.status != BluetoothGatt.GATT_SUCCESS) throw IOException("Send failed at byte $i of ${data.size} (status ${w.status})")
            i = end
            onProgress(i)
        }
    }

    override fun read(timeoutMs: Long): ByteArray? = input.poll(timeoutMs, TimeUnit.MILLISECONDS)

    override fun clearInput() = input.clear()

    override fun close() {
        closed = true
        dropLink()
        events.offer(Event.Connection(STATUS_CLOSED, false)) // wakes a connect() that is waiting
    }

    private fun dropLink() {
        ready = false
        writeChar = null
        gatt?.let { it.disconnect(); it.close() }
        gatt = null
    }

    private inline fun <reified T : Event> await(timeoutMs: Long, step: String): T {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            val e = events.poll(maxOf(0, end - System.nanoTime()), TimeUnit.NANOSECONDS)
                ?: throw IOException("Timed out trying to $step")
            if (e is T) return e
            if (e is Event.Connection && !e.connected) throw IOException("Printer disconnected (status ${e.status})")
        }
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("000018f0-0000-1000-8000-00805f9b34fb")
        val WRITE: UUID = UUID.fromString("00002af1-0000-1000-8000-00805f9b34fb")
        val NOTIFY: UUID = UUID.fromString("00002af0-0000-1000-8000-00805f9b34fb")
        private val CLIENT_CONFIG: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val DEFAULT_MTU = 23
        private const val WANTED_MTU = 247
        private const val ATT_HEADER = 3
        private const val CONNECT_ATTEMPTS = 2 // PrinterManager keeps trying after that
        private const val RETRY_DELAY_MS = 1_000L
        private const val CONNECT_TIMEOUT_MS = 8_000L
        private const val QUICK_FAILURE_MS = 3_000L
        private const val STATUS_CLOSED = -1
        private const val STEP_TIMEOUT_MS = 8_000L
        private const val WRITE_TIMEOUT_MS = 20_000L
    }
}
