package trupp.ware.util;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * How far one movement packet may take you from where the server had you when its tick started.
 *
 * <p>The server measures every move packet from that tick-start spot, and allows a squared distance
 * that grows with the number of move packets it has had from you that tick:</p>
 * <ul>
 *   <li><b>Vanilla</b>: 100 × n, and past five packets n drops back to one — so about 22 blocks at
 *       most, reached by sending empty "still here" packets first;</li>
 *   <li><b>Paper</b>/Spigot: (10 × n)², so each extra packet buys ten more blocks.</li>
 * </ul>
 * <p>A packet back to the tick-start spot is distance zero and always passes, whatever the count.</p>
 */
public final class MoveBudget {

    private MoveBudget() {}

    /** {@code packets} move packets this tick, the far one last; it may go {@code reach} blocks. */
    public record Plan(int packets, double reach) {}

    /** The fewest packets that let one packet go {@code want} blocks — or as far as the server allows. */
    public static Plan plan(double want, boolean paper) {
        int n;
        double allowed;
        if (paper) {
            n = Math.min(20, Math.max(1, (int) Math.ceil(want / 10.0)));
            allowed = 10.0 * n;
        } else {
            n = Math.min(5, Math.max(1, (int) Math.ceil(want * want / 100.0)));
            allowed = Math.sqrt(100.0 * n);
        }
        // A hair under the limit: the tick-start spot can be a fraction off where we think it is.
        return new Plan(n, allowed - 0.05);
    }

    /**
     * Would the server's move get {@code box} by {@code delta} untouched? The server does not move in
     * a straight line: it resolves Y first, then the longer horizontal axis, then the shorter. Anything
     * in the way stops it short, which reads as "moved wrongly" and gets you set back.
     */
    public static boolean clear(Entity e, AABB box, Vec3 delta) {
        AABB b = box;
        if (delta.y != 0) {
            if (!e.level().noCollision(e, b.expandTowards(0, delta.y, 0))) return false;
            b = b.move(0, delta.y, 0);
        }
        boolean zFirst = Math.abs(delta.x) < Math.abs(delta.z);
        double first = zFirst ? delta.z : delta.x;
        double second = zFirst ? delta.x : delta.z;
        if (first != 0) {
            AABB step = zFirst ? b.expandTowards(0, 0, first) : b.expandTowards(first, 0, 0);
            if (!e.level().noCollision(e, step)) return false;
            b = zFirst ? b.move(0, 0, first) : b.move(first, 0, 0);
        }
        if (second != 0) {
            AABB step = zFirst ? b.expandTowards(second, 0, 0) : b.expandTowards(0, 0, second);
            if (!e.level().noCollision(e, step)) return false;
        }
        return true;
    }
}
