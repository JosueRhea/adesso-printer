package com.btprinter

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid

data class FoundPrinter(val name: String, val address: String, val rssi: Int, val device: BluetoothDevice) {
    /** Last 4 hex characters of the Bluetooth MAC address (e.g. "BB0E"), to tell identical models apart. */
    val shortId: String get() = shortMacId(address)
}

internal fun shortMacId(address: String): String = address.replace(":", "").takeLast(4).uppercase()

/** Finds nearby printers that advertise the BLE print service. Callbacks run on the main thread. */
@SuppressLint("MissingPermission") // The app asks for BtPermissions.required first.
class PrinterScanner(context: Context) {
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val main = Handler(Looper.getMainLooper())
    private var active: ScanCallback? = null
    private val timeout = Runnable { finish(null) }
    private var done: ((String?) -> Unit)? = null

    val isBluetoothOn: Boolean get() = adapter?.isEnabled == true

    /** [onDone] gets null when the scan ended normally, or an error message. */
    fun start(durationMs: Long = 10_000, onFound: (FoundPrinter) -> Unit, onDone: (error: String?) -> Unit) {
        stop()
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (scanner == null) { onDone("Bluetooth is off"); return }
        val seen = HashSet<String>()
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val name = r.scanRecord?.deviceName ?: r.device.name ?: return
                if (seen.add(r.device.address)) onFound(FoundPrinter(name, r.device.address, r.rssi, r.device))
            }
            override fun onScanFailed(code: Int) = finish("Scan failed (code $code)")
        }
        active = cb
        done = onDone
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(BlePrinterTransport.SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, cb)
        main.postDelayed(timeout, durationMs)
    }

    fun stop() {
        main.removeCallbacks(timeout)
        active?.let { cb -> adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner?.stopScan(cb) }
        active = null
        done = null
    }

    private fun finish(error: String?) {
        val d = done
        stop()
        d?.invoke(error)
    }
}
