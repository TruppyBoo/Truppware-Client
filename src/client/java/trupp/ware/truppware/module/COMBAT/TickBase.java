package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventPacket;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.PacketDih;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.NumberSetting;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * TickBase — bank ticks while someone closes in, then spend them all at once to be on them first.
 *
 * <p>Charge: while an enemy is between BurstRange and ChargeRange, your player simply doesn't tick:
 * no movement, no tick end — nothing goes out, so to the server you've just paused (lag). Every
 * paused tick is one banked. Release: when they reach BurstRange (or the bank is full, or the moment
 * passes), the next frame runs all the banked ticks back to back — every one a real tick of your own
 * movement, so you cover the gap in an instant.</p>
 *
 * <p>Why Grim's Timer lets it through: its balance gains 50 ms per movement packet and flags once it
 * gets ahead of real time; the floor it can't fall below only moves when a ping reply arrives after
 * a movement packet. Paused, you send no movement, so the floor stays where you paused and the time
 * piles up. The burst runs inside one frame — no ping is answered in between — and spends one tick
 * less than was banked, so the balance lands just under real time. TimerLimit caps that window at
 * 1 s of held ping replies, hence MaxTicks tops out at 18.</p>
 *
 * <p>While charging, everything you'd send — clicks, swings, slot changes, ping replies — is held
 * back, then let out right before the burst with the ping replies first. Grim's Post check flags an
 * action that comes after a movement tick but before the next ping reply; replies first means none
 * can. Don't run this with FakeLag or HighJump holding packets at the same time.</p>
 */
public class TickBase extends Module {

    public static TickBase instance;

    private final Minecraft mc = Minecraft.getInstance();

    /** The most ticks to bank before letting go (18 = 900 ms, inside Grim's 1 s ping-abuse cap). */
    public NumberSetting maxTicks = new NumberSetting("MaxTicks", 2, 18, 10, 1);
    /** Start banking once an enemy is this close... */
    public NumberSetting chargeRange = new NumberSetting("ChargeRange", 3, 10, 7, 0.5);
    /** ...and spend it all once they're this close. */
    public NumberSetting burstRange = new NumberSetting("BurstRange", 2, 6, 3.6, 0.1);
    /** Only bank while you're walking forward — the burst then carries you at them. */
    public BooleanSetting onlyMoving = new BooleanSetting("OnlyMoving", true);
    /** Rest between bursts (ms), so the server's clock settles before the next bank. */
    public NumberSetting cooldown = new NumberSetting("Cooldown", 0, 3000, 600, 50);

    /** Ticks banked so far. */
    private int charged = 0;
    /** This tick is a paused one (read by the LocalPlayer tick hook and the tick-end packet). */
    private boolean frozen = false;
    /** Spend the bank at the start of the next frame. */
    private boolean releaseRequested = false;
    /** Ticks of the current burst still to run (none of them pause). */
    private int burstLeft = 0;
    /** Ticks the burst frame runs — the frame loop's cap is lifted to this. */
    private int frameTicks = 0;
    private long cooldownUntil = 0;
    /** What the charge held back, in order. */
    private final ConcurrentLinkedQueue<Packet<?>> held = new ConcurrentLinkedQueue<>();

    public TickBase() {
        super("TickBase", Category.COMBAT, "Banks ticks as an enemy closes in, then spends them at once", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(maxTicks, chargeRange, burstRange, onlyMoving, cooldown);
        instance = this;
    }

    // ------------------------------------------------------------------ hooks

    /** MixinLocalPlayer: skip the player's tick — this one is being banked. */
    public static boolean frozen() {
        TickBase t = instance;
        return t != null && t.toggled && t.frozen;
    }

    /**
     * Minecraft.runTick, on the frame's tick count: if a release is waiting, let the held packets
     * out (ping replies first) and add the banked ticks to this frame. All of them run back to back.
     */
    public static int adjustTicks(int ticks) {
        TickBase t = instance;
        if (t == null) return ticks;
        t.frameTicks = 0;
        if (!t.toggled || !t.releaseRequested) return ticks;
        t.releaseRequested = false;
        t.flushHeld();
        // One tick short of the bank: the balance lands 50 ms under real time instead of on it.
        int extra = Math.max(0, t.charged - 1);
        t.charged = 0;
        t.frozen = false;
        t.burstLeft = ticks + extra;
        t.frameTicks = ticks + extra;
        t.cooldownUntil = System.currentTimeMillis() + (long) t.cooldown.getNum();
        return ticks + extra;
    }

    /** Minecraft.runTick, on the frame loop's "at most 10 ticks" cap: lifted for a burst frame. */
    public static int frameCap(int cap) {
        TickBase t = instance;
        return t != null && t.frameTicks > 0 ? Math.max(cap, t.frameTicks) : cap;
    }

    // ------------------------------------------------------------------ module

    @Override
    public void onEvent(Event e, Timing time) {
        if (e instanceof EventPacket pe) {
            onPacket(pe);
            return;
        }
        if (!(e instanceof EventTick) || time != Timing.PRE) return;

        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) {
            reset();
            return;
        }
        if (burstLeft > 0) {          // a burst tick: run it for real
            burstLeft--;
            frozen = false;
            return;
        }
        if (releaseRequested) {       // the release is due next frame: keep this tick banked too
            frozen = true;
            charged++;
            return;
        }

        boolean charging = charged > 0;
        Player target = target(p);
        double d = target == null ? Double.MAX_VALUE : distance(p, target);
        boolean keepCharging = target != null && d <= chargeRange.getNum() && d > burstRange.getNum()
                && charged < (int) maxTicks.getNum() && stateOk(p)
                && (!onlyMoving.isEnabled() || mc.options.keyUp.isDown())
                && !(Aura.enabled && Aura.currentTargetInRange);

        if (charging && !keepCharging) {
            // In range, bank full, or the chance is gone: spend it. This tick is banked as well, so
            // no movement goes out between here and the burst.
            releaseRequested = true;
            frozen = true;
            charged++;
            return;
        }
        if (!charging && keepCharging && System.currentTimeMillis() < cooldownUntil) {
            frozen = false;
            return;
        }
        frozen = keepCharging;
        if (frozen) charged++;
    }

    private void onPacket(EventPacket pe) {
        Packet<?> p = pe.getPacket();
        if (pe.getPacketDih() == PacketDih.INCOMING) {
            // Teleported mid-charge: stop banking at once rather than answer it a second late.
            if (p instanceof ClientboundPlayerPositionPacket && charged > 0) releaseRequested = true;
            return;
        }
        if (!holding()) return;
        pe.canceled = true;
        // A paused tick never happened, so neither did its end.
        if (p instanceof ServerboundClientTickEndPacket) return;
        held.add(p);
    }

    /** From the first paused tick until the release sends it all. */
    private boolean holding() {
        return charged > 0 || releaseRequested;
    }

    /** Held packets out, ping replies and keep-alives first, past our own send hook. */
    private void flushHeld() {
        if (held.isEmpty()) return;
        List<Packet<?>> all = new ArrayList<>();
        Packet<?> p;
        while ((p = held.poll()) != null) all.add(p);
        if (mc.player == null || mc.player.connection == null) return;
        var conn = mc.player.connection.getConnection();
        for (Packet<?> q : all) {
            if (q instanceof ServerboundPongPacket || q instanceof ServerboundKeepAlivePacket) conn.send(q);
        }
        for (Packet<?> q : all) {
            if (!(q instanceof ServerboundPongPacket) && !(q instanceof ServerboundKeepAlivePacket)) conn.send(q);
        }
    }

    /** Aura's target if it has one, otherwise the nearest player. */
    private Player target(LocalPlayer p) {
        if (Aura.enabled && Aura.currentTarget instanceof Player t && t.isAlive()) return t;
        Player best = null;
        double bestD = Double.MAX_VALUE;
        for (Player o : mc.level.players()) {
            if (o == p || !o.isAlive() || o.isSpectator()) continue;
            double d = distance(p, o);
            if (d < bestD) { bestD = d; best = o; }
        }
        return best;
    }

    /** Eye to the nearest point of their hitbox — the distance Aura and the server measure. */
    private static double distance(LocalPlayer p, Player o) {
        Vec3 e = p.getEyePosition();
        AABB b = o.getBoundingBox();
        double dx = Math.max(b.minX - e.x, Math.max(0, e.x - b.maxX));
        double dy = Math.max(b.minY - e.y, Math.max(0, e.y - b.maxY));
        double dz = Math.max(b.minZ - e.z, Math.max(0, e.z - b.maxZ));
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /** Nothing that pausing would break or that Grim treats differently. */
    private boolean stateOk(LocalPlayer p) {
        return mc.screen == null && !p.isPassenger() && !p.isFallFlying() && !p.isInWater() && !p.isInLava()
                && !p.getAbilities().flying && !p.isSpectator() && p.isAlive();
    }

    private void reset() {
        held.clear();
        charged = 0;
        frozen = false;
        releaseRequested = false;
        burstLeft = 0;
        frameTicks = 0;
    }

    @Override
    public void OnDisable() {
        // Turned off mid-charge: let everything held go; the bank itself is simply dropped.
        flushHeld();
        reset();
    }
}
