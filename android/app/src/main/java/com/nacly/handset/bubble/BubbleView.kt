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
    private val onTap: () -> Unit,
) : View(context) {

    var state: BubbleState = BubbleState.Idle
        set(value) {
            if (field != value) {
                field = value
                if (value == BubbleState.Recording) post { choreographer.postFrameCallback(frame) }
                invalidate()
            }
        }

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
            // Speech peaks sit well below full scale; x4 lets a normal voice reach the top.
            val target = (MicLevel.value * 8f).coerceIn(0f, 1f)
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
    private val radius = 28f * density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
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

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (radius * 2f).toInt()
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
        // The disc breathes with the icon so the icon never spills outside it.
        canvas.drawCircle(cx, cy, (radius - 2f * density) * (1f + 0.05f * swell), body)

        val bitmap = icon
        if (bitmap != null) {
            // Base 1.30 and up to 1.95 with the voice: the largest icon still fits
            // inside the 2*radius window, and the pulse is easy to see.
            val side = radius * 1.30f * (1f + 0.5f * swell)
            val dst = RectF(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f)
            canvas.drawBitmap(bitmap, null, dst, iconPaint)
        }

        if (state == BubbleState.Recording) {
            stroke.color = Color.WHITE
            canvas.drawCircle(cx, cy, (radius - 4f * density) * (1f + 0.08f * swell), stroke)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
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
