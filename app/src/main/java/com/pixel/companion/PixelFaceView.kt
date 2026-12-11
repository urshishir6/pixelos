package com.pixel.companion

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Pixel's face, drawn entirely with Canvas paths (no bitmaps, no video). Each frame the live [Face] eases
 * toward the target for the current emotion; blinking, gaze wandering, floating and breathing are layered on top.
 * Frame rate drops automatically when asleep or in battery-saver mode.
 */
class PixelFaceView(ctx: Context) : View(ctx) {
    enum class Region { HEAD, EYES, MOUTH, OTHER }
    interface Listener { fun onFaceTouch(region: Region); fun onTwoFingerHold() }

    var state: FaceState? = null
    var palette: Palette = Themes.resolve("dark")
    var intensity = 1f
    var batterySaver = false
    var listener: Listener? = null

    private val cur = Face()
    private var tgt: Face = Faces.of(Emotion.NEUTRAL)
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var lastT = 0L

    private var gX = 0f; private var gY = 0f
    private var wanderX = 0f; private var wanderY = 0f; private var nextWander = 0L
    private var touching = false; private var touchX = 0f; private var touchY = 0f; private var touchUntil = 0L
    private var blinkStart = -1000L; private var nextBlink = 0L
    private var asleepNow = false; private var talkingNow = false

    // geometry from last draw (used for hit-testing)
    private var fcx = 0f; private var fcy = 0f; private var gew = 1f; private var geh = 1f

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER }
    private val eyePath = Path(); private val cut = Path(); private val mouth = Path(); private val star = Path()
    private val rect = RectF()

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            step(); invalidate()
            handler.postDelayed(this, interval())
        }
    }

    private fun interval(): Long = when {
        asleepNow -> 110L
        batterySaver -> 66L
        else -> 33L
    }

    fun start() { if (running) return; running = true; lastT = SystemClock.uptimeMillis(); handler.post(tick) }
    fun stop() { running = false; handler.removeCallbacks(tick) }
    override fun onDetachedFromWindow() { stop(); super.onDetachedFromWindow() }

    // ------------------------------------------------------------------ animation state
    private fun step() {
        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastT) / 1000f).coerceIn(0.001f, 0.25f); lastT = now
        val st = state
        asleepNow = st?.asleep == true
        talkingNow = st?.talking == true
        val emo = st?.emotion ?: Emotion.NEUTRAL
        tgt = if (asleepNow) Faces.sleeping else Faces.of(emo)
        cur.lerpTo(tgt, 1f - exp(-dt * 9f), tgt.color)

        if (touching && now > touchUntil) touching = false
        if (now > nextWander) {
            wanderX = (Math.random().toFloat() - 0.5f) * 1.3f
            wanderY = (Math.random().toFloat() - 0.5f) * 0.6f
            nextWander = now + (1800 + Math.random() * 3600).toLong()
        }
        val tx = if (touching) touchX else if (asleepNow) 0f else wanderX * intensity
        val ty = if (touching) touchY else if (asleepNow) 0f else wanderY * intensity
        val k = 1f - exp(-dt * 7f)
        gX += (tx - gX) * k; gY += (ty - gY) * k

        if (!asleepNow && now >= nextBlink) {
            blinkStart = now
            nextBlink = now + if (Math.random() < 0.15) 380L else (2400 + Math.random() * 4200).toLong()
        }
    }

    private fun blinkAmount(now: Long): Float {
        val p = (now - blinkStart) / 150f
        return if (p in 0f..1f) 1f - abs(2f * p - 1f) else 0f
    }

    // ------------------------------------------------------------------ drawing
    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        c.drawColor(palette.bg)
        val f = cur
        val ew = min(w * 0.17f, h * 0.27f); val eh = ew * 1.28f
        val now = SystemClock.uptimeMillis()
        val col = palette.tint(f.color)
        val inten = intensity
        val floatY = (sin(now * 0.0017) * h * 0.012 * inten).toFloat()
        val breathe = 1f + (sin(now * 0.0022) * 0.012 * inten).toFloat()
        val bounce = abs(sin(now * 0.009)).toFloat() * h * 0.03f * f.bounce * inten
        val tremble = sin(now * 0.085).toFloat() * ew * 0.035f * f.tremble
        fcx = w / 2f; fcy = h * 0.44f; gew = ew; geh = eh
        val blink = blinkAmount(now)

        c.save()
        c.translate(fcx + tremble, fcy + floatY - bounce)
        c.scale(breathe, breathe)

        if (f.ring > 0.02f) drawRing(c, ew, eh, col, f.ring, state?.level ?: 0f, now)
        drawEye(c, true, ew, eh, col, blink)
        drawEye(c, false, ew, eh, col, blink)
        drawMouth(c, ew, eh, col, now)
        drawExtras(c, ew, eh, col, now)
        c.restore()
    }

    private fun alpha(color: Int, a: Float) = (color and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255).toInt() shl 24)

    private fun drawRing(c: Canvas, ew: Float, eh: Float, col: Int, amt: Float, level: Float, now: Long) {
        val r = eh * 1.35f + level * ew * 0.35f
        line.strokeWidth = ew * 0.05f
        line.color = alpha(palette.accent, 0.55f * amt); c.drawCircle(0f, eh * 0.15f, r, line)
        val pulse = ((now % 1400) / 1400f)
        line.color = alpha(col, (1f - pulse) * 0.35f * amt); c.drawCircle(0f, eh * 0.15f, r + pulse * ew * 0.6f, line)
    }

    private fun drawEye(c: Canvas, left: Boolean, ew: Float, eh: Float, col: Int, blink: Float) {
        val f = cur
        val sc = if (left) f.scaleL else f.scaleR
        val wE = ew * f.eyeW * sc
        val hFull = eh * f.eyeH * sc
        val close = max(blink, if (left) 0f else f.winkR)
        val hE = max(hFull * (1f - 0.92f * close), ew * 0.11f)
        val ex = (if (left) -1f else 1f) * ew * 1.15f + (gX + f.gx) * ew * 0.3f
        val ey = (gY + f.gy) * eh * 0.16f
        rect.set(ex - wE / 2, ey - hE / 2, ex + wE / 2, ey + hE / 2)
        val rad = min(wE * 0.45f, hE / 2f)
        eyePath.reset(); eyePath.addRoundRect(rect, rad, rad, Path.Direction.CW)

        // lids: a polygon removed from the top of the eye, slanted by emotion (inner side = toward the nose)
        if (f.lidTop > 0.004f || abs(f.slant) > 0.004f) {
            val inner = (f.lidTop + f.slant).coerceIn(0f, 1f) * hE
            val outer = (f.lidTop - f.slant).coerceIn(0f, 1f) * hE
            val xi = if (left) rect.right else rect.left
            val xo = if (left) rect.left else rect.right
            val pad = ew * 0.3f
            val padI = if (left) pad else -pad
            cut.reset()
            cut.moveTo(xo - padI, rect.top - pad); cut.lineTo(xi + padI, rect.top - pad)
            cut.lineTo(xi + padI, rect.top + inner); cut.lineTo(xo - padI, rect.top + outer); cut.close()
            eyePath.op(cut, Path.Op.DIFFERENCE)
        }
        // happy "^ ^" eyes: a circle bites into the bottom of the eye
        if (f.cheek > 0.02f) {
            val r = wE * 0.62f
            cut.reset(); cut.addCircle(ex, rect.bottom + r * (1f - 0.7f * f.cheek), r, Path.Direction.CW)
            eyePath.op(cut, Path.Op.DIFFERENCE)
        }

        // soft glow = three translucent strokes following the final eye outline
        glow.color = alpha(col, 0.10f); glow.strokeWidth = ew * 0.30f; c.drawPath(eyePath, glow)
        glow.color = alpha(col, 0.16f); glow.strokeWidth = ew * 0.17f; c.drawPath(eyePath, glow)
        glow.color = alpha(col, 0.28f); glow.strokeWidth = ew * 0.07f; c.drawPath(eyePath, glow)
        fill.color = col; c.drawPath(eyePath, fill)

        // glint
        if (close < 0.5f) {
            c.save(); c.clipPath(eyePath)
            fill.color = alpha(0xFFFFFFFF.toInt(), 0.75f)
            val gx = rect.left + wE * 0.2f + gX * wE * 0.05f; val gy = rect.top + hE * 0.14f + gY * hE * 0.03f
            c.drawRoundRect(gx, gy, gx + wE * 0.24f, gy + hE * 0.13f, wE * 0.06f, wE * 0.06f, fill)
            c.drawCircle(gx + wE * 0.34f, gy + hE * 0.19f, wE * 0.035f, fill)
            c.restore()
        }
    }

    private fun drawMouth(c: Canvas, ew: Float, eh: Float, col: Int, now: Long) {
        val f = cur
        var open = f.mouthOpen
        if (talkingNow) {
            val a = abs(sin(now * 0.014)) * (0.55 + 0.45 * sin(now * 0.0053))
            open = max(open, (0.12 + 0.55 * a).toFloat())
        }
        val y = eh * 0.5f + ew * 0.62f + (gY * ew * 0.05f)
        val hw = ew * (0.15f + f.mouthW * 1.0f)
        val k = f.mouthCurve * ew * 0.28f
        val cornerY = y - k * 0.5f
        mouth.reset()
        if (open < 0.04f) {
            mouth.moveTo(-hw, cornerY); mouth.quadTo(0f, y + k * 0.9f, hw, cornerY)
            line.color = col; line.strokeWidth = ew * 0.075f; c.drawPath(mouth, line)
        } else {
            val depth = open * ew * 0.75f
            mouth.moveTo(-hw, cornerY)
            mouth.quadTo(0f, cornerY + k * 0.3f, hw, cornerY)
            mouth.quadTo(0f, cornerY + depth * 2f + max(k, 0f), -hw, cornerY)
            mouth.close()
            fill.color = alpha(col, 0.92f); c.drawPath(mouth, fill)
            // tongue
            if (open > 0.3f && hw > ew * 0.4f) {
                fill.color = alpha(0xFFFF7FB0.toInt(), 0.8f)
                c.drawOval(-hw * 0.4f, cornerY + depth * 0.75f, hw * 0.4f, cornerY + depth * 1.1f, fill)
            }
        }
    }

    private fun drawStar(c: Canvas, x: Float, y: Float, r: Float) {
        star.reset()
        star.moveTo(x, y - r); star.quadTo(x, y, x + r, y); star.quadTo(x, y, x, y + r)
        star.quadTo(x, y, x - r, y); star.quadTo(x, y, x, y - r); star.close()
        c.drawPath(star, fill)
    }

    private fun drawExtras(c: Canvas, ew: Float, eh: Float, col: Int, now: Long) {
        val f = cur
        if (f.blush > 0.02f) {
            fill.color = alpha(0xFFFF6FA8.toInt(), 0.36f * f.blush)
            for (s in intArrayOf(-1, 1)) c.drawOval(s * ew * 1.15f - ew * 0.38f, eh * 0.46f, s * ew * 1.15f + ew * 0.38f, eh * 0.46f + ew * 0.24f, fill)
        }
        if (f.tear > 0.02f) {
            val p = (now % 1900) / 1900f
            fill.color = alpha(0xFF8FD8FF.toInt(), 0.9f * f.tear * (1f - p * 0.6f))
            val tx = -ew * 1.15f - ew * 0.25f; val ty = eh * 0.45f + p * ew * 1.2f
            c.drawCircle(tx, ty, ew * 0.075f, fill)
        }
        if (f.sparkle > 0.02f) {
            fill.color = alpha(0xFFFFF2A8.toInt(), f.sparkle)
            val s = 0.6f + 0.4f * sin(now * 0.008).toFloat()
            drawStar(c, -ew * 2.15f, -eh * 0.55f, ew * 0.2f * s)
            drawStar(c, ew * 2.2f, -eh * 0.3f, ew * 0.16f * (1.2f - s * 0.5f))
            drawStar(c, ew * 1.9f, eh * 0.45f, ew * 0.12f * s)
            drawStar(c, -ew * 2.0f, eh * 0.35f, ew * 0.13f * (1.2f - s * 0.5f))
        }
        if (f.zzz > 0.02f) {
            text.color = alpha(palette.accent, 0.9f * f.zzz)
            for (i in 0..2) {
                val p = ((now / 2200f) + i / 3f) % 1f
                text.textSize = ew * (0.22f + 0.1f * i)
                text.alpha = (sin(p * PI).toFloat() * 255 * f.zzz).toInt().coerceIn(0, 255)
                c.drawText("z", ew * 1.9f + p * ew * 0.5f, -eh * 0.25f - p * eh * 0.9f, text)
            }
        }
        if (f.sweat > 0.02f) {
            fill.color = alpha(0xFF8FD8FF.toInt(), 0.9f * f.sweat)
            val wob = sin(now * 0.004).toFloat() * ew * 0.03f
            c.drawCircle(-ew * 2.1f + wob, -eh * 0.35f, ew * 0.08f, fill)
            c.drawCircle(-ew * 2.1f + wob, -eh * 0.35f - ew * 0.14f, ew * 0.04f, fill)
        }
        if (f.qmark > 0.02f) {
            text.color = alpha(col, f.qmark); text.alpha = (f.qmark * 255).toInt(); text.textSize = ew * 0.95f
            c.save(); c.rotate(sin(now * 0.004).toFloat() * 8f, ew * 2f, -eh * 0.55f)
            c.drawText("?", ew * 2f, -eh * 0.45f, text); c.restore()
        }
        if (f.vein > 0.02f) {
            line.color = alpha(0xFFFF4D5E.toInt(), f.vein); line.strokeWidth = ew * 0.05f
            val p = 1f + 0.12f * sin(now * 0.02).toFloat()
            val x = ew * 2.0f; val y = -eh * 0.62f; val r = ew * 0.16f * p
            c.drawLine(x - r, y - r * 0.3f, x + r * 0.2f, y - r * 0.3f, line); c.drawLine(x - r * 0.3f, y - r, x - r * 0.3f, y + r * 0.2f, line)
            c.drawLine(x + r * 0.3f, y + r * 0.3f, x + r, y + r * 0.3f, line); c.drawLine(x + r * 0.3f, y + r * 0.3f, x + r * 0.3f, y + r, line)
        }
        if (f.dots > 0.02f) {
            for (i in 0..2) {
                val on = ((now / 380) % 4).toInt() > i
                fill.color = alpha(col, f.dots * (if (on) 1f else 0.25f))
                c.drawCircle(ew * 1.7f + i * ew * 0.3f, -eh * 0.72f, ew * 0.07f, fill)
            }
        }
    }

    // ------------------------------------------------------------------ touch
    private val twoFinger = Runnable { listener?.onTwoFingerHold() }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                touching = true; touchUntil = SystemClock.uptimeMillis() + 1500
                touchX = ((e.x - fcx) / (width * 0.3f)).coerceIn(-1f, 1f)
                touchY = ((e.y - fcy) / (height * 0.3f)).coerceIn(-1f, 1f)
                if (e.actionMasked == MotionEvent.ACTION_DOWN) listener?.onFaceTouch(regionAt(e.x, e.y))
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2) handler.postDelayed(twoFinger, 800)
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> handler.removeCallbacks(twoFinger)
        }
        return true
    }

    private fun regionAt(x: Float, y: Float): Region {
        val dx = abs(x - fcx); val dy = y - fcy
        return when {
            dy < -geh * 0.62f && dx < gew * 2.6f -> Region.HEAD
            dy in (-geh * 0.62f)..(geh * 0.55f) && dx < gew * 1.9f -> Region.EYES
            dy > geh * 0.55f && dy < geh * 0.55f + gew * 1.4f && dx < gew * 1.5f -> Region.MOUTH
            else -> Region.OTHER
        }
    }
}
