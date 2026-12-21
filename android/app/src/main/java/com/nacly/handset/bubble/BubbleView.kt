package com.nacly.handset.bubble

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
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
                invalidate()
            }
        }

    /** Deltas since the previous move, so the service only adds to its x/y. */
    var onDrag: ((dx: Float, dy: Float) -> Unit)? = null
    var onDrop: (() -> Unit)? = null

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
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (radius * 2f).toInt()
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        body.color = when (state) {
            BubbleState.Idle -> Color.parseColor("#70A0AF")
            BubbleState.Recording -> Color.parseColor("#D9534F")
            BubbleState.Busy -> Color.parseColor("#3F4A4E")
        }
        canvas.drawCircle(cx, cy, radius - 2f * density, body)

        val white = Color.WHITE
        fill.color = white
        stroke.color = white
        val d = density
        // Capsule.
        canvas.drawRoundRect(
            cx - 5f * d, cy - 12f * d, cx + 5f * d, cy + 1f * d,
            5f * d, 5f * d, fill,
        )
        // Cradle under the capsule.
        val cradle = Path().apply {
            moveTo(cx - 8f * d, cy - 2f * d)
            lineTo(cx - 8f * d, cy + 2f * d)
            quadTo(cx - 8f * d, cy + 9f * d, cx, cy + 9f * d)
            quadTo(cx + 8f * d, cy + 9f * d, cx + 8f * d, cy + 2f * d)
            lineTo(cx + 8f * d, cy - 2f * d)
        }
        canvas.drawPath(cradle, stroke)
        canvas.drawLine(cx, cy + 9f * d, cx, cy + 13f * d, stroke)

        if (state == BubbleState.Recording) {
            canvas.drawCircle(cx, cy, radius - 4f * d, stroke)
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
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && (abs(event.rawX - downX) > slop || abs(event.rawY - downY) > slop)) {
                    dragging = true
                }
                if (dragging) {
                    onDrag?.invoke(event.rawX - lastX, event.rawY - lastY)
                    lastX = event.rawX
                    lastY = event.rawY
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) onDrop?.invoke() else performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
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
