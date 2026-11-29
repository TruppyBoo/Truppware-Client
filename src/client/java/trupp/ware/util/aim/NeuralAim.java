package trupp.ware.util.aim;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.Random;

/**
 * Aura's side of the neural aim: one tick at a time, ask the network what you'd do and do it.
 *
 * <p>It is fed exactly what the recorder saw. The rotation history is what actually went to the
 * server the last three ticks; the target is measured from where it and you stood a tick ago, the
 * same pairing the recordings were made with. The turn it draws is snapped to your own mouse
 * sensitivity's step, as every turn your hand makes is.</p>
 *
 * <p>Smooth: a real hand's wobble carries on from one moment to the next, it doesn't start fresh
 * every tick. So the random part of each turn is correlated with the last one's. Between ticks,
 * {@link #renderYaw}/{@link #renderPitch} let the model glide from last tick's rotation to this
 * one's, the way vanilla draws every other player.</p>
 *
 * <p>Strength: after the human turn is drawn, whatever of the target's hitbox it would still miss is
 * pulled in — Strength of it, each tick. The pull is capped (see {@link #step}), so a flick lands
 * sooner but never becomes a snap: the reaction, the speed-up and the slow-down all stay yours. At 1
 * it ends every tick, once the flick is over, inside the box.</p>
 *
 * <p>If the network ever loses the plot — still more than 25 degrees off after two seconds — it
 * says so through {@link #failed()} and Aura takes over with its Human aim until the next target.</p>
 *
 * <p>Scaffold drives it at block faces ({@link #stepBlock}), with its own network if you've recorded
 * your bridging, and a pull that works on the face itself.</p>
 */
public final class NeuralAim {

    private final Random rnd = new Random();

    private final float[] histYaw = new float[3], histPitch = new float[3];
    private int histN = 0;
    /** The player tick the history was last fed on — a gap means it's stale. */
    private int lastTick = Integer.MIN_VALUE;

    private int targetId = Integer.MIN_VALUE;
    private int acq = 0;
    /** Last tick's view of the target: {cx, cy, cz, width, height}, and where our eye was. */
    private double[] lastT;
    private Vec3 lastEye;
    /** The tick before that. */
    private double[] lastT2;
    private Vec3 lastEye2;

    /** The rotation sent last tick and the one sent this tick — what the frames draw between. */
    private float prevYaw, prevPitch, outYaw, outPitch;
    /** The hand's wobble, carried tick to tick. */
    private double noiseYaw, noisePitch;

    private int offTicks = 0;
    private boolean failed = false;

    /** The pull's allowance, degrees a tick (see {@link #turn}). Tuned offline for Aura. */
    private static final double PULL_BASE = 3.0;
    /**
     * A block whose click is due next tick: enough to close the gap between lining up from just past
     * the edge and the real spot in one go. (Tuned offline on bridging: with it, the first click from
     * past the edge lands, so Scaffold has no reason to crouch.)
     */
    private static final double PULL_BASE_DUE = 10.0;

    /**
     * Every tick, before anything moves the rotation. While engaged, the history is our own output —
     * exactly what went out — rather than the sent rotation as the frames last left it.
     *
     * <p>The history only means something if it's unbroken. After a gap — Aura was off, a respawn, a
     * new world — the last thing it holds may be a minute and half a turn ago, and the network would
     * read that as one enormous mouse movement and carry it on: a snap. So a gap (or a jump no hand
     * makes in a tick) forgets everything and starts the hand at rest where the rotation is now.</p>
     */
    public void observe(float yaw, float pitch, int tick) {
        boolean gap = histN == 0 || tick != lastTick + 1;
        lastTick = tick;
        if (gap) reset();
        if (engaged() && !failed) {
            yaw = outYaw;
            pitch = outPitch;
        }
        if (gap || Math.abs(yaw - histYaw[0]) > AimData.MAX_DELTA || Math.abs(pitch - histPitch[0]) > AimData.MAX_DELTA) {
            histYaw[0] = histYaw[1] = histYaw[2] = yaw;
            histPitch[0] = histPitch[1] = histPitch[2] = pitch;
            histN = 3;
            return;
        }
        histYaw[2] = histYaw[1]; histYaw[1] = histYaw[0]; histYaw[0] = yaw;
        histPitch[2] = histPitch[1]; histPitch[1] = histPitch[0]; histPitch[0] = pitch;
    }

    /** Aura turned on or off: forget the engagement and the history. */
    public void restart() {
        reset();
        histN = 0;
    }

    /** No target: forget the engagement (the rotation history keeps running). */
    public void reset() {
        targetId = Integer.MIN_VALUE;
        lastT = lastT2 = null;
        lastEye = lastEye2 = null;
        acq = 0;
        offTicks = 0;
        failed = false;
        noiseYaw = noisePitch = 0;
    }

    public boolean failed() {
        return failed;
    }

    /** Has made at least one turn at the current target. */
    public boolean engaged() {
        return targetId != Integer.MIN_VALUE;
    }

    /** What to draw this frame: last tick's rotation gliding into this tick's. */
    public float renderYaw(float partialTick) {
        return prevYaw + (outYaw - prevYaw) * partialTick;
    }

    public float renderPitch(float partialTick) {
        return prevPitch + (outPitch - prevPitch) * partialTick;
    }

    /**
     * One tick of aim at {@code target}. Returns the rotation to send, {yaw, pitch}, or null when it
     * can't (no history yet). {@code smooth} and {@code strength} are 0..1.
     */
    public float[] step(Entity self, Entity target, AimNet net, double randomness, double smooth, double strength) {
        Vec3 eyeNow = self.getEyePosition();
        double[] tNow = box(target);
        return turn(eyeNow, tNow, target.getId(), net, randomness, smooth, strength, false, true, PULL_BASE,
                (y, p, k, cap) -> pull(y, p, eyeNow, tNow, k, cap));
    }

    /**
     * One tick of aim at a block face — Scaffold's. {@code box} is the block's outline in the world
     * ({@link #outline}), {@code face} the side to click, {@code key} anything that changes when the
     * face does (a new face is a new target: the hand starts over on it).
     *
     * <p>{@code blockModel}: {@code net} learned from your bridging (AimRecorder Bridge) and is shown
     * the face the way it was recorded. Otherwise it's the fight aim, and it's shown a player-sized
     * stand-in along the same line — the kind of thing it learned on — with big turns turned sideways.</p>
     *
     * <p>Either way it's the pull ({@link #pullFace}) that puts the click on the block, and it works
     * on the face itself, not a circle round its centre: from where you bridge the face is wide but
     * only a few degrees tall, so "within a few degrees of the centre" was often the top of the block.
     * It aims from {@code clickEye} — where the eye will be when this rotation is next clicked with,
     * a tick from now. Walking, that's a fifth of a block further on, and a fifth of a block is most
     * of the gap between the edge and a fall.</p>
     *
     * <p>{@code strength} is how loosely it lines up while you back up. Once that click is from past
     * the edge, it's pulled all the way onto the face whatever the setting: from there the face is
     * barely a degree tall, and anything less is the fall. (0 still means no pull at all.)</p>
     */
    public float[] stepBlock(Vec3 eye, Vec3 clickEye, AABB box, Direction face, int key, AimNet net, boolean blockModel,
                             double randomness, double smooth, double strength) {
        Vec3 from = AimData.faceEye(eye, box, face);
        double[] t = AimData.faceTarget(box, face);
        if (!blockModel) t = standIn(from, t);
        boolean due = faceOut(clickEye, box, face) > 0;
        double k = strength > 0 && due ? 1.0 : strength;
        float[] r = turn(from, t, key, net, randomness, smooth, k, !blockModel, false, due ? PULL_BASE_DUE : PULL_BASE,
                (y, p, kk, cap) -> pullFace(y, p, clickEye, box, face, kk, cap));
        if (r != null && k > 0 && due && faceMiss(r[0], r[1], clickEye, box, face) > 0) {
            // A mouse step can be most of a face this thin: a neighbouring step may land where this one doesn't.
            double g = gcd();
            for (int i = -1; i <= 1; i++) {
                for (int j = -1; j <= 1; j++) {
                    float y = (float) (r[0] + i * g), p = Mth.clamp((float) (r[1] + j * g), -90f, 90f);
                    if (faceMiss(y, p, clickEye, box, face) == 0) {
                        outYaw = y;
                        outPitch = p;
                        return new float[]{y, p};
                    }
                }
            }
        }
        return r;
    }

    /** A player-sized target on the line from {@code eye} to {@code t}'s centre, as far away — for the fight aim. */
    private static double[] standIn(Vec3 eye, double[] t) {
        double dx = t[0] - eye.x, dy = t[1] - eye.y, dz = t[2] - eye.z;
        double len = Math.max(Math.sqrt(dx * dx + dy * dy + dz * dz), 1e-6);
        double d = Math.max(0.5, len);
        dx *= d / len;
        dy *= d / len;
        dz *= d / len;
        double flat = Math.max(Math.sqrt(dx * dx + dz * dz), 0.3);
        // Width chosen so it looks exactly as wide as a player would from this far away.
        double width = 2 * flat * Math.tan(Math.atan2(0.3, d));
        return new double[]{eye.x + dx, eye.y + dy, eye.z + dz, width, width};
    }

    /** Placement pinned this tick to last tick's rotation: no turn this tick. */
    public void hold() {
        if (!engaged()) return;
        prevYaw = outYaw;
        prevPitch = outPitch;
    }

    /** How a turn gets pulled onto its target: {extra yaw, extra pitch}. */
    @FunctionalInterface
    private interface Pull {
        double[] apply(float yaw, float pitch, double k, double cap);
    }

    /**
     * {@code align}: for a big turn, show the network the situation rotated so the miss points
     * straight sideways, and rotate its answer back. Fight recordings are mostly flat aiming at
     * players; a steep swing down onto a block is something they have hardly seen, and it crawls
     * there. Turned sideways it's a flick it knows — your speed-up and slow-down, pointed at the block.
     *
     * <p>{@code watch}: give up on it ({@link #failed}) if it stays way off. Only for a target that
     * moves — a block's pull always gets there. {@code pullBase}: the pull's allowance in degrees
     * a tick, before Strength and once the hand has had its reaction time.</p>
     */
    private float[] turn(Vec3 eyeNow, double[] tNow, int key, AimNet net, double randomness, double smooth,
                         double strength, boolean align, boolean watch, double pullBase, Pull pullFn) {
        if (histN < 3) return null;
        if (key != targetId) {
            reset();
            targetId = key;
        }
        // The situation as of last tick (what the recordings pair with this rotation history). Fresh
        // target: there's no last tick, so use now and call it stationary.
        Vec3 eye0 = lastT != null ? lastEye : eyeNow;
        double[] t0 = lastT != null ? lastT : tNow;
        float[] s = AimData.situation(histYaw[0], histYaw[1], histYaw[2], histPitch[0], histPitch[1], histPitch[2],
                eye0, t0, lastEye2, lastT2, acq);
        // How fast the target is sliding across our view right now (for the pull's allowance).
        double slide = lastT == null ? 0 : Math.hypot(
                Mth.wrapDegrees(AimData.yawTo(eyeNow, tNow) - AimData.yawTo(lastEye, lastT)),
                AimData.pitchTo(eyeNow, tNow) - AimData.pitchTo(lastEye, lastT));

        lastT2 = lastT; lastEye2 = lastEye;
        lastT = tNow; lastEye = eyeNow;
        acq++;

        // ---- your turn, as the network sees it ----
        double rho = 0.85 * Mth.clamp(smooth, 0, 1);
        double fresh = Math.sqrt(1 - rho * rho);
        noiseYaw = rho * noiseYaw + fresh * rnd.nextGaussian();
        noisePitch = rho * noisePitch + fresh * rnd.nextGaussian();
        double th = 0;
        double miss = Math.hypot(s[AimData.E_YAW], s[AimData.E_PITCH]);
        if (align && miss > 15) {
            double ang = Math.atan2(s[AimData.E_PITCH], s[AimData.E_YAW]);
            // Onto the nearer sideways direction, so left/right mirroring still means what it did.
            double toSide = s[AimData.E_YAW] >= 0 ? ang : ang - Math.copySign(Math.PI, ang);
            th = toSide * Mth.clamp((miss - 15) / 15, 0, 1);   // blended in over 15-30 degrees
        }
        double[] p = net.predict(AimData.inputs(th == 0 ? s : rotate(s, -th)));
        double oy = AimData.unslog(p[0] + randomness * Math.exp(p[2]) * noiseYaw, AimData.OUT_SCALE);
        double op = AimData.unslog(p[1] + randomness * Math.exp(p[3]) * noisePitch, AimData.OUT_SCALE);
        double dy = oy * Math.cos(th) - op * Math.sin(th);
        double dp = oy * Math.sin(th) + op * Math.cos(th);
        // Never faster than you have ever turned.
        double fastest = net.maxTurn > 0 ? net.maxTurn : 45.0;
        double[] lim = limit(dy, dp, fastest);
        dy = lim[0];
        dp = lim[1];

        // ---- Strength: pull in whatever would still miss the hitbox ----
        // The allowance: enough to keep up with the target sliding, a little on top of how fast the
        // hand is already going (so flicks land sooner without turning into snaps), and a base that
        // eases in over the first 4 ticks on a new target — your reaction time stays yours.
        // (Tuned offline: at Strength 1, every settled tick in the box, flick peaks ~1.25x the hand's.)
        if (strength > 0) {
            double base = pullBase * Math.min(1.0, s[AimData.ACQ] / 4.0);
            double cap = strength * (base + 0.3 * Math.hypot(dy, dp) + slide);
            double[] pull = pullFn.apply(histYaw[0] + (float) dy, histPitch[0] + (float) dp, strength, cap);
            dy += pull[0];
            dp += pull[1];
            lim = limit(dy, dp, fastest * (1 + 0.25 * strength));
            dy = lim[0];
            dp = lim[1];
        }

        // Your mouse can only turn in whole steps of this size.
        double gcd = gcd();
        dy = Math.round(dy / gcd) * gcd;
        dp = Math.round(dp / gcd) * gcd;

        if (watch) {
            float err = (float) Math.hypot(s[AimData.E_YAW], s[AimData.E_PITCH]);
            offTicks = err > 25f ? offTicks + 1 : 0;
            if (offTicks > 40) failed = true;
        }

        prevYaw = histYaw[0];
        prevPitch = histPitch[0];
        outYaw = (float) (histYaw[0] + dy);
        outPitch = Mth.clamp((float) (histPitch[0] + dp), -90f, 90f);
        return new float[]{outYaw, outPitch};
    }

    /**
     * The extra turn that brings a rotation inside the target's hitbox — its core, kept clear of the
     * edges so a hit is never marginal — times {@code k}, no longer than {@code cap} degrees. Zero
     * when the rotation is already inside: your own wander on the body is left alone.
     */
    public static double[] pull(float yaw, float pitch, Vec3 eye, double[] t, double k, double cap) {
        double dx = t[0] - eye.x, dz = t[2] - eye.z;
        double flat = Math.max(Math.sqrt(dx * dx + dz * dz), 0.3);
        double centreYaw = AimData.yawTo(eye, t);
        double halfYaw = Math.toDegrees(Math.atan2(t[3] * 0.5, flat)) * 0.7;
        double margin = Math.min(0.25, t[4] * 0.15);
        double top = t[1] + t[4] * 0.5 - margin, bottom = t[1] - t[4] * 0.5 + margin;
        double pitchTop = -Math.toDegrees(Math.atan2(top - eye.y, flat));       // looking higher = smaller pitch
        double pitchBottom = -Math.toDegrees(Math.atan2(bottom - eye.y, flat));

        double off = Mth.wrapDegrees(yaw - centreYaw);
        double ry = off > halfYaw ? halfYaw - off : off < -halfYaw ? -halfYaw - off : 0;
        double rp = pitch < pitchTop ? pitchTop - pitch : pitch > pitchBottom ? pitchBottom - pitch : 0;
        ry *= k;
        rp *= k;
        double len = Math.hypot(ry, rp);
        if (len > cap && len > 0) {
            ry *= cap / len;
            rp *= cap / len;
        }
        return new double[]{ry, rp};
    }

    /** How much of a face's edge the pull leaves alone, blocks: a click is never on the brink of the next block. */
    private static final double FACE_MARGIN = 0.15;

    /**
     * The extra turn that puts the ray on a block face — its core, kept {@link #FACE_MARGIN} clear of
     * the edges — times {@code k}, no longer than {@code cap}. Zero when it's already there: your own
     * wander on the face is left alone.
     *
     * <p>Exact, not a circle: where the ray meets the face's plane is moved to the nearest point of the
     * core, and the turn is the one that looks there. Not past the edge yet, the face can't be seen at
     * all, so it lines up from just past it ({@link AimData#faceEye}) — ready for the moment it can.</p>
     */
    public static double[] pullFace(float yaw, float pitch, Vec3 eye, AABB box, Direction face, double k, double cap) {
        double[] r = toFace(yaw, pitch, eye, box, face, FACE_MARGIN);
        double ry = r[0] * k, rp = r[1] * k;
        double len = Math.hypot(ry, rp);
        if (len > cap && len > 0) {
            ry *= cap / len;
            rp *= cap / len;
        }
        return new double[]{ry, rp};
    }

    /** Degrees a rotation is from clicking the face at all, lined up as {@link #pullFace} does. 0: it would. */
    public static double faceMiss(float yaw, float pitch, Vec3 eye, AABB box, Direction face) {
        double[] r = toFace(yaw, pitch, eye, box, face, 0);
        return Math.hypot(r[0], r[1]);
    }

    /** How far the eye is out in front of the face, blocks — 0 or less: behind it, the face can't be seen. */
    public static double faceOut(Vec3 eye, AABB box, Direction face) {
        Direction.Axis ax = face.getAxis();
        int out = face.getAxisDirection().getStep();
        return (eye.get(ax) - (out > 0 ? box.max(ax) : box.min(ax))) * out;
    }

    /** The turn {yaw, pitch} that puts the ray on the face inset by {@code margin}; {0, 0} if it's on already. */
    private static double[] toFace(float yaw, float pitch, Vec3 eye, AABB box, Direction face, double margin) {
        Direction.Axis ax = face.getAxis();
        double plane = face.getAxisDirection().getStep() > 0 ? box.max(ax) : box.min(ax);
        Vec3 from = faceOut(eye, box, face) > 0.02 ? eye : AimData.faceEye(eye, box, face);
        double yr = Math.toRadians(yaw), pr = Math.toRadians(pitch);
        Vec3 dir = new Vec3(-Math.sin(yr) * Math.cos(pr), -Math.sin(pr), Math.cos(yr) * Math.cos(pr));
        double along = dir.get(ax);
        double t = Math.abs(along) < 1e-9 ? -1 : (plane - from.get(ax)) / along;
        Vec3 goal;
        if (t <= 0) {
            // Looking away from it altogether: make for the middle.
            goal = box.getCenter().with(ax, plane);
        } else {
            Vec3 hit = from.add(dir.scale(t));
            goal = hit;
            for (Direction.Axis a : Direction.Axis.values()) {
                if (a == ax) continue;
                double m = Math.min(margin, (box.max(a) - box.min(a)) * 0.25);
                goal = goal.with(a, Mth.clamp(hit.get(a), box.min(a) + m, box.max(a) - m));
            }
            if (goal.distanceToSqr(hit) < 1e-12) return new double[]{0, 0};
        }
        double dx = goal.x - from.x, dy = goal.y - from.y, dz = goal.z - from.z;
        double flat = Math.sqrt(dx * dx + dz * dz);
        double wantYaw = flat < 1e-6 ? yaw : Math.toDegrees(Math.atan2(dz, dx)) - 90.0;
        double wantPitch = -Math.toDegrees(Math.atan2(dy, flat));
        return new double[]{Mth.wrapDegrees(wantYaw - yaw), wantPitch - pitch};
    }

    /** A block's outline in the world — what a click's raycast hits. A whole block if it has none. */
    public static AABB outline(BlockGetter level, BlockPos pos) {
        VoxelShape s = level.getBlockState(pos).getShape(level, pos);
        return s.isEmpty() ? new AABB(pos) : s.bounds().move(pos);
    }

    private static double[] limit(double dy, double dp, double max) {
        double len = Math.hypot(dy, dp);
        return len > max && len > 0 ? new double[]{dy * max / len, dp * max / len} : new double[]{dy, dp};
    }

    /** Every (yaw, pitch) pair in a situation turned by {@code th} radians. */
    private static float[] rotate(float[] s, double th) {
        float[] r = s.clone();
        double c = Math.cos(th), sn = Math.sin(th);
        int[][] pairs = {{AimData.E_YAW, AimData.E_PITCH}, {AimData.D1_YAW, AimData.D1_PITCH},
                {AimData.D2_YAW, AimData.D2_PITCH}, {AimData.V_YAW, AimData.V_PITCH}};
        for (int[] pr : pairs) {
            double x = s[pr[0]], y = s[pr[1]];
            r[pr[0]] = (float) (x * c - y * sn);
            r[pr[1]] = (float) (x * sn + y * c);
        }
        return r;
    }

    /** {centre x, centre y, centre z, width, height} of an entity's hitbox. */
    public static double[] box(Entity e) {
        var b = e.getBoundingBox();
        return new double[]{(b.minX + b.maxX) * 0.5, (b.minY + b.maxY) * 0.5, (b.minZ + b.maxZ) * 0.5, b.getXsize(), b.getYsize()};
    }

    /** The smallest turn your mouse can make at your sensitivity, in degrees. */
    public static double gcd() {
        double s = Minecraft.getInstance().options.sensitivity().get() * 0.6 + 0.2;
        return s * s * s * 8.0 * 0.15;
    }
}
