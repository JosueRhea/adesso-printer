package com.btprinter

/**
 * Answer to ESC/POS status queries. [answered] is false if the printer stayed silent.
 *
 * On printers that expose extended status (such as the Adesso NuPrint 320 via DLE EOT 5/8/9),
 * [batteryBars] (0..4) and [charging] are also populated alongside real-time [paperOut] and [coverOpen].
 */
data class PrinterStatus(
    val answered: Boolean,
    val coverOpen: Boolean,
    val paperOut: Boolean,
    val error: Boolean,
    val batteryBars: Int? = null,
    val charging: Boolean? = null,
) {
    /** Short description of what is wrong, or null if nothing was reported. */
    val problem: String? get() = when {
        coverOpen -> "The printer cover is open"
        paperOut -> "The printer is out of paper"
        error -> "The printer reports an error"
        else -> null
    }

    companion object {
        /**
         * Decodes standard ESC/POS status ([offline] = DLE EOT 2, [paper] = DLE EOT 4, [sensor] = GS r 1)
         * plus NuPrint 320 extended hardware registers:
         * - [ext5] (DLE EOT 5): bits 4..5 = 11 (0x3x), bit 0 = paper present (1=in, 0=out),
         *   bit 1 = cover open, bit 3 = charger plugged in.
         * - [ext8] (DLE EOT 8): base 0x92, bit 2 (0x04) = out of paper, bit 3 (0x08) = cover open.
         * - [ext9] (DLE EOT 9): battery bars (0..4).
         */
        fun parse(
            offline: Int?,
            paper: Int?,
            sensor: Int? = null,
            ext5: Int? = null,
            ext8: Int? = null,
            ext9: Int? = null,
        ): PrinterStatus {
            val hasExt5 = ext5 != null && (ext5 and 0xf0) == 0x30
            val hasExt8 = ext8 != null && (ext8 and 0x93) == 0x92
            val hasExt = hasExt5 || hasExt8
            return PrinterStatus(
                answered = offline != null && paper != null,
                coverOpen = (offline != null && offline and 0x04 != 0) ||
                    (hasExt5 && ext5!! and 0x02 != 0) ||
                    (hasExt8 && ext8!! and 0x08 != 0),
                paperOut = (offline != null && offline and 0x20 != 0) ||
                    (paper != null && paper and 0x60 != 0) ||
                    (sensor != null && sensor and 0x0c != 0) ||
                    (hasExt5 && ext5!! and 0x01 == 0) ||
                    (hasExt8 && ext8!! and 0x04 != 0),
                error = offline != null && offline and 0x40 != 0,
                batteryBars = if (hasExt && ext9 != null && ext9 in 0..4) ext9 else null,
                charging = if (hasExt5) (ext5!! and 0x08 != 0) else null,
            )
        }
    }
}

/**
 * The NuPrint 320 always answers "all OK" (00), even with no paper in it. But it goes quiet while paper is moving,
 * and answers almost at once when there is none. Measured on the real printer:
 *
 *                        with paper       no paper
 *   receipt              2610-2800 ms     500-520 ms
 *   kitchen ticket       1420-1630 ms     260-480 ms
 *
 * Shorter prints are too quick to tell apart, so those are never judged.
 */
internal fun finishedTooFast(data: ByteArray, quietMs: Long): Boolean =
    printedHeight(data) >= MIN_HEIGHT_TO_JUDGE && quietMs < PAPER_MOVED_MS

/** Height in normal text lines: a double-height line counts as two. Blank feed at the end is not counted. */
internal fun printedHeight(data: ByteArray): Int {
    var height = 1
    var total = 0
    for (i in data.indices) {
        if (data[i] == 0x0a.toByte()) total += height
        else if (i + 2 < data.size && data[i] == 0x1d.toByte() && data[i + 1] == 0x21.toByte()) height = (data[i + 2].toInt() and 0x07) + 1
    }
    return total
}

private const val MIN_HEIGHT_TO_JUDGE = 12
private const val PAPER_MOVED_MS = 900L
