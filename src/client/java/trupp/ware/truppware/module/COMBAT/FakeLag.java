package trupp.ware.truppware.module.COMBAT;
import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.game.*;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.*;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.GhostPlayer;
import trupp.ware.util.Render3DUtil;
import trupp.ware.util.TimerUtil;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;

public class FakeLag extends Module {
    private final Minecraft mc = Minecraft.getInstance();
    private final TimerUtil burstTimer = new TimerUtil();
    private final TimerUtil recoilTimer = new TimerUtil();
    private final Random random = new Random();
    /** Written on the main thread, read on the NETWORK thread by the incoming hold -> volatile. */
    private volatile boolean wasNearPlayer = false;
    private long currentDelay = 400;

    public static final List<Packet<?>> sharedQueue = new ArrayList<>();
    public static boolean sending = false;

    /** A held clientbound packet plus the time it arrived, so it can be released once it has aged
     *  past the current lag window. */
    private record HeldIncoming(Packet<?> packet, long time) {}

    /** Incoming packets held by Dynamic mode. Filled on the NETWORK thread, drained on the MAIN
     *  thread (packet handlers must run there), so it has to be a concurrent queue. */
    private static final Queue<HeldIncoming> incomingQueue = new ConcurrentLinkedQueue<>();
    /** Set when something wants the incoming buffer released; the next tick does the actual replay. */
    private static volatile boolean releaseIncomingNow = false;
    /** True while replaying, so a replayed packet can't be re-held. */
    private static boolean replaying = false;
    /** Hard cap so a stall can never balloon the buffer. */
    private static final int MAX_INCOMING_HELD = 512;

    /** Last position the SERVER actually knows about — i.e. the position in the most recent move
     *  packet that was really transmitted (not one still sitting in the buffer). Rendered as a box. */
    public static Vec3 serverPos = null;
    /** The rotation the server last received from us. NaN until a packet carrying one goes out. */
    public static float serverYaw = Float.NaN, serverPitch = Float.NaN;

    // Normal  = buffer OUTGOING only (the server sees you in the past).
    // Dynamic = buffer both directions: outgoing AND the incoming entity-movement packets, so enemies
    //           are held in the past too and both sides un-lag together on each flush.
    public ModeSetting mode          = new ModeSetting("Mode", List.of("Normal", "Dynamic"));
    public NumberSetting range       = new NumberSetting("Range",        1,   10,   5,    0.5);
    public NumberSetting minDelay    = new NumberSetting("MinDelay",     50,  2000, 200,  10);
    public NumberSetting maxDelay    = new NumberSetting("MaxDelay",     50,  2000, 600,  10);
    public BooleanSetting flushOnHit = new BooleanSetting("FlushOnHit", true);
    // Draw a box where the server currently thinks you are (updates each time packets are flushed).
    public BooleanSetting showServerPos = new BooleanSetting("ShowServerPos", true);
    /**
     * Lag all the time, not just with a player within Range. Everything else is the same — the
     * delay cycle, FlushOnHit, flushing on knockback and explosions, Dynamic holding other players.
     */
    public BooleanSetting always = new BooleanSetting("Always", false);

    public FakeLag() {
        super("FakeLag", Category.COMBAT, "Buffers outgoing packets to simulate lag", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(mode, always, range, minDelay, maxDelay, flushOnHit, showServerPos);
        currentDelay = pickDelay();
    }

    private boolean isDynamic() {
        return mode.getCurrentMode().equals("Dynamic");
    }

    /**
     * Whether an incoming packet may be held. This is an explicit ALLOW-list of other-entity movement
     * packets and nothing else — everything not listed here (keep-alive, chunks, health, inventory,
     * disconnect, our own position, ...) always passes straight through, so holding can never time us
     * out or desync the world. Our own entity is excluded: self-movement is authoritative.
     */
    private boolean holdableIncoming(Packet<?> p) {
        if (mc.player == null || mc.level == null) return false;
        int self = mc.player.getId();
        if (p instanceof ClientboundMoveEntityPacket move) {
            return move.getEntity(mc.level) != mc.player;
        }
        if (p instanceof ClientboundRotateHeadPacket head) {
            return head.getEntity(mc.level) != mc.player;
        }
        if (p instanceof ClientboundTeleportEntityPacket tp)        return tp.id() != self;
        if (p instanceof ClientboundEntityPositionSyncPacket sync)  return sync.id() != self;
        if (p instanceof ClientboundSetEntityMotionPacket motion)   return motion.getId() != self;
        return false;
    }

    /** Replay a held clientbound packet. MAIN THREAD ONLY — vanilla handlers assert on that. */
    @SuppressWarnings("unchecked")
    private void replay(Packet<?> packet) {
        ClientGamePacketListener listener = mc.player.connection;
        try {
            ((Packet<ClientGamePacketListener>) packet).handle(listener);
        } catch (Exception ignored) {
            // A stale packet referencing a now-removed entity can throw; dropping it is correct.
        }
    }

    /**
     * Release incoming packets that have aged past the lag window (or everything, if a flush was
     * signalled). Called from the tick, so we're on the main thread.
     */
    private void releaseIncomingDue() {
        if (incomingQueue.isEmpty()) return;
        if (mc.player == null || mc.player.connection == null) { dropIncoming(); return; }

        boolean all = releaseIncomingNow;
        releaseIncomingNow = false;
        long now = System.currentTimeMillis();

        replaying = true;
        HeldIncoming head;
        while ((head = incomingQueue.peek()) != null) {
            if (!all && now - head.time() < currentDelay) break;   // still inside the lag window
            incomingQueue.poll();
            replay(head.packet());
        }
        replaying = false;
    }

    /** Replay everything we're holding right now (used when switching off cleanly). */
    private void releaseAllIncoming() {
        releaseIncomingNow = true;
        releaseIncomingDue();
    }

    /** Throw the incoming buffer away WITHOUT replaying — for teardown/world changes, where the held
     *  packets refer to a world that no longer exists. */
    private static void dropIncoming() {
        incomingQueue.clear();
        releaseIncomingNow = false;
    }

    /** Record the position the server will know about from a move packet that's actually beingwad sent. */
    private static void notePos(Packet<?> packet) {
        if (!(packet instanceof ServerboundMovePlayerPacket move)) return;
        if (move instanceof ServerboundMovePlayerPacket.Pos
                || move instanceof ServerboundMovePlayerPacket.PosRot) {
            serverPos = new Vec3(move.getX(0), move.getY(0), move.getZ(0));
        }
        if (move.hasRotation()) {
            serverYaw = move.getYRot(serverYaw);
            serverPitch = move.getXRot(serverPitch);
        }
    }

    private long pickDelay() {
        long min = (long) minDelay.getNum();
        long max = (long) maxDelay.getNum();
        if (min >= max) return min;
        return min + (long) (random.nextDouble() * (max - min));
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (e instanceof EventTick && time == Timing.POST) {
            updateGhost();
            return;
        }
        if (e instanceof EventTick) {
            if (mc.player == null || mc.level == null) {
                hardReset();
                return;
            }

            // Drain aged incoming packets FIRST, and before any early-return below, so the buffer
            // always keeps draining even once we're out of rangwdae / not buffering any more. This is
            // deliberately NOT gated on Dynamic: switching Dynamic -> Normal mid-fight must still let
            // whatever is already held drain, or those entities would freeze. It no-ops instantly when
            // the buffer is empty, which in Normal mode it always is.
            releaseIncomingDue();

            boolean nearPlayer = always.isEnabled() || isNearPlayer();
            if (nearPlayer && !wasNearPlayer) {
                burstTimer.reset();
                currentDelay = pickDelay(); // pick fresh delay when we enter range
            }
            if (!nearPlayer && wasNearPlayer) {
                flushQueue();
            }
            wasNearPlayer = nearPlayer;
            if (!nearPlayer) return;

            if (burstTimer.hasElapsed(currentDelay)) {
                flushQueue();
                currentDelay = pickDelay(); // pick new random delay after each flush
                burstTimer.reset();
            }
        }

        if (e instanceof EventAttack) {
            if (flushOnHit.isEnabled()) {
                flushQueue();
                currentDelay = pickDelay();
                recoilTimer.reset();
            }
        }

        if (e instanceof EventPacket eventPacket) {
            Packet<?> packet = eventPacket.getPacket();

            if (eventPacket.getPacketDih() == PacketDih.INCOMING) {
                // Server is switching us to the CONFIGURATION phase (e.g. swapping sub-servers
                // inside a network). The netty pipeline gets torn down and rebuilt; flushing our
                // held PLAY packets across that transition races the reconfiguration task and
                // corrupts the channel (UnsupportedOperationException: unsupported message type ...
                // -> disconnect). Drop the queue WITHOUT sending and stop buffering.
                if (packet instanceof ClientboundStartConfigurationPacket) {
                    sharedQueue.clear();
                    dropIncoming();   // the world is going away; replaying stale entity moves is garbage
                    sending = false;
                    wasNearPlayer = false;
                    currentDelay = pickDelay();
                    burstTimer.reset();
                    recoilTimer.reset();
                    return;
                }
                if (packet instanceof ClientboundPlayerPositionPacket
                        || packet instanceof ClientboundDisconnectPacket
                        || packet instanceof ClientboundRespawnPacket) {
                    hardReset();
                    return;
                }
                if (packet instanceof ClientboundSetHealthPacket hp && hp.getHealth() <= 0) {
                    hardReset();
                    return;
                }
                if (packet instanceof ClientboundSetEntityMotionPacket velPacket) {
                    if (mc.player != null && velPacket.getId() == mc.player.getId()) {
                        Vec3 motion = velPacket.getMovement();
                        if (motion.lengthSqr() > 0) {
                            flushQueue();
                            currentDelay = pickDelay();
                            recoilTimer.reset();
                            return;
                        }
                    }
                }
                if (packet instanceof ClientboundExplodePacket) {
                    flushQueue();
                    currentDelay = pickDelay();
                    recoilTimer.reset();
                    return;
                }

                // --- Dynamic mode: hold other players' movement in the past too. ---
                // Runs LAST, so every safety case above still passes through untouched. This is on the
                // NETWORK thread: we only enqueue here and never call a handler — the replay happens on
                // the main thread in releaseIncomingDue().
                if (isDynamic() && !replaying && !e.canceled && wasNearPlayer && holdableIncoming(packet)) {
                    if (incomingQueue.size() >= MAX_INCOMING_HELD) return;   // over cap -> let it through
                    incomingQueue.add(new HeldIncoming(packet, System.currentTimeMillis()));
                    e.canceled = true;
                    return;
                }
            }

            if (eventPacket.getPacketDih() == PacketDih.OUTGOING) {
                if (sending) return;
                if (e.canceled) return;
                // Not buffering this packet -> it goes to the server live, so the server learns this pos.
                if (!wasNearPlayer) { notePos(packet); return; }
                if (!recoilTimer.hasElapsed(150L)) { notePos(packet); return; }
                sharedQueue.add(packet);   // buffered -> the server does NOT know this position yet
                e.canceled = true;
            }
        }

    }

    // ── Server-position ghost ────────────────────────────────────────────────

    /**
     * Show a copy of you where the server thinks you are, while FakeLag is actually holding.
     *
     * <p>Keyed off the queue rather than distance on purpose. Even with nothing held, the last
     * position the server got trails you by about a tick of movement — a third of a block sprinting,
     * more on an elytra — so a distance threshold would flicker the ghost in and out of your own
     * body. Holding packets is the only time the server is genuinely somewhere else.</p>
     *
     * <p>Runs on the tick's POST, after the world has ticked the ghost: the world has just recorded
     * its previous position, so setting the new one now gives render interpolation a clean
     * start and end and it moves smoothly instead of hopping each tick.</p>
     */
    private GhostPlayer ghost;

    private void updateGhost() {
        Vec3 sp = serverPos;
        boolean want = showServerPos.isEnabled() && mc.player != null && mc.level != null && sp != null
                && !sharedQueue.isEmpty()
                && sp.distanceToSqr(mc.player.position()) > 0.15 * 0.15;
        if (!want) { removeGhost(); return; }

        float yaw = Float.isNaN(serverYaw) ? mc.player.getYRot() : serverYaw;
        float pitch = Float.isNaN(serverPitch) ? mc.player.getXRot() : serverPitch;

        GhostPlayer g = ghost;
        if (g == null || g.level() != mc.level || g.source() != mc.player) {
            removeGhost();
            g = new GhostPlayer(mc.level, mc.player, GhostPlayer.SELF_ID);
            g.sync(sp, yaw, pitch);
            g.setOldPosAndRot();   // first frame: no streak in from wherever it was constructed
            mc.level.addEntity(g);
            ghost = g;
            return;
        }
        g.sync(sp, yaw, pitch);
    }

    private void removeGhost() {
        if (ghost == null) return;
        ghost.despawn();   // after a world change it went with the old level; despawn knows
        ghost = null;
    }

    private void hardReset() {
        flushQueue();
        // Teleport / respawn / death / disconnect: the held entity moves describe a world state that
        // no longer applies, so bin them rather than replaying them into the new one.
        dropIncoming();
        wasNearPlayer = false;
        currentDelay = pickDelay();
        burstTimer.reset();
        recoilTimer.reset();
    }

    public static void flushQueue() {
        // Whatever un-lags the outgoing side should un-lag the incoming side with it. We only raise the
        // flag here — flushQueue can be called from the network thread, and the replay must happen on
        // the main thread, so the next tick performs it. Guarded on a non-empty buffer so that in
        // Normal mode (which never holds anything incoming) this touches no shared state at all.
        if (!incomingQueue.isEmpty()) releaseIncomingNow = true;

        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.player.connection == null) {
            sharedQueue.clear();
            sending = false;
            return;
        }
        if (sharedQueue.isEmpty()) return;
        sending = true;
        List<Packet<?>> toSend = new ArrayList<>(sharedQueue);
        sharedQueue.clear();
        for (Packet<?> packet : toSend) {
            mc.player.connection.getConnection().send(packet);
            notePos(packet);   // server now knows this position (ends at the last move packet sent)
        }
        sending = false;
    }

    private boolean isNearPlayer() {
        if (mc.player == null || mc.level == null) return false;
        for (Player player : mc.level.players()) {
            if (player == mc.player) continue;
            if (player instanceof LivingEntity living && living.isDeadOrDying()) continue;
            if (mc.player.distanceTo(player) <= range.getNum()) return true;
        }
        return false;
    }

    @Override
    public void OnDisable() {
        // Toggling off happens on the main thread, so replay what we're holding instead of dropping it
        // — a dropped relative-move packet would leave that entity visibly offset until the server
        // next sends an absolute position for it.
        releaseAllIncoming();
        hardReset();
        removeGhost();
    }
}