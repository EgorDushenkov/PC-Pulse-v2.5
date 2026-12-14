package com.example.pc.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

class TouchpadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface Listener {
        fun onMouseMove(dx: Int, dy: Int)
        fun onMouseClick(button: String, doubleClick: Boolean = false)
        fun onMouseDown(button: String)
        fun onMouseUp(button: String)
        fun onMouseScroll(dx: Int, dy: Int)
        fun onThreeFingerSwipe(direction: Int)
        fun onHapticFeedback(durationMs: Long = 8L)
    }

    var listener: Listener? = null
    var sensitivity: Float = 1.6f
    var hintText: String = "1 палец — курсор • 2 — скролл / ПКМ • 3 — Alt+Tab"
        set(value) {
            field = value
            invalidate()
        }

    private enum class GestureMode { IDLE, ONE_FINGER, TWO_FINGER, THREE_FINGER }

    private var mode = GestureMode.IDLE
    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    // 1-finger tracking
    private var primaryPointerId = MotionEvent.INVALID_POINTER_ID
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var totalMove = 0f

    // Double-tap + hold drag
    private var lastTapUpTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var isDragging = false

    // 2-finger tracking
    private var prevTwoX = 0f
    private var prevTwoY = 0f
    private var twoFingerStartTime = 0L
    private var twoFingerTotalMove = 0f
    private var twoFingerRightClickSent = false
    private var scrollAccumX = 0f
    private var scrollAccumY = 0f
    private var lastScrollSendTime = 0L

    // 3-finger tracking
    private var threeFingerStartX = 0f
    private var threeFingerTriggered = false

    // Subpixel float accumulator + 120Hz (8ms) immediate-dispatch throttling
    private var remX = 0f
    private var remY = 0f
    private var lastMoveSendTime = 0L
    private val handler = Handler(Looper.getMainLooper())
    private var moveFlushScheduled = false
    private val moveFlushRunnable = Runnable {
        moveFlushScheduled = false
        flushPendingMove(forceRound = false)
    }

    // Visuals
    private var touchActive = false
    private var activeTouchX = 0f
    private var activeTouchY = 0f
    private var activePointerCount = 0

    private val accentColor: Int = run {
        val tv = TypedValue()
        if (context.theme.resolveAttribute(androidx.appcompat.R.attr.colorPrimary, tv, true)) {
            tv.data
        } else {
            Color.parseColor("#BA55D3")
        }
    }

    private val bgRect = RectF()
    private val cornerRadius = 20f * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#181818")
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accentColor
        alpha = 90
        strokeWidth = 1.5f * density
        style = Paint.Style.STROKE
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2A2A2A")
        style = Paint.Style.FILL
    }

    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accentColor
        alpha = 65
        style = Paint.Style.FILL
    }

    private val rippleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accentColor
        alpha = 180
        strokeWidth = 2f * density
        style = Paint.Style.STROKE
    }

    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#55FFFFFF")
        textSize = 12f * density
        textAlign = Paint.Align.CENTER
    }

    companion object {
        private const val MOVE_THROTTLE_MS = 8L
        private const val SCROLL_THROTTLE_MS = 20L
        private const val TAP_MAX_DURATION_MS = 220L
        private const val DOUBLE_TAP_WINDOW_MS = 280L
        private const val TWO_FINGER_TAP_MAX_MS = 260L
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pad = 1.5f * density
        bgRect.set(pad, pad, width - pad, height - pad)
        canvas.drawRoundRect(bgRect, cornerRadius, cornerRadius, bgPaint)

        // Subtle dot matrix
        val step = 28f * density
        val dotR = 1.3f * density
        var y = step
        while (y < height - step / 2f) {
            var x = step
            while (x < width - step / 2f) {
                canvas.drawCircle(x, y, dotR, dotPaint)
                x += step
            }
            y += step
        }

        // Border highlight when active or dragging
        borderPaint.alpha = when {
            isDragging -> 240
            touchActive -> 165
            else -> 75
        }
        canvas.drawRoundRect(bgRect, cornerRadius, cornerRadius, borderPaint)

        // Centered subtle hint or touch ripple
        if (!touchActive) {
            canvas.drawText(hintText, width / 2f, height / 2f + 4f * density, hintPaint)
        } else {
            val radius = (if (isDragging) 34f else 26f) * density
            canvas.drawCircle(activeTouchX, activeTouchY, radius, ripplePaint)
            canvas.drawCircle(activeTouchX, activeTouchY, radius, rippleStrokePaint)
        }
    }

    private fun isValidPointerIndex(event: MotionEvent, index: Int): Boolean {
        return index >= 0 && index < event.pointerCount
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        try {
            return handleTouchEvent(event)
        } catch (_: IllegalArgumentException) {
            // Guards against OEM multitouch pointerIndex out-of-range anomalies
            return true
        }
    }

    private fun handleTouchEvent(event: MotionEvent): Boolean {
        val pointerCount = event.pointerCount
        if (pointerCount <= 0) return true

        val now = SystemClock.uptimeMillis()
        activePointerCount = pointerCount

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!isValidPointerIndex(event, 0)) return true
                touchActive = true
                primaryPointerId = event.getPointerId(0)
                val x0 = event.getX(0)
                val y0 = event.getY(0)
                lastX = x0
                lastY = y0
                downX = x0
                downY = y0
                activeTouchX = x0
                activeTouchY = y0
                downTime = now
                totalMove = 0f
                remX = 0f
                remY = 0f
                mode = GestureMode.ONE_FINGER

                // Check double-tap + hold -> drag & drop
                val dtSinceTap = now - lastTapUpTime
                val distSinceTap = hypot(downX - lastTapX, downY - lastTapY)
                if (dtSinceTap in 1..DOUBLE_TAP_WINDOW_MS && distSinceTap < touchSlop * 3f) {
                    isDragging = true
                    lastTapUpTime = 0L
                    listener?.onMouseDown("left")
                    listener?.onHapticFeedback(12L)
                }
                invalidate()
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelScheduledMoveFlush()
                flushPendingMove(forceRound = true)
                if (isDragging) {
                    isDragging = false
                    listener?.onMouseUp("left")
                }
                if (pointerCount == 2 && isValidPointerIndex(event, 0) && isValidPointerIndex(event, 1)) {
                    mode = GestureMode.TWO_FINGER
                    prevTwoX = (event.getX(0) + event.getX(1)) / 2f
                    prevTwoY = (event.getY(0) + event.getY(1)) / 2f
                    activeTouchX = prevTwoX
                    activeTouchY = prevTwoY
                    twoFingerStartTime = now
                    twoFingerTotalMove = 0f
                    twoFingerRightClickSent = false
                    scrollAccumX = 0f
                    scrollAccumY = 0f
                } else if (pointerCount >= 3) {
                    mode = GestureMode.THREE_FINGER
                    threeFingerStartX = averageX(event, 3)
                    threeFingerTriggered = false
                }
                invalidate()
            }

            MotionEvent.ACTION_MOVE -> {
                when (mode) {
                    GestureMode.ONE_FINGER -> {
                        val idx = event.findPointerIndex(primaryPointerId)
                        if (isValidPointerIndex(event, idx)) {
                            val cx = event.getX(idx)
                            val cy = event.getY(idx)
                            val rawDx = cx - lastX
                            val rawDy = cy - lastY
                            lastX = cx
                            lastY = cy
                            activeTouchX = cx
                            activeTouchY = cy

                            val dist = hypot(rawDx, rawDy)
                            totalMove += dist

                            // Smooth, natural acceleration curve (precise on slow moves, fluid ramp on flicks)
                            val distDp = dist / density
                            val speedFactor = (distDp / 18f).coerceIn(0f, 1.8f)
                            val accel = (0.85f + 0.95f * speedFactor + 0.25f * speedFactor * speedFactor)
                                .coerceAtMost(2.6f) * sensitivity

                            remX += rawDx * accel
                            remY += rawDy * accel

                            val elapsed = now - lastMoveSendTime
                            if (elapsed >= MOVE_THROTTLE_MS) {
                                cancelScheduledMoveFlush()
                                flushPendingMove(forceRound = false)
                            } else {
                                scheduleMoveFlush((MOVE_THROTTLE_MS - elapsed).coerceAtLeast(1L))
                            }
                        }
                    }

                    GestureMode.TWO_FINGER -> {
                        if (pointerCount >= 2 && isValidPointerIndex(event, 0) && isValidPointerIndex(event, 1)) {
                            val midX = (event.getX(0) + event.getX(1)) / 2f
                            val midY = (event.getY(0) + event.getY(1)) / 2f
                            val dx = midX - prevTwoX
                            val dy = midY - prevTwoY
                            prevTwoX = midX
                            prevTwoY = midY
                            activeTouchX = midX
                            activeTouchY = midY

                            twoFingerTotalMove += hypot(dx, dy)
                            scrollAccumX += dx
                            scrollAccumY += dy

                            val stepPx = 22f * density
                            if (now - lastScrollSendTime >= SCROLL_THROTTLE_MS) {
                                val scrollX = (scrollAccumX / stepPx).toInt()
                                // dy < 0 scrolls down, dy > 0 scrolls up
                                val scrollY = (-scrollAccumY / stepPx).toInt()
                                if (scrollX != 0 || scrollY != 0) {
                                    scrollAccumX -= scrollX * stepPx
                                    scrollAccumY += scrollY * stepPx
                                    lastScrollSendTime = now
                                    listener?.onMouseScroll(scrollX, scrollY)
                                }
                            }
                        }
                    }

                    GestureMode.THREE_FINGER -> {
                        if (pointerCount >= 3 && !threeFingerTriggered) {
                            val avgX = averageX(event, 3)
                            activeTouchX = avgX
                            val deltaX = avgX - threeFingerStartX
                            if (abs(deltaX) >= 72f * density) {
                                threeFingerTriggered = true
                                listener?.onHapticFeedback(15L)
                                listener?.onThreeFingerSwipe(if (deltaX > 0) 1 else -1)
                            }
                        }
                    }

                    GestureMode.IDLE -> Unit
                }
                invalidate()
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (mode == GestureMode.TWO_FINGER && pointerCount == 2) {
                    if (!twoFingerRightClickSent &&
                        twoFingerTotalMove < touchSlop * 1.6f &&
                        (now - twoFingerStartTime) <= TWO_FINGER_TAP_MAX_MS
                    ) {
                        twoFingerRightClickSent = true
                        listener?.onHapticFeedback(10L)
                        listener?.onMouseClick("right", false)
                    }
                }
                val actionIndex = event.actionIndex
                if (isValidPointerIndex(event, actionIndex)) {
                    val liftedId = event.getPointerId(actionIndex)
                    if (liftedId == primaryPointerId && pointerCount > 1) {
                        val newIdx = if (actionIndex == 0) 1 else 0
                        if (isValidPointerIndex(event, newIdx)) {
                            primaryPointerId = event.getPointerId(newIdx)
                            lastX = event.getX(newIdx)
                            lastY = event.getY(newIdx)
                        }
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelScheduledMoveFlush()
                flushPendingMove(forceRound = true)
                val duration = now - downTime

                if (isDragging) {
                    isDragging = false
                    listener?.onMouseUp("left")
                } else if (event.actionMasked == MotionEvent.ACTION_UP && mode == GestureMode.ONE_FINGER) {
                    if (duration <= TAP_MAX_DURATION_MS && totalMove < touchSlop) {
                        listener?.onHapticFeedback(8L)
                        listener?.onMouseClick("left", false)
                        lastTapUpTime = now
                        if (isValidPointerIndex(event, 0)) {
                            lastTapX = event.getX(0)
                            lastTapY = event.getY(0)
                        }
                    }
                }

                touchActive = false
                mode = GestureMode.IDLE
                primaryPointerId = MotionEvent.INVALID_POINTER_ID
                remX = 0f
                remY = 0f
                invalidate()
            }
        }
        return true
    }

    private fun averageX(event: MotionEvent, count: Int): Float {
        val n = count.coerceAtMost(event.pointerCount)
        if (n <= 0) return activeTouchX
        var sum = 0f
        for (i in 0 until n) {
            if (isValidPointerIndex(event, i)) {
                sum += event.getX(i)
            }
        }
        return sum / n
    }

    private fun scheduleMoveFlush(delayMs: Long) {
        if (!moveFlushScheduled) {
            moveFlushScheduled = true
            handler.postDelayed(moveFlushRunnable, delayMs)
        }
    }

    private fun cancelScheduledMoveFlush() {
        if (moveFlushScheduled) {
            handler.removeCallbacks(moveFlushRunnable)
            moveFlushScheduled = false
        }
    }

    private fun flushPendingMove(forceRound: Boolean) {
        val ix = if (forceRound) remX.roundToInt() else remX.toInt()
        val iy = if (forceRound) remY.roundToInt() else remY.toInt()
        if (ix != 0 || iy != 0) {
            remX -= ix
            remY -= iy
            lastMoveSendTime = SystemClock.uptimeMillis()
            listener?.onMouseMove(ix, iy)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelScheduledMoveFlush()
        if (isDragging) {
            isDragging = false
            listener?.onMouseUp("left")
        }
    }
}
