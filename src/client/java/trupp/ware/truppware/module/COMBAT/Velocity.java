package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetHealthPacket;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.damagesource.DamageSource;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventKnockback;
import trupp.ware.event.events.EventMovementInput;
import trupp.ware.event.events.EventPacket;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.PacketDih;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;

import java.util.Arrays;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;

public class Velocity extends Module {

    public ModeSetting mode = new ModeSetting("Mode", Arrays.asList("Jump", "Cancel", "Delay"));
    public NumberSetting chance = new NumberSetting("Chance", 0, 100, 50, 1); // min=0, max=100, default=50, increment=1
    /** Delay mode: how long the knockback packet is held before it's applied (ms). Ignored when
     *  GrimSafe is on. Anything past ~1 tick is a prediction offset on a Grim server. */
    public NumberSetting delay = new NumberSetting("Delay", 0, 1000, 200, 25);
    /**
     * Delay mode: clamp the hold to the ONE tick Grim genuinely cannot be certain about.
     *
     * <p>Grim brackets every knockback with transactions — it pings before and after sending the
     * velocity, and the moment you ack the second one the knockback is certain, so still not having
     * taken it is a straight prediction offset. The only free window is before that ack. Because we
     * capture on the network thread and replay on the tick, holding for 0ms already lands the
     * knockback on the very next tick, which sits inside that window. You get one tick of hitting
     * before it lands, and Grim has nothing to compare against. Turn this off only on servers
     * without prediction-based anticheat (Watchdog), where the longer Delay is worth using.</p>
     */
    public BooleanSetting grimSafe = new BooleanSetting("GrimSafe", true);

    /** Prevents multiple jumps per hit */
    private boolean jumpedThisHit = false;

    private final Random random = new Random();

    /** A held knockback packet plus the time it arrived. */
    private record HeldKb(Packet<?> packet, long time) {}

    /** Held knockback. Filled on the NETWORK thread, drained on the MAIN thread (packet handlers must
     *  run there), so it has to be a concurrent queue. */
    private final Queue<HeldKb> heldKb = new ConcurrentLinkedQueue<>();
    /** True while replaying, so a replayed packet can't be re-held. */
    private boolean releasing = false;
    private static final int MAX_HELD = 32;

    public Velocity() {
        super("Velocity", Category.COMBAT, "Modify incoming knockback", -1);
        addSettings(mode, chance, delay, grimSafe);
    }

    /**
     * Replay any knockback that has been held longer than the configured delay. Runs from the tick so
     * we're on the main thread. Nothing is ever discarded here — held knockback is always eventually
     * applied, which is the whole point of this mode versus Cancel.
     */
    @SuppressWarnings("unchecked")
    private void releaseDueKb() {
        if (heldKb.isEmpty()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.player.connection == null) { heldKb.clear(); return; }

        long now = System.currentTimeMillis();
        // GrimSafe: no extra wait at all. The capture-on-netty / replay-on-tick split already defers
        // the knockback to the next tick, which is the whole window Grim can't resolve — stretching it
        // any further is what turns a free tick into a prediction offset.
        long wait = grimSafe.isEnabled() ? 0L : (long) delay.getNum();
        ClientGamePacketListener listener = mc.player.connection;

        releasing = true;
        HeldKb head;
        while ((head = heldKb.peek()) != null) {
            if (now - head.time() < wait) break;      // still inside the delay window
            heldKb.poll();
            try {
                ((Packet<ClientGamePacketListener>) head.packet()).handle(listener);
            } catch (Exception ignored) {
                // Stale packet against a torn-down world; dropping it is correct.
            }
        }
        releasing = false;
    }

    /** Apply everything we're holding right now (main thread only). */
    private void releaseAllKb() {
        if (heldKb.isEmpty()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.player.connection == null) { heldKb.clear(); return; }
        long old = (long) delay.getNum();
        delay.setValue(0);
        releaseDueKb();
        delay.setValue(old);
    }

    @Override
    public void onEvent(Event e, Timing time) {
        Minecraft mc = Minecraft.getInstance();
        Player player = mc.player;
        if (player == null) return;

        String current = mode.getCurrentMode();

        /* ---------------- Delay mode ----------------
         * Rather than zeroing the knockback, hold the server's velocity packet and replay it a moment
         * later — same hold-and-replay approach Backtrack uses. You still take the full knockback, it
         * just lands late, which buys the window to keep hitting. Held on the network thread, replayed
         * on the tick because vanilla packet handlers must run on the main thread. */
        if (e instanceof EventPacket pe && pe.getPacketDih() == PacketDih.INCOMING) {
            Packet<?> packet = pe.getPacket();

            // Always let these through, and drop the buffer — the world we'd replay into is gone.
            if (packet instanceof ClientboundPlayerPositionPacket
                    || packet instanceof ClientboundDisconnectPacket
                    || packet instanceof ClientboundRespawnPacket) {
                heldKb.clear();
                return;
            }
            if (packet instanceof ClientboundSetHealthPacket hp && hp.getHealth() <= 0) {
                heldKb.clear();
                return;
            }

            if (!current.equals("Delay") || releasing) return;
            if (packet instanceof ClientboundSetEntityMotionPacket motion
                    && motion.getId() == player.getId()) {
                if (heldKb.size() >= MAX_HELD) return;   // over cap -> let it through untouched
                heldKb.add(new HeldKb(packet, System.currentTimeMillis()));
                e.canceled = true;
            }
            return;
        }

        // Drain on the main thread. Not gated on the mode, so switching away from Delay while holding
        // still applies what's queued instead of silently swallowing it.
        if (e instanceof EventTick && time == Timing.PRE) {
            releaseDueKb();
        }

        /* ---------------- Cancel mode ---------------- */
        if (current.equals("Cancel")
                && e instanceof EventKnockback kb
                && time == Timing.PRE) {

            kb.setX(0);
            kb.setY(0);
            kb.setZ(0);
            return;
        }

        if (current.equals("Jump")) {
            if (e instanceof EventTick && player.hurtTime == 0) {
                jumpedThisHit = false;
            }

            if (!(e instanceof EventMovementInput movementEvent)) return;

            // Exact knockback tick
            if (player.hurtTime != 9) return;
            if (!player.onGround()) return;
            if (jumpedThisHit) return;

            DamageSource source = player.getLastDamageSource();
            if (source == null || !(source.getEntity() instanceof LivingEntity)) return;

            // Check chance
            int roll = random.nextInt(101); // 0 to 100 inclusive
            if (roll > chance.getNum()) return; // Only jump if roll is within chance

            // ONE precise jump
            movementEvent.setJump(true);
            jumpedThisHit = true;
        }
    }

    @Override
    public void OnDisable() {
        // Apply rather than discard: this mode delays knockback, it never cancels it, and that should
        // hold true even on the way out.
        releaseAllKb();
        heldKb.clear();
        jumpedThisHit = false;
        releasing = false;
    }
}