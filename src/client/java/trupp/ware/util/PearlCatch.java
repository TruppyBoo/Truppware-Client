package trupp.ware.util;

/**
 * Pearl catch: a pearl that runs into a wind charge teleports you to where it was, in mid-air. This
 * finds a pearl throw and a wind charge throw that meet above a target. Pure math, no game classes,
 * so the offline sim can run it. The physics are 1.21.11's, read off the game code:
 * <ul>
 * <li>Pearl: spawns 0.1 below your eye. Each tick v.y -= 0.03, v *= 0.99, then it moves, hit-testing
 *     the move. On a hit it teleports you to where it was at the start of that tick.</li>
 * <li>Wind charge: spawns at your eye. Constant velocity: no gravity, no drag. A pearl can hit it
 *     (it's a redirectable projectile); it can't hit a pearl.</li>
 * <li>Both: 1.5 blocks a tick, plus your own movement (its vertical part only while airborne).</li>
 * <li>The pearl's move hits the charge's box inflated by min(0.3, (pearl tick - 2) / 20). The pearl
 *     was thrown first, so it ticks first: it sees the charge where it ended the tick before.</li>
 * </ul>
 */
public final class PearlCatch {

    private PearlCatch() {}

    private static final double SPEED = 1.5, GRAVITY = 0.03, DRAG = 0.99;
    /** The charge's box around its position: 0.3125 wide, from 0.15 below to 0.1625 above. */
    private static final double HALF_W = 0.15625, BELOW = 0.15, ABOVE = 0.1625, CENTRE = (ABOVE - BELOW) / 2;

    /**
     * Throw the pearl at (pearlYaw, pearlPitch) and the wind charge aimed by {@link #windAim}, in the
     * order and {@link #gap} {@code lead} says. On the pearl's {@code catchTick}th tick it hits the
     * charge, {@code windTicks} ticks into its flight at (qx, qy, qz), and you're teleported to
     * (tx, ty, tz). {@code error}: how far that is sideways from the target, by then.
     *
     * <p>{@code lead}: the charge's ticks done minus the pearl's, as the pearl ticks. Whatever is
     * thrown first ticks first, so the same tick gives two: -1 (pearl first) and 0 (charge first).
     * Below -1 the charge goes -1 - lead ticks after the pearl; above 0, lead ticks before it.</p>
     */
    public record Plan(float pearlYaw, float pearlPitch, int lead, int windTicks, int catchTick,
                       double qx, double qy, double qz, double tx, double ty, double tz, double error, int misses) {

        public boolean windFirst() {
            return lead >= 0;
        }

        /** Ticks between the first throw and the second. */
        public int gap() {
            return lead >= 0 ? lead : -1 - lead;
        }

        /** The wind charge's yaw and pitch, thrown from eye (ex, ey, ez) while moving (mx, my, mz) a tick. */
        public float[] windAim(double ex, double ey, double ez, double mx, double my, double mz) {
            return rotation(qx - ex - windTicks * mx, qy - ey - windTicks * my, qz - ez - windTicks * mz);
        }
    }

    /**
     * The best plan to land over the target, {@code minAbove} to {@code maxAbove} over their feet and
     * the higher the better, or null if there's none.
     *
     * @param e  your eye position
     * @param m  your movement last tick (y = 0 on the ground); the server adds it to both throws
     * @param t  the target's feet; {@code tv} its movement a tick, assumed to carry on
     * @param radius how far to the side of them still counts, along x and along z: 2.5 is a 5x5 square
     * @param minGap fewest ticks between the throws: 1 when each needs its own tick
     */
    public static Plan solve(double ex, double ey, double ez, double mx, double my, double mz,
                             double tx, double ty, double tz, double tvx, double tvz,
                             double minAbove, double maxAbove, double radius, int minGap, int maxDelay) {
        double floor = ty + minAbove, ceil = ty + maxAbove;
        Plan best = null;
        int eta = 10;
        // Aim at where they'll be by the catch; the second pass uses the first pass's flight time.
        for (int pass = 0; pass < 2; pass++) {
            double ax = tx + tvx * eta - ex, az = tz + tvz * eta - ez;
            float yaw = (float) Math.toDegrees(Math.atan2(-ax, az));
            for (int tenth = -899; tenth <= 300; tenth++) {
                Plan p = tryPitch(yaw, tenth / 10f, ex, ey, ez, mx, my, mz, tx, floor, ceil, tz, tvx, tvz, radius, minGap, maxDelay,
                        best == null ? Double.MAX_VALUE : score(best, floor));
                if (p != null && (best == null || score(p, floor) < score(best, floor))) best = p;
            }
            if (best == null) return null;
            eta = best.catchTick();
        }
        return best;
    }

    /**
     * Lower is better. Mostly: how many of {@link #SAMPLES} spread draws miss (landing outside the
     * radius, or outside the heights). Then height: 20 blocks higher is worth a miss. Then how far
     * off to the side, then fewer ticks between the throws, which is fewer chances for lag to pull
     * them apart.
     */
    private static double score(Plan p, double floor) {
        return p.misses() + cost(p.error(), p.ty() - floor, p.gap());
    }

    /** {@link #score} without the misses: what a plan scores at best, before the samples are run. */
    private static double cost(double side, double rise, int gap) {
        return 0.3 * side - 0.05 * rise + 0.1 * gap;
    }

    /**
     * Each throw is nudged off its aim at random: triangle(0, 0.0172275) per axis. A fixed set of
     * draws, so every plan is judged against the same luck.
     */
    private static final double[][] SAMPLES = new double[24][];
    static {
        java.util.Random r = new java.util.Random(1);
        for (int k = 0; k < SAMPLES.length; k++) {
            SAMPLES[k] = new double[6];
            for (int a = 0; a < 6; a++) SAMPLES[k][a] = 0.0172275 * (r.nextDouble() - r.nextDouble());
        }
    }

    /**
     * How many of the sample draws fail to land you over the target: within {@code radius} of where
     * they'll be by then (wx0, wz0 moving tvx, tvz a tick), between {@code floor} and {@code ceil}.
     */
    private static int misses(Plan p, double ex, double ey, double ez, double mx, double my, double mz,
                              double wx0, double floor, double ceil, double wz0, double tvx, double tvz, double radius) {
        int miss = 0;
        double[] at = new double[3];
        for (double[] s : SAMPLES) {
            int k = firstHit(p, ex, ey, ez, mx, my, mz, new double[]{s[0], s[1], s[2]}, new double[]{s[3], s[4], s[5]}, at);
            if (k < 0 || at[1] < floor || at[1] > ceil || !inside(at[0] - wx0 - tvx * k, at[2] - wz0 - tvz * k, radius)) miss++;
        }
        return miss;
    }

    /** Within {@code r} along x and along z: a (2r)-wide square, so 2.5 is 5x5. */
    private static boolean inside(double dx, double dz, double r) {
        return Math.abs(dx) <= r && Math.abs(dz) <= r;
    }

    /** {@code beat}: the best score so far; candidates that can't beat it skip the samples. */
    private static Plan tryPitch(float yaw, float pitch, double ex, double ey, double ez,
                                 double mx, double my, double mz, double wx0, double floor, double ceil, double wz0,
                                 double tvx, double tvz, double radius, int minGap, int maxDelay, double beat) {
        double[] d = direction(yaw, pitch);
        double px = ex, py = ey - 0.1, pz = ez;
        double vx = d[0] * SPEED + mx, vy = d[1] * SPEED + my, vz = d[2] * SPEED + mz;
        Plan best = null;
        double[] at = new double[3];
        for (int j = 1; j <= 140; j++) {
            vy -= GRAVITY;
            vx *= DRAG; vy *= DRAG; vz *= DRAG;
            double nx = px + vx, ny = py + vy, nz = pz + vz;
            // Aim the charge onto this tick's move. Flat throws fly the two side by side, so the pearl
            // often clips the charge a few ticks before that: aim a few ticks past the target and let
            // the replay say where the catch really lands. Only ticks near over the target can land there.
            if (py > floor - 4 && py < ceil + 8 && sq(px - wx0 - tvx * j) + sq(pz - wz0 - tvz * j) < sq(radius + 7)) {
                double ra = Math.sqrt(sq(px - ex) + sq(py - ey) + sq(pz - ez));
                double rb = Math.sqrt(sq(nx - ex) + sq(ny - ey) + sq(nz - ez));
                // The charge covers 1.5 a tick, so only the one or two flight times that put it on this
                // move are worth trying.
                int iLo = (int) Math.floor((Math.min(ra, rb) - 0.5) / SPEED), iHi = (int) Math.ceil((Math.max(ra, rb) + 0.5) / SPEED);
                for (int i = Math.max(1, iLo); i <= iHi; i++) {
                    int lead = i - j;
                    int gap = lead >= 0 ? lead : -1 - lead;
                    if (gap < minGap || gap > maxDelay) continue;
                    // The charge's box centre, i ticks out, has to be somewhere on this tick's move.
                    double kx = ex + i * mx, ky = ey + i * my + CENTRE, kz = ez + i * mz;
                    double s = crossing(px, py, pz, nx, ny, nz, kx, ky, kz, SPEED * i);
                    if (Double.isNaN(s)) continue;
                    double cx = px + (nx - px) * s, cy = py + (ny - py) * s, cz = pz + (nz - pz) * s;
                    Plan p = new Plan(yaw, pitch, lead, i, j, cx, cy - CENTRE, cz, px, py, pz, 0, 0);
                    int hit = firstHit(p, ex, ey, ez, mx, my, mz, null, null, at);
                    if (hit < 0) continue;
                    double dx = at[0] - wx0 - tvx * hit, dz = at[2] - wz0 - tvz * hit;
                    if (!inside(dx, dz, radius) || at[1] < floor || at[1] > ceil) continue;
                    double side = Math.sqrt(dx * dx + dz * dz);
                    double bar = Math.min(beat, best == null ? Double.MAX_VALUE : score(best, floor));
                    if (cost(side, at[1] - floor, gap) >= bar) continue;
                    p = new Plan(yaw, pitch, lead, i, hit, cx, cy - CENTRE, cz, at[0], at[1], at[2], side, 0);
                    p = new Plan(yaw, pitch, lead, i, hit, cx, cy - CENTRE, cz, at[0], at[1], at[2], side,
                            misses(p, ex, ey, ez, mx, my, mz, wx0, floor, ceil, wz0, tvx, tvz, radius));
                    if (score(p, floor) < bar) best = p;
                }
            }
            if (vy < 0 && ny < floor - 8) break;   // well below the floor and dropping
            px = nx; py = ny; pz = nz;
        }
        return best;
    }

    /**
     * Where along the move a→b the point sits {@code r} from k, as a fraction 0..1, or NaN. A near
     * miss at either end (under 0.35, inside the box's reach) counts: {@link #firstHit} decides.
     */
    private static double crossing(double ax, double ay, double az, double bx, double by, double bz,
                                   double kx, double ky, double kz, double r) {
        double fa = Math.sqrt(sq(ax - kx) + sq(ay - ky) + sq(az - kz)) - r;
        double fb = Math.sqrt(sq(bx - kx) + sq(by - ky) + sq(bz - kz)) - r;
        if ((fa > 0) == (fb > 0)) {
            if (Math.min(Math.abs(fa), Math.abs(fb)) > 0.35) return Double.NaN;
            return Math.abs(fa) < Math.abs(fb) ? 0 : 1;
        }
        double lo = 0, hi = 1;
        for (int it = 0; it < 40; it++) {
            double mid = (lo + hi) / 2;
            double f = Math.sqrt(sq(ax + (bx - ax) * mid - kx) + sq(ay + (by - ay) * mid - ky) + sq(az + (bz - az) * mid - kz)) - r;
            if ((f > 0) == (fa > 0)) lo = mid; else hi = mid;
        }
        return (lo + hi) / 2;
    }

    /**
     * Replays both throws tick by tick the way the server runs them. Returns the pearl tick it first
     * hits the charge on, or -1. Public for the offline sim.
     */
    public static int firstHit(Plan p, double ex, double ey, double ez, double mx, double my, double mz) {
        return firstHit(p, ex, ey, ez, mx, my, mz, null, null, null);
    }

    /**
     * {@link #firstHit} with the throws' random spread added (unit-vector offsets, or null). On a hit,
     * {@code at} (if given) gets where the pearl teleports you.
     */
    public static int firstHit(Plan p, double ex, double ey, double ez, double mx, double my, double mz,
                               double[] pearlSpread, double[] windSpread, double[] at) {
        double[] d = direction(p.pearlYaw(), p.pearlPitch());
        float[] wa = p.windAim(ex, ey, ez, mx, my, mz);
        double[] u = direction(wa[0], wa[1]);
        if (pearlSpread != null) for (int k = 0; k < 3; k++) d[k] += pearlSpread[k];
        if (windSpread != null) for (int k = 0; k < 3; k++) u[k] += windSpread[k];
        double px = ex, py = ey - 0.1, pz = ez;
        double vx = d[0] * SPEED + mx, vy = d[1] * SPEED + my, vz = d[2] * SPEED + mz;
        double ux = u[0] * SPEED + mx, uy = u[1] * SPEED + my, uz = u[2] * SPEED + mz;
        for (int k = 1; k <= p.catchTick() + 10; k++) {
            vy -= GRAVITY;
            vx *= DRAG; vy *= DRAG; vz *= DRAG;
            int n = k + p.lead();   // charge ticks done when the pearl does its kth
            if (n >= 0) {
                double cx = ex + n * ux, cy = ey + n * uy, cz = ez + n * uz;
                double g = Math.max(0, Math.min(0.3, (k - 2) / 20.0));
                if (clips(px, py, pz, vx, vy, vz,
                        cx - HALF_W - g, cy - BELOW - g, cz - HALF_W - g,
                        cx + HALF_W + g, cy + ABOVE + g, cz + HALF_W + g)) {
                    if (at != null) { at[0] = px; at[1] = py; at[2] = pz; }
                    return k;
                }
            }
            px += vx; py += vy; pz += vz;
        }
        return -1;
    }

    /** AABB.clip: does the move from (sx, sy, sz) by (dx, dy, dz) enter the box? Starting inside doesn't count. */
    private static boolean clips(double sx, double sy, double sz, double dx, double dy, double dz,
                                 double x0, double y0, double z0, double x1, double y1, double z1) {
        double tin = Double.NEGATIVE_INFINITY, tout = Double.POSITIVE_INFINITY;
        double[] s = {sx, sy, sz}, dd = {dx, dy, dz}, lo = {x0, y0, z0}, hi = {x1, y1, z1};
        for (int a = 0; a < 3; a++) {
            if (Math.abs(dd[a]) < 1.0e-7) {
                if (s[a] < lo[a] || s[a] > hi[a]) return false;
                continue;
            }
            double t0 = (lo[a] - s[a]) / dd[a], t1 = (hi[a] - s[a]) / dd[a];
            tin = Math.max(tin, Math.min(t0, t1));
            tout = Math.min(tout, Math.max(t0, t1));
        }
        return tin <= tout && tin > 0 && tin < 1;
    }

    /** Minecraft's look vector for a yaw and pitch, in degrees. */
    public static double[] direction(float yaw, float pitch) {
        double y = Math.toRadians(yaw), x = Math.toRadians(pitch);
        return new double[]{-Math.sin(y) * Math.cos(x), -Math.sin(x), Math.cos(y) * Math.cos(x)};
    }

    /** The yaw and pitch that look along (x, y, z). */
    public static float[] rotation(double x, double y, double z) {
        return new float[]{(float) Math.toDegrees(Math.atan2(-x, z)),
                (float) Math.toDegrees(-Math.atan2(y, Math.sqrt(x * x + z * z)))};
    }

    private static double sq(double v) {
        return v * v;
    }
}
