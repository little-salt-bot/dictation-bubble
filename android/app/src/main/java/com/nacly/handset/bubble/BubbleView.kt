package com.nacly.handset.bubble

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.nacly.handset.MicLevel
import com.nacly.handset.R
import kotlin.math.abs

/**
 * The floating mic button.
 *
 * Drawn by hand instead of a ComposeView: a Compose view in an overlay window
 * needs a fake lifecycle owner and view-tree owners, and this is one circle and
 * one glyph. The window it lives in is not focusable, so a tap here never drops
 * the text field's focus and never closes the keyboard.
 */
@SuppressLint("ClickableViewAccessibility")
class BubbleView(
    context: Context,
    /** How far the icon may swell: 0 is off, 1 is the designed maximum. */
    private val pulse: Float = 1f,
    /** Size scale: 1 is the designed 28 dp radius, 0.5 is tiny, 2.0 is huge. */
    private val size: Float = 1f,
    private val onTap: () -> Unit,
) : View(context) {

    var state: BubbleState = BubbleState.Idle
        set(value) {
            if (field != value) {
                val before = windowHalf
                field = value
                val after = windowHalf
                if (after != before) {
                    requestLayout()
                    onWindowResize?.invoke(before, after)
                }
                if (value == BubbleState.Recording) {
                    post { choreographer.postFrameCallback(frame) }
                } else {
                    swell = 0f
                }
                invalidate()
            }
        }

    /** Called when the window grows or shrinks for a pulse, in px half-sizes. */
    var onWindowResize: ((oldHalf: Float, newHalf: Float) -> Unit)? = null

    /** How far the icon has swollen with the voice, 0..1, smoothed per frame. */
    private var swell = 0f
    private val choreographer = Choreographer.getInstance()
    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (state != BubbleState.Recording) {
                swell = 0f
                invalidate()
                return
            }
            // Speech peaks sit around 0.1-0.3. A linear gain either saturates or barely
            // moves, so the square root gives a loud syllable the top and a quiet one half.
            val target = kotlin.math.sqrt(MicLevel.value.coerceIn(0f, 1f) * 4f).coerceIn(0f, 1f)
            // Fast attack, slow release: a syllable swells the icon at once and the
            // gap between syllables lets it fall back instead of flickering.
            swell = if (target > swell) swell + (target - swell) * 0.6f else swell * 0.88f
            invalidate()
            choreographer.postFrameCallback(this)
        }
    }

    override fun onDetachedFromWindow() {
        choreographer.removeFrameCallback(frame)
        swell = 0f
        super.onDetachedFromWindow()
    }

    /** Deltas since the previous move, so the service only adds to its x/y. */
    var onDrag: ((dx: Float, dy: Float) -> Unit)? = null
    var onDrop: (() -> Unit)? = null
    /** Long press: cancels the take that is being recorded. */
    var onLongPress: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    /** Density that also carries the size scale, so every drawn part scales together. */
    private val unit = density * size
    private val radius = 28f * unit
    /** Radius of the visible dark disc at rest. */
    private val discRadius = radius - 2f * unit
    /** Half the window while recording: large enough for the biggest pulse. */
    private val pulseHalf = maxOf(discRadius, radius * (BASE + RISE * pulse) / 2f + 2f * unit)
    /** Half the window now: the disc at rest, the pulse room only while recording. */
    val windowHalf: Float get() = if (state == BubbleState.Recording) pulseHalf else discRadius
    /** Half the visible disc, so the window hugs the bubble at rest. */
    val visibleHalf: Float get() = discRadius
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * unit
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val iconPaint = Paint().apply { isFilterBitmap = false }
    private val icon: Bitmap? =
        BitmapFactory.decodeResource(context.resources, R.drawable.bubble_icon)

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false
    private var longPressed = false
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val longPress = Runnable {
        if (!dragging) {
            longPressed = true
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            onLongPress?.invoke()
        }
    }

    companion object {
        /** The icon at rest, as a multiple of the disc radius (36.4 dp on a 28 dp disc). */
        private const val BASE = 1.30f
        /** How much further the icon grows at pulse = 1. */
        private const val RISE = 1.95f
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (windowHalf * 2f).toInt()
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        body.color = when (state) {
            BubbleState.Idle -> Color.parseColor("#111111")
            BubbleState.Recording -> Color.parseColor("#D9534F")
            BubbleState.Busy -> Color.parseColor("#3F4A4E")
        }
        val amp = pulse * swell
        // The disc breathes with the icon so the icon never spills outside it.
        canvas.drawCircle(cx, cy, discRadius * (1f + 0.55f * amp), body)

        val bitmap = icon
        if (bitmap != null) {
            val side = radius * (BASE + RISE * amp)
            val dst = RectF(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f)
            canvas.drawBitmap(bitmap, null, dst, iconPaint)
        }

        if (state == BubbleState.Recording) {
            stroke.color = Color.WHITE
            canvas.drawCircle(cx, cy, (radius - 4f * unit) * (1f + 0.6f * amp), stroke)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // The window is wider than the disc: ignore the invisible margin so a
                // tap near the bubble never starts a take.
                val offX = event.x - width / 2f
                val offY = event.y - height / 2f
                if (offX * offX + offY * offY > (radius * 1.15f) * (radius * 1.15f)) return false
                downX = event.rawX
                downY = event.rawY
                lastX = downX
                lastY = downY
                dragging = false
                longPressed = false
                handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && (abs(event.rawX - downX) > slop || abs(event.rawY - downY) > slop)) {
                    dragging = true
                }
                if (dragging) {
                    handler.removeCallbacks(longPress)
                    onDrag?.invoke(event.rawX - lastX, event.rawY - lastY)
                    lastX = event.rawX
                    lastY = event.rawY
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPress)
                when {
                    longPressed -> Unit
                    dragging -> onDrop?.invoke()
                    else -> performClick()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPress)
                if (dragging) onDrop?.invoke()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        onTap()
        return true
    }
}
