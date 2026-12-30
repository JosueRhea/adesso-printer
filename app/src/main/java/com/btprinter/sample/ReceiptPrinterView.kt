package com.btprinter.sample

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.PathInterpolator
import com.btprinter.EscPos
import kotlin.math.floor
import kotlin.math.min

/**
 * A little printer. The receipt climbs out of its slot line by line, but never further than what
 * the real printer has confirmed, so the picture stops when the printing stops.
 */
class ReceiptPrinterView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    enum class Light { OFF, BUSY, READY, PROBLEM }

    /** One receipt on its way through the printer. */
    inner class Sheet internal constructor(internal val receipt: EscPos) {
        internal var image: ReceiptBitmap? = null
        internal var allowed = 0f   // 0..1, how much the printer has confirmed
        internal var lines = 0f     // lines fed so far
        internal var failed = false
        internal var finishedAt = 0L
        internal var leavingAt = 0L
        internal var onFinished: (() -> Unit)? = null

        /** Stops just short of the end: only [finish] lets the receipt come all the way out. */
        fun progress(fraction: Float) { allowed = maxOf(allowed, fraction * .96f); wake() }
        /** All data confirmed. [then] runs when the drawing has caught up. */
        fun finish(then: () -> Unit) { allowed = 1f; onFinished = then; wake() }
        fun fail() { failed = true; wake() }
        fun remove() { sheets.remove(this); wake() }
    }

    var light = Light.OFF
        set(value) { field = value; invalidate() }

    private val sheets = ArrayDeque<Sheet>()
    private var lastFrame = 0L
    private val dp = resources.displayMetrics.density
    private val easeOut = PathInterpolator(0.23f, 1f, 0.32f, 1f)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val box = RectF()

    fun add(receipt: EscPos): Sheet {
        sheets.removeAll { it.failed } // a new print clears the one that got stuck
        return Sheet(receipt).also { sheets += it; wake() }
    }

    private fun wake() { lastFrame = 0; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 0f else min(50L, now - lastFrame) / 1000f
        val bodyWidth = min(width - 40 * dp, 380 * dp)
        val left = (width - bodyWidth) / 2
        val bodyTop = height - 92 * dp
        val slotY = bodyTop + 20 * dp
        var moving = false

        // Back edge of the printer, behind the paper.
        paint.color = 0xFF3A3D45.toInt()
        box.set(left, bodyTop, left + bodyWidth, bodyTop + 60 * dp)
        canvas.drawRoundRect(box, 18 * dp, 18 * dp, paint)
        paint.color = 0xFF0D0E10.toInt()
        box.set(left + 18 * dp, slotY - 5 * dp, left + bodyWidth - 18 * dp, slotY + 5 * dp)
        canvas.drawRoundRect(box, 5 * dp, 5 * dp, paint)

        sheets.firstOrNull()?.let { s ->
            val image = s.image ?: ReceiptBitmap(s.receipt, (bodyWidth - 52 * dp).toInt()).also { s.image = it }
            moving = step(s, image, dt, now)
            // Fed like a real printer: a quick step per line, then a tiny pause.
            val whole = floor(s.lines)
            val fed = min((whole + easeOut.getInterpolation(s.lines - whole)) * image.lineHeight, image.bitmap.height.toFloat())
            var lift = 0f
            if (s.finishedAt > 0) lift = 14 * dp * ease(now - s.finishedAt, TEAR_MS)
            if (s.leavingAt > 0) lift += slotY * ease(now - s.leavingAt, LEAVE_MS)
            canvas.save()
            canvas.clipRect(0f, 0f, width.toFloat(), slotY)
            paint.color = 0xFF000000.toInt()
            canvas.drawBitmap(image.bitmap, (width - image.bitmap.width) / 2f, slotY - fed - lift, paint)
            canvas.restore()
            if (fed > 0 && s.finishedAt == 0L) { // the slot shades the paper as it leaves
                paint.shader = LinearGradient(0f, slotY - 12 * dp, 0f, slotY, 0, 0x55000000, Shader.TileMode.CLAMP)
                val x = (width - image.bitmap.width) / 2f
                canvas.drawRect(x, maxOf(slotY - 12 * dp, slotY - fed), x + image.bitmap.width, slotY, paint)
                paint.shader = null
            }
            if (s.leavingAt > 0 && now - s.leavingAt >= LEAVE_MS) { sheets.remove(s); moving = sheets.isNotEmpty() }
        }

        // Front of the printer, covering where the paper comes from.
        paint.color = 0xFF2A2C32.toInt()
        box.set(left, slotY, left + bodyWidth, height - 8 * dp)
        canvas.drawRoundRect(box, 16 * dp, 16 * dp, paint)
        paint.color = when (light) {
            Light.OFF -> 0xFF5B5F69.toInt()
            Light.BUSY -> 0xFFFFB020.toInt()
            Light.READY -> 0xFF34D17B.toInt()
            Light.PROBLEM -> 0xFFFF5A52.toInt()
        }
        canvas.drawCircle(left + bodyWidth - 28 * dp, slotY + 32 * dp, 5 * dp, paint)

        lastFrame = if (moving) now else 0L
        if (moving) postInvalidateOnAnimation()
    }

    /** Moves [s] forward by one frame. Returns whether another frame is needed. */
    private fun step(s: Sheet, image: ReceiptBitmap, dt: Float, now: Long): Boolean {
        val total = image.bitmap.height / image.lineHeight
        if (s.failed) return false
        if (s.finishedAt == 0L) {
            val limit = total * s.allowed
            // "Remove animations" in Android settings: show the result without the movement.
            s.lines = if (ValueAnimator.areAnimatorsEnabled()) min(limit, s.lines + LINES_PER_SECOND * dt) else limit
            if (s.lines < total) return s.lines < limit
            s.finishedAt = now
            s.onFinished?.invoke()
        }
        val hold = if (sheets.size > 1) TEAR_MS else HOLD_MS
        if (s.leavingAt == 0L && now - s.finishedAt >= hold) s.leavingAt = now
        return true
    }

    private fun ease(elapsed: Long, duration: Long) =
        if (ValueAnimator.areAnimatorsEnabled()) easeOut.getInterpolation((elapsed / duration.toFloat()).coerceIn(0f, 1f)) else if (duration == LEAVE_MS) 1f else 0f

    private companion object {
        const val LINES_PER_SECOND = 13f
        const val TEAR_MS = 280L
        const val HOLD_MS = 2_500L
        const val LEAVE_MS = 450L
    }
}
