package trupp.ware.truppware.module.render;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.NumberSetting;

/**
 * ThirdPerson — a smoother third-person camera.
 *
 * <p>Vanilla bolts the camera rigidly behind your head: every bob, step and turn arrives on screen
 * at full strength, and a wall behind you snaps it in and back out. This keeps three things
 * separately smoothed instead:</p>
 * <ul>
 *   <li><b>the pivot</b> it orbits — your eyes — follows a fraction behind, so movement reads as
 *       motion rather than jitter (capped, so it never trails far);</li>
 *   <li><b>the orbit angle</b>, optionally, so turning sweeps instead of cutting;</li>
 *   <li><b>the collision pull-in</b>: when something is in the way it moves in at once — you never
 *       see the inside of a wall — but eases back out once clear, instead of popping.</li>
 * </ul>
 *
 * <p>Collision is tested from your REAL eyes to the camera, not from the smoothed pivot. A lagging
 * pivot can sit inside a block for a frame as you round a corner; testing from the eyes keeps the
 * one guarantee that matters — nothing ever sits between the camera and you.</p>
 *
 * <p>Front view works too: it orbits whatever rotation vanilla chose, which already includes the
 * front-view flip.</p>
 */
public class ThirdPerson extends Module {

    private static ThirdPerson INSTANCE;

    public NumberSetting distance = new NumberSetting("Distance", 1, 12, 4, 0.25);
    /** How far behind the camera follows. 0 = rigid like vanilla. */
    public NumberSetting smoothness = new NumberSetting("Smoothness", 0, 0.95, 0.4, 0.05);
    /** How much the camera's turning lags your mouse. 0 = none; keeps aim where you expect it. */
    public NumberSetting rotSmoothing = new NumberSetting("RotSmoothing", 0, 0.95, 0, 0.05);
    /** Over-the-shoulder offset. Positive = camera over your right shoulder. */
    public NumberSetting shoulder = new NumberSetting("Shoulder", -2, 2, 0, 0.05);
    public NumberSetting height = new NumberSetting("Height", -1, 2, 0, 0.05);
    /** Let the camera pass through walls instead of being pulled in. */
    public BooleanSetting noClip = new BooleanSetting("NoClip", false);

    /** Where the camera should end up this frame. */
    public record Result(Vec3 pos, float yaw, float pitch) {}

    private static Vec3 sPivot;
    private static float sYaw, sPitch;
    private static double sRatio = 1.0;
    private static long lastNs;
    private static boolean primed = false;

    /** The furthest the pivot may trail your eyes. Past this it reads as lag, not smoothness. */
    private static final double MAX_LAG = 1.5;
    /** Further than this between frames is a teleport or a respawn — jump there, don't glide. */
    private static final double SNAP_DIST_SQ = 64.0;
    /** How quickly the camera slides back out once whatever pulled it in is gone. */
    private static final double EASE_OUT_SPEED = 6.0;

    public ThirdPerson() {
        super("ThirdPerson", Category.RENDER, "Smoother third-person camera", -1);
        addSettings(distance, smoothness, rotSmoothing, shoulder, height, noClip);
        INSTANCE = this;
    }

    /** Called when not in third person, so the next time you enter it starts from rest. */
    public static void reset() {
        primed = false;
    }

    /**
     * Work out the camera for this frame, or null to leave vanilla's untouched.
     *
     * @param pivot      your interpolated eye position — the true one, not smoothed
     * @param targetYaw  the rotation vanilla chose for the camera (front-view flip included)
     */
    public static Result apply(Level level, Entity entity, Vec3 pivot, float targetYaw, float targetPitch) {
        if (INSTANCE == null || !INSTANCE.toggled || level == null || entity == null) {
            primed = false;
            return null;
        }
        ThirdPerson m = INSTANCE;

        long now = System.nanoTime();
        double dt = primed ? Math.min(0.1, (now - lastNs) / 1_000_000_000.0) : 0.0;
        lastNs = now;

        if (!primed || sPivot == null || sPivot.distanceToSqr(pivot) > SNAP_DIST_SQ) {
            sPivot = pivot;
            sYaw = targetYaw;
            sPitch = targetPitch;
            sRatio = 1.0;
            primed = true;
        }

        // Pivot: follow, but never trail further than MAX_LAG.
        sPivot = sPivot.add(pivot.subtract(sPivot).scale(alpha(m.smoothness.getNum(), dt)));
        Vec3 lag = sPivot.subtract(pivot);
        if (lag.lengthSqr() > MAX_LAG * MAX_LAG) sPivot = pivot.add(lag.normalize().scale(MAX_LAG));

        // Orbit angle. Off means exactly vanilla's — anything else and aiming drifts off-screen centre.
        double ra = alpha(m.rotSmoothing.getNum(), dt);
        if (ra >= 1.0) {
            sYaw = targetYaw;
            sPitch = targetPitch;
        } else {
            sYaw += (float) (wrapDegrees(targetYaw - sYaw) * ra);
            sPitch += (float) ((targetPitch - sPitch) * ra);
        }

        // Where the camera wants to be: back along the view, then shoulder and height offsets.
        double yr = Math.toRadians(sYaw), pr = Math.toRadians(sPitch);
        Vec3 fwd = new Vec3(-Math.sin(yr) * Math.cos(pr), -Math.sin(pr), Math.cos(yr) * Math.cos(pr));
        Vec3 right = new Vec3(-Math.cos(yr), 0, -Math.sin(yr));
        Vec3 desired = sPivot
                .add(fwd.scale(-m.distance.getNum()))
                .add(right.scale(m.shoulder.getNum()))
                .add(0, m.height.getNum(), 0);

        // Collision, from the real eyes to that point.
        Vec3 span = desired.subtract(pivot);
        double len = span.length();
        double ratio = 1.0;
        if (!m.noClip.isEnabled() && len > 1e-4) ratio = clip(level, entity, pivot, span, len) / len;

        if (ratio < sRatio) sRatio = ratio;                                     // in at once
        else sRatio += (ratio - sRatio) * (1.0 - Math.exp(-dt * EASE_OUT_SPEED)); // out gently

        return new Result(pivot.add(span.scale(sRatio)), sYaw, sPitch);
    }

    /**
     * Distance from {@code from} to the first obstruction along {@code span}, capped at {@code len}.
     * Eight rays from the corners of a small box around the start, the same way vanilla's camera
     * does it, so a thin edge does not slip between a single ray and the camera.
     */
    private static double clip(Level level, Entity entity, Vec3 from, Vec3 span, double len) {
        double best = len;
        for (int i = 0; i < 8; i++) {
            double ox = ((i & 1) * 2 - 1) * 0.1;
            double oy = ((i >> 1 & 1) * 2 - 1) * 0.1;
            double oz = ((i >> 2 & 1) * 2 - 1) * 0.1;
            Vec3 a = from.add(ox, oy, oz);
            HitResult hit = level.clip(new ClipContext(a, a.add(span),
                    ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, entity));
            if (hit.getType() != HitResult.Type.MISS) {
                double d = hit.getLocation().distanceTo(from);
                if (d < best) best = d;
            }
        }
        return best;
    }

    /**
     * Frame-rate independent smoothing factor. 0 = no smoothing (follow exactly); towards 1 it
     * follows more and more slowly.
     */
    private static double alpha(double smoothness, double dt) {
        if (smoothness <= 0.001) return 1.0;
        double speed = 2.0 + (1.0 - smoothness) * 28.0;
        return 1.0 - Math.exp(-dt * speed);
    }

    private static float wrapDegrees(float v) {
        v %= 360f;
        if (v >= 180f) v -= 360f;
        if (v < -180f) v += 360f;
        return v;
    }
}
