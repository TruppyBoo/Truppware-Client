package trupp.ware.util.aim;

import net.minecraft.client.Minecraft;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * What one tick of aiming looks like to the network, and the file the recordings live in.
 *
 * <p>A sample is the situation at one tick and what your hand did next. The situation: how far off
 * the target you are, how you've been moving the last two ticks, how the target is sliding across
 * your view, how big it looks, and how long you've been on it. What you did: the turn you made by the
 * next tick. Everything is measured to the centre of the target's hitbox — where you really like to
 * aim relative to that, the network learns on its own. Bridging uses the same layout with the block
 * face you clicked as the target: its centre, 1 block wide.</p>
 *
 * <p>Raw values are stored in degrees and squashed only when they go into the network, so a change
 * to the squashing never invalidates a recording.</p>
 */
public final class AimData {

    private AimData() {}

    /** Raw sample layout. */
    public static final int E_YAW = 0, E_PITCH = 1, D1_YAW = 2, D1_PITCH = 3, D2_YAW = 4, D2_PITCH = 5,
            V_YAW = 6, V_PITCH = 7, HALF_W = 8, ACQ = 9, OUT_YAW = 10, OUT_PITCH = 11;
    public static final int RAW = 12;
    /** Network inputs: everything before the two outputs. */
    public static final int FEATURES = 10;
    /** "How long you've been on this target" stops counting here, in ticks. */
    public static final int ACQ_CAP = 20;
    /** A turn bigger than this in one tick is a teleport or a respawn, not a hand. */
    public static final float MAX_DELTA = 60f;

    // ---- geometry ----

    /** Yaw from {@code eye} to a target centre, Minecraft convention. */
    public static float yawTo(Vec3 eye, double[] t) {
        return (float) (Math.toDegrees(Math.atan2(t[2] - eye.z, t[0] - eye.x)) - 90.0);
    }

    public static float pitchTo(Vec3 eye, double[] t) {
        double dx = t[0] - eye.x, dz = t[2] - eye.z;
        return (float) -Math.toDegrees(Math.atan2(t[1] - eye.y, Math.max(Math.sqrt(dx * dx + dz * dz), 0.15)));
    }

    // ---- bridging: a block face as the target ----

    /** Bridging: how far in front of the face the eye always counts as standing, blocks. */
    public static final double FACE_OUTSET = 0.2;

    /**
     * Bridging: the eye a face is measured from. Until you're past the edge you can't see the face you
     * are about to click — the straight line to its centre points back under your own feet — so the
     * eye is counted as standing at least {@link #FACE_OUTSET} in front of it, square on: the direction
     * is then the one you'll click along from just past the edge, what a bridging hand holds while it
     * backs up. Square on, because that close a step to the side would swing the line to the centre
     * by 45 degrees, and nobody bridges like that. Your sideways offset comes back in as you get
     * further out, and from a block away it's simply your eye.
     */
    public static Vec3 faceEye(Vec3 eye, AABB box, Direction face) {
        Direction.Axis ax = face.getAxis();
        int sgn = face.getAxisDirection().getStep();
        double plane = sgn > 0 ? box.max(ax) : box.min(ax);
        double out = (eye.get(ax) - plane) * sgn;
        if (out >= 1) return eye;
        Vec3 c = box.getCenter();
        double side = Mth.clamp((out - FACE_OUTSET) / (1 - FACE_OUTSET), 0, 1);
        Vec3 v = eye.with(ax, plane + sgn * Math.max(out, FACE_OUTSET));
        for (Direction.Axis a : Direction.Axis.values()) {
            if (a == ax || a == Direction.Axis.Y) continue;   // your height always counts
            v = v.with(a, c.get(a) + (eye.get(a) - c.get(a)) * side);
        }
        return v;
    }

    /**
     * Bridging: a face as a target the network can read, {cx, cy, cz, width, height} — the face's
     * centre, its width across, its height up (a top or bottom face: its two sides).
     */
    public static double[] faceTarget(AABB box, Direction face) {
        Direction.Axis ax = face.getAxis();
        Vec3 c = box.getCenter().with(ax, face.getAxisDirection().getStep() > 0 ? box.max(ax) : box.min(ax));
        return switch (ax) {
            case X -> new double[]{c.x, c.y, c.z, box.getZsize(), box.getYsize()};
            case Z -> new double[]{c.x, c.y, c.z, box.getXsize(), box.getYsize()};
            case Y -> new double[]{c.x, c.y, c.z, box.getXsize(), box.getZsize()};
        };
    }

    /** Half the target's width as it looks from {@code eye}, in degrees. {@code t[3]} is its width in blocks. */
    public static float halfWidth(Vec3 eye, double[] t) {
        double dx = t[0] - eye.x, dz = t[2] - eye.z;
        return (float) Math.toDegrees(Math.atan2(t[3] * 0.5, Math.max(Math.sqrt(dx * dx + dz * dz), 0.3)));
    }

    /**
     * The situation at a tick. {@code y0..y2} / {@code p0..p2}: your rotation this tick and the two
     * before. {@code t0}: the target {cx, cy, cz, width} seen from {@code eye0} this tick; {@code tm1}
     * from {@code eyeM1} last tick, or null if it only just appeared (then it isn't sliding anywhere).
     */
    public static float[] situation(float y0, float y1, float y2, float p0, float p1, float p2,
                                    Vec3 eye0, double[] t0, Vec3 eyeM1, double[] tm1, int acq) {
        float[] f = new float[RAW];
        float ay = yawTo(eye0, t0), ap = pitchTo(eye0, t0);
        f[E_YAW] = Mth.wrapDegrees(ay - y0);
        f[E_PITCH] = ap - p0;
        f[D1_YAW] = y0 - y1;
        f[D1_PITCH] = p0 - p1;
        f[D2_YAW] = y1 - y2;
        f[D2_PITCH] = p1 - p2;
        if (tm1 != null && eyeM1 != null) {
            f[V_YAW] = Mth.wrapDegrees(ay - yawTo(eyeM1, tm1));
            f[V_PITCH] = ap - pitchTo(eyeM1, tm1);
        }
        f[HALF_W] = halfWidth(eye0, t0);
        f[ACQ] = Math.min(acq, ACQ_CAP);
        return f;
    }

    /** Fit to learn from: no teleport-sized turns anywhere in it. */
    public static boolean sane(float[] s) {
        for (int i : new int[]{D1_YAW, D1_PITCH, D2_YAW, D2_PITCH, OUT_YAW, OUT_PITCH}) {
            if (!Float.isFinite(s[i]) || Math.abs(s[i]) > MAX_DELTA) return false;
        }
        for (int i = 0; i < FEATURES; i++) if (!Float.isFinite(s[i])) return false;
        return true;
    }

    /** The same moment, left and right swapped. Aim is near enough symmetric, and this doubles the data. */
    public static float[] mirror(float[] s) {
        float[] m = s.clone();
        m[E_YAW] = -m[E_YAW];
        m[D1_YAW] = -m[D1_YAW];
        m[D2_YAW] = -m[D2_YAW];
        m[V_YAW] = -m[V_YAW];
        m[OUT_YAW] = -m[OUT_YAW];
        return m;
    }

    // ---- squashing: big angles still matter, but a 120 flick shouldn't drown out a 0.3 correction ----

    public static double slog(double x, double scale) {
        return Math.signum(x) * Math.log1p(Math.abs(x) / scale);
    }

    public static double unslog(double z, double scale) {
        return Math.signum(z) * scale * Math.expm1(Math.abs(z));
    }

    /** Scale of the output squash, degrees. */
    public static final double OUT_SCALE = 1.0;

    public static double[] inputs(float[] s) {
        return new double[]{
                slog(s[E_YAW], 3), slog(s[E_PITCH], 3),
                slog(s[D1_YAW], 1), slog(s[D1_PITCH], 1),
                slog(s[D2_YAW], 1), slog(s[D2_PITCH], 1),
                slog(s[V_YAW], 1), slog(s[V_PITCH], 1),
                Math.log(Math.max(s[HALF_W], 0.2)) * 0.5 - 0.5,
                s[ACQ] / ACQ_CAP * 2.0 - 1.0
        };
    }

    public static double[] targets(float[] s) {
        return new double[]{slog(s[OUT_YAW], OUT_SCALE), slog(s[OUT_PITCH], OUT_SCALE)};
    }

    // ---- the recordings files (one per AimModel: fights, bridging) ----

    public static File dir() {
        File d = new File(Minecraft.getInstance().gameDirectory, "config/truppware/aim");
        d.mkdirs();
        return d;
    }

    /** Add samples to the end of a recordings file. */
    public static synchronized void append(File f, List<float[]> samples) throws IOException {
        if (samples.isEmpty()) return;
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(f, true)))) {
            for (float[] s : samples) {
                for (int i = 0; i < RAW; i++) out.writeFloat(s[i]);
            }
        }
    }

    public static synchronized List<float[]> load(File f) throws IOException {
        List<float[]> all = new ArrayList<>();
        if (!f.exists()) return all;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(f)))) {
            while (true) {
                float[] s = new float[RAW];
                try {
                    for (int i = 0; i < RAW; i++) s[i] = in.readFloat();
                } catch (EOFException end) {
                    break;   // a half-written last record is dropped
                }
                if (sane(s)) all.add(s);
            }
        }
        return all;
    }

    public static long count(File f) {
        return f.exists() ? f.length() / (RAW * 4L) : 0;
    }

    public static synchronized boolean clear(File f) {
        return !f.exists() || f.delete();
    }
}
