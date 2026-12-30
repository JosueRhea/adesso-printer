package com.btprinter

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Keeps the printer connected without anyone touching it.
 *
 * Call [setUp] once with the printer the user picked. After that, [start] (from Application.onCreate)
 * is all it takes: it connects, reconnects after every drop, and holds print jobs while offline.
 * Work happens on one background thread; callbacks arrive on the main thread.
 */
class PrinterManager(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("btprinter", Context.MODE_PRIVATE)
    private val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())

    // Only touched on worker, except that forget() and setUp() may close `connecting` to cancel it.
    private var target: SavedPrinter? = load()
    private var transport: PrinterTransport? = null
    private var failures = 0
    private var lastProblem: Problem? = null
    private var retry: ScheduledFuture<*>? = null
    private var status: PrinterStatus? = null
    private var lastRaw: List<Int?>? = null
    private var firstReplyAt = 0L
    private val jobs = ArrayDeque<PrintJob>()
    @Volatile private var connecting: PrinterTransport? = null

    /** Read on the main thread. */
    var state: PrinterState = PrinterState.NotSetUp
        private set
    var onStateChanged: ((PrinterState) -> Unit)? = null

    init {
        worker.scheduleWithFixedDelay(guarded { checkWhileIdle() }, STATUS_EVERY_MS, STATUS_EVERY_MS, TimeUnit.MILLISECONDS)
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                    BluetoothAdapter.STATE_ON -> retryNow()
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> onWorker {
                        if (target != null) { drop(); waitFor(Problem.BLUETOOTH_OFF) }
                    }
                }
            }
        }, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    /** Connects to the saved printer, if there is one. Call it as often as you like. */
    fun start() = retryNow()

    /** Skips the countdown. Does nothing while connected. */
    fun retryNow() = onWorker { if (transport == null) tryConnect() }

    /** First-time setup, or switching printers. It is remembered once the first connection works. */
    fun setUp(name: String, address: String, type: ConnectionType = ConnectionType.BLE) {
        connecting?.close()
        onWorker {
            drop()
            failures = 0
            lastProblem = null
            target = SavedPrinter(name, address, type)
            tryConnect()
        }
    }

    /** Disconnects and forgets the printer. */
    fun forget() {
        connecting?.close()
        onWorker {
            drop()
            retry?.cancel(false)
            target = null
            prefs.edit().clear().apply()
            while (jobs.isNotEmpty()) jobs.removeFirst().report(PrintStage.Failed("The printer was removed", false))
            post(PrinterState.NotSetUp)
        }
    }

    /**
     * Prints [data]. If the printer is offline the job waits up to [waitMs] for it to come back,
     * then fails, so an old order never prints by surprise. A job that breaks off halfway is not
     * repeated by itself, because that could print it twice.
     */
    fun print(data: ByteArray, waitMs: Long = 60_000, onStage: (PrintStage) -> Unit = {}): PrintJob {
        val job = PrintJob(data, SystemClock.elapsedRealtime() + waitMs, onStage)
        // Say so at once: the worker can be busy for seconds with a connection attempt.
        main.post { if (state !is PrinterState.Connected) onStage(PrintStage.WaitingForPrinter) }
        onWorker {
            jobs += job
            if (transport == null) {
                worker.schedule(guarded { dropExpiredJobs() }, waitMs + 50, TimeUnit.MILLISECONDS)
                tryConnect()
            } else {
                runJobs()
            }
        }
        return job
    }

    /** Asks the printer about paper and cover. Null if not connected. */
    fun queryStatus(onResult: (PrinterStatus?) -> Unit) = onWorker {
        val s = try { transport?.let(::readStatus) } catch (e: IOException) { null }
        main.post { onResult(s) }
    }

    // ---- everything below runs on worker ----

    private fun tryConnect() {
        retry?.cancel(false)
        val p = target ?: return post(PrinterState.NotSetUp)
        if (!BtPermissions.granted(app)) return waitFor(Problem.NO_PERMISSION)
        if (adapter?.isEnabled != true) return waitFor(Problem.BLUETOOTH_OFF)
        post(PrinterState.Connecting(p, failures + 1, lastProblem))
        val device = adapter.getRemoteDevice(p.address)
        val t = if (p.type == ConnectionType.BLE) BlePrinterTransport(app, device) else ClassicPrinterTransport(device)
        t.onDisconnected = { onWorker { if (transport === t) lost() } }
        connecting = t
        try {
            t.connect()
        } catch (e: Exception) {
            Log.w(TAG, "Connect failed: ${e.message}")
            t.close()
            failures++
            return waitFor(if (adapter.isEnabled) Problem.NOT_REACHABLE else Problem.BLUETOOTH_OFF)
        } finally {
            connecting = null
        }
        transport = t
        failures = 0
        lastProblem = null
        status = null
        lastRaw = null
        save(p)
        post(PrinterState.Connected(p))
        runJobs()
        checkWhileIdle()
    }

    private fun checkWhileIdle() {
        val t = transport ?: return
        try {
            var s = readStatus(t)
            // Ask again before raising an alarm: a late reply can land on the wrong question.
            if (s.problem != null && s.problem != status?.problem) s = readStatus(t)
            show(s)
        } catch (e: IOException) {
            if (transport === t) lost()
        }
    }

    private fun show(s: PrinterStatus) {
        val changed = s != status
        status = s
        val p = target
        if (changed && p != null && transport != null) post(PrinterState.Connected(p, s))
    }

    private fun lost() {
        drop()
        failures = 1
        waitFor(if (adapter?.isEnabled == true) Problem.CONNECTION_LOST else Problem.BLUETOOTH_OFF)
    }

    private fun waitFor(problem: Problem) {
        val p = target ?: return
        lastProblem = problem
        retry?.cancel(false)
        val delay = when (problem) {
            Problem.NOT_REACHABLE, Problem.CONNECTION_LOST -> retryDelayMs(failures)
            Problem.BLUETOOTH_OFF, Problem.NO_PERMISSION -> null
        }
        if (delay != null) retry = worker.schedule(guarded { if (transport == null) tryConnect() }, delay, TimeUnit.MILLISECONDS)
        post(PrinterState.Waiting(p, problem, failures, delay?.let { SystemClock.elapsedRealtime() + it }))
    }

    private fun runJobs() {
        dropExpiredJobs()
        while (transport != null && jobs.isNotEmpty()) {
            val job = jobs.removeFirst()
            if (!job.cancelled) run(job)
        }
    }

    private fun run(job: PrintJob) {
        val t = transport ?: return
        var sent = 0
        try {
            val before = readStatus(t).also(::show)
            before.problem?.let { return job.report(PrintStage.Failed("$it. Nothing was printed.", false)) }
            job.report(PrintStage.Sending(0, job.data.size))
            t.write(job.data) { sent = it; job.report(PrintStage.Sending(it, job.data.size)) }
            // The printer only answers once the paper has stopped moving.
            val sentAt = SystemClock.elapsedRealtime()
            val end = readStatus(t, FINISH_TIMEOUT_MS).also(::show)
            val quietMs = firstReplyAt - sentAt
            Log.i(TAG, "Quiet for $quietMs ms after ${job.data.size} bytes, height ${printedHeight(job.data)}")
            if (end.problem == null && end.answered && lastRaw?.all { it == 0 } == true && finishedTooFast(job.data, quietMs)) {
                return job.report(PrintStage.Failed("This may not have printed. Check the paper.", true))
            }
            val after = end.problem ?: "The printer stopped answering, check the paper".takeIf { before.answered && !end.answered }
            job.report(if (after == null) PrintStage.Done else PrintStage.Failed("$after. The print may be incomplete.", true))
        } catch (e: IOException) {
            Log.w(TAG, "Print failed after $sent bytes: ${e.message}")
            job.report(
                if (sent == 0) PrintStage.Failed("The connection dropped. Check the paper before printing again.", true)
                else PrintStage.Failed("The connection dropped while printing. The print may be incomplete.", true)
            )
            if (transport === t) lost()
        }
    }

    private fun readStatus(t: PrinterTransport, firstReplyMs: Long = REPLY_TIMEOUT_MS): PrinterStatus {
        fun ask(vararg question: Byte, waitMs: Long = REPLY_TIMEOUT_MS): Int? {
            while (true) { // anything the printer sent on its own is worth knowing about
                val extra = t.read(0) ?: break
                if (extra.any { it != 0.toByte() }) Log.i(TAG, "Printer sent: " + extra.joinToString(" ") { "%02x".format(it) })
            }
            t.write(question)
            return t.read(waitMs)?.firstOrNull()?.toInt()?.and(0xff)
        }
        val offline = ask(0x10, 0x04, 2, waitMs = firstReplyMs)
        firstReplyAt = SystemClock.elapsedRealtime()
        if (offline == null) { // silent printer: do not wait again
            if (lastRaw != emptyList<Int?>()) Log.i(TAG, "Status replies: none")
            lastRaw = emptyList()
            return PrinterStatus.parse(null, null)
        }
        val paper = ask(0x10, 0x04, 4)
        val sensor = ask(0x1d, 0x72, 1)
        // Printers like the NuPrint 320 stub DLE EOT 1..4 to 0x00 and put real sensors + battery in DLE EOT 5/8/9.
        val ext5 = if (offline == 0 && paper == 0) ask(0x10, 0x04, 5) else null
        val ext8 = if (ext5 != null && ext5 != 0) ask(0x10, 0x04, 8) else null
        val ext9 = if (ext5 != null && ext5 != 0) ask(0x10, 0x04, 9) else null
        val raw = listOfNotNull(offline, paper, sensor, ext5, ext8, ext9)
        if (raw != lastRaw) Log.i(TAG, "Status replies: " + raw.joinToString(" ") { "%02x".format(it) })
        lastRaw = raw
        return PrinterStatus.parse(offline, paper, sensor, ext5, ext8, ext9)
    }

    private fun dropExpiredJobs() {
        val now = SystemClock.elapsedRealtime()
        jobs.removeAll { j ->
            if (!j.cancelled && now >= j.expiresAt) j.report(PrintStage.Failed("The printer did not come back in time. Nothing was printed.", false))
            j.cancelled || now >= j.expiresAt
        }
    }

    private fun drop() {
        transport?.close()
        transport = null
    }

    private fun PrintJob.report(s: PrintStage) { main.post { onStage(s) } }

    private fun post(s: PrinterState) { main.post { state = s; onStateChanged?.invoke(s) } }

    private fun onWorker(block: () -> Unit) { worker.execute(guarded(block)) }

    /** A scheduled executor swallows exceptions silently; at least log them. */
    private fun guarded(block: () -> Unit) = Runnable {
        try { block() } catch (e: Exception) { Log.e(TAG, "Printer task failed", e) }
    }

    private fun load(): SavedPrinter? {
        val address = prefs.getString("address", null) ?: return null
        val type = ConnectionType.entries.find { it.name == prefs.getString("type", null) } ?: ConnectionType.BLE
        return SavedPrinter(prefs.getString("name", null) ?: "Printer", address, type)
    }

    private fun save(p: SavedPrinter) {
        prefs.edit().putString("name", p.name).putString("address", p.address).putString("type", p.type.name).apply()
    }

    private companion object {
        const val TAG = "BtPrinter"
        const val STATUS_EVERY_MS = 2_000L
        const val REPLY_TIMEOUT_MS = 800L
        const val FINISH_TIMEOUT_MS = 12_000L
    }
}
