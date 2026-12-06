package com.zeekr.sentrycam

import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONObject

/**
 * What the phone plays, straight from the phone's Orbit app over a Bluetooth serial link (no relay, no network): the car connects to the
 * paired phone, which sends its players (title, artist, cover, which one is current) once a second and takes a "switch player" command.
 * Orbit's "Share now playing with the car" must be on. Without Orbit nothing connects and the media bar stays as it was.
 */
object PhoneLink {
    class App(val pkg: String, val name: String, val title: String, val artist: String, val playing: Boolean)
    class Info(val cur: String, val apps: List<App>, val pos: Long, val dur: Long)

    private val UUID = java.util.UUID.fromString("5a43414d-4d45-4449-4100-0000000a0001")   // same as Orbit's CarLink
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var run = false
    @Volatile private var sock: BluetoothSocket? = null

    /** The newest state, or null while not connected; and the cover (null = none). Both are set on the main thread. */
    @Volatile var info: Info? = null; private set
    @Volatile var art: Bitmap? = null; private set
    var onChange: (() -> Unit)? = null

    fun start(ctx: Context) {
        if (run) return
        run = true
        val app = ctx.applicationContext
        Thread {
            while (run) {
                try {
                    val ad = app.getSystemService(BluetoothManager::class.java)?.adapter
                    if (ad != null && ad.isEnabled) for (d in ad.bondedDevices.orEmpty()) {
                        if (!run) break
                        val s = try { d.createRfcommSocketToServiceRecord(UUID).also { it.connect() } } catch (_: Throwable) { continue }
                        sock = s
                        Logger.log(app, "phonelink: connected")
                        read(s)
                        sock = null
                        main.post { info = null; art = null; onChange?.invoke() }
                        Logger.log(app, "phonelink: dropped")
                    }
                } catch (_: Throwable) {}
                if (run) try { Thread.sleep(6000) } catch (_: InterruptedException) { return@Thread }
            }
        }.also { it.isDaemon = true; it.start() }
    }

    fun stop() {
        run = false
        try { sock?.close() } catch (_: Throwable) {}
        sock = null
        main.post { info = null; art = null }
    }

    private fun read(s: BluetoothSocket) {
        try {
            val rd = s.inputStream.bufferedReader()
            while (run) {
                val line = rd.readLine() ?: break
                val j = JSONObject(line)
                val arr = j.optJSONArray("apps")
                val apps = (0 until (arr?.length() ?: 0)).map { i -> arr!!.getJSONObject(i).let { App(it.optString("p"), it.optString("n"), it.optString("t"), it.optString("a"), it.optInt("on") == 1) } }
                val inf = Info(j.optString("cur"), apps, j.optLong("pos"), j.optLong("dur"))
                val a = if (j.has("art")) j.optString("art").let { if (it.isEmpty()) null else try { val b = Base64.decode(it, Base64.NO_WRAP); BitmapFactory.decodeByteArray(b, 0, b.size) } catch (_: Throwable) { null } } else null
                main.post { info = inf; if (j.has("art")) art = a; onChange?.invoke() }
            }
        } catch (_: Throwable) {}
        try { s.close() } catch (_: Throwable) {}
    }

    /** Asks the phone to switch to (and play) that player. */
    fun pick(pkg: String) {
        val s = sock ?: return
        Thread { try { s.outputStream.write((JSONObject().put("c", "pick").put("p", pkg).toString() + "\n").toByteArray()); s.outputStream.flush() } catch (_: Throwable) {} }.start()
    }
}
