package com.btprinter

/** Where the connection is right now. [PrinterManager] moves between these by itself. */
sealed interface PrinterState {
    /** No printer was ever connected on this device: show the setup screen. */
    data object NotSetUp : PrinterState
    /** [lastProblem] is why the previous try failed, or null on the first try. */
    data class Connecting(val printer: SavedPrinter, val attempt: Int, val lastProblem: Problem?) : PrinterState
    /** [status] is checked every few seconds, so a paper or cover problem shows up before anyone prints. */
    data class Connected(val printer: SavedPrinter, val status: PrinterStatus? = null) : PrinterState
    /**
     * Not connected, and why. [retryAt] is the SystemClock.elapsedRealtime() of the next automatic try,
     * or null if something has to change first (Bluetooth on, permission granted). It then retries by itself.
     */
    data class Waiting(val printer: SavedPrinter, val problem: Problem, val attempt: Int, val retryAt: Long?) : PrinterState
}

enum class Problem(val message: String) {
    BLUETOOTH_OFF("Bluetooth is turned off on this device"),
    NO_PERMISSION("This app is not allowed to use Bluetooth"),
    NOT_REACHABLE("The printer is off, too far away, or in use by another device"),
    CONNECTION_LOST("The connection to the printer dropped"),
}

data class SavedPrinter(val name: String, val address: String, val type: ConnectionType) {
    /** Last 4 hex characters of the Bluetooth MAC address (e.g. "BB0E"), to tell identical models apart. */
    val shortId: String get() = shortMacId(address)
    /** Printer name with its short hardware ID, e.g. "Nuprint 320 (BB0E)". */
    val label: String get() = if (shortId.isEmpty()) name else "$name ($shortId)"
}

/** Progress of one print job, always reported on the main thread. */
sealed interface PrintStage {
    /** Printer is not connected. The job prints by itself if it comes back in time. */
    data object WaitingForPrinter : PrintStage
    data class Sending(val sent: Int, val total: Int) : PrintStage
    /** The printer took all the data and reported no problem. */
    data object Done : PrintStage
    /** [mayBePartial]: some of it may be on paper, so check before printing again. */
    data class Failed(val message: String, val mayBePartial: Boolean) : PrintStage
}

class PrintJob internal constructor(
    internal val data: ByteArray,
    internal val expiresAt: Long,
    internal val onStage: (PrintStage) -> Unit,
) {
    @Volatile internal var cancelled = false
    /** Stops a job that is still waiting. Once sending has started it runs to the end. */
    fun cancel() { cancelled = true }
}

/** 1, 2, 4, 8, then every 10 seconds for as long as it takes. */
internal fun retryDelayMs(failures: Int): Long = minOf(10_000L, 1_000L shl (failures - 1).coerceIn(0, 4))
