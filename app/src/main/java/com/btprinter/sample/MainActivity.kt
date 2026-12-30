package com.btprinter.sample

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import com.btprinter.BtPermissions
import com.btprinter.ConnectionType
import com.btprinter.EscPos
import com.btprinter.FoundPrinter
import com.btprinter.PrintJob
import com.btprinter.PrintStage
import com.btprinter.PrinterScanner
import com.btprinter.PrinterState
import com.btprinter.Problem
import com.btprinter.sample.ReceiptPrinterView.Light

class MainActivity : Activity() {
    private val printer get() = (application as SampleApp).printer
    private val scanner by lazy { PrinterScanner(this) }
    private val paper by lazy { findViewById<ReceiptPrinterView>(R.id.paper) }
    private var choosing = false
    private val waiting = LinkedHashMap<PrintJob, ReceiptPrinterView.Sheet>()
    private var pulse: ObjectAnimator? = null
    private val tick = Runnable { render(printer.state) }

    private fun <T : View> v(id: Int): T = findViewById(id)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        if (Build.VERSION.SDK_INT >= 30) v<View>(R.id.root).setOnApplyWindowInsetsListener { view, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        v<View>(R.id.change).setOnClickListener { choosing = !choosing; if (!choosing) scanner.stop(); render(printer.state) }
        v<View>(R.id.scan).setOnClickListener { if (BtPermissions.granted(this)) scan() else requestPermissions(BtPermissions.required, DO_SCAN) }
        v<View>(R.id.printReceipt).setOnClickListener { print("Receipt", Samples.receipt()) }
        v<View>(R.id.printKitchen).setOnClickListener { print("Kitchen ticket", Samples.kitchenTicket()) }
        v<View>(R.id.cancel).setOnClickListener {
            waiting.forEach { (job, sheet) -> job.cancel(); sheet.remove() }
            waiting.clear()
            showCancel()
            say("Print cancelled")
        }
    }

    override fun onStart() {
        super.onStart()
        printer.onStateChanged = { Log.i(TAG, "State: $it"); render(it) }
        render(printer.state)
        printer.start() // coming back to the app: do not sit out a long countdown
    }

    override fun onStop() {
        printer.onStateChanged = null
        v<View>(R.id.dot).removeCallbacks(tick)
        scanner.stop()
        resetScanButton()
        super.onStop()
    }

    // ---- connection stage ----

    private fun render(s: PrinterState) {
        val title: String
        val detail: String
        val color: Int
        var fix: Pair<String, () -> Unit>? = null
        when (s) {
            PrinterState.NotSetUp -> {
                title = "Set up your printer"; color = GREY; paper.light = Light.OFF
                detail = "You only do this once. After that it connects by itself."
            }
            is PrinterState.Connecting -> {
                title = "Connecting..."; color = AMBER; paper.light = Light.BUSY
                detail = s.printer.label + (s.lastProblem?.let { ", try ${s.attempt}\n${it.message}." } ?: "")
            }
            is PrinterState.Connected -> {
                val problem = s.status?.problem
                title = when {
                    problem == null -> "Connected"
                    s.status?.coverOpen == true -> "Printer cover is open"
                    s.status?.paperOut == true -> "Out of paper"
                    else -> "Printer problem"
                }
                color = if (problem == null) GREEN else RED
                paper.light = if (problem == null) Light.READY else Light.PROBLEM
                detail = when {
                    problem == null -> s.printer.label
                    s.status?.coverOpen == true -> "Close the cover on ${s.printer.label} to keep printing."
                    s.status?.paperOut == true -> "Put a new roll in ${s.printer.label} to keep printing."
                    else -> "Check ${s.printer.label}."
                }
            }
            is PrinterState.Waiting -> {
                title = if (s.problem == Problem.CONNECTION_LOST) "Connection lost" else "Couldn't connect"
                color = RED; paper.light = Light.PROBLEM
                val next = s.retryAt?.let { "Trying again in ${((it - SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(1)} s" }
                    ?: "It reconnects by itself once this is fixed."
                detail = "${s.problem.message}.\n$next"
                fix = when (s.problem) {
                    Problem.BLUETOOTH_OFF -> "Turn on Bluetooth" to ::turnOnBluetooth
                    Problem.NO_PERMISSION -> "Allow Bluetooth" to { requestPermissions(BtPermissions.required, DO_CONNECT) }
                    else -> null
                }
            }
        }
        val titleView = v<TextView>(R.id.title)
        if (titleView.text.toString() != title) {
            titleView.text = title
            titleView.alpha = 0f
            titleView.animate().alpha(1f).setDuration(150)
        }
        v<TextView>(R.id.detail).text = detail
        val powerView = v<TextView>(R.id.power)
        val hw = (s as? PrinterState.Connected)?.status
        val powerText = hw?.let(::formatPower)
        if (powerText != null) {
            powerView.visibility = View.VISIBLE
            powerView.text = powerText
            val lowBattery = (hw.batteryBars ?: 4) <= 1 && hw.charging != true
            powerView.setTextColor(if (lowBattery) AMBER else getColor(R.color.muted))
        } else {
            powerView.visibility = View.GONE
        }
        v<Button>(R.id.fix).apply {
            visibility = if (fix == null) View.GONE else View.VISIBLE
            text = fix?.first
            setOnClickListener { fix?.second?.invoke() }
        }
        v<View>(R.id.setup).visibility = if (choosing || s == PrinterState.NotSetUp) View.VISIBLE else View.GONE
        v<TextView>(R.id.change).apply {
            visibility = if (s == PrinterState.NotSetUp) View.GONE else View.VISIBLE
            text = if (choosing) "Close" else "Change"
        }
        listOf(R.id.printReceipt, R.id.printKitchen).forEach { v<View>(it).isEnabled = s != PrinterState.NotSetUp }

        val dot = v<View>(R.id.dot)
        dot.backgroundTintList = ColorStateList.valueOf(color)
        if (s is PrinterState.Connecting) {
            if (pulse == null) pulse = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, .25f).apply {
                duration = 600; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE; start()
            }
        } else { pulse?.cancel(); pulse = null; dot.alpha = 1f }
        dot.removeCallbacks(tick)
        if (s is PrinterState.Waiting && s.retryAt != null) dot.postDelayed(tick, 500)
    }

    // ---- printing ----

    private fun print(what: String, receipt: EscPos) {
        val again = v<View>(R.id.again)
        again.visibility = View.GONE
        val sheet = paper.add(receipt)
        lateinit var job: PrintJob
        job = printer.print(receipt.build()) { stage ->
            if (stage !is PrintStage.Sending) Log.i(TAG, "$what: $stage")
            if (stage != PrintStage.WaitingForPrinter && waiting.remove(job) != null) showCancel()
            when (stage) {
                PrintStage.WaitingForPrinter -> {
                    waiting[job] = sheet
                    showCancel()
                    say("$what is waiting. It prints when the printer reconnects.")
                }
                is PrintStage.Sending -> {
                    if (stage.sent == 0) paper.light = Light.READY
                    if (stage.sent == 0) say("Printing ${what.lowercase()}...")
                    sheet.progress(stage.sent / stage.total.toFloat())
                }
                PrintStage.Done -> sheet.finish {
                    say("$what sent to the printer")
                    paper.performHapticFeedback(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY)
                }
                is PrintStage.Failed -> {
                    sheet.fail()
                    paper.light = Light.PROBLEM
                    say("$what: ${stage.message}")
                    again.visibility = View.VISIBLE
                    again.setOnClickListener { print(what, receipt) }
                    paper.performHapticFeedback(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS)
                }
            }
        }
    }

    private fun formatPower(s: com.btprinter.PrinterStatus): String? {
        val parts = mutableListOf<String>()
        s.batteryBars?.let { bars ->
            val meter = "▮".repeat(bars.coerceIn(0, 4)) + "▯".repeat((4 - bars).coerceIn(0, 4))
            parts += if (bars <= 1 && s.charging != true) "Low battery $meter ($bars/4)" else "Battery $meter ($bars/4)"
        }
        when (s.charging) {
            true -> parts += "Charging"
            false -> parts += "On battery"
            null -> {}
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("  ·  ")
    }

    private fun say(s: String) { v<TextView>(R.id.job).text = s }

    private fun showCancel() { v<View>(R.id.cancel).visibility = if (waiting.isEmpty()) View.GONE else View.VISIBLE }

    // ---- first-time setup ----

    private fun scan() {
        val list = v<LinearLayout>(R.id.found)
        val discovered = mutableListOf<FoundPrinter>()
        list.removeAllViews()
        v<Button>(R.id.scan).apply { isEnabled = false; text = "Looking for printers..." }
        scanner.start(onFound = { p ->
            discovered += p
            discovered.sortByDescending { it.rssi }
            list.removeAllViews()
            discovered.forEach { list.addView(printerButton(it)) }
        }) { error ->
            resetScanButton()
            if (error != null || discovered.isEmpty()) say(error ?: "No printer found. Turn it on and keep it close.")
        }
    }

    private fun resetScanButton() { v<Button>(R.id.scan).apply { isEnabled = true; text = "Find printer" } }

    private fun printerButton(p: FoundPrinter) = Button(this).apply {
        val proximity = when {
            p.rssi >= -55 -> "Very close"
            p.rssi >= -75 -> "Nearby"
            else -> "Far"
        }
        text = "Use ${p.name} (${p.shortId})  ·  $proximity"
        isAllCaps = false
        setOnClickListener {
            scanner.stop()
            resetScanButton()
            v<LinearLayout>(R.id.found).removeAllViews()
            choosing = false
            printer.setUp(p.name, p.address, if (v<CheckBox>(R.id.classic).isChecked) ConnectionType.CLASSIC else ConnectionType.BLE)
        }
    }

    @SuppressLint("MissingPermission") // This button only shows once permission is granted.
    private fun turnOnBluetooth() = startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        when {
            BtPermissions.granted(this) -> if (code == DO_SCAN) scan() else printer.retryNow()
            // Android stops showing the prompt after two refusals; settings is the only way then.
            BtPermissions.required.none(::shouldShowRequestPermissionRationale) && results.isNotEmpty() ->
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            else -> say("Bluetooth permission is needed to reach the printer")
        }
    }

    private companion object {
        const val TAG = "BtPrinter"
        const val DO_SCAN = 1
        const val DO_CONNECT = 2
        const val GREY = 0xFF8A8F9A.toInt()
        const val AMBER = 0xFFE99A00.toInt()
        const val GREEN = 0xFF1FAE61.toInt()
        const val RED = 0xFFE5483F.toInt()
    }
}
