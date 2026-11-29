package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetHealthPacket;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.world.entity.player.Input;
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
import trupp.ware.truppware.module.modules.MOVEMENT.Fly;
import trupp.ware.truppware.module.modules.MOVEMENT.KBFly;
import trupp.ware.util.GrimSlack;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;

import java.util.Arrays;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

public class Velocity extends Module {

    /**
     * Grim2371 and BlocksMC are ported from LiquidBounce.
     * <ul>
     *   <li><b>Grim2371</b> — see {@link VelocityGrim2371}: drops the knockback that follows damage,
     *       then right-clicks the block under your feet and freezes you until the server and Grim have
     *       caught up. Made for GrimAC 2.3.71.</li>
     *   <li><b>BlocksMC</b> — drops every knockback and taps sneak in its place.</li>
     *   <li><b>GrimSlack</b> — Grim 2.0's own blind spots, read from its source (see {@link GrimSlack}).
     *       Within a block of a boat, shulker or happy ghast — and for 2 ticks after — Grim's
     *       knockback check takes 1.2 off a SQUARED miss, which forgives ignoring a whole hit; with
     *       server flight or on a mount Grim doesn't model, it doesn't check at all. There, every
     *       knockback (and explosion push) is ignored outright. Everywhere else it lands as normal —
     *       pair it with AlsoJump for jump resets there. Drop a boat and fight beside it.</li>
     * </ul>
     */
    public ModeSetting mode = new ModeSetting("Mode", Arrays.asList("Jump", "Cancel", "Delay", "Lag", "Grim2371", "BlocksMC", "Hypixel", "GrimSlack"));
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

    /**
     * Lag: how long the whole connection is frozen once knockback arrives (ms).
     *
     * <p>This is Backtrack's Sync trap pointed at yourself. Delay holds only the knockback, and Grim
     * still sees you answer the pings around it, so it knows you should already have taken it. Lag
     * holds EVERYTHING inbound from the knockback on — pings included, in order — so as far as Grim
     * can tell you simply haven't received it yet. You keep walking and hitting through the freeze,
     * then it all lands at once. Hits taken during the freeze land in the same instant, and each one's
     * knockback replaces the last, so three hits cost you one knockback.</p>
     *
     * <p>The price is the same as the trap's: the world freezes for you for the length of it, and to
     * the server it is one long lag spike. Defaults to the trap's 2.5 seconds.</p>
     */
    public NumberSetting lagTime = new NumberSetting("FreezeTime", 100, 5000, 2500, 50);

    /**
     * Jump reset on top of whichever mode is picked — the Jump mode's jump, combined with Cancel,
     * Delay, Lag, BlocksMC and the rest. It jumps the moment your knockback actually lands, so with
     * Delay or Lag (which land it late) the jump still lines up with the push. Grim2371 and BlocksMC
     * throw the knockback away before it lands, so with those it jumps on the hit instead, like the
     * Jump mode does. Uses Chance too.
     */
    public BooleanSetting alsoJump = new BooleanSetting("AlsoJump", false);

    /**
     * Jump reset (Jump mode, AlsoJump): only while sprinting. A jump reset works by the sprint-jump's
     * forward push cancelling the knockback — without sprint, the jump counters nothing.
     */
    public BooleanSetting sprintOnly = new BooleanSetting("SprintOnly", true);
    /**
     * Jump reset: how often. Delay — at least JumpLimitValue ticks since the last one. Hits — only every
     * JumpLimitValue-th hit. None — every hit. (LiquidBounce's JumpReset.)
     */
    public ModeSetting jumpLimit = new ModeSetting("JumpLimit", Arrays.asList("Delay", "Hits", "None"));
    public NumberSetting jumpLimitValue = new NumberSetting("JumpLimitValue", 0, 20, 2, 1);

    /** Prevents multiple jumps per hit */
    private boolean jumpedThisHit = false;
    /** JumpLimit's counter: ticks (Delay) or hits (Hits) since the last jump reset. */
    private int sinceJump = 0;
    /** Hypixel: the first knockback taken in the air has been swallowed; resets on landing. */
    private boolean absorbed = false;
    /** Knockback was just applied to us (lerpMotion) — AlsoJump's cue. Main thread. */
    private boolean kbArrived = false;

    private final Random random = new Random();

    /** A held knockback packet plus the time it arrived. */
    private record HeldKb(Packet<?> packet, long time) {}

    /** Held knockback. Filled on the NETWORK thread, drained on the MAIN thread (packet handlers must
     *  run there), so it has to be a concurrent queue. */
    private final Queue<HeldKb> heldKb = new ConcurrentLinkedQueue<>();
    /** True while replaying, so a replayed packet can't be re-held. */
    private boolean releasing = false;
    private static final int MAX_HELD = 32;

    // ── Lag mode: everything inbound, in arrival order ──
    /** Filled on the network thread, replayed on the main thread. */
    private final Queue<Packet<?>> lagQueue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger lagCount = new AtomicInteger();
    private static final int MAX_LAG_HELD = 4096;
    private volatile boolean lagging = false;
    private volatile long lagStartedAt = 0L;
    /** Our own teleport, our death, or a full queue — let it all go on the next tick. */
    private volatile boolean lagReleaseRequested = false;
    /** The world we would replay into is gone — bin the queue on the next tick. */
    private volatile boolean lagDropRequested = false;

    public static Velocity instance;

    private final VelocityGrim2371 grim = new VelocityGrim2371();
    /** The mode last tick — so leaving Grim2371 mid-sequence lets go of what it holds. */
    private String lastMode = "";

    public Velocity() {
        super("Velocity", Category.COMBAT, "Modify incoming knockback", -1);
        addSettings(mode, chance, delay, grimSafe, lagTime, alsoJump, sprintOnly, jumpLimit, jumpLimitValue);
        instance = this;
    }

    /** MixinLocalPlayer: skip the player's tick — Grim2371 freezes you while the server catches up. */
    public static boolean freezePlayer() {
        Velocity v = instance;
        return v != null && v.toggled && v.mode.getCurrentMode().equals("Grim2371") && v.grim.freezePlayer();
    }

    /**
     * BlocksMC: drop the knockback, tap sneak instead. Sneaking is part of the input packet since
     * 1.21.5; the tap ends on your real sneak state, so the server and the client still agree on it.
     */
    private void blocksMc(EventPacket pe, Player player) {
        if (!(pe.getPacket() instanceof ClientboundSetEntityMotionPacket m) || m.getId() != player.getId()) return;
        if (!(player instanceof net.minecraft.client.player.LocalPlayer lp) || lp.connection == null) return;
        pe.canceled = true;
        Input cur = lp.input.keyPresses;
        boolean real = cur.shift();
        lp.connection.send(new ServerboundPlayerInputPacket(withShift(cur, !real)));
        lp.connection.send(new ServerboundPlayerInputPacket(withShift(cur, real)));
    }

    /**
     * GrimSlack, network thread: an explosion's push on us is dropped while the slack holds. The
     * explosion itself (sound, particles) still plays — rebuilt without the push and handled on the
     * main thread, as vanilla would have.
     */
    private void grimSlackExplosion(EventPacket pe) {
        if (!(pe.getPacket() instanceof ClientboundExplodePacket ex) || ex.playerKnockback().isEmpty()) return;
        if (!GrimSlack.knockbackFree()) return;
        pe.canceled = true;
        ClientboundExplodePacket quiet = new ClientboundExplodePacket(ex.center(), ex.radius(), ex.blockCount(),
                java.util.Optional.empty(), ex.explosionParticle(), ex.explosionSound(), ex.blockParticles());
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.getConnection() != null) quiet.handle(mc.getConnection());
        });
    }

    private static Input withShift(Input i, boolean shift) {
        return new Input(i.forward(), i.backward(), i.left(), i.right(), i.jump(), shift, i.sprint());
    }

    // ========================
    //   LAG MODE
    // ========================

    /**
     * Network thread. Queue, cancel, flag — never replay here. Returns true when it has taken the
     * packet, so the other modes leave it alone.
     */
    private boolean lagIncoming(EventPacket pe, Packet<?> packet, Player player, String current) {
        // The world we would replay into is going away. Let these through and bin the queue.
        if (packet instanceof ClientboundDisconnectPacket
                || packet instanceof ClientboundLoginPacket
                || packet instanceof ClientboundRespawnPacket
                || packet instanceof ClientboundStartConfigurationPacket) {
            if (lagging || !lagQueue.isEmpty()) {
                lagging = false;
                lagDropRequested = true;
            }
            return false;
        }
        if (pe.canceled) return false;                               // already someone else's
        if (packet instanceof ClientboundKeepAlivePacket) return false; // late keep-alive = timeout

        if (!lagging) {
            if (!current.equals("Lag") || !isKnockback(packet, player)) return false;
            // A Sync trap is already holding everything, in order. Holding the newer half here would
            // let it out ahead of the older half Backtrack has — and the trap freezes knockback anyway.
            if (Backtrack.holdingEverything()) return false;
            lagStartedAt = System.currentTimeMillis();
            lagging = true;
        }

        lagQueue.add(packet);
        pe.canceled = true;
        // Our own teleport or death is held like everything else so the order stays right, then the
        // whole lot goes next tick. Over the cap: same — hold it, then let go.
        if (packet instanceof ClientboundPlayerPositionPacket
                || (packet instanceof ClientboundSetHealthPacket hp && hp.getHealth() <= 0)
                || lagCount.incrementAndGet() >= MAX_LAG_HELD) {
            lagReleaseRequested = true;
        }
        return true;
    }

    private static boolean isKnockback(Packet<?> packet, Player player) {
        if (packet instanceof ClientboundSetEntityMotionPacket motion) {
            return motion.getId() == player.getId() && motion.getMovement().lengthSqr() > 0;
        }
        if (packet instanceof ClientboundExplodePacket explode) {
            return explode.playerKnockback().isPresent();
        }
        return false;
    }

    /** Main thread, every tick: let the freeze go once LagTime is up (or something asked for it). */
    private void tickLag(Player player) {
        if (lagDropRequested) {
            lagDropRequested = false;
            lagging = false;
            lagQueue.clear();
            lagCount.set(0);
            return;
        }
        if (!lagging && lagQueue.isEmpty()) return;
        boolean due = System.currentTimeMillis() - lagStartedAt >= (long) lagTime.getNum();
        // Not gated on still being in Lag mode: switching away mid-freeze lets it go instead of
        // stranding it. A packet that slipped in just as a freeze ended goes the same way.
        if (!lagging || due || lagReleaseRequested || player.isDeadOrDying()
                || !mode.getCurrentMode().equals("Lag")) {
            releaseLag();
        }
    }

    /**
     * Replay everything held, in arrival order. Main thread only. {@code lagging} drops first so the
     * network thread stops queuing before the drain starts; anything it queued in that instant is
     * still in the queue and goes out in order, and the next tick sweeps up any straggler.
     */
    @SuppressWarnings("unchecked")
    private void releaseLag() {
        lagging = false;
        lagReleaseRequested = false;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.player.connection == null) {
            lagQueue.clear();
            lagCount.set(0);
            return;
        }
        ClientGamePacketListener listener = mc.player.connection;
        Packet<?> p;
        while ((p = lagQueue.poll()) != null) {
            try {
                ((Packet<ClientGamePacketListener>) p).handle(listener);
            } catch (Exception ignored) {
                // A stale packet about an entity that has since gone; dropping it is correct.
            }
        }
        lagCount.set(0);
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

        // KBFly needs every knockback untouched — not cancelled, delayed, zeroed or jumped on, and a
        // SpearFly lunge's push arrives as a knockback packet. Stand aside, but keep ticking so
        // anything already held here still drains.
        if ((KBFly.on() || SpearFly.lunging()) && !(e instanceof EventTick)) return;

        if (e instanceof EventPacket pe) {
            if (current.equals("Grim2371")) {
                grim.onPacket(pe);
                return;
            }
            if (current.equals("BlocksMC") && pe.getPacketDih() == PacketDih.INCOMING) {
                blocksMc(pe, player);
                return;
            }
            if (current.equals("GrimSlack") && pe.getPacketDih() == PacketDih.INCOMING) {
                grimSlackExplosion(pe);
                return;
            }
        }
        if (e instanceof EventTick && time == Timing.PRE) {
            GrimSlack.tick();
            if (lastMode.equals("Grim2371") && !current.equals("Grim2371")) grim.stop();
            lastMode = current;
            if (current.equals("Grim2371")) grim.onTick();
        }

        /* ---------------- Delay mode ----------------
         * Rather than zeroing the knockback, hold the server's velocity packet and replay it a moment
         * later — same hold-and-replay approach Backtrack uses. You still take the full knockback, it
         * just lands late, which buys the window to keep hitting. Held on the network thread, replayed
         * on the tick because vanilla packet handlers must run on the main thread. */
        if (e instanceof EventPacket pe && pe.getPacketDih() == PacketDih.INCOMING) {
            Packet<?> packet = pe.getPacket();
            if (lagIncoming(pe, packet, player, current)) return;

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
            tickLag(player);
        }

        /* ---------------- GrimSlack mode ----------------
         * Ignore the knockback outright — keep moving exactly as before it — while Grim can't hold it
         * against us. Not zeroed like Cancel: unchanged motion is precisely the "didn't take it"
         * movement Grim also predicts. Outside the slack it lands normally (AlsoJump still works). */
        if (current.equals("GrimSlack") && e instanceof EventKnockback kb && time == Timing.PRE) {
            GrimSlack.tick();
            if (GrimSlack.knockbackFree()) {
                kb.canceled = true;
                return;
            }
        }

        // Note every knockback that lands, BEFORE Cancel zeroes it below — AlsoJump keys off it.
        if (e instanceof EventKnockback && time == Timing.PRE) kbArrived = true;

        if (current.equals("Jump") || alsoJump.isEnabled()) jumpReset(e, player, current);

        /* ---------------- Hypixel mode (LiquidBounce) ----------------
         * The first knockback that reaches us in the air is swallowed whole. Every other one keeps only
         * its vertical part — our sideways motion stays what it was. Landing re-arms the swallow. Hands
         * off while flying. */
        if (current.equals("Hypixel") && !(Fly.instance != null && Fly.instance.toggled)) {
            if (e instanceof EventTick && player.onGround()) absorbed = false;
            if (e instanceof EventKnockback kb && time == Timing.PRE) {
                if (!player.onGround() && !absorbed) {
                    kb.canceled = true;
                    absorbed = true;
                    return;
                }
                net.minecraft.world.phys.Vec3 now = player.getDeltaMovement();
                kb.setX(now.x);
                kb.setZ(now.z);
                return;
            }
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

    }

    /**
     * The jump reset — Jump mode, and AlsoJump on top of any other mode.
     *
     * <p>Timing: the jump has to go in on the input tick right after the knockback has been applied.
     * Normally the hit and its knockback arrive together, so that's the tick after the hit (hurtTime 9,
     * exactly as LiquidBounce's JumpReset). When the knockback comes a tick late, it now waits for it
     * instead of jumping first with nothing to counter; Delay/Lag landing it later still line up. The
     * modes that throw the knockback away (Grim2371, BlocksMC) jump on the hit itself.</p>
     *
     * <p>Then LiquidBounce's conditions: on the ground, sprinting (SprintOnly), the hit came from a player
     * or mob (not a fall), JumpLimit is satisfied, and Chance rolls in.</p>
     */
    private void jumpReset(Event e, Player player, String current) {
        if (e instanceof EventTick && player.hurtTime == 0 && !kbArrived) jumpedThisHit = false;
        if (!(e instanceof EventMovementInput movementEvent)) return;

        boolean dropsPacket = current.equals("Grim2371") || current.equals("BlocksMC") || current.equals("Hypixel");
        boolean trigger = dropsPacket ? player.hurtTime == 9
                : kbArrived && player.hurtTime >= 5 && player.hurtTime <= 9;
        boolean freshHit = player.hurtTime == 9;
        kbArrived = false;   // one input tick to act on it; a push that lands mid-air is gone by landing

        DamageSource source = player.getLastDamageSource();
        boolean fromAttack = source != null && source.getEntity() instanceof LivingEntity;
        boolean ok = trigger && !jumpedThisHit && player.onGround()
                && (!sprintOnly.isEnabled() || player.isSprinting())
                && fromAttack && jumpLimitReady() && random.nextDouble() * 100 < chance.getNum();
        if (!ok) {
            countJumpLimit(freshHit);
            return;
        }
        movementEvent.setJump(true);
        jumpedThisHit = true;
        sinceJump = 0;
    }

    private boolean jumpLimitReady() {
        return switch (jumpLimit.getCurrentMode()) {
            case "Delay", "Hits" -> sinceJump >= (int) jumpLimitValue.getNum();
            default -> true;
        };
    }

    /** Delay counts every input tick that isn't a jump; Hits counts each new hit. */
    private void countJumpLimit(boolean freshHit) {
        switch (jumpLimit.getCurrentMode()) {
            case "Delay" -> sinceJump++;
            case "Hits" -> { if (freshHit) sinceJump++; }
            default -> { }
        }
    }

    @Override
    public void OnDisable() {
        // Apply rather than discard: this mode delays knockback, it never cancels it, and that should
        // hold true even on the way out.
        releaseAllKb();
        heldKb.clear();
        releaseLag();
        grim.stop();
        jumpedThisHit = false;
        kbArrived = false;
        sinceJump = 0;
        absorbed = false;
        releasing = false;
    }
}