package trupp.ware.util;

import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;

/**
 * How an arrow flies — read from the 1.21 server, not guessed. It starts 0.1 below the shooter's
 * eyes, moving at power × 3 blocks a tick along the shooter's rotation, plus the shooter's own last
 * movement (not the up/down part while they're on the ground). Every tick it moves, then loses 1% to
 * drag, then 0.05 to gravity. On top of that a player's shot gets a random spread of about half a
 * degree that nothing can aim out.
 */
public final class Ballistics {

    private Ballistics() {}

    public static final double GRAVITY = 0.05, DRAG = 0.99;
    /** Longest flight looked at, ticks (six seconds — well past any bow's reach). */
    private static final int MAX_TICKS = 120;

    /** Arrow speed from a bow drawn {@code ticks} ticks, blocks a tick. 0: it wouldn't fire. */
    public static double arrowSpeed(int ticks) {
        float power = BowItem.getPowerForTime(ticks);
        return power < 0.1f ? 0 : power * 3.0;
    }

    /** Where the arrow starts. */
    public static Vec3 origin(Entity shooter) {
        return new Vec3(shooter.getX(), shooter.getEyeY() - 0.1, shooter.getZ());
    }

    /** A rotation's direction, Minecraft convention. */
    public static Vec3 direction(float yaw, float pitch) {
        double y = Math.toRadians(yaw), p = Math.toRadians(pitch);
        return new Vec3(-Math.sin(y) * Math.cos(p), -Math.sin(p), Math.cos(y) * Math.cos(p));
    }

    /**
     * An aim: the rotation, how many ticks the arrow takes to get there, and whether it gets there at
     * all — out of reach, it's the rotation that throws furthest toward it.
     */
    public record Aim(float yaw, float pitch, double ticks, boolean reachable) {}

    /**
     * The rotation that sends an arrow from {@code from} through {@code to} on the flatter of the two
     * arcs. {@code push} is the shooter movement the arrow inherits (its y already zeroed if they're
     * on the ground): what of it lies along the shot speeds it up, what lies across is aimed off.
     */
    public static Aim solve(Vec3 from, Vec3 to, double speed, Vec3 push) {
        double dx = to.x - from.x, dz = to.z - from.z;
        double dist = Math.sqrt(dx * dx + dz * dz);
        double rise = to.y - from.y;
        if (dist < 0.3) {
            // (Nearly) straight up or down: no arc to speak of.
            float pitch = rise >= 0 ? -90f : 90f;
            return new Aim(0f, pitch, Math.abs(rise) / speed, true);
        }
        double ux = dx / dist, uz = dz / dist;
        float baseYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        double along = push.x * ux + push.z * uz;
        double across = -push.x * uz + push.z * ux;   // the way a larger yaw turns

        // The height reached at the target's distance climbs with elevation up to the angle that
        // throws furthest, then falls: find that angle, then the flatter answer lies below it.
        double best = 40, bestH = Double.NEGATIVE_INFINITY;   // 40: about the furthest throw, if none arrive
        for (double a = -88; a <= 88; a += 2) {
            double h = flight(dist, a, speed, along, push.y)[0];
            if (h > bestH) { bestH = h; best = a; }
        }
        double lo = Math.max(-89.9, best - 2), hi = Math.min(89.9, best + 2);
        for (int i = 0; i < 30; i++) {   // and refine it
            double m1 = lo + (hi - lo) / 3, m2 = hi - (hi - lo) / 3;
            if (flight(dist, m1, speed, along, push.y)[0] < flight(dist, m2, speed, along, push.y)[0]) lo = m1; else hi = m2;
        }
        best = (lo + hi) / 2;
        boolean reachable = flight(dist, best, speed, along, push.y)[0] >= rise;

        double elev = best;
        if (reachable) {
            lo = -89.9;
            hi = best;
            for (int i = 0; i < 40; i++) {
                double mid = (lo + hi) / 2;
                if (flight(dist, mid, speed, along, push.y)[0] < rise) lo = mid; else hi = mid;
            }
            elev = (lo + hi) / 2;
        }
        double ticks = flight(dist, elev, speed, along, push.y)[1];

        // Turn off the line by just enough that the sideways push cancels.
        double horiz = speed * Math.cos(Math.toRadians(elev));
        double off = horiz > 1e-6 ? Math.toDegrees(Math.asin(Mth.clamp(-across / horiz, -1, 1))) : 0;
        return new Aim(baseYaw + (float) off, (float) -elev, Double.isFinite(ticks) ? ticks : MAX_TICKS, reachable);
    }

    /**
     * Fly a shot in the vertical plane: {height when it has come {@code dist} out, ticks taken}, or
     * {-inf, inf} if it never gets that far. {@code elev} degrees above level.
     */
    private static double[] flight(double dist, double elev, double speed, double along, double lift) {
        double r = Math.toRadians(elev);
        double vx = speed * Math.cos(r) + along, vy = speed * Math.sin(r) + lift;
        double x = 0, y = 0;
        for (int k = 0; k < MAX_TICKS; k++) {
            if (vx <= 1e-6) break;
            double nx = x + vx, ny = y + vy;
            if (nx >= dist) {
                double f = (dist - x) / (nx - x);
                return new double[]{y + (ny - y) * f, k + f};
            }
            x = nx;
            y = ny;
            vx *= DRAG;
            vy = vy * DRAG - GRAVITY;
        }
        return new double[]{Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY};
    }

    /** Where a target's box is {@code tick} ticks after the arrow leaves. */
    @FunctionalInterface
    public interface BoxPath {
        AABB at(int tick);
    }

    /**
     * Fly the arrow for real — the shooter's rotation, speed and push, through the world's blocks —
     * and say whether it meets the target's box (wherever {@code boxes} has it each tick) before it
     * meets a wall. The box counts slightly bigger than it is, as the server's own test does.
     */
    public static boolean hits(Level level, Entity shooter, float yaw, float pitch, double speed, Vec3 push, BoxPath boxes) {
        if (speed <= 0) return false;
        Vec3 pos = origin(shooter);
        Vec3 v = direction(yaw, pitch).scale(speed).add(push);
        for (int k = 0; k < MAX_TICKS; k++) {
            Vec3 next = pos.add(v);
            AABB box = boxes.at(k + 1).inflate(0.1);
            Optional<Vec3> in = box.contains(pos) ? Optional.of(pos) : box.clip(pos, next);
            BlockHitResult wall = level.clip(new ClipContext(pos, next, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, shooter));
            boolean walled = wall.getType() != HitResult.Type.MISS;
            if (in.isPresent()) {
                return !walled || wall.getLocation().distanceToSqr(pos) >= in.get().distanceToSqr(pos);
            }
            if (walled) return false;
            pos = next;
            v = v.scale(DRAG).subtract(0, GRAVITY, 0);
        }
        return false;
    }
}
