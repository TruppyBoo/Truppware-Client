package trupp.ware.util;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.camel.Camel;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.animal.happyghast.HappyGhast;
import net.minecraft.world.entity.animal.nautilus.AbstractNautilus;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.monster.Strider;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.AABB;

/**
 * When Grim 2.0 stops being strict about how you move — read from its own source.
 *
 * <p><b>Hard-collision slack.</b> Any boat, shulker or happy ghast within 1 block of your hitbox
 * ({@code UncertaintyHandler.hasHardCollision}) switches on {@code reduceOffset}'s boat allowance for
 * that tick and the 3 after it: 1.2 blocks off the movement offset. Its knockback, explosion and
 * NoSlow checks run their offsets through the same function — but squared, so there the 1.2 forgives
 * any miss under ~1.1 blocks: a whole ignored knockback.</p>
 *
 * <p><b>Not simulated.</b> With server-granted flight, or riding anything other than a boat, horse
 * (donkey, mule, llama...), camel, pig, strider, nautilus or happy ghast, Grim doesn't predict your
 * movement at all that tick — so there's no knockback to check either.</p>
 *
 * <p>Call {@link #tick} once a client tick (Velocity and Speed do); the result is cached for the
 * network thread.</p>
 */
public final class GrimSlack {

    private GrimSlack() {}

    /**
     * How far round your hitbox we count. Grim uses 1.0 against where IT has the entity (the server's
     * position, with interpolation leeway); ours is the interpolated one, so leave a margin.
     */
    private static final double REACH = 0.85;
    /** Grim keeps the allowance 3 ticks after the last touch; we trust 2. */
    private static final int TAIL = 2;

    private static int lastNearTick = Integer.MIN_VALUE;
    private static int lastTick = Integer.MIN_VALUE;
    private static volatile boolean cachedSlack, cachedUnsimulated;

    /** Once a tick, main thread. */
    public static void tick() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) {
            cachedSlack = cachedUnsimulated = false;
            return;
        }
        if (p.tickCount == lastTick) return;
        lastTick = p.tickCount;
        if (nearHardEntity(p)) lastNearTick = p.tickCount;
        cachedSlack = p.tickCount - lastNearTick <= TAIL;
        cachedUnsimulated = unsimulated(p);
    }

    /** Grim's 1.2 allowance is live this tick. */
    public static boolean slack() {
        return cachedSlack;
    }

    /** Grim isn't simulating this tick at all. */
    public static boolean unsimulated() {
        return cachedUnsimulated;
    }

    /** Either: ignoring a knockback right now costs nothing. */
    public static boolean knockbackFree() {
        return cachedSlack || cachedUnsimulated;
    }

    /** A boat, shulker or happy ghast within Grim's window — not the one we ride, nor its passengers. */
    public static boolean nearHardEntity(LocalPlayer p) {
        Entity vehicle = p.getVehicle();
        AABB box = p.getBoundingBox().inflate(REACH);
        return !Minecraft.getInstance().level.getEntities(p, box, e ->
                (e instanceof AbstractBoat || e instanceof Shulker || e instanceof HappyGhast)
                        && e != vehicle && (vehicle == null || !vehicle.hasPassenger(e))
                        && e.getBoundingBox().intersects(box)).isEmpty();
    }

    private static boolean unsimulated(LocalPlayer p) {
        if (p.getAbilities().flying) return true;
        Entity v = p.getVehicle();
        if (v == null) return false;
        return !(v instanceof AbstractBoat || v instanceof AbstractHorse || v instanceof Camel || v instanceof Pig
                || v instanceof Strider || v instanceof AbstractNautilus || v instanceof HappyGhast);
    }
}
