package com.btprinter

import org.junit.Assert.*
import org.junit.Test

class EscPosTest {
    private val header = EscPos().build().size
    private fun body(p: EscPos) = p.build().drop(header).toByteArray()

    @Test fun rowFillsTheWidth() {
        assertEquals("Coffee" + " ".repeat(37) + "$4.50\n", String(body(EscPos().row("Coffee", "$4.50")), Charsets.US_ASCII))
    }
    @Test fun longNameIsCutNotWrapped() {
        val s = String(body(EscPos(32).row("x".repeat(60), "$1.00")), Charsets.US_ASCII)
        assertEquals(33, s.length)
        assertTrue(s.endsWith("x $1.00\n"))
    }
    @Test fun accentsAreOneByte() {
        assertArrayEquals(byteArrayOf(0xA4.toByte(), 0x82.toByte(), 'A'.code.toByte(), '?'.code.toByte()), EscPos.encode("ñéÁ€"))
    }
    @Test fun qrLengthCoversData() {
        val b = body(EscPos().qr("a".repeat(300)))
        val i = 9 + 8 + 8
        assertEquals(303, (b[i + 3].toInt() and 0xff) + (b[i + 4].toInt() and 0xff) * 256)
    }
    @Test fun statusBits() {
        assertEquals(PrinterStatus(true, false, false, false), PrinterStatus.parse(0, 0))
        assertEquals(PrinterStatus(true, false, false, false), PrinterStatus.parse(0x12, 0x12))
        assertTrue(PrinterStatus.parse(0x16, 0x12).coverOpen)
        assertTrue(PrinterStatus.parse(0x12, 0x72).paperOut)
        assertFalse(PrinterStatus.parse(null, null).answered)
        assertTrue(PrinterStatus.parse(0, 0, 0x0c).paperOut)
        assertNull(PrinterStatus.parse(0, 0, 0x03).problem) // running low, but not out
    }
    @Test fun nuprintExtendedStatusRegisters() {
        // Paper in, cover closed, charging, 3/4 battery bars
        assertEquals(
            PrinterStatus(true, coverOpen = false, paperOut = false, error = false, batteryBars = 3, charging = true),
            PrinterStatus.parse(0, 0, 0, ext5 = 0x3d, ext8 = 0x92, ext9 = 3),
        )
        // Paper in, cover open, charging
        val open = PrinterStatus.parse(0, 0, 0, ext5 = 0x3f, ext8 = 0x9a, ext9 = 3)
        assertTrue(open.coverOpen)
        assertFalse(open.paperOut)
        assertEquals("The printer cover is open", open.problem)
        // Paper out, cover closed, charging
        val noPaper = PrinterStatus.parse(0, 0, 0, ext5 = 0x3c, ext8 = 0x96, ext9 = 3)
        assertFalse(noPaper.coverOpen)
        assertTrue(noPaper.paperOut)
        assertEquals(true, noPaper.charging)
        assertEquals("The printer is out of paper", noPaper.problem)
        // Paper out, cover closed, unplugged
        val unplugged = PrinterStatus.parse(0, 0, 0, ext5 = 0x34, ext8 = 0x96, ext9 = 3)
        assertTrue(unplugged.paperOut)
        assertEquals(false, unplugged.charging)
        assertEquals(3, unplugged.batteryBars)
        // Unknown printer answering 0x00 to everything should not fake battery or paper-out
        val generic = PrinterStatus.parse(0, 0, 0, ext5 = 0, ext8 = 0, ext9 = 0)
        assertNull(generic.problem)
        assertNull(generic.batteryBars)
        assertNull(generic.charging)
    }
    @Test fun retriesSlowDownThenStayAtTenSeconds() {
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 10000L, 10000L), (1..6).map(::retryDelayMs))
        assertEquals(10000L, retryDelayMs(100_000))
    }
    @Test fun onlyLongPrintsAreJudgedByTiming() {
        val long = EscPos().apply { repeat(20) { line("x") } }.build()
        assertTrue(finishedTooFast(long, 500))
        assertFalse(finishedTooFast(long, 1500))
        assertFalse(finishedTooFast(EscPos().line("x").build(), 100))
        // 9 lines, 14 high, like the sample kitchen ticket
        val ticket = EscPos().apply { repeat(4) { line("x") }; size(2, 2); repeat(5) { line("x") } }.size().feed().build()
        assertEquals(14, printedHeight(ticket))
        listOf(262L, 476L).forEach { assertTrue(finishedTooFast(ticket, it)) }
        listOf(1418L, 1626L).forEach { assertFalse(finishedTooFast(ticket, it)) }
    }
    @Test fun previewKeepsStyle() {
        val l = EscPos().align(EscPos.Align.CENTER).size(2, 2).line("HI").size().qr("X").preview
        assertEquals(EscPos.PreviewLine("HI", EscPos.Align.CENTER, false, 2, 2), l[0])
        assertTrue(l[1].isQr)
        assertEquals(2, l.count { !it.isQr }) // the QR is followed by an empty line
    }
    @Test fun savedPrinterShortIdAndLabel() {
        val p = SavedPrinter("Nuprint 320", "66:22:e5:fd:bb:0e", ConnectionType.BLE)
        assertEquals("BB0E", p.shortId)
        assertEquals("Nuprint 320 (BB0E)", p.label)
    }
}
