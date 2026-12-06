package com.garickbox.igruxapsp.gamepad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import com.garickbox.igruxapsp.core.PadButtons
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

class Ps1MultiTouchGamepadView(context: Context) : View(context) {

    enum class ZoneId(
        val label: String,
        val defaultNx: Float,
        val defaultNy: Float,
        val baseRadiusFraction: Float
    ) {
        DPAD("D-PAD", 0.14f, 0.56f, 0.125f),
        LEFT_STICK("L-STICK", 0.28f, 0.78f, 0.088f),
        RIGHT_STICK("R-STICK", 0.72f, 0.78f, 0.088f),
        FACE("△ ○ ✕ □", 0.86f, 0.56f, 0.125f),
        L1("L1", 0.10f, 0.21f, 0.056f),
        L2("L2", 0.22f, 0.15f, 0.056f),
        R1("R1", 0.90f, 0.21f, 0.056f),
        R2("R2", 0.78f, 0.15f, 0.056f),
        SELECT("SELECT", 0.37f, 0.11f, 0.048f),
        ANALOG("ANALOG", 0.50f, 0.11f, 0.046f),
        START("START", 0.63f, 0.11f, 0.048f),
        MENU("MENU", 0.50f, 0.21f, 0.042f)
    }

    var onButtonsChanged: ((mask: Int) -> Unit)? = null
    var onAnalogChanged: ((lx: Float, ly: Float, rx: Float, ry: Float) -> Unit)? = null
    var onMenuPressed: (() -> Unit)? = null
    var onAnalogTogglePressed: (() -> Unit)? = null

    var editMode: Boolean = false
        set(value) {
            field = value
            activePointerZones.clear()
            currentMask = 0
            leftStickX = 0f
            leftStickY = 0f
            rightStickX = 0f
            rightStickY = 0f
            invalidate()
        }

    var analogVisible: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var overlayAlpha: Float = 0.85f
        set(value) {
            field = value.coerceIn(0.2f, 1f)
            invalidate()
        }

    var vibrationEnabled: Boolean = true

    private val prefs = context.getSharedPreferences("igruxa_psp_pad_layout", Context.MODE_PRIVATE)
    private val centers = mutableMapOf<ZoneId, PointF>()
    private val scales = mutableMapOf<ZoneId, Float>()

    private var currentMask = 0
    private var leftStickX = 0f
    private var leftStickY = 0f
    private var rightStickX = 0f
    private var rightStickY = 0f

    private val activePointerZones = mutableMapOf<Int, Pair<ZoneId, Int>>()
    private var dragZone: ZoneId? = null
    private var dragLastX = 0f
    private var dragLastY = 0f

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val symbolPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    @Suppress("DEPRECATION")
    private val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    init {
        isFocusable = false
        isClickable = true
        loadLayout()
    }

    fun loadLayout() {
        ZoneId.entries.forEach { z ->
            val nx = prefs.getFloat("${z.name}_x", z.defaultNx).coerceIn(0.05f, 0.95f)
            val ny = prefs.getFloat("${z.name}_y", z.defaultNy).coerceIn(0.06f, 0.94f)
            val sc = prefs.getFloat("${z.name}_s", 1.0f).coerceIn(0.65f, 1.55f)
            centers[z] = PointF(nx, ny)
            scales[z] = sc
        }
        invalidate()
    }

    fun saveLayout() {
        val e = prefs.edit()
        ZoneId.entries.forEach { z ->
            centers[z]?.let {
                e.putFloat("${z.name}_x", it.x)
                e.putFloat("${z.name}_y", it.y)
            }
            e.putFloat("${z.name}_s", scales[z] ?: 1.0f)
        }
        e.apply()
    }

    fun resetLayout() {
        prefs.edit().clear().apply()
        loadLayout()
    }

    private fun zoneCenterPx(z: ZoneId): PointF {
        val c = centers[z] ?: PointF(z.defaultNx, z.defaultNy)
        return PointF(c.x * max(width, 1), c.y * max(height, 1))
    }

    private fun zoneRadiusPx(z: ZoneId): Float {
        val ref = min(max(width, 1), max(height, 1)).toFloat()
        return ref * z.baseRadiusFraction * (scales[z] ?: 1.0f) * 1.45f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val alphaInt = (overlayAlpha * 255).toInt().coerceIn(40, 255)
        drawDpad(canvas, alphaInt)
        drawFaceCluster(canvas, alphaInt)
        if (analogVisible || editMode) {
            drawAnalogStick(canvas, ZoneId.LEFT_STICK, leftStickX, leftStickY, alphaInt)
            drawAnalogStick(canvas, ZoneId.RIGHT_STICK, rightStickX, rightStickY, alphaInt)
        }
        drawShoulder(canvas, ZoneId.L1, "L1", PadButtons.BIT_L1, alphaInt)
        drawShoulder(canvas, ZoneId.L2, "L2", PadButtons.BIT_L2, alphaInt)
        drawShoulder(canvas, ZoneId.R1, "R1", PadButtons.BIT_R1, alphaInt)
        drawShoulder(canvas, ZoneId.R2, "R2", PadButtons.BIT_R2, alphaInt)
        drawPillButton(canvas, ZoneId.SELECT, "SELECT", (currentMask and PadButtons.BIT_SELECT) != 0, "#334155", alphaInt)
        drawPillButton(canvas, ZoneId.ANALOG, if (analogVisible) "ANALOG" else "DIGI", analogVisible, "#4F46E5", alphaInt)
        drawPillButton(canvas, ZoneId.START, "START", (currentMask and PadButtons.BIT_START) != 0, "#334155", alphaInt)
        drawPillButton(canvas, ZoneId.MENU, "МЕНЮ", false, "#0EA5E9", alphaInt)

        if (editMode) {
            textPaint.color = Color.argb(230, 245, 158, 11)
            textPaint.textSize = min(width, height) * 0.032f
            canvas.drawText("Режим правки: перетащите кнопки пальцем", width / 2f, height * 0.94f, textPaint)
        }
    }

    private fun drawDpad(canvas: Canvas, alphaInt: Int) {
        val c = zoneCenterPx(ZoneId.DPAD)
        val r = zoneRadiusPx(ZoneId.DPAD)
        bgPaint.color = Color.argb((alphaInt * 0.45f).toInt(), 20, 26, 40)
        canvas.drawCircle(c.x, c.y, r, bgPaint)
        strokePaint.color = Color.argb(alphaInt, 71, 85, 105)
        strokePaint.strokeWidth = 3f
        canvas.drawCircle(c.x, c.y, r, strokePaint)

        val arm = r * 0.62f
        val dirs = listOf(
            Quad(0f, -arm, PadButtons.BIT_UP, "▲"),
            Quad(0f, arm, PadButtons.BIT_DOWN, "▼"),
            Quad(-arm, 0f, PadButtons.BIT_LEFT, "◀"),
            Quad(arm, 0f, PadButtons.BIT_RIGHT, "▶")
        )
        for (d in dirs) {
            val pressed = (currentMask and d.bit) != 0
            bgPaint.color = Color.argb(
                if (pressed) alphaInt else (alphaInt * 0.72f).toInt(),
                if (pressed) 59 else 30,
                if (pressed) 130 else 41,
                if (pressed) 246 else 59
            )
            canvas.drawCircle(c.x + d.dx, c.y + d.dy, r * 0.30f, bgPaint)
            textPaint.color = Color.argb(alphaInt, 226, 232, 240)
            textPaint.textSize = r * 0.25f
            canvas.drawText(d.symbol, c.x + d.dx, c.y + d.dy + textPaint.textSize * 0.35f, textPaint)
        }
    }

    private fun drawFaceCluster(canvas: Canvas, alphaInt: Int) {
        val c = zoneCenterPx(ZoneId.FACE)
        val r = zoneRadiusPx(ZoneId.FACE)
        bgPaint.color = Color.argb((alphaInt * 0.35f).toInt(), 18, 22, 34)
        canvas.drawCircle(c.x, c.y, r, bgPaint)

        val d = r * 0.60f
        val br = r * 0.31f
        drawFaceSymbol(canvas, c.x, c.y - d, br, "T", PadButtons.BIT_TRIANGLE, Color.parseColor("#10B981"), alphaInt)
        drawFaceSymbol(canvas, c.x + d, c.y, br, "O", PadButtons.BIT_CIRCLE, Color.parseColor("#EF4444"), alphaInt)
        drawFaceSymbol(canvas, c.x, c.y + d, br, "X", PadButtons.BIT_CROSS, Color.parseColor("#3B82F6"), alphaInt)
        drawFaceSymbol(canvas, c.x - d, c.y, br, "S", PadButtons.BIT_SQUARE, Color.parseColor("#EC4899"), alphaInt)
    }

    private fun drawFaceSymbol(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        kind: String,
        bit: Int,
        color: Int,
        alphaInt: Int
    ) {
        val pressed = (currentMask and bit) != 0
        bgPaint.color = Color.argb(if (pressed) alphaInt else (alphaInt * 0.75f).toInt(), 24, 30, 48)
        canvas.drawCircle(cx, cy, radius, bgPaint)
        strokePaint.color = Color.argb(alphaInt, Color.red(color), Color.green(color), Color.blue(color))
        strokePaint.strokeWidth = if (pressed) 5f else 3f
        canvas.drawCircle(cx, cy, radius, strokePaint)

        symbolPaint.color = strokePaint.color
        symbolPaint.strokeWidth = radius * 0.18f
        val s = radius * 0.45f
        when (kind) {
            "O" -> canvas.drawCircle(cx, cy, s, symbolPaint)
            "S" -> canvas.drawRect(cx - s, cy - s, cx + s, cy + s, symbolPaint)
            "X" -> {
                canvas.drawLine(cx - s, cy - s, cx + s, cy + s, symbolPaint)
                canvas.drawLine(cx + s, cy - s, cx - s, cy + s, symbolPaint)
            }
            "T" -> {
                val p = Path().apply {
                    moveTo(cx, cy - s)
                    lineTo(cx + s, cy + s * 0.85f)
                    lineTo(cx - s, cy + s * 0.85f)
                    close()
                }
                canvas.drawPath(p, symbolPaint)
            }
        }
    }

    private fun drawAnalogStick(canvas: Canvas, zone: ZoneId, ax: Float, ay: Float, alphaInt: Int) {
        val c = zoneCenterPx(zone)
        val r = zoneRadiusPx(zone)
        bgPaint.color = Color.argb((alphaInt * 0.50f).toInt(), 15, 23, 42)
        canvas.drawCircle(c.x, c.y, r, bgPaint)
        strokePaint.color = Color.argb(alphaInt, 99, 102, 241)
        strokePaint.strokeWidth = 2.5f
        canvas.drawCircle(c.x, c.y, r, strokePaint)

        val kx = c.x + ax * r * 0.55f
        val ky = c.y + ay * r * 0.55f
        bgPaint.color = Color.argb((alphaInt * 0.88f).toInt(), 51, 65, 85)
        canvas.drawCircle(kx, ky, r * 0.46f, bgPaint)
        strokePaint.color = Color.argb(alphaInt, 148, 163, 184)
        canvas.drawCircle(kx, ky, r * 0.46f, strokePaint)
    }

    private fun drawShoulder(canvas: Canvas, zone: ZoneId, label: String, bit: Int, alphaInt: Int) {
        val c = zoneCenterPx(zone)
        val r = zoneRadiusPx(zone)
        val rect = RectF(c.x - r * 1.15f, c.y - r * 0.52f, c.x + r * 1.15f, c.y + r * 0.52f)
        val pressed = (currentMask and bit) != 0
        bgPaint.color = Color.argb(
            if (pressed) alphaInt else (alphaInt * 0.72f).toInt(),
            if (pressed) 79 else 24,
            if (pressed) 70 else 30,
            if (pressed) 229 else 46
        )
        canvas.drawRoundRect(rect, r * 0.35f, r * 0.35f, bgPaint)
        strokePaint.color = Color.argb(alphaInt, 100, 116, 139)
        strokePaint.strokeWidth = 2.5f
        canvas.drawRoundRect(rect, r * 0.35f, r * 0.35f, strokePaint)

        textPaint.color = Color.argb(alphaInt, 241, 245, 249)
        textPaint.textSize = r * 0.46f
        canvas.drawText(label, c.x, c.y + textPaint.textSize * 0.35f, textPaint)
    }

    private fun drawPillButton(
        canvas: Canvas,
        zone: ZoneId,
        label: String,
        active: Boolean,
        hexAccent: String,
        alphaInt: Int
    ) {
        val c = zoneCenterPx(zone)
        val r = zoneRadiusPx(zone)
        val rect = RectF(c.x - r * 1.35f, c.y - r * 0.48f, c.x + r * 1.35f, c.y + r * 0.48f)
        val accent = Color.parseColor(hexAccent)
        bgPaint.color = Color.argb(
            if (active) alphaInt else (alphaInt * 0.65f).toInt(),
            Color.red(accent), Color.green(accent), Color.blue(accent)
        )
        canvas.drawRoundRect(rect, r * 0.45f, r * 0.45f, bgPaint)
        strokePaint.color = Color.argb(alphaInt, 148, 163, 184)
        strokePaint.strokeWidth = 2f
        canvas.drawRoundRect(rect, r * 0.45f, r * 0.45f, strokePaint)

        textPaint.color = Color.argb(alphaInt, 248, 250, 252)
        textPaint.textSize = r * 0.38f
        canvas.drawText(label, c.x, c.y + textPaint.textSize * 0.35f, textPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val idx = event.actionIndex
        if (editMode) {
            return handleEditTouch(event)
        }
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val pid = event.getPointerId(idx)
                val x = event.getX(idx)
                val y = event.getY(idx)
                val hit = hitTestZone(x, y)
                if (hit == ZoneId.MENU) {
                    pulseHaptic()
                    onMenuPressed?.invoke()
                    return true
                }
                if (hit == ZoneId.ANALOG) {
                    pulseHaptic()
                    onAnalogTogglePressed?.invoke()
                    return true
                }
                if (hit != null) {
                    val bit = resolveZoneBit(hit, x, y)
                    activePointerZones[pid] = hit to bit
                    if (hit == ZoneId.LEFT_STICK || hit == ZoneId.RIGHT_STICK) {
                        updateStick(hit, x, y)
                    }
                    pulseHaptic()
                    recomputeAndEmit()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val pid = event.getPointerId(i)
                    val x = event.getX(i)
                    val y = event.getY(i)
                    val active = activePointerZones[pid] ?: continue
                    val zone = active.first
                    if (zone == ZoneId.LEFT_STICK || zone == ZoneId.RIGHT_STICK) {
                        updateStick(zone, x, y)
                    } else if (zone == ZoneId.DPAD || zone == ZoneId.FACE) {
                        activePointerZones[pid] = zone to resolveZoneBit(zone, x, y)
                    }
                }
                recomputeAndEmit()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                val pid = event.getPointerId(idx)
                val removed = activePointerZones.remove(pid)
                if (removed?.first == ZoneId.LEFT_STICK) {
                    leftStickX = 0f; leftStickY = 0f
                } else if (removed?.first == ZoneId.RIGHT_STICK) {
                    rightStickX = 0f; rightStickY = 0f
                }
                if (action == MotionEvent.ACTION_CANCEL) {
                    activePointerZones.clear()
                    leftStickX = 0f; leftStickY = 0f
                    rightStickX = 0f; rightStickY = 0f
                }
                recomputeAndEmit()
            }
        }
        return true
    }

    private fun handleEditTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragZone = hitTestZone(event.x, event.y)
                dragLastX = event.x
                dragLastY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                val z = dragZone ?: return true
                val dx = (event.x - dragLastX) / max(width, 1)
                val dy = (event.y - dragLastY) / max(height, 1)
                val cur = centers[z] ?: PointF(z.defaultNx, z.defaultNy)
                centers[z] = PointF((cur.x + dx).coerceIn(0.05f, 0.95f), (cur.y + dy).coerceIn(0.06f, 0.94f))
                dragLastX = event.x
                dragLastY = event.y
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragZone != null) saveLayout()
                dragZone = null
            }
        }
        return true
    }

    private fun hitTestZone(x: Float, y: Float): ZoneId? {
        val candidates = if (analogVisible || editMode) {
            ZoneId.entries
        } else {
            ZoneId.entries.filter { it != ZoneId.LEFT_STICK && it != ZoneId.RIGHT_STICK }
        }
        var best: ZoneId? = null
        var bestDist = Float.MAX_VALUE
        for (z in candidates) {
            val c = zoneCenterPx(z)
            val r = zoneRadiusPx(z) * 1.25f
            val dist = hypot(x - c.x, y - c.y)
            if (dist <= r && dist < bestDist) {
                bestDist = dist
                best = z
            }
        }
        return best
    }

    private fun resolveZoneBit(zone: ZoneId, x: Float, y: Float): Int {
        val c = zoneCenterPx(zone)
        return when (zone) {
            ZoneId.DPAD -> {
                val dx = x - c.x
                val dy = y - c.y
                val thr = zoneRadiusPx(zone) * 0.22f
                var mask = 0
                if (dy < -thr) mask = mask or PadButtons.BIT_UP
                if (dy > thr) mask = mask or PadButtons.BIT_DOWN
                if (dx < -thr) mask = mask or PadButtons.BIT_LEFT
                if (dx > thr) mask = mask or PadButtons.BIT_RIGHT
                mask
            }
            ZoneId.FACE -> {
                val dx = x - c.x
                val dy = y - c.y
                val r = zoneRadiusPx(zone)
                val d = r * 0.60f
                val br = r * 0.42f
                var mask = 0
                if (hypot(dx, dy + d) < br) mask = mask or PadButtons.BIT_TRIANGLE
                if (hypot(dx - d, dy) < br) mask = mask or PadButtons.BIT_CIRCLE
                if (hypot(dx, dy - d) < br) mask = mask or PadButtons.BIT_CROSS
                if (hypot(dx + d, dy) < br) mask = mask or PadButtons.BIT_SQUARE
                if (mask == 0) {
                    mask = if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                        if (dx > 0) PadButtons.BIT_CIRCLE else PadButtons.BIT_SQUARE
                    } else {
                        if (dy > 0) PadButtons.BIT_CROSS else PadButtons.BIT_TRIANGLE
                    }
                }
                mask
            }
            ZoneId.L1 -> PadButtons.BIT_L1
            ZoneId.L2 -> PadButtons.BIT_L2
            ZoneId.R1 -> PadButtons.BIT_R1
            ZoneId.R2 -> PadButtons.BIT_R2
            ZoneId.SELECT -> PadButtons.BIT_SELECT
            ZoneId.START -> PadButtons.BIT_START
            else -> 0
        }
    }

    private fun updateStick(zone: ZoneId, x: Float, y: Float) {
        val c = zoneCenterPx(zone)
        val r = zoneRadiusPx(zone) * 0.65f
        val dx = ((x - c.x) / max(r, 1f)).coerceIn(-1f, 1f)
        val dy = ((y - c.y) / max(r, 1f)).coerceIn(-1f, 1f)
        val mag = hypot(dx, dy)
        val (nx, ny) = if (mag < 0.12f) 0f to 0f else if (mag > 1f) (dx / mag) to (dy / mag) else dx to dy
        if (zone == ZoneId.LEFT_STICK) {
            leftStickX = nx; leftStickY = ny
        } else {
            rightStickX = nx; rightStickY = ny
        }
    }

    private fun recomputeAndEmit() {
        var newMask = 0
        for ((_, bit) in activePointerZones.values) {
            newMask = newMask or bit
        }
        if (newMask != currentMask) {
            currentMask = newMask
            onButtonsChanged?.invoke(currentMask)
        }
        onAnalogChanged?.invoke(leftStickX, leftStickY, rightStickX, rightStickY)
        invalidate()
    }

    private fun pulseHaptic() {
        if (!vibrationEnabled) return
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { vibrator?.vibrate(VibrationEffect.createOneShot(14L, 50)) }
        }
    }

    private data class Quad(val dx: Float, val dy: Float, val bit: Int, val symbol: String)
}
