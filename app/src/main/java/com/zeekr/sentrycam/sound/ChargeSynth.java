package com.zeekr.sentrycam.sound;

import java.util.Random;

/** Z_Cam: the charging sounds (played when the charge port opens), synthesised offline into a mono buffer peaking at 1. */
public final class ChargeSynth {
    public static final String[] KEYS = {"glass", "sweep", "whoosh", "pad", "holo", "pulse", "crystal", "sonar", "twotone", "chime", "bubbles"};
    public static final String[] NAMES = {"Glass rise", "Digital sweep + chord", "Airy whoosh", "Soft synth swell", "Hologram blips", "Pulse ring", "Crystal notes", "Sonar ping", "Minimal two-tone", "Soft EV chime", "Battery filling"};

    private final int rate;
    private final float[] o;

    private ChargeSynth(int rate) {
        this.rate = rate;
        this.o = new float[(int) (rate * 2.8)];
    }

    public static float[] render(String key, int rate) {
        ChargeSynth s = new ChargeSynth(rate);
        s.play(key);
        float peak = 1e-6f;
        for (float v : s.o) peak = Math.max(peak, Math.abs(v));
        int end = s.o.length;
        while (end > rate / 10 && Math.abs(s.o[end - 1]) < peak * 1e-3f) end--;
        float[] r = new float[end];
        for (int i = 0; i < end; i++) r[i] = s.o[i] / peak;
        return r;
    }

    // ---- building blocks (same shapes as the test page: exponential attack/decay envelope, exp or linear pitch glide) ----

    private static double env(double t, double t0, double peak, double att, double dec) {
        double x = t - t0;
        if (x < 0) return 0;
        if (x < att) return 0.0001 * Math.pow(peak / 0.0001, x / att);
        if (x < att + dec) return peak * Math.pow(0.0001 / peak, (x - att) / dec);
        return 0;
    }

    private static double wave(char type, double ph) {
        double f = ph - Math.floor(ph);
        switch (type) {
            case 't': return f < 0.5 ? 4 * f - 1 : 3 - 4 * f;
            case 'w': return 2 * f - 1;
            case 'q': return f < 0.5 ? 1 : -1;
            default: return Math.sin(2 * Math.PI * f);
        }
    }

    /** Adds one oscillator note into dst. f1 <= 0 = steady pitch. */
    private void tone(float[] dst, char type, double f0, double f1, boolean lin, double t0, double dur, double peak, double att, double dec) {
        int a = (int) (t0 * rate), b = Math.min(dst.length, (int) ((t0 + Math.min(dur + 0.05, att + dec)) * rate));
        double ph = 0;
        for (int i = a; i < b; i++) {
            double t = (double) i / rate, k = Math.min(1, (t - t0) / dur);
            double f = f1 <= 0 ? f0 : lin ? f0 + (f1 - f0) * k : f0 * Math.pow(f1 / f0, k);
            ph += f / rate;
            dst[i] += (float) (wave(type, ph) * env(t, t0, peak, att, dec));
        }
    }

    private void note(char type, double f0, double f1, double t0, double dur, double peak, double att, double dec) {
        tone(o, type, f0, f1, false, t0, dur, peak, att, dec);
    }

    /** A note with a feedback echo (dry + 0.5 x delayed repeats). */
    private void echoNote(double f0, double f1, double t0, double dur, double peak, double att, double dec, double delay, double fb) {
        float[] x = new float[o.length];
        tone(x, 's', f0, f1, false, t0, dur, peak, att, dec);
        int d = (int) (delay * rate);
        float[] y = new float[o.length];
        for (int i = d; i < o.length; i++) y[i] = (float) (x[i - d] + fb * y[i - d]);
        for (int i = 0; i < o.length; i++) o[i] += x[i] + 0.5f * y[i];
    }

    /** RBJ biquad over buf with the cutoff gliding exponentially from f0 to f1 between t0 and t0+dur. */
    private void filter(float[] buf, boolean band, double f0, double f1, double t0, double dur, double q) {
        double x1 = 0, x2 = 0, y1 = 0, y2 = 0;
        for (int i = 0; i < buf.length; i++) {
            double k = Math.max(0, Math.min(1, ((double) i / rate - t0) / dur));
            double w = 2 * Math.PI * Math.min(f0 * Math.pow(f1 / f0, k), 0.45 * rate) / rate;
            double cs = Math.cos(w), al = Math.sin(w) / (2 * q), a0 = 1 + al;
            double b0, b1, b2;
            if (band) { b0 = al; b1 = 0; b2 = -al; } else { b0 = (1 - cs) / 2; b1 = 1 - cs; b2 = b0; }
            double x0 = buf[i];
            double y0 = (b0 * x0 + b1 * x1 + b2 * x2 + 2 * cs * y1 - (1 - al) * y2) / a0;
            x2 = x1; x1 = x0; y2 = y1; y1 = y0;
            buf[i] = (float) y0;
        }
    }

    private void play(String key) {
        double t = 0.02;
        switch (key) {
            case "sweep": {
                note('s', 300, 1200, t, 0.65, 0.12, 0.5, 0.15);
                for (double f : new double[]{784, 988, 1175}) echoNote(f, 0, t + 0.6, 1, 0.1, 0.01, 0.9, 0.14, 0.3);
                break;
            }
            case "whoosh": {
                float[] n = new float[o.length];
                Random r = new Random(7);
                int end = Math.min(n.length, (int) ((t + 1.2) * rate));
                for (int i = (int) (t * rate); i < end; i++) n[i] = r.nextFloat() * 2 - 1;
                filter(n, true, 300, 6000, t, 1.1, 3);
                for (int i = 0; i < n.length; i++) o[i] += (float) (n[i] * env((double) i / rate, t, 0.5, 0.9, 0.3));
                echoNote(1047, 0, t + 1, 0.6, 0.15, 0.01, 0.5, 0.12, 0.3);
                break;
            }
            case "pad": {
                float[] x = new float[o.length];
                for (double n : new double[]{261, 329, 392, 523}) {
                    tone(x, 'w', n * 0.998, 0, false, t, 1.6, 0.12, 0.8, 0.7);
                    tone(x, 'w', n * 1.003, 0, false, t, 1.6, 0.12, 0.8, 0.7);
                }
                filter(x, false, 400, 2500, t, 1, 0.8);
                for (int i = 0; i < o.length; i++) o[i] += x[i];
                break;
            }
            case "holo": {
                double[][] ns = {{1760, 0}, {2349, 0.12}, {2637, 0.24}};
                for (double[] n : ns) echoNote(n[0], 0, t + n[1], 0.1, 0.12, 0.003, 0.08, 0.2, 0.45);
                break;
            }
            case "pulse": {
                double ph = 0, lph = 0;
                int b = Math.min(o.length, (int) ((t + 1.6) * rate));
                for (int i = (int) (t * rate); i < b; i++) {
                    double x = (double) i / rate - t, k = Math.min(1, x / 1.5);
                    ph += (523 + (659 - 523) * k) / rate;
                    lph += (3 + 9 * k) / rate;
                    double trem = 0.5 + 0.5 * Math.sin(2 * Math.PI * lph);
                    o[i] += (float) (Math.sin(2 * Math.PI * ph) * trem * env(x + t, t, 0.25, 0.05, 1.45));
                }
                break;
            }
            case "crystal": {
                double[] fs = {523, 659, 784, 1047, 1319, 1568};
                for (int i = 0; i < fs.length; i++) echoNote(fs[i], 0, t + i * 0.07, 0.55, 0.1, 0.004, 0.5, 0.17, 0.35);
                break;
            }
            case "sonar": {
                echoNote(700, 1400, t, 0.2, 0.25, 0.005, 0.6, 0.3, 0.5);
                note('s', 1400, 0, t + 0.25, 0.6, 0.05, 0.01, 0.5);
                break;
            }
            case "twotone": {
                note('t', 587, 0, t, 1, 0.22, 0.008, 0.9);
                note('t', 1175, 0, t + 0.35, 1, 0.22, 0.008, 0.9);
                break;
            }
            case "chime": {
                double[][] ns = {{659, 0}, {988, 0.18}};
                for (double[] n : ns) {
                    note('s', n[0], 0, t + n[1], 1.5, 0.28, 0.01, 1.4);
                    note('s', n[0] * 2, 0, t + n[1], 0.7, 0.07, 0.01, 0.6);
                }
                break;
            }
            case "bubbles": {
                for (int i = 0; i < 12; i++) {
                    double f = 300 * Math.pow(1.12, i);
                    note('s', f, f * 1.5, t + i * 0.12, 0.11, 0.15, 0.005, 0.1);
                }
                note('s', 1568, 0, t + 1.44, 0.35, 0.2, 0.005, 0.3);
                break;
            }
            default: {   // glass
                double[][] ns = {{880, 0}, {1320, 0.22}};
                for (double[] n : ns) echoNote(n[0] * 0.94, n[0], t + n[1], 1.2, 0.2, 0.01, 1.1, 0.16, 0.3);
            }
        }
    }
}
