package com.nacly.handset.bubble

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import com.nacly.handset.MicLevel
import com.nacly.handset.R

/**
 * The keyboard panel shown while a take is running with the keyboard switched in.
 *
 * It sits in the space the normal keyboard used, so the field above keeps its
 * height and the screen does not jump. One large Confide icon bounces with the
 * voice, and a back-arrow button in the top left drops the take.
 */
class TakePanel(
    context: Context,
    private val onStop: () -> Unit,
    private val onCancel: () -> Unit,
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
            // Same curve as the bubble: speech peaks sit around 0.1-0.3, so the
            // square root gives a loud syllable the top and a quiet one half.
            val target = kotlin.math.sqrt(MicLevel.value.coerceIn(0f, 1f) * 4f).coerceIn(0f, 1f)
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

    private val density = resources.displayMetrics.density
    private val background = Paint().apply { color = Color.parseColor("#111111") }
    private val iconPaint = Paint().apply { isFilterBitmap = false }
    private val icon: Bitmap? =
        BitmapFactory.decodeResource(context.resources, R.drawable.bubble_icon)

    private val cancelFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#262626")
    }
    private val arrow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.WHITE
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9AA0A3")
        textSize = 15f * density
        textAlign = Paint.Align.CENTER
    }

    /** Cancel button centre, in view pixels. */
    private var cancelX = 0f
    private var cancelY = 0f
    private val cancelRadius = 22f * density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val metrics = resources.displayMetrics
        // Same height the keyboard took, so the app above it does not resize.
        setMeasuredDimension(
            MeasureSpec.getSize(widthMeasureSpec),
            (metrics.heightPixels * KEYBOARD_FRACTION).toInt(),
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cancelX = 16f * density + cancelRadius
        cancelY = 16f * density + cancelRadius
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), background)

        // The bouncing icon, centred in the panel. Quiet speech sits at bubble
        // size; a loud syllable jumps to the max side.
        val amp = swell
        val centerX = width / 2f
        val centerY = height * 0.48f
        val rest = BUBBLE_DP * density
        val maxSide = minOf(width, height) * 0.62f * 1.30f
        val bitmap = icon
        if (bitmap != null) {
            val side = rest + (maxSide - rest) * amp
            val dst = RectF(
                centerX - side / 2f,
                centerY - side / 2f,
                centerX + side / 2f,
                centerY + side / 2f,
            )
            canvas.drawBitmap(bitmap, null, dst, iconPaint)
        }

        // Cancel: the back arrow, top left.
        canvas.drawCircle(cancelX, cancelY, cancelRadius, cancelFill)
        val arm = cancelRadius * 0.42f
        val path = Path().apply {
            moveTo(cancelX + arm * 0.25f, cancelY - arm)
            lineTo(cancelX - arm * 0.55f, cancelY)
            lineTo(cancelX + arm * 0.25f, cancelY + arm)
            moveTo(cancelX - arm * 0.55f, cancelY)
            lineTo(cancelX + arm, cancelY)
        }
        canvas.drawPath(path, arrow)

        // Status line under the icon. The icon is the stop button; the arrow drops the take.
        val text = when (state) {
            BubbleState.Idle -> "Listening"
            BubbleState.Recording -> "Listening \u2014 tap the icon to finish"
            BubbleState.Busy -> "Transcribing\u2026"
        }
        canvas.drawText(text, centerX, height * 0.90f, label)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> {
                if (state == BubbleState.Busy) return true
                val cx = width / 2f
                val cy = height * 0.48f
                val dx = event.x - cancelX
                val dy = event.y - cancelY
                // A generous hit area around the 22 dp circle.
                val reach = cancelRadius * 1.6f
                if (dx * dx + dy * dy <= reach * reach) {
                    performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                    onCancel()
                    return true
                }
                // Anywhere else on the panel is the stop button, so a tap that misses
                // the icon a little still finishes the take.
                if (state == BubbleState.Recording) {
                    val ix = event.x - cx
                    val iy = event.y - cy
                    val iconReach = minOf(width, height) * 0.45f
                    if (ix * ix + iy * iy <= iconReach * iconReach) {
                        performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                        onStop()
                    }
                }
            }
        }
        return super.onTouchEvent(event)
    }

    companion object {
        /** A normal keyboard's share of the screen height. */
        private const val KEYBOARD_FRACTION = 0.33f
        /** The floating bubble's disc, so a quiet take rests at bubble size. */
        private const val BUBBLE_DP = 56f
    }
}
