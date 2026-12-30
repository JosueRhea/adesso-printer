package com.btprinter

import java.io.ByteArrayOutputStream
import java.text.Normalizer

/** Builds an ESC/POS receipt. 80 mm paper fits 48 characters per line, 58 mm paper fits 32. */
class EscPos(val width: Int = 48) {
    enum class Align { LEFT, CENTER, RIGHT }

    /** One printed line, kept so an app can show the receipt on screen. */
    data class PreviewLine(val text: String, val align: Align, val bold: Boolean, val w: Int, val h: Int, val isQr: Boolean = false)

    private val out = ByteArrayOutputStream()
    private val previewLines = ArrayList<PreviewLine>()
    private var align = Align.LEFT
    private var bold = false
    private var w = 1
    private var h = 1

    /** What this receipt looks like, line by line. [raw] commands are not included. */
    val preview: List<PreviewLine> get() = previewLines.toList()

    init {
        raw(0x1b, 0x40)       // reset
        raw(0x1c, 0x2e)       // leave Chinese character mode, or accents print as Chinese
        raw(0x1b, 0x74, 0x00) // code page 437
    }

    fun raw(vararg b: Int) = apply { b.forEach(out::write) }
    fun align(a: Align): EscPos { align = a; return raw(0x1b, 0x61, a.ordinal) }
    fun bold(on: Boolean): EscPos { bold = on; return raw(0x1b, 0x45, if (on) 1 else 0) }

    /** Text size, 1 to 8 times normal. Double width halves how many characters fit. */
    fun size(w: Int = 1, h: Int = 1): EscPos {
        require(w in 1..8 && h in 1..8)
        this.w = w
        this.h = h
        return raw(0x1d, 0x21, ((w - 1) shl 4) or (h - 1))
    }

    fun line(s: String = "") = apply {
        out.write(encode(s))
        out.write('\n'.code)
        previewLines += PreviewLine(s, align, bold, w, h)
    }
    fun divider(c: Char = '-') = line(c.toString().repeat(width))

    /** Left text and right text on one line, for example an item and its price. */
    fun row(left: String, right: String): EscPos {
        val room = width - right.length - 1
        require(room > 0) { "Right side is too long" }
        return line(left.take(room).padEnd(width - right.length) + right)
    }

    fun qr(text: String, dotSize: Int = 6) = apply {
        previewLines += PreviewLine(text, align, false, 1, 1, isQr = true)
        val d = text.toByteArray(Charsets.UTF_8)
        val n = d.size + 3
        raw(0x1d, 0x28, 0x6b, 4, 0, 0x31, 0x41, 0x32, 0)
        raw(0x1d, 0x28, 0x6b, 3, 0, 0x31, 0x43, dotSize)
        raw(0x1d, 0x28, 0x6b, 3, 0, 0x31, 0x45, 0x31)
        raw(0x1d, 0x28, 0x6b, n and 0xff, n shr 8, 0x31, 0x50, 0x30)
        out.write(d)
        raw(0x1d, 0x28, 0x6b, 3, 0, 0x31, 0x51, 0x30)
        line()
    }

    /** Blank paper at the end. The print head sits below the tear bar, so with too little of it the tear hits the text. */
    fun feed(lines: Int = 8): EscPos {
        repeat(minOf(lines, 3)) { previewLines += PreviewLine("", Align.LEFT, false, 1, 1) } // on screen a little is enough
        return raw(0x1b, 0x64, lines)
    }

    /** Only for printers with a cutter. The NuPrint 320 has none: use [feed] and tear. */
    fun cut() = raw(0x1d, 0x56, 0x42, 0)

    fun build(): ByteArray = out.toByteArray()

    companion object {
        private val cp437 = mapOf(
            'á' to 0xA0, 'é' to 0x82, 'í' to 0xA1, 'ó' to 0xA2, 'ú' to 0xA3, 'ñ' to 0xA4, 'Ñ' to 0xA5,
            'ü' to 0x81, 'Ü' to 0x9A, 'É' to 0x90, '¿' to 0xA8, '¡' to 0xAD, 'ç' to 0x87, 'ª' to 0xA6, 'º' to 0xA7,
        )

        /** Always one byte per character, so columns stay lined up. */
        internal fun encode(s: String): ByteArray = ByteArray(s.length) { i ->
            val c = s[i]
            val code = when {
                c.code in 0x20..0x7e -> c.code
                c in cp437 -> cp437.getValue(c)
                else -> Normalizer.normalize(c.toString(), Normalizer.Form.NFD)[0].code.takeIf { it in 0x20..0x7e } ?: '?'.code
            }
            code.toByte()
        }
    }
}
