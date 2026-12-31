package com.zeekr.sentrycam.sound;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;

/** Z_Cam: key-fob style double chirp on the outside speaker when the car locks, so you can walk away sure it is locked. */
public final class LockSound {
    private static final float EDGE_SEC = 0.006f;
    // note = {startHz, endHz, seconds, gapSeconds, decay (1 = fades out), timbre (0 sine, 1 horn)}
    private static float[][] notes(String style) {
        switch (style) {
            case "single": return new float[][]{{2700, 2700, 0.14f, 0f, 0, 0}};
            case "triple": return new float[][]{{2600, 2600, 0.08f, 0.07f, 0, 0}, {2600, 2600, 0.08f, 0.07f, 0, 0}, {2600, 2600, 0.08f, 0f, 0, 0}};
            case "fob": return new float[][]{{1800, 1800, 0.10f, 0.07f, 0, 0}, {2800, 2800, 0.12f, 0f, 0, 0}};
            case "chime": return new float[][]{{1047, 1047, 0.22f, 0.02f, 1, 0}, {1568, 1568, 0.22f, 0.02f, 1, 0}, {2093, 2093, 0.40f, 0f, 1, 0}};
            case "horn": return new float[][]{{420, 420, 0.12f, 0.10f, 0, 1}, {420, 420, 0.12f, 0f, 0, 1}};
            case "u_down": return new float[][]{{2800, 2800, 0.10f, 0.07f, 0, 0}, {1800, 1800, 0.14f, 0f, 0, 0}};
            case "u_rise3": return new float[][]{{1800, 1800, 0.07f, 0.05f, 0, 0}, {2300, 2300, 0.07f, 0.05f, 0, 0}, {2900, 2900, 0.12f, 0f, 0, 0}};
            case "u_bell": return new float[][]{{1760, 1760, 0.45f, 0.05f, 1, 0}, {2349, 2349, 0.70f, 0f, 1, 0}};
            case "u_sweepdown": return new float[][]{{3500, 1500, 0.30f, 0f, 0, 0}};
            case "u_horn": return new float[][]{{520, 520, 0.40f, 0f, 0, 1}};
            case "u_greet": return new float[][]{{2000, 2000, 0.18f, 0.06f, 0, 0}, {2000, 2000, 0.07f, 0.06f, 0, 0}, {2600, 2600, 0.28f, 0f, 0, 0}};
            case "sweep": return new float[][]{{1500, 3500, 0.25f, 0f, 0, 0}};
            default: return new float[][]{{2400, 2400, 0.09f, 0.07f, 0, 0}, {3000, 3000, 0.09f, 0f, 0, 0}};
        }
    }

    private static volatile boolean busy;

    private LockSound() {
    }

    public static void play(Context context) {
        playStyle(context, null);
    }

    /** Plays the chosen charging sound (ChargeSynth key in pref "chargeSndStyle"). */
    public static void playCharge(Context context) {
        String k = context.getSharedPreferences("cfg", Context.MODE_PRIVATE).getString("chargeSndStyle", "glass");
        playStyle(context, "ch_" + k);
    }

    /** Plays a given style key (the unlock sounds, "u_..."); null = the chosen lock style. */
    public static void playStyle(Context context, String style) {
        if (busy) {
            return;
        }
        busy = true;
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                render(app, style);
            } catch (Throwable e) {
                Shim.log("locksound: " + e.getClass().getSimpleName() + " " + e.getMessage());
            } finally {
                busy = false;
            }
        }, "locksound").start();
    }

    /** Reads a 16-bit stereo 44.1 kHz WAV asset into interleaved floats at the output rate, plus a short silent tail. */
    private static float[] loadWav(Context app, String asset, int rate, float gain) {
        try (java.io.InputStream in = app.getAssets().open(asset)) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int r;
            while ((r = in.read(b)) > 0) bo.write(b, 0, r);
            byte[] d = bo.toByteArray();
            int n = (d.length - 44) / 4;
            int outN = (int) ((long) n * rate / 44100) + rate / 10;
            float[] o = new float[2 * outN];
            for (int i = 0; i < outN - rate / 10; i++) {
                double src = (double) i * 44100 / rate;
                int i0 = Math.min((int) src, n - 1), i1 = Math.min(i0 + 1, n - 1);
                float f = (float) (src - i0);
                for (int ch = 0; ch < 2; ch++) {
                    float a = (short) ((d[44 + 4 * i0 + 2 * ch] & 0xff) | (d[45 + 4 * i0 + 2 * ch] << 8)) / 32768f;
                    float c = (short) ((d[44 + 4 * i1 + 2 * ch] & 0xff) | (d[45 + 4 * i1 + 2 * ch] << 8)) / 32768f;
                    o[2 * i + ch] = Math.max(-0.95f, Math.min(0.95f, (a + (c - a) * f) * gain));
                }
            }
            return o;
        } catch (java.io.IOException e) {
            return new float[2 * (rate / 10)];
        }
    }

    private static void render(Context app, String style) {
        Shim.app = app;
        for (int i = 0; i < 40 && WelcomeSound.isPlaying(); i++) {   // a welcome engine winds down on lock; chirp after it
            try { Thread.sleep(100); } catch (InterruptedException e) { return; }
        }
        AppConfig c = new AppConfig(app);
        SharedPreferences p = app.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        int usage = "0".equals(p.getString("engExt", "1")) ? AudioAttributes.USAGE_MEDIA : AudioAttributes.USAGE_ASSISTANCE_SONIFICATION;
        float amp = Math.min(0.9f, 0.15f * EngineVoice.dbToLin(DriveSoundRules.exteriorDb(c.getDriveSoundExteriorVolume()) * 0.5f));
        SoundOutput out = SoundOutput.open(app, CarSpeakers.exteriorAddress(c.getDriveSoundExteriorRoute()), 60, usage, true);
        try {
            int rate = SoundOutput.RATE;
            String st = style != null ? style : p.getString("lockStyle", "chirp");
            float[][] ns = st.startsWith("ev_") || st.startsWith("ch_") ? new float[0][] : notes(st);
            int edge = Math.round(EDGE_SEC * rate);
            int total = rate / 10;
            for (float[] n : ns) total += Math.round((n[2] + n[3]) * rate);
            float[] lr = new float[2 * total];
            if (st.startsWith("ev_")) {
                lr = loadWav(app, "ev/" + st.substring(3) + ".wav", rate, amp / 0.15f);
                total = lr.length / 2;
            } else if (st.startsWith("ch_")) {   // charging sounds: synthesised, scaled like the ev_ clips
                float[] m = ChargeSynth.render(st.substring(3), rate);
                float g = Math.min(0.95f, amp / 0.15f * 0.6f);
                total = m.length + rate / 10;
                lr = new float[2 * total];
                for (int i = 0; i < m.length; i++) { lr[2 * i] = m[i] * g; lr[2 * i + 1] = m[i] * g; }
            }
            int pos = 0;
            for (float[] n : ns) {
                int len = Math.round(n[2] * rate);
                double ph = 0;
                for (int i = 0; i < len; i++, pos++) {
                    float k = (float) i / len;
                    ph += 2.0 * Math.PI * (n[0] + (n[1] - n[0]) * k) / rate;
                    float env = Math.min(1f, (float) Math.min(i, len - 1 - i) / edge);
                    if (n[4] > 0) env *= (float) Math.exp(-4.0 * k);
                    float w = (float) Math.sin(ph);
                    if (n[5] > 0) w = 0.6f * w + 0.3f * (float) Math.sin(2 * ph) + 0.25f * (float) Math.sin(3 * ph);   // horn: harmonics
                    float s = amp * env * w;
                    lr[2 * pos] = s;
                    lr[2 * pos + 1] = s;
                }
                pos += Math.round(n[3] * rate);
            }
            final int block = 256;
            float[] buf = new float[2 * block];
            for (int f = 0; f < total; f += block) {
                int n = Math.min(block, total - f);
                java.util.Arrays.fill(buf, 0f);
                System.arraycopy(lr, 2 * f, buf, 0, 2 * n);
                if (!out.write(buf, block)) {
                    break;
                }
            }
            java.util.Arrays.fill(buf, 0f);
            for (int i = 0; i < 40; i++) {
                if (!out.write(buf, block)) {
                    break;
                }
            }
        } finally {
            out.close();
        }
    }
}
