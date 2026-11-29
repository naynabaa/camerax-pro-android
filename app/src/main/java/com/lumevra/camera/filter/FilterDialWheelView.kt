package com.lumevra.camera.filter

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.roundToInt

class FilterDialWheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var minValue: Int = -100
        private set
    var maxValue: Int = 100
        private set
    var neutralValue: Int = 0
        private set
    var currentValue: Int = 0
        private set

    var controlLabel: String = "INTENSITY"
    var unitSuffix: String = "%"
    var accentColor: Int = Color.parseColor("#FACC15")

    // Lock-Box target marker state (shown directly on the ruler as a glowing ▼ notch)
    var targetValue: Int? = null
    var targetTolerance: Int = 12
    var isTargetLocked: Boolean = false
    var isHintGuided: Boolean = false

    var onValueChanged: ((newValue: Int, fromUser: Boolean) -> Unit)? = null
    var onDoubleTapReset: (() -> Unit)? = null
    var onTargetLockChanged: ((locked: Boolean) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val tickSpacingPx = 10f * density
    private var continuousValue: Float = 0f

    private var lastTouchX = 0f
    private var isDragging = false
    private var velocityTracker: VelocityTracker? = null
    private val scroller = OverScroller(context)
    private var wasLockedInsideTarget = false
    private var neutralDetentAccumulator = 0f

    // Pre-allocated Paints & Paths (Zero GC allocations in onDraw)
    private val minorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#64748B")
        strokeWidth = 1.25f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val majorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CBD5E1")
        strokeWidth = 1.8f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val activeTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FACC15")
        strokeWidth = 2.0f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val needlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FACC15")
        strokeWidth = 2.6f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val needleGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4DFACC15")
        strokeWidth = 7f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val targetBandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#2EF59E0B")
    }
    private val targetNotchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#F59E0B")
    }
    private val neutralDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#E2E8F0")
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 9.5f * density
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
        textSize = 11.5f * density
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val edgeFadePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val notchPath = Path()
    private val trackLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#26FFFFFF")
        strokeWidth = 1f * density
    }

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            setValueInternal(neutralValue, fromUser = true, forceHaptic = true)
            onDoubleTapReset?.invoke()
            return true
        }
    })

    fun configureControl(
        label: String,
        min: Int,
        max: Int,
        neutral: Int,
        value: Int,
        suffix: String,
        accentColorHex: String
    ) {
        scroller.forceFinished(true)
        controlLabel = label
        minValue = min
        maxValue = max
        neutralValue = neutral
        unitSuffix = suffix
        accentColor = try {
            Color.parseColor(accentColorHex)
        } catch (_: Exception) {
            Color.parseColor("#FACC15")
        }
        val clamped = value.coerceIn(minValue, maxValue)
        currentValue = clamped
        continuousValue = clamped.toFloat()
        wasLockedInsideTarget = computeLocked(clamped)
        invalidate()
    }

    fun setValueSilently(value: Int) {
        scroller.forceFinished(true)
        val clamped = value.coerceIn(minValue, maxValue)
        currentValue = clamped
        continuousValue = clamped.toFloat()
        wasLockedInsideTarget = computeLocked(clamped)
        invalidate()
    }

    fun updateTargetPin(target: Int?, tolerance: Int, guided: Boolean) {
        targetValue = target
        targetTolerance = tolerance.coerceAtLeast(3)
        isHintGuided = guided
        val nowLocked = computeLocked(currentValue)
        isTargetLocked = nowLocked
        wasLockedInsideTarget = nowLocked
        invalidate()
    }

    private fun computeLocked(v: Int): Boolean {
        val t = targetValue ?: return false
        return abs(v - t) <= targetTolerance
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0) {
            edgeFadePaint.shader = LinearGradient(
                0f, 0f, w.toFloat(), 0f,
                intArrayOf(
                    Color.parseColor("#E60B1120"),
                    Color.TRANSPARENT,
                    Color.TRANSPARENT,
                    Color.parseColor("#E60B1120")
                ),
                floatArrayOf(0f, 0.16f, 0.84f, 1f),
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            val scrolledPx = scroller.currX.toFloat()
            val mapped = (scrolledPx / tickSpacingPx).coerceIn(minValue.toFloat(), maxValue.toFloat())
            continuousValue = mapped
            val rounded = mapped.roundToInt().coerceIn(minValue, maxValue)
            if (rounded != currentValue) {
                commitSteppedValue(rounded, fromUser = true)
            } else {
                invalidate()
            }
            if (!scroller.isFinished) {
                postInvalidateOnAnimation()
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                scroller.forceFinished(true)
                lastTouchX = event.x
                isDragging = true
                neutralDetentAccumulator = 0f
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!isDragging) return false
                velocityTracker?.addMovement(event)
                val dx = event.x - lastTouchX
                lastTouchX = event.x

                // Dragging finger LEFT increases value (natural camera ruler scrolling)
                var deltaUnits = -dx / tickSpacingPx

                // Subtle magnetic detent at neutral value (0 or 100) so returning to exact neutral feels crisp
                if (currentValue == neutralValue && abs(neutralDetentAccumulator) < 0.55f) {
                    neutralDetentAccumulator += deltaUnits
                    if (abs(neutralDetentAccumulator) < 0.55f) {
                        return true
                    }
                    deltaUnits = neutralDetentAccumulator
                    neutralDetentAccumulator = 0f
                }

                continuousValue = (continuousValue + deltaUnits).coerceIn(minValue.toFloat(), maxValue.toFloat())
                val rounded = continuousValue.roundToInt().coerceIn(minValue, maxValue)
                if (rounded != currentValue) {
                    commitSteppedValue(rounded, fromUser = true)
                } else {
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                isDragging = false
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    velocityTracker?.let { vt ->
                        vt.computeCurrentVelocity(1000)
                        val vx = vt.xVelocity
                        if (abs(vx) > 220f * density) {
                            val startX = (continuousValue * tickSpacingPx).roundToInt()
                            val minX = (minValue * tickSpacingPx).roundToInt()
                            val maxX = (maxValue * tickSpacingPx).roundToInt()
                            // Invert velocity because left swipe increases value
                            scroller.fling(startX, 0, (-vx * 0.55f).roundToInt(), 0, minX, maxX, 0, 0)
                            postInvalidateOnAnimation()
                        }
                    }
                }
                velocityTracker?.recycle()
                velocityTracker = null
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun setValueInternal(newVal: Int, fromUser: Boolean, forceHaptic: Boolean = false) {
        val clamped = newVal.coerceIn(minValue, maxValue)
        continuousValue = clamped.toFloat()
        if (clamped != currentValue || forceHaptic) {
            commitSteppedValue(clamped, fromUser, forceHaptic)
        } else {
            invalidate()
        }
    }

    private fun commitSteppedValue(rounded: Int, fromUser: Boolean, forceHaptic: Boolean = false) {
        val prev = currentValue
        currentValue = rounded
        val nowLocked = computeLocked(rounded)
        isTargetLocked = nowLocked

        if (fromUser || forceHaptic) {
            when {
                nowLocked && !wasLockedInsideTarget -> {
                    val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        HapticFeedbackConstants.CONFIRM
                    } else {
                        HapticFeedbackConstants.LONG_PRESS
                    }
                    performHapticFeedback(code)
                    onTargetLockChanged?.invoke(true)
                }
                !nowLocked && wasLockedInsideTarget -> {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onTargetLockChanged?.invoke(false)
                }
                rounded == neutralValue && prev != neutralValue -> {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }
                else -> {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
        }
        wasLockedInsideTarget = nowLocked
        invalidate()
        onValueChanged?.invoke(rounded, fromUser)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val centerX = w * 0.5f
        val rulerTop = 18f * density
        val rulerBottom = h - 18f * density
        val rulerMidY = (rulerTop + rulerBottom) * 0.5f

        // Subtle horizontal baseline
        canvas.drawLine(8f * density, rulerBottom, w - 8f * density, rulerBottom, trackLinePaint)

        // Draw glowing Lock-Box target band & ▼ notch directly on the ruler when active
        val tVal = targetValue
        if (tVal != null) {
            val targetX = centerX + (tVal - continuousValue) * tickSpacingPx
            val tolHalfPx = targetTolerance * tickSpacingPx
            val bandLeft = (targetX - tolHalfPx).coerceAtLeast(0f)
            val bandRight = (targetX + tolHalfPx).coerceAtMost(w)

            val lockColor = if (isTargetLocked) Color.parseColor("#34D399") else Color.parseColor("#F59E0B")
            targetBandPaint.color = if (isTargetLocked) {
                Color.parseColor("#3834D399")
            } else if (isHintGuided) {
                Color.parseColor("#38F59E0B")
            } else {
                Color.parseColor("#20F59E0B")
            }
            if (bandRight > bandLeft) {
                canvas.drawRect(bandLeft, rulerTop + 2f * density, bandRight, rulerBottom, targetBandPaint)
            }

            // Draw crisp ▼ triangle notch above target position
            if (targetX in -12f * density..(w + 12f * density)) {
                targetNotchPaint.color = lockColor
                val halfW = 5.5f * density
                val triTop = 4f * density
                val triBottom = 13.5f * density
                notchPath.reset()
                notchPath.moveTo(targetX - halfW, triTop)
                notchPath.lineTo(targetX + halfW, triTop)
                notchPath.lineTo(targetX, triBottom)
                notchPath.close()
                canvas.drawPath(notchPath, targetNotchPaint)
            }
        }

        // Visible integer range for zero-waste drawing
        val halfSpanUnits = (w * 0.5f / tickSpacingPx).toInt() + 2
        val firstUnit = (continuousValue.roundToInt() - halfSpanUnits).coerceAtLeast(minValue)
        val lastUnit = (continuousValue.roundToInt() + halfSpanUnits).coerceAtMost(maxValue)

        // Active fill accent tint between neutral and current value
        val activeColor = if (isTargetLocked) Color.parseColor("#34D399") else accentColor
        activeTickPaint.color = activeColor

        for (u in firstUnit..lastUnit) {
            val x = centerX + (u - continuousValue) * tickSpacingPx
            val distNorm = (abs(x - centerX) / (w * 0.5f)).coerceIn(0f, 1f)
            val alpha = ((1f - distNorm * 0.72f) * 255f).toInt().coerceIn(45, 255)

            val isMajor = (u % 10 == 0)
            val isMid = (u % 5 == 0)
            val isInActiveSpan = (u in neutralValue..currentValue) || (u in currentValue..neutralValue)

            val tickH = when {
                isMajor -> (rulerBottom - rulerTop) * 0.76f
                isMid -> (rulerBottom - rulerTop) * 0.52f
                else -> (rulerBottom - rulerTop) * 0.34f
            }
            val topY = rulerBottom - tickH

            val p = when {
                isInActiveSpan && u != neutralValue -> activeTickPaint
                isMajor -> majorTickPaint
                else -> minorTickPaint
            }
            p.alpha = alpha
            canvas.drawLine(x, topY, x, rulerBottom, p)

            // Crisp dot beneath the exact neutral point (0 or 100)
            if (u == neutralValue) {
                neutralDotPaint.alpha = alpha
                canvas.drawCircle(x, rulerTop + 1.5f * density, 2.2f * density, neutralDotPaint)
            }
        }

        // Soft side vignette fade so ruler curves away cleanly
        canvas.drawRect(0f, rulerTop - 4f * density, w, rulerBottom + 2f * density, edgeFadePaint)

        // Center stationary pointer needle + soft glow
        val needleColor = if (isTargetLocked) Color.parseColor("#34D399") else Color.parseColor("#FACC15")
        needlePaint.color = needleColor
        needleGlowPaint.color = if (isTargetLocked) Color.parseColor("#5534D399") else Color.parseColor("#4DFACC15")
        canvas.drawLine(centerX, rulerTop - 2f * density, centerX, rulerBottom + 1f * density, needleGlowPaint)
        canvas.drawLine(centerX, rulerTop - 3f * density, centerX, rulerBottom + 1f * density, needlePaint)

        // Bottom live label & formatted value readout
        val formattedVal = when {
            minValue < 0 && currentValue > 0 -> "+$currentValue$unitSuffix"
            else -> "$currentValue$unitSuffix"
        }
        val readoutText = if (tVal != null && isHintGuided && !isTargetLocked) {
            val targetStr = if (minValue < 0 && tVal > 0) "+$tVal$unitSuffix" else "$tVal$unitSuffix"
            "$controlLabel  $formattedVal  →  ▼ $targetStr"
        } else if (isTargetLocked) {
            "$controlLabel  $formattedVal  ✓"
        } else {
            "$controlLabel  $formattedVal"
        }
        valuePaint.color = if (isTargetLocked) Color.parseColor("#34D399") else Color.parseColor("#F8FAFC")
        canvas.drawText(readoutText, centerX, h - 3.5f * density, valuePaint)
    }
}
