package trupp.ware.util;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * Finds a teleport route for an entity through the world: a path of open spots from where it stands
 * to anywhere within {@code reach} of a target box, then cut into hops the server will accept.
 *
 * <p>The search is A* over block cells — feet at each cell's centre, kept at the same height
 * fraction as the start so a route that begins on a slab stays consistent. A cell is open when the
 * entity's box fits there. Moves are the four sides, the four diagonals (only when both corners
 * are open too, since the server's move turns a diagonal into two straight legs), and straight up
 * and down. Flying is fine: every hop claims the ground, so height costs nothing.</p>
 *
 * <p>Then the path is cut into hops, greedily taking the farthest point each hop can reach that is
 * no longer than {@code step}, drops less than {@code maxDrop}, and is clear both ways under the
 * server's own move order ({@link MoveBudget#clear}) — the trip home runs the same hops backwards.</p>
 */
public final class HopPathfinder {

    private HopPathfinder() {}

    private static final int[][] MOVES = {
            {1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1},
            {1, 0, 1}, {1, 0, -1}, {-1, 0, 1}, {-1, 0, -1},
            {0, 1, 0}, {0, -1, 0},
    };

    private record Node(int x, int y, int z, double g, double f, Node parent) {}

    /**
     * Hops from the entity's position to a spot within {@code reach} of {@code target}, the last one
     * being that spot. Empty if it is already within reach; null if no route was found.
     */
    public static List<Vec3> route(Entity e, AABB target, double reach, double maxRange,
                                   double step, double maxDrop, int maxNodes) {
        Vec3 start = e.position();
        double eye = e.getEyeHeight();
        if (distTo(target, start.add(0, eye, 0)) <= reach) return Collections.emptyList();

        double frac = start.y - Math.floor(start.y);
        int sx = (int) Math.floor(start.x), sy = (int) Math.floor(start.y), sz = (int) Math.floor(start.z);
        Map<Long, Boolean> open = new HashMap<>();
        Map<Long, Double> best = new HashMap<>();
        PriorityQueue<Node> queue = new PriorityQueue<>((a, b) -> Double.compare(a.f, b.f));
        Vec3 tc = target.getCenter();

        Node first = new Node(sx, sy, sz, 0, 0, null);
        queue.add(first);
        best.put(key(sx, sy, sz), 0.0);
        Node goal = null;
        int expanded = 0;

        while (!queue.isEmpty() && expanded++ < maxNodes) {
            Node n = queue.poll();
            Vec3 feet = feet(n.x, n.y, n.z, frac);
            if (n != first && distTo(target, feet.add(0, eye, 0)) <= reach) { goal = n; break; }

            for (int[] m : MOVES) {
                int nx = n.x + m[0], ny = n.y + m[1], nz = n.z + m[2];
                Vec3 nf = feet(nx, ny, nz, frac);
                if (nf.distanceTo(start) > maxRange) continue;
                if (!isOpen(e, start, nf, open, key(nx, ny, nz))) continue;
                // A diagonal is two straight legs to the server — both corners have to be open.
                if (m[0] != 0 && m[2] != 0
                        && (!isOpen(e, start, feet(n.x + m[0], n.y, n.z, frac), open, key(n.x + m[0], n.y, n.z))
                        || !isOpen(e, start, feet(n.x, n.y, n.z + m[2], frac), open, key(n.x, n.y, n.z + m[2])))) {
                    continue;
                }
                double g = n.g + ((m[0] != 0 && m[2] != 0) ? 1.414 : 1.0);
                long k = key(nx, ny, nz);
                Double seen = best.get(k);
                if (seen != null && seen <= g) continue;
                best.put(k, g);
                double h = Math.max(0, nf.add(0, eye, 0).distanceTo(tc) - reach);
                queue.add(new Node(nx, ny, nz, g, g + h, n));
            }
        }
        if (goal == null) return null;

        // Walk back from the goal; the start cell is replaced by where the entity really stands.
        List<Vec3> path = new ArrayList<>();
        for (Node n = goal; n != null; n = n.parent) path.add(feet(n.x, n.y, n.z, frac));
        Collections.reverse(path);
        path.set(0, start);
        return cut(e, start, path, step, maxDrop);
    }

    /** Greedy: from each point, hop to the farthest later point the server will take — both ways. */
    private static List<Vec3> cut(Entity e, Vec3 start, List<Vec3> path, double step, double maxDrop) {
        List<Vec3> hops = new ArrayList<>();
        int i = 0;
        int window = (int) Math.ceil(step) * 2 + 2;   // path points are at most ~1.4 apart
        while (i < path.size() - 1) {
            int found = -1;
            for (int j = Math.min(path.size() - 1, i + window); j > i; j--) {
                Vec3 a = path.get(i), b = path.get(j);
                if (a.distanceTo(b) > step) continue;
                if (a.y - b.y > maxDrop || b.y - a.y > maxDrop) continue;   // either way is a drop
                Vec3 d = b.subtract(a);
                if (!MoveBudget.clear(e, boxAt(e, start, a), d)) continue;
                if (!MoveBudget.clear(e, boxAt(e, start, b), d.reverse())) continue;
                found = j;
                break;
            }
            if (found < 0) return null;
            hops.add(path.get(found));
            i = found;
        }
        return hops;
    }

    private static boolean isOpen(Entity e, Vec3 start, Vec3 feet, Map<Long, Boolean> cache, long key) {
        Boolean v = cache.get(key);
        if (v == null) {
            v = e.level().noCollision(e, boxAt(e, start, feet));
            cache.put(key, v);
        }
        return v;
    }

    /** The entity's box with its feet at {@code feet}. */
    public static AABB boxAt(Entity e, Vec3 start, Vec3 feet) {
        return e.getBoundingBox().move(feet.subtract(start));
    }

    private static Vec3 feet(int x, int y, int z, double frac) {
        return new Vec3(x + 0.5, y + frac, z + 0.5);
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    public static double distTo(AABB b, Vec3 v) {
        double dx = Math.max(Math.max(b.minX - v.x, 0), v.x - b.maxX);
        double dy = Math.max(Math.max(b.minY - v.y, 0), v.y - b.maxY);
        double dz = Math.max(Math.max(b.minZ - v.z, 0), v.z - b.maxZ);
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
}
