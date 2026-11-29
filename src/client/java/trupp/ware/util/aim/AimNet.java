package trupp.ware.util.aim;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;

/**
 * The aim network: a small two-layer net that, given the situation at a tick, says what turn you
 * would make next — not one answer, but how likely each turn is. It gives a centre (your typical move
 * there) and a spread (how much your hand varies around it) for yaw and for pitch. Aura draws a turn
 * from that, so it varies the way you vary: tight when you're settled on someone, loose mid-flick.
 *
 * <p>Training is plain maximum likelihood — make the turns you actually made as likely as possible —
 * with Adam, on the CPU, in a few seconds. Immutable once trained, so Aura can read it from the main
 * thread while a new one trains on another.</p>
 */
public final class AimNet {

    public static final int IN = AimData.FEATURES;
    public static final int H = 48;
    /** Centre yaw, centre pitch, log-spread yaw, log-spread pitch. */
    public static final int OUT = 4;
    private static final double LS_MIN = -5.0, LS_MAX = 2.0;

    public double[] w1 = new double[H * IN], b1 = new double[H];
    public double[] w2 = new double[H * H], b2 = new double[H];
    public double[] w3 = new double[OUT * H], b3 = new double[OUT];

    // Filled in by training, for the report and the stats command.
    public int samples;
    public long trainedAt;
    /** Average miss of the centre guess on held-back data, degrees per tick, yaw and pitch together. */
    public double valError;
    /** The same for "keep turning exactly as you just were" — what the network has to beat. */
    public double naiveError;
    /**
     * Your fastest turn in the recordings, degrees per tick (99.5th percentile, so one wild sample
     * doesn't count). Neural never turns faster than this — 0 on a model trained before it existed.
     */
    public double maxTurn;

    private void init(Random r) {
        xavier(w1, IN, H, r);
        xavier(w2, H, H, r);
        xavier(w3, H, OUT, r);
        // Start the spread small-ish rather than at 1 (= e^0) in squashed units.
        b3[2] = -1.0;
        b3[3] = -1.0;
    }

    private static void xavier(double[] w, int fanIn, int fanOut, Random r) {
        double a = Math.sqrt(6.0 / (fanIn + fanOut));
        for (int i = 0; i < w.length; i++) w[i] = (r.nextDouble() * 2 - 1) * a;
    }

    private void forward(double[] x, double[] a1, double[] a2, double[] y) {
        for (int i = 0; i < H; i++) {
            double s = b1[i];
            int o = i * IN;
            for (int j = 0; j < IN; j++) s += w1[o + j] * x[j];
            a1[i] = Math.tanh(s);
        }
        for (int i = 0; i < H; i++) {
            double s = b2[i];
            int o = i * H;
            for (int j = 0; j < H; j++) s += w2[o + j] * a1[j];
            a2[i] = Math.tanh(s);
        }
        for (int i = 0; i < OUT; i++) {
            double s = b3[i];
            int o = i * H;
            for (int j = 0; j < H; j++) s += w3[o + j] * a2[j];
            y[i] = s;
        }
    }

    /** Centre and log-spread for a situation, in squashed units: {muYaw, muPitch, lsYaw, lsPitch}. */
    public double[] predict(double[] x) {
        double[] y = new double[OUT];
        forward(x, new double[H], new double[H], y);
        y[2] = clampLs(y[2]);
        y[3] = clampLs(y[3]);
        return y;
    }

    private static double clampLs(double v) {
        return Math.max(LS_MIN, Math.min(LS_MAX, v));
    }

    // ------------------------------------------------------------------ training

    /** Gradient accumulators + Adam moments for every parameter array. */
    private static final class Opt {
        final double[][] p, g, m, v;

        Opt(AimNet n) {
            p = new double[][]{n.w1, n.b1, n.w2, n.b2, n.w3, n.b3};
            g = new double[p.length][];
            m = new double[p.length][];
            v = new double[p.length][];
            for (int i = 0; i < p.length; i++) {
                g[i] = new double[p[i].length];
                m[i] = new double[p[i].length];
                v[i] = new double[p[i].length];
            }
        }

        void zero() {
            for (double[] a : g) java.util.Arrays.fill(a, 0);
        }

        void step(double lr, int t, double scale) {
            // Clip the whole gradient's length: one wild flick in a batch shouldn't throw the net.
            double norm = 0;
            for (double[] a : g) for (double d : a) norm += d * d * scale * scale;
            norm = Math.sqrt(norm);
            double clip = norm > 5.0 ? 5.0 / norm : 1.0;
            double b1c = 1 - Math.pow(0.9, t), b2c = 1 - Math.pow(0.999, t);
            for (int k = 0; k < p.length; k++) {
                double[] pk = p[k], gk = g[k], mk = m[k], vk = v[k];
                for (int i = 0; i < pk.length; i++) {
                    double gi = gk[i] * scale * clip;
                    mk[i] = 0.9 * mk[i] + 0.1 * gi;
                    vk[i] = 0.999 * vk[i] + 0.001 * gi * gi;
                    pk[i] -= lr * (mk[i] / b1c) / (Math.sqrt(vk[i] / b2c) + 1e-8);
                }
            }
        }
    }

    /** Backprop one sample into {@code o.g}; returns its loss. */
    private double accumulate(double[] x, double[] z, Opt o, double[] a1, double[] a2, double[] y,
                              double[] dy, double[] dz2, double[] dz1) {
        forward(x, a1, a2, y);
        double loss = 0;
        for (int k = 0; k < 2; k++) {
            double raw = y[2 + k];
            double ls = clampLs(raw);
            double inv = Math.exp(-ls);
            double r = (z[k] - y[k]) * inv;
            loss += 0.5 * r * r + ls;
            dy[k] = -r * inv;
            dy[2 + k] = (raw > LS_MIN && raw < LS_MAX) ? 1.0 - r * r : 0.0;
        }
        double[] gw1 = o.g[0], gb1 = o.g[1], gw2 = o.g[2], gb2 = o.g[3], gw3 = o.g[4], gb3 = o.g[5];
        for (int i = 0; i < OUT; i++) {
            gb3[i] += dy[i];
            int off = i * H;
            for (int j = 0; j < H; j++) gw3[off + j] += dy[i] * a2[j];
        }
        for (int j = 0; j < H; j++) {
            double s = 0;
            for (int i = 0; i < OUT; i++) s += dy[i] * w3[i * H + j];
            dz2[j] = s * (1 - a2[j] * a2[j]);
        }
        for (int i = 0; i < H; i++) {
            gb2[i] += dz2[i];
            int off = i * H;
            for (int j = 0; j < H; j++) gw2[off + j] += dz2[i] * a1[j];
        }
        for (int j = 0; j < H; j++) {
            double s = 0;
            for (int i = 0; i < H; i++) s += dz2[i] * w2[i * H + j];
            dz1[j] = s * (1 - a1[j] * a1[j]);
        }
        for (int i = 0; i < H; i++) {
            gb1[i] += dz1[i];
            int off = i * IN;
            for (int j = 0; j < IN; j++) gw1[off + j] += dz1[i] * x[j];
        }
        return loss;
    }

    /**
     * Learn from the recordings. Holds back a tenth to measure honestly, mirrors left/right at random
     * as it goes, and keeps whichever epoch did best on the held-back part.
     */
    public static AimNet train(List<float[]> raw, Consumer<String> progress) {
        Random rnd = new Random(1337);
        List<float[]> data = new ArrayList<>(raw);
        Collections.shuffle(data, rnd);
        int nVal = Math.max(1, data.size() / 10);
        List<float[]> val = data.subList(0, nVal);
        List<float[]> train = new ArrayList<>(data.subList(nVal, data.size()));

        AimNet net = new AimNet();
        net.init(rnd);
        AimNet best = net.copy();
        double bestLoss = Double.MAX_VALUE;

        Opt o = new Opt(net);
        double[] a1 = new double[H], a2 = new double[H], y = new double[OUT], dy = new double[OUT];
        double[] dz2 = new double[H], dz1 = new double[H];
        int epochs = Math.max(15, Math.min(80, 600_000 / Math.max(1, train.size())));
        int batch = 64;
        int step = 0;
        int totalSteps = epochs * ((train.size() + batch - 1) / batch);

        for (int epoch = 0; epoch < epochs; epoch++) {
            Collections.shuffle(train, rnd);
            for (int start = 0; start < train.size(); start += batch) {
                int end = Math.min(train.size(), start + batch);
                o.zero();
                for (int i = start; i < end; i++) {
                    float[] s = train.get(i);
                    if (rnd.nextBoolean()) s = AimData.mirror(s);
                    net.accumulate(AimData.inputs(s), AimData.targets(s), o, a1, a2, y, dy, dz2, dz1);
                }
                step++;
                // Cosine from 3e-3 down to 2e-4.
                double lr = 2e-4 + (3e-3 - 2e-4) * 0.5 * (1 + Math.cos(Math.PI * step / totalSteps));
                o.step(lr, step, 1.0 / (end - start));
            }
            double vl = net.loss(val);
            if (vl < bestLoss) {
                bestLoss = vl;
                best = net.copy();
            }
            if (progress != null && (epoch + 1) % Math.max(1, epochs / 4) == 0) {
                progress.accept("training " + (epoch + 1) * 100 / epochs + "%");
            }
        }

        best.samples = raw.size();
        best.maxTurn = fastestTurn(raw);
        best.trainedAt = System.currentTimeMillis();
        double[] err = best.errors(val);
        best.valError = err[0];
        best.naiveError = err[1];
        return best;
    }

    private static double fastestTurn(List<float[]> raw) {
        double[] t = new double[raw.size()];
        for (int i = 0; i < t.length; i++) t[i] = Math.hypot(raw.get(i)[AimData.OUT_YAW], raw.get(i)[AimData.OUT_PITCH]);
        java.util.Arrays.sort(t);
        return t.length == 0 ? 0 : t[Math.min(t.length - 1, (int) (t.length * 0.995))];
    }

    /** Mean loss over a set (both orientations). */
    private double loss(List<float[]> set) {
        double sum = 0;
        for (float[] s : set) {
            for (float[] v : new float[][]{s, AimData.mirror(s)}) {
                double[] p = predict(AimData.inputs(v));
                double[] z = AimData.targets(v);
                for (int k = 0; k < 2; k++) {
                    double r = (z[k] - p[k]) * Math.exp(-p[2 + k]);
                    sum += 0.5 * r * r + p[2 + k];
                }
            }
        }
        return sum / Math.max(1, set.size() * 2);
    }

    /** {network's average miss, naive average miss}, degrees per tick. */
    private double[] errors(List<float[]> set) {
        double net = 0, naive = 0;
        for (float[] s : set) {
            double[] p = predict(AimData.inputs(s));
            double py = AimData.unslog(p[0], AimData.OUT_SCALE), pp = AimData.unslog(p[1], AimData.OUT_SCALE);
            net += Math.hypot(py - s[AimData.OUT_YAW], pp - s[AimData.OUT_PITCH]);
            naive += Math.hypot(s[AimData.D1_YAW] - s[AimData.OUT_YAW], s[AimData.D1_PITCH] - s[AimData.OUT_PITCH]);
        }
        int n = Math.max(1, set.size());
        return new double[]{net / n, naive / n};
    }

    private AimNet copy() {
        AimNet c = new AimNet();
        c.w1 = w1.clone(); c.b1 = b1.clone();
        c.w2 = w2.clone(); c.b2 = b2.clone();
        c.w3 = w3.clone(); c.b3 = b3.clone();
        return c;
    }

    /** Right shape after loading from a file? */
    public boolean valid() {
        return w1 != null && w1.length == H * IN && b1 != null && b1.length == H
                && w2 != null && w2.length == H * H && b2 != null && b2.length == H
                && w3 != null && w3.length == OUT * H && b3 != null && b3.length == OUT;
    }
}
