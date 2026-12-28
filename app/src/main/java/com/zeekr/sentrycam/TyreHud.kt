package com.zeekr.sentrycam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Tyre pressures on the HUD: the car seen from the top with each tyre's pressure next to it (red = the car's own tyre warning).
 * Pressures come live from the car's own TPMS (ECARX adaptapi) when it answers; otherwise from the relay (/cam/vehicle, every 60 s).
 * Warnings (and temperature if the car gives none) still come from the relay.
 * Prefs: tyOn, tyX/tyY (centre, % of the HUD), tySize (% of the HUD height), tyUnit (0 kPa, 1 psi, 2 bar), tyLhd (left-hand drive: swaps the fronts),
 * tyPreviewUntil (settings editor shows sample values). Same HUD display pick as [SpeedLimitHud]. Owned by CamService.
 */
class TyreHud(private val ctx: Context) {
    companion object {
        private const val HUD_W = 1440; private const val HUD_H = 480
        private const val HUD_FALLBACK_ID = 3
        private const val CLUSTER_W = 2560; private const val CLUSTER_H = 536
        const val ASPECT = 1.2f
    }

    private val p = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private var running = false
    @Volatile private var kpa: DoubleArray? = null      // raw-field order: Driver, Passenger, DriverRear, PassengerRear
    @Volatile private var warn = BooleanArray(4)
    @Volatile private var temps = DoubleArray(4) { Double.NaN }   // degC, same order
    @Volatile private var busy = false
    private var fetchAt = 0L
    private var view: TyreView? = null
    private var hudId = -1; private var hudW = 0; private var hudH = 0; private var retryAt = 0L
    private val dm get() = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val tickRun = Runnable { tick() }

    fun start() {
        if (running) return
        running = true
        HudLayer.raisers["tyr"] = { removeView(); tick() }
        main.post(tickRun)
    }

    fun stop() {
        if (!running) return
        running = false
        HudLayer.raisers.remove("tyr")
        main.removeCallbacks(tickRun)
        removeView()
    }

    private fun fetch() {
        val now = System.currentTimeMillis()
        if (busy || now - fetchAt < 60_000) return
        val base = p.getString("url", "").orEmpty().trimEnd('/'); val token = p.getString("token", "")
        if (base.isEmpty() || token.isNullOrEmpty()) return
        busy = true; fetchAt = now
        Thread {
            try {
                val r = Net.get("$base/cam/vehicle", token)
                val a = r?.takeIf { it.optBoolean("ok", false) }?.optJSONArray("tirePressures")
                if (a != null && a.length() >= 4) {
                    val v = DoubleArray(4) { if (a.isNull(it)) Double.NaN else a.optDouble(it, Double.NaN) }
                    if (v.any { !it.isNaN() && it > 0 }) kpa = v
                    val t = r.optJSONArray("tireTemps")
                    temps = DoubleArray(4) { if (t == null || t.isNull(it)) Double.NaN else t.optDouble(it, Double.NaN) }
                    val w = r.optJSONArray("tireWarnings")
                    warn = BooleanArray(4) { w?.optBoolean(it, false) ?: false }
                }
            } catch (_: Throwable) {} finally { busy = false }
        }.start()
    }

    // Live values from the car's own tyre sensors (ECARX adaptapi TPMS class, by reflection); screen order FL, FR, RL, RR.
    @Volatile private var carKpa: DoubleArray? = null
    @Volatile private var carTemps = DoubleArray(4) { Double.NaN }
    @Volatile private var carBusy = false
    private var tpms: Any? = null
    private var tpmsTryAt = 0L
    private var tpmsLogged = false; private var tpmsFailLogged = false

    private fun readCar() {
        if (carBusy) return
        carBusy = true
        Thread {
            try {
                val now = System.currentTimeMillis()
                if (tpms == null && now >= tpmsTryAt) {
                    tpmsTryAt = now + 30_000
                    tpms = try {
                        Class.forName("com.ecarx.xui.adaptapi.tpms.TPMS").getMethod("create", Context::class.java).invoke(null, ctx.applicationContext)
                            ?.also { t -> try { t.javaClass.getMethod("connect").invoke(t) } catch (_: Throwable) {} }
                    } catch (e: Throwable) { if (!tpmsFailLogged) { tpmsFailLogged = true; Logger.log(ctx, "tyrehud: no car TPMS ${(e.cause ?: e).javaClass.simpleName}") }; null }
                }
                val t = tpms ?: return@Thread
                val getState = t.javaClass.methods.firstOrNull { it.name == "getTireState" && it.parameterTypes.size == 1 } ?: return@Thread
                // positions 1 FL, 2 RL, 3 FR, 4 RR (unconfirmed on the Zeekr)
                val pos = intArrayOf(1, 3, 2, 4)
                val k = DoubleArray(4) { Double.NaN }; val tc = DoubleArray(4) { Double.NaN }
                for (i in 0 until 4) {
                    val s = try { getState.invoke(t, pos[i]) } catch (_: Throwable) { null } ?: continue
                    if (!tpmsLogged) {
                        tpmsLogged = true
                        Logger.log(ctx, "tyrehud: car TPMS state ${s.javaClass.name}: " + s.javaClass.methods.filter { it.parameterTypes.isEmpty() && it.declaringClass != Any::class.java }
                            .joinToString(" ") { m -> m.name + "=" + (try { m.invoke(s) } catch (_: Throwable) { "?" }) })
                    }
                    fun num(vararg names: String): Double? = names.firstNotNullOfOrNull { n -> try { (s.javaClass.getMethod(n).invoke(s) as? Number)?.toDouble() } catch (_: Throwable) { null } }
                    num("getPressure")?.takeIf { it > 0.0001 && it < 637.5 }?.let { k[i] = it }
                    num("getTemperature", "getTemp", "getTireTemperature")?.takeIf { it > -40 && it < 150 }?.let { tc[i] = it }
                }
                carKpa = if (k.any { !it.isNaN() }) k else null
                carTemps = tc
            } catch (_: Throwable) {} finally { carBusy = false }
        }.start()
    }

    private fun tick() {
        if (!running) return
        val preview = p.getLong("tyPreviewUntil", 0L) > System.currentTimeMillis()
        val on = p.getBoolean("tyOn", false)
        if (on) { readCar(); fetch() }
        val car = carKpa
        if (car != null && on) {
            // car sensors: pressure live; temperature from the car if it gives one, else the cloud's
            val lhd = p.getBoolean("tyLhd", false); val idx = if (lhd) intArrayOf(1, 0, 2, 3) else intArrayOf(0, 1, 2, 3)
            val ct = carTemps; val cl = temps
            update(car, DoubleArray(4) { if (!ct[it].isNaN()) ct[it] else cl[idx[it]] }, physical = true)
        } else {
            val data = kpa ?: if (preview) doubleArrayOf(250.0, 248.0, 252.0, 251.0) else null
            val tmp = if (kpa == null && preview) doubleArrayOf(24.0, 25.0, 23.0, 24.0) else temps
            update(if (on || preview) data else null, tmp)
        }
        main.postDelayed(tickRun, 1000L)
    }

    private fun findHud(): Display? {
        val on = dm.displays.filter { it.state == Display.STATE_ON && it.displayId != Display.DEFAULT_DISPLAY }
        fun size(d: Display) = Point().also { d.getRealSize(it) }
        return on.firstOrNull { size(it).let { s -> s.x == HUD_W && s.y == HUD_H } }
            ?: on.firstOrNull { it.displayId == HUD_FALLBACK_ID && size(it).let { s -> !(s.x == CLUSTER_W && s.y == CLUSTER_H) } }
    }

    private fun lp(type: Int): WindowManager.LayoutParams {
        val h = (hudH * p.getInt("tySize", 36).coerceIn(20, 100) / 100).coerceAtLeast(16); val w = (h * ASPECT).toInt()
        return WindowManager.LayoutParams(w, h, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = (hudW * p.getInt("tyX", 85) / 100f - w / 2f).toInt(); y = (hudH * p.getInt("tyY", 36) / 100f - h / 2f).toInt()
        }
    }

    /** [physical] = data/tmp already in screen order (car sensors); otherwise cloud raw order. */
    private fun update(data: DoubleArray?, tmp: DoubleArray, physical: Boolean = false) {
        var v = view
        if (data == null) { v?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }; return }
        if (v != null) {
            val d = dm.getDisplay(hudId)
            if (!v.isAttachedToWindow || d == null || d.state != Display.STATE_ON) { removeView(); v = null }
        }
        if (v == null) {
            if (System.currentTimeMillis() < retryAt || Build.VERSION.SDK_INT < 30 || !Settings.canDrawOverlays(ctx)) return
            val hud = findHud() ?: return
            val sz = Point().also { hud.getRealSize(it) }
            hudW = sz.x; hudH = sz.y; hudId = hud.displayId
            val dctx = ctx.createDisplayContext(hud)
            val ovl = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            val type = BlindSpotHud.WIN_TYPES[BlindSpotHud.winTypeIndex(p)]
            var wctx = try { dctx.createWindowContext(type, null) } catch (_: Throwable) { try { dctx.createWindowContext(ovl, null) } catch (_: Throwable) { dctx } }
            var nv = TyreView(wctx)
            try { wctx.getSystemService(WindowManager::class.java).addView(nv, lp(type)) }
            catch (_: Throwable) {
                try {
                    wctx = try { dctx.createWindowContext(ovl, null) } catch (_: Throwable) { dctx }
                    nv = TyreView(wctx)
                    wctx.getSystemService(WindowManager::class.java).addView(nv, lp(ovl))
                } catch (e2: Throwable) {
                    Logger.log(ctx, "tyrehud: addView failed: ${e2.javaClass.simpleName} ${e2.message ?: ""}")
                    retryAt = System.currentTimeMillis() + 10_000
                    return
                }
            }
            view = nv; v = nv
            HudLayer.added(p, "tyr")
        }
        v.visibility = View.VISIBLE
        // screen order FL, FR, RL, RR; raw order is Driver, Passenger, DriverRear, PassengerRear (same mapping as the ZDash tyre view)
        val lhd = p.getBoolean("tyLhd", false)
        val idx = if (lhd) intArrayOf(1, 0, 2, 3) else intArrayOf(0, 1, 2, 3)
        val di = if (physical) intArrayOf(0, 1, 2, 3) else idx
        v.set(DoubleArray(4) { data[di[it]] }, DoubleArray(4) { tmp[di[it]] }, BooleanArray(4) { warn[idx[it]] }, p.getInt("tyUnit", 0))
        val w = v.layoutParams as? WindowManager.LayoutParams ?: return
        val n = lp(w.type)
        if (w.width != n.width || w.height != n.height || w.x != n.x || w.y != n.y) {
            w.width = n.width; w.height = n.height; w.x = n.x; w.y = n.y
            try { v.context.getSystemService(WindowManager::class.java).updateViewLayout(v, w) } catch (_: Throwable) {}
        }
    }

    private fun removeView() {
        val v = view ?: return
        view = null
        try { v.context.getSystemService(WindowManager::class.java).removeView(v) } catch (_: Throwable) {}
    }
}

/** Top view of the car (the ZDash 3D model, pre-rendered, front up), beside each wheel: unit, pressure, tyre temperature; a red dot marks a tyre the car warns about. */
class TyreView(c: Context) : View(c) {
    private var vals = DoubleArray(4) { Double.NaN }; private var temps = DoubleArray(4) { Double.NaN }; private var warn = BooleanArray(4); private var unit = 0
    private val car = android.graphics.BitmapFactory.decodeResource(c.resources, R.drawable.tyre_car_top)
    private val bmp = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = android.graphics.Typeface.DEFAULT_BOLD }
    fun set(v: DoubleArray, t: DoubleArray, w: BooleanArray, u: Int) {
        if (!v.contentEquals(vals) || !t.contentEquals(temps) || !w.contentEquals(warn) || u != unit) { vals = v; temps = t; warn = w; unit = u; invalidate() }
    }
    private fun unitName() = when (unit) { 1 -> "psi"; 2 -> "bar"; else -> "kPa" }
    private fun fmtT(t: Double) = if (t.isNaN() || t < -60 || t > 200) "--°C" else "${Math.round(t)}°C"
    private fun fmt(k: Double) = if (k.isNaN() || k <= 0) "--" else when (unit) { 1 -> String.format(java.util.Locale.US, "%.1f", k * 0.145038); 2 -> String.format(java.util.Locale.US, "%.2f", k / 100); else -> Math.round(k).toString() }
    override fun onDraw(cv: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val iw = h * car.width / car.height; val il = (w - iw) / 2
        cv.drawBitmap(car, null, RectF(il, 0f, il + iw, h), bmp)
        // wheel centres in the rendered image (projected from the model): x 15% / 85%, y 23% / 74%
        val gap = h * 0.03f; val room = il - gap - h * 0.01f
        for (i in 0 until 4) {
            val left = i % 2 == 0; val cy = h * (if (i < 2) 0.23f else 0.74f)
            val col = if (warn[i]) Color.rgb(255, 60, 60) else Color.WHITE
            if (warn[i]) { fill.color = col; cv.drawCircle(il + iw * (if (left) 0.15f else 0.85f), cy, h * 0.035f, fill) }
            txt.textAlign = if (left) Paint.Align.RIGHT else Paint.Align.LEFT
            val x = if (left) il - gap else il + iw + gap
            // unit above, pressure centred on the wheel, temperature below
            fun line(s: String, size: Float, c: Int, y: Float) {
                txt.textSize = size; txt.color = c
                txt.textScaleX = 1f; val m = txt.measureText(s); if (m > room) txt.textScaleX = room / m
                cv.drawText(s, x, y - (txt.ascent() + txt.descent()) / 2, txt)
            }
            line(unitName(), h * 0.065f, if (warn[i]) col else Color.rgb(170, 170, 170), cy - h * 0.1f)
            line(fmt(vals[i]), h * 0.12f, col, cy)
            line(fmtT(temps[i]), h * 0.08f, if (warn[i]) col else Color.rgb(210, 210, 210), cy + h * 0.105f)
        }
    }
}
