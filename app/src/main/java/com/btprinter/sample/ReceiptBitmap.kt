package com.btprinter.sample

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import com.btprinter.EscPos
import kotlin.random.Random

/** Draws a receipt the way it comes out on paper. The QR code is only a drawing, it does not scan. */
class ReceiptBitmap(receipt: EscPos, width: Int) {
    val lineHeight: Float
    val bitmap: Bitmap

    init {
        val margin = width * 0.06f
        val cell = (width - 2 * margin) / receipt.width
        lineHeight = cell * 2.3f
        val qrSize = lineHeight * 7
        val tooth = width / 40f
        val pad = lineHeight * 1.5f
        val lines = receipt.preview
        val height = 2 * pad + lines.sumOf { (if (it.isQr) qrSize else lineHeight * it.h).toDouble() }.toFloat()
        bitmap = Bitmap.createBitmap(width, height.toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        // Paper with torn edges.
        val edge = Path().apply {
            moveTo(0f, tooth)
            for (i in 0 until 40) { lineTo((i + .5f) * tooth, 0f); lineTo((i + 1) * tooth, tooth) }
            lineTo(width.toFloat(), height - tooth)
            for (i in 40 downTo 1) { lineTo((i - .5f) * tooth, height); lineTo((i - 1) * tooth, height - tooth) }
            close()
        }
        paint.color = 0xFFFDFCF8.toInt()
        canvas.drawPath(edge, paint)

        paint.color = 0xFF26272B.toInt()
        var y = pad
        for (l in lines) {
            if (l.isQr) { drawQr(canvas, paint, (width - qrSize) / 2, y, qrSize * .92f, l.text); y += qrSize; continue }
            paint.typeface = Typeface.create(Typeface.MONOSPACE, if (l.bold) Typeface.BOLD else Typeface.NORMAL)
            paint.textScaleX = 1f
            paint.textSize = 100f
            val advance = paint.measureText("0") / 100f
            paint.textSize = cell * 1.75f * l.h
            paint.textScaleX = cell * l.w / (advance * paint.textSize)
            val textWidth = l.text.length * cell * l.w
            val x = when (l.align) {
                EscPos.Align.LEFT -> margin
                EscPos.Align.CENTER -> (width - textWidth) / 2
                EscPos.Align.RIGHT -> width - margin - textWidth
            }
            canvas.drawText(l.text, x, y + lineHeight * l.h * .76f, paint)
            y += lineHeight * l.h
        }
    }

    private fun drawQr(c: Canvas, p: Paint, x: Float, y: Float, size: Float, seed: String) {
        val n = 21
        val s = size / n
        val random = Random(seed.hashCode())
        fun inFinder(i: Int, j: Int) = (i < 8 && j < 8) || (i > 12 && j < 8) || (i < 8 && j > 12)
        for (i in 0 until n) for (j in 0 until n) {
            if (!inFinder(i, j) && random.nextBoolean()) c.drawRect(x + i * s, y + j * s, x + (i + 1) * s, y + (j + 1) * s, p)
        }
        val ink = p.color
        for ((i, j) in listOf(0 to 0, 14 to 0, 0 to 14)) {
            for ((inset, color) in listOf(0 to ink, 1 to Color.WHITE, 2 to ink)) {
                p.color = color
                c.drawRect(x + (i + inset) * s, y + (j + inset) * s, x + (i + 7 - inset) * s, y + (j + 7 - inset) * s, p)
            }
        }
        p.color = ink
    }
}
