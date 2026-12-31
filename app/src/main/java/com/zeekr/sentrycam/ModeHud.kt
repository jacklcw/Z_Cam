package com.zeekr.sentrycam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RadialGradient
import android.graphics.Shader
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Short futuristic click for a drive mode switch (a rising chirp, then a ring-modulated blip), through the cabin speakers. */
object ModeClick {
    @Volatile var lastAt = 0L
    private var track: AudioTrack? = null
    @Synchronized fun play() {
        lastAt = System.currentTimeMillis()
        try {
            val t = track ?: run {
                val rate = 44_100
                val a = rate * 38 / 1000; val gap = rate * 12 / 1000; val b = rate * 45 / 1000
                val pcm = ShortArray(a + gap + b)
                var ph = 0.0
                for (i in 0 until a) {
                    val u = i / a.toDouble(); ph += 2 * Math.PI * (1200 + 3000 * u * u) / rate
                    pcm[i] = (Math.sin(ph) * Math.exp(-u * 3.0) * 11000).toInt().toShort()
                }
                for (i in 0 until b) {
                    val u = i / b.toDouble(); val tt = i / rate.toDouble()
                    val v = Math.sin(2 * Math.PI * 5600 * tt) * (0.6 + 0.4 * Math.sin(2 * Math.PI * 140 * tt)) * Math.exp(-u * 5.0)
                    pcm[a + gap + i] = (v * 9000).toInt().toShort()
                }
                AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build().also { it.write(pcm, 0, pcm.size); track = it }
            }
            t.stop(); t.reloadStaticData(); t.play()
        } catch (_: Throwable) {}
    }
}

/**
 * Drive mode name on the HUD: fades in, holds, fades out whenever the car's drive mode changes (switch "mmOn"); [anim] plays the switch effect (switch "mmAnim").
 * Prefs: mmX/mmY (centre, % of the HUD), mmSize (% of the HUD height). Same HUD display pick as [SpeedLimitHud].
 */
object ModeHud {
    private const val HUD_W = 1440; private const val HUD_H = 480
    private const val HUD_FALLBACK_ID = 3
    private const val CLUSTER_W = 2560; private const val CLUSTER_H = 536
    private const val FADE_IN = 300L; private const val HOLD = 1800L; private const val FADE_OUT = 700L
    private val main = Handler(Looper.getMainLooper())
    private var view: View? = null
    private var animView: View? = null
    private val kill = Runnable { removeView() }
    private val killAnim = Runnable { removeAnim() }

    fun show(ctx: Context, name: String, color: Int) {
        val app = ctx.applicationContext
        main.post {
            try { showNow(app, name, color) } catch (e: Throwable) { Logger.log(app, "modehud: ${e.javaClass.simpleName} ${e.message ?: ""}") }
        }
    }

    /** The driver display's drive mode switch effect, along the bottom of the HUD (switch "mmAnim"): [mode] picks the effect, [color] tints it. */
    fun anim(ctx: Context, mode: Int, color: Int) {
        val app = ctx.applicationContext
        main.post {
            try { animNow(app, mode, color) } catch (e: Throwable) { Logger.log(app, "modeanim: ${e.javaClass.simpleName} ${e.message ?: ""}") }
        }
    }

    private fun size(d: Display) = Point().also { d.getRealSize(it) }

    private fun hudDisplay(ctx: Context): Display? {
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val on = dm.displays.filter { it.state == Display.STATE_ON && it.displayId != Display.DEFAULT_DISPLAY }
        return on.firstOrNull { size(it).let { s -> s.x == HUD_W && s.y == HUD_H } }
            ?: on.firstOrNull { it.displayId == HUD_FALLBACK_ID && size(it).let { s -> !(s.x == CLUSTER_W && s.y == CLUSTER_H) } }
    }

    /** Adds [make]'s view to the HUD as a click-through w x h window at (x, y); falls back to a plain app overlay if the chosen window type is refused. */
    private fun add(ctx: Context, hud: Display, x: Int, y: Int, w: Int, h: Int, make: (Context) -> View): View {
        val p = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val dctx = ctx.createDisplayContext(hud)
        val ovl = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        fun lp(type: Int) = WindowManager.LayoutParams(w, h, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            this.x = x; this.y = y
        }
        val type = BlindSpotHud.WIN_TYPES[BlindSpotHud.winTypeIndex(p)]
        var wctx = try { dctx.createWindowContext(type, null) } catch (_: Throwable) { try { dctx.createWindowContext(ovl, null) } catch (_: Throwable) { dctx } }
        var v = make(wctx)
        try { wctx.getSystemService(WindowManager::class.java).addView(v, lp(type)) }
        catch (_: Throwable) {
            wctx = try { dctx.createWindowContext(ovl, null) } catch (_: Throwable) { dctx }
            v = make(wctx)
            wctx.getSystemService(WindowManager::class.java).addView(v, lp(ovl))
        }
        return v
    }

    private fun showNow(ctx: Context, name: String, color: Int) {
        if (Build.VERSION.SDK_INT < 30 || !Settings.canDrawOverlays(ctx)) return
        val p = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val hud = hudDisplay(ctx) ?: return
        removeView()
        val sz = size(hud)
        val h = (sz.y * p.getInt("mmSize", 16).coerceIn(8, 60) / 100).coerceAtLeast(16)
        val w = (h * 6.5f).toInt()
        val v = add(ctx, hud, (sz.x * p.getInt("mmX", 36) / 100f - w / 2f).toInt(), (sz.y * p.getInt("mmY", 55) / 100f - h / 2f).toInt(), w, h) { ModeView(it, name, color) }
        view = v
        v.alpha = 0f
        v.animate().alpha(1f).setDuration(FADE_IN).withEndAction {
            v.animate().alpha(0f).setStartDelay(HOLD).setDuration(FADE_OUT).start()
        }.start()
        main.removeCallbacks(kill); main.postDelayed(kill, FADE_IN + HOLD + FADE_OUT + 200)
    }

    private fun animNow(ctx: Context, mode: Int, color: Int) {
        if (Build.VERSION.SDK_INT < 30 || !Settings.canDrawOverlays(ctx)) return
        val hud = hudDisplay(ctx) ?: return
        removeAnim()
        // a band across the part of the HUD the windshield shows (x 111-1329 of 1440, see RevBar), at the rev bar's height so it stays clear of boxes above it (e.g. the radar)
        val sz = size(hud); val kx = sz.x / HUD_W.toFloat()
        val (y, h) = revBand(ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE), sz)
        animView = add(ctx, hud, (111 * kx).toInt(), y, ((1329 - 111) * kx).toInt(), h) { ModeAnimView(it, mode, color) }
        main.removeCallbacks(killAnim); main.postDelayed(killAnim, ModeAnimView.DURATION + 200)
    }

    /** The rev bar's top and thickness on the HUD in px (same maths as [RevBar]); with the bar off, vertical or on the right side: its thickness at the bottom of the visible part (y 341 of 480). */
    private fun revBand(p: android.content.SharedPreferences, sz: Point): Pair<Int, Int> {
        val hh = sz.y; val k = sz.x / HUD_W.toFloat()
        val pos = if (p.getBoolean("revGearOn", false)) 3 else p.getInt("revPos", 0).coerceIn(0, 3)
        val t = (hh * p.getInt("revSize", 14).coerceIn(2, 30) / 100).coerceAtLeast(4)
        val inset = hh * p.getInt("revInset", 8).coerceIn(0, 40) / 100
        if (p.getBoolean("revOn", false)) when {
            pos == 0 -> return inset to t
            pos == 1 -> return (hh - inset - t) to t
            pos == 3 && !p.getBoolean("revVert", false) -> return (hh * p.getInt("revY", 65) / 100f - t / 2f).coerceIn(0f, maxOf(0f, 341f * k - t)).toInt() to t
        }
        return ((341 * sz.y / HUD_H.toFloat()).toInt() - t) to t
    }

    private fun removeView() {
        val v = view ?: return
        view = null
        try { v.animate().cancel() } catch (_: Throwable) {}
        try { v.context.getSystemService(WindowManager::class.java).removeView(v) } catch (_: Throwable) {}
    }

    private fun removeAnim() {
        val v = animView ?: return
        animView = null
        try { v.context.getSystemService(WindowManager::class.java).removeView(v) } catch (_: Throwable) {}
    }
}

/** Mode name in bold capitals with a soft glow in the mode's colour. */
private class ModeView(c: Context, private val text: String, private val col: Int) : View(c) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(cv: Canvas) {
        val t = text.uppercase()
        paint.typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = height * 0.55f
        paint.letterSpacing = 0.12f
        val y = height / 2f - (paint.ascent() + paint.descent()) / 2f
        paint.color = col; paint.setShadowLayer(height * 0.18f, 0f, 0f, col)
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        cv.drawText(t, width / 2f, y, paint)
    }
}

/**
 * The driver display's drive mode switch effect, redrawn for the HUD, about 2.8 s in the mode's colour:
 * Eco = a glow rising from the bottom with leaves drifting up, Comfort = soft waves flowing sideways, Sport = slanted shards flashing outwards.
 */
private class ModeAnimView(c: Context, private val mode: Int, private val col: Int) : View(c) {
    companion object {
        const val DURATION = 2800L
        private const val ECO = 0x22010101; private const val SPORT = 0x22010103
    }
    private val start = SystemClock.uptimeMillis()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val leaf = Path().apply { moveTo(0f, -1f); quadTo(0.9f, 0f, 0f, 1f); quadTo(-0.9f, 0f, 0f, -1f); close() }
    private val taperM = Matrix()
    private var taperSh: Shader? = null
    // leaves / shards: 7 random numbers each (fixed per mode, so a mode always plays the same way)
    private val parts = java.util.Random(mode.toLong()).let { r -> Array(when (mode) { ECO -> 16; SPORT -> 26; else -> 0 }) { FloatArray(7) { r.nextFloat() } } }

    // size of the leaves, waves and shards: as in a band at least 9% of the width tall (about 110 px), so they stay visible in a thin rev-bar-height band
    private val u get() = maxOf(height.toFloat(), width * 0.09f)
    private fun a(alpha: Float) = (col and 0xFFFFFF) or ((alpha.coerceIn(0f, 1f) * 255).toInt() shl 24)
    private fun easeOut(x: Float) = 1f - (1f - x.coerceIn(0f, 1f)).let { it * it }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        glow.shader = RadialGradient(0f, 0f, w * 0.42f, intArrayOf(a(0.9f), a(0.45f), a(0f)), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        taperSh = LinearGradient(-0.5f, 0f, 0.5f, 0f, intArrayOf(a(0f), a(1f), a(1f), a(0f)), floatArrayOf(0f, 0.3f, 0.7f, 1f), Shader.TileMode.CLAMP)
    }

    /** The taper shader (clear ends, solid middle) stretched over [span] of the width, centred. */
    private fun taper(span: Float): Shader? = taperSh?.also { taperM.setScale(width * span.coerceAtLeast(0.01f), 1f); taperM.postTranslate(width / 2f, 0f); it.setLocalMatrix(taperM) }

    override fun onDraw(cv: Canvas) {
        val t = ((SystemClock.uptimeMillis() - start) / DURATION.toFloat()).coerceIn(0f, 1f)
        val env = minOf(1f, t / 0.12f, (1f - t) / 0.25f)
        when (mode) { ECO -> eco(cv, t, env); SPORT -> sport(cv, t, env); else -> comfort(cv, t, env) }
        if (t < 1f) postInvalidateOnAnimation()
    }

    private fun eco(cv: Canvas, t: Float, env: Float) {
        val w = width.toFloat(); val h = height.toFloat(); val r = w * 0.42f
        glow.alpha = (env * 255).toInt()
        cv.save(); cv.translate(w / 2f, h); cv.scale(1f, h * 0.8f * easeOut(t / 0.2f) / r); cv.drawCircle(0f, 0f, r, glow); cv.restore()
        for (p in parts) {
            val u = (t - p[1] * 0.45f) / 0.5f
            if (u <= 0f || u >= 1f) continue
            val s = this.u * (0.06f + 0.05f * p[3])
            val x = w * (0.18f + 0.64f * p[0]) + sin(u * 6.28f * (1f + p[5]) + p[4] * 6.28f) * this.u * 0.18f
            val y = h * 0.95f - u * h * 0.9f
            fill.color = a(sin(PI.toFloat() * u) * env * (0.7f + 0.3f * p[6]))
            cv.save(); cv.translate(x, y); cv.rotate(p[4] * 360f + u * 240f * (p[5] - 0.5f)); cv.scale(s * 0.55f, s)
            cv.drawPath(leaf, fill); cv.restore()
        }
    }

    private fun comfort(cv: Canvas, t: Float, env: Float) {
        val w = width.toFloat(); val h = height.toFloat()
        val spread = 0.3f + 0.6f * easeOut(t / 0.3f)
        line.shader = taper(spread)
        for (k in 0 until 4) {
            val base = h * (0.6f + 0.09f * k); val amp = u * (0.13f - 0.025f * k)
            val lam = w * (0.3f + 0.07f * k); val ph = t * 6.28f * (1.1f + 0.35f * k) * (if (k % 2 == 0) 1f else -1f)
            path.reset()
            var x = 0f
            while (x <= w) {
                val e = sin(PI.toFloat() * ((x - w / 2f) / (w * spread) + 0.5f).coerceIn(0f, 1f))
                val y = base + amp * e * sin(6.28f * x / lam + ph) - h * 0.08f * e
                if (x == 0f) path.moveTo(x, y) else path.lineTo(x, y)
                x += 8f
            }
            val fade = env * (1f - 0.18f * k)
            line.strokeWidth = u * 0.1f; line.alpha = (0.2f * fade * 255).toInt(); cv.drawPath(path, line)
            line.strokeWidth = u * 0.035f; line.alpha = (0.85f * fade * 255).toInt(); cv.drawPath(path, line)
        }
    }

    private fun sport(cv: Canvas, t: Float, env: Float) {
        val w = width.toFloat(); val h = height.toFloat()
        line.shader = taper(0.7f); line.strokeWidth = u * 0.015f; line.alpha = (0.5f * env * 255).toInt()
        cv.drawLine(0f, h * 0.96f, w, h * 0.96f, line)   // a faint floor under the shards
        line.shader = null
        for (p in parts) {
            val u = (t - p[1] * 0.65f) / (0.15f + 0.2f * p[2])
            if (u <= 0f || u >= 1f) continue
            val row = (p[6] * 3).toInt().coerceAtMost(2)   // 0 = nearest: lowest and biggest
            val side = if (p[0] < 0.5f) -1f else 1f
            val off = abs(p[0] - 0.5f) * 2f
            val cx = w / 2f + side * (off * off * w * 0.22f + w * 0.015f) * (1f + 0.35f * u)
            val k = 1f - 0.22f * row
            val bw = w * (0.035f + 0.05f * p[3]) * k; val bh = this.u * (0.07f + 0.05f * p[4]) * k
            val by = h * (0.93f - 0.13f * row); val sk = bh * 1.1f * side
            val flick = if ((t * 40f + p[5] * 7f).toInt() % 5 == 0) 0.45f else 1f
            val al = env * (1f - u * u) * flick
            path.reset(); path.moveTo(cx - bw / 2f, by); path.lineTo(cx + bw / 2f, by); path.lineTo(cx + bw / 2f + sk, by - bh); path.lineTo(cx - bw / 2f + sk, by - bh); path.close()
            line.strokeWidth = this.u * 0.06f; line.color = a(0.25f * al); cv.drawPath(path, line)
            fill.color = a(0.95f * al); cv.drawPath(path, fill)
        }
    }
}
