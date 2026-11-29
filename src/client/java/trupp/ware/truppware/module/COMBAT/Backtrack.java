package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.game.*;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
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
import trupp.ware.util.TimerUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Backtrack — hold the target's incoming position updates, so you see (and hit) them where they were.
 *
 * <p><b>Normal</b> holds only while the old position is the better one to hit, and lets go on every
 * attack.</p>
 *
 * <p><b>Trap</b> freezes the target in place the moment they are in reach and keeps them there for
 * TrapTime, hit after hit — it does not let go on an attack, which is what made Normal's holds so
 * short. After a trap ends there is a brief gap (ReTrapDelay) so their position can catch up before
 * the next one.</p>
 *
 * <p><b>Sync</b> decides whether a trap actually counts against an anticheat that tracks what you
 * have seen. Grim brackets every entity update with a ping and judges your hits against the
 * positions you have acknowledged. Hold only the target and you still acknowledge the pings, so Grim
 * knows you have "seen" where they really are, and hits on the frozen spot are judged against that.
 * With Sync on, a trap holds EVERYTHING inbound, in order, pings included — Grim's view of what you
 * have seen freezes along with the target, and hits on the frozen position are judged against the
 * frozen position. The cost is that the whole world freezes for you for the length of the trap,
 * your own knockback included, and to the server it is one long lag spike.</p>
 *
 * <p><b>ShowReal</b> draws a copy of the target where they really are while they are being held, so
 * you can see how far the model you are hitting has been left behind. Players only.</p>
 *
 * <p>Threading: packets arrive on the network thread and vanilla's handlers must run on the main
 * thread. So the network side only ever queues and cancels; everything is replayed from the tick.</p>
 */
public class Backtrack extends Module {
    private static Backtrack instance;

    private final Minecraft mc = Minecraft.getInstance();
    private final TimerUtil holdTimer = new TimerUtil();

    // Shared between the network thread (reads) and the tick (writes) — hence volatile.
    private volatile Entity currentTarget = null;
    private volatile Vec3 realPosition = Vec3.ZERO;
    private volatile float realYaw, realPitch, realHeadYaw;
    private volatile boolean active = false;
    /** Whether the hold that is running right now holds everything (a Sync trap). */
    private volatile boolean holdAll = false;
    /** Our own teleport, our death, or a full queue — release everything on the next tick. */
    private volatile boolean releaseRequested = false;
    /** The world we would replay into is gone — drop everything on the next tick. */
    private volatile boolean dropRequested = false;

    public double dis = 0;

    private final Queue<Packet<?>> held = new ConcurrentLinkedQueue<>();
    private final AtomicInteger heldCount = new AtomicInteger();
    /** Caps. A Sync trap holds the whole world, so it needs far more room than a single target. */
    private static final int MAX_HELD_TARGET = 512;
    private static final int MAX_HELD_ALL = 4096;

    private long trapStartedAt = 0L;
    private long trapResumeAt = 0L;

    public ModeSetting mode = new ModeSetting("Mode", List.of("Normal", "Trap"));
    public NumberSetting range = new NumberSetting("Range", 1, 20, 4, 0.5);
    public NumberSetting maxHoldTime = new NumberSetting("MaxHoldTime", 0, 5000, 800, 50);
    /** Trap: how long the target stays frozen, per trap (ms). */
    public NumberSetting trapTime = new NumberSetting("TrapTime", 200, 20000, 2500, 100);
    /** Trap: the gap between traps, so their position can catch up (ms). */
    public NumberSetting reTrapDelay = new NumberSetting("ReTrapDelay", 0, 2000, 200, 50);
    /** Trap: hold everything inbound so an anticheat judges your hits against the frozen spot. */
    public BooleanSetting sync = new BooleanSetting("Sync", true);
    /** Show the target's real position while held: Ghost (see-through), Solid, or Offd. */
    public ModeSetting showReal = new ModeSetting("ShowReal", List.of("Ghost", "Solid", "Off"));

    /** The real-position copy of the target. Main thread only. */
    private GhostPlayer ghost;

    public Backtrack() {
        super("Backtrack", Category.COMBAT, "Delays targedwadt movement packets to hit old positions", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(mode, range, maxHoldTime, trapTime, reTrapDelay, sync, showReal);
        instance = this;
    }

    /** A Sync trap is holding every inbound packet right now. Netwoawdsadrk-thread safe. */
    public static boolean holdingEverything() {
        Backtrack b = instance;
        return b != null && b.toggled && b.active && b.holdAll;
    }

    private boolean trapMode() {
        return mode.getCurrentMode().equals("Trap");
    }

    @Override
    public void onEvent(Event e, Timing time) {

        // ── Network thread: queue, cancel, flag. Never replay here. ──────────
        if (e instanceof EventPacket eventPacket) {
            if (eventPacket.getPacketDih() != PacketDih.INCOMING) return;   // outgoing: untouched
            Packet<?> packet = eventPacket.getPacket();

            // The world we'd replay into is going away. Let these through, bin the queue.
            if (packet instanceof ClientboundDisconnectPacket
                    || packet instanceof ClientboundLoginPacket
                    || packet instanceof ClientboundRespawnPacket
                    || packet instanceof ClientboundStartConfigurationPacket) {
                active = false;
                dropRequested = true;
                return;
            }
            // Never held: a late keep-alive is a timeout, not a backtrack.
            if (packet instanceof ClientboundKeepAlivePacket) return;

            Entity target = currentTarget;
            trackRealPosition(packet, target);   // held or not, always know where they really are
            if (!active || target == null) return;
            // Already held by something earlier in line (Velocity's Lag). Queuing it here too would
            // replay it twice.
            if (eventPacket.canceled) return;

            boolean all = holdAll;

            // Our own teleport or death. In a Sync trap it is held like everything else so order is
            // kept, and the whole lot is released next tick; otherwise it is not ours to hold, it
            // just ends the hold.
            if (packet instanceof ClientboundPlayerPositionPacket
                    || (packet instanceof ClientboundSetHealthPacket hp && hp.getHealth() <= 0)) {
                if (all) hold(packet, eventPacket);
                releaseRequested = true;
                return;
            }

            if (heldCount.get() >= (all ? MAX_HELD_ALL : MAX_HELD_TARGET)) {
                releaseRequested = true;   // over cap: this one goes through, the tick lets go
                return;
            }

            if (all || isTargetMovement(packet, target)) hold(packet, eventPacket);
            return;
        }

        // ── Main thread from here on ─────────────────────────────────────────

        if (e instanceof EventAttack attack) {
            dis = attack.entity.distanceTo(mc.player);
            // Normal lets go on every hit. Trap deliberately doesn't — that is the whole mode.
            if (trapMode()) return;
            releaseAll();
            if (currentTarget != null) realPosition = currentTarget.position();
            holdTimer.reset();
            return;
        }

        if (e instanceof EventTick && time == Timing.POST) {
            updateGhost();
            return;
        }
        if (!(e instanceof EventTick)) return;
        if (mc.player == null || mc.level == null) {
            held.clear();
            heldCount.set(0);
            resetState();
            return;
        }

        if (dropRequested) {
            dropRequested = false;
            held.clear();
            heldCount.set(0);
            resetState();
        }
        if (releaseRequested || mc.player.isDeadOrDying()) {
            releaseRequested = false;
            releaseAll();
            trapResumeAt = System.currentTimeMillis() + (long) reTrapDelay.getNum();
        }
        // Anything that slipped into the queue just as a hold ended — let it go rather than leave it
        // stranded behind packets that have already been handled.
        if (!active && !held.isEmpty()) releaseAll();

        Entity newTarget = findTarget();
        if (newTarget != currentTarget) {
            releaseAll();
            currentTarget = newTarget;
            if (newTarget != null) {
                realPosition = newTarget.position();
                realYaw = newTarget.getYRot();
                realPitch = newTarget.getXRot();
                realHeadYaw = newTarget.getYHeadRot();
            }
            holdTimer.reset();
        }
        if (currentTarget == null) {
            active = false;
            return;
        }
        dis = mc.player.distanceTo(currentTarget);

        if (trapMode()) tickTrap();
        else tickNormal();
    }

    /** Normal: hold while the old position is the better one to hit, up to MaxHoldTime. */
    private void tickNormal() {
        Vec3 eyePos = mc.player.getEyePosition();
        double distDisplayed = boxDist(eyePos, currentTarget.getBoundingBox());
        double distReal = boxDistAtPos(eyePos, currentTarget, realPosition);
        boolean shouldHold = distDisplayed <= range.getNum()
                && distReal > distDisplayed
                && !holdTimer.hasElapsed((long) maxHoldTime.getNum());
        if (shouldHold) {
            if (!active) {
                holdAll = false;
                active = true;
                holdTimer.reset();
            }
        } else if (active) {
            releaseAll();
        }
    }

    /** Trap: freeze them for TrapTime, regardless of attacks, then a short gap, then again. */
    private void tickTrap() {
        long now = System.currentTimeMillis();
        Vec3 eye = mc.player.getEyePosition();
        boolean inReach = boxDist(eye, currentTarget.getBoundingBox()) <= range.getNum();

        // The server still has the last word on reach, judged against where they REALLY are — vanilla
        // allows interaction range plus three. Past that no hit lands whatever we show, so holding on
        // only makes the snap at the end bigger.
        double serverReach = mc.player.entityInteractionRange() + 3.0;
        boolean worthIt = boxDistAtPos(eye, currentTarget, realPosition) <= serverReach;

        if (!active) {
            if (inReach && worthIt && now >= trapResumeAt) {
                holdAll = sync.isEnabled();
                trapStartedAt = now;
                active = true;
            }
            return;
        }
        if (!inReach || !worthIt || now - trapStartedAt >= (long) trapTime.getNum()) {
            releaseAll();
            trapResumeAt = now + (long) reTrapDelay.getNum();
        }
    }

    private void hold(Packet<?> packet, EventPacket event) {
        held.add(packet);
        heldCount.incrementAndGet();
        event.canceled = true;
    }

    /** The target's own movement — what a target-only hold freezes. */
    private boolean isTargetMovement(Packet<?> packet, Entity target) {
        if (packet instanceof ClientboundEntityPositionSyncPacket sync) return sync.id() == target.getId();
        if (packet instanceof ClientboundTeleportEntityPacket tp) return tp.id() == target.getId();
        if (mc.level == null) return false;
        if (packet instanceof ClientboundRotateHeadPacket head) return head.getEntity(mc.level) == target;
        if (packet instanceof ClientboundMoveEntityPacket move) {
            if (move.getEntity(mc.level) != target) return false;
            // Normal keeps its original behaviour of only holding moves that carry a position. A trap
            // holds the turns as well, so the frozen model doesn't stand still while spinning.
            return trapMode() || move.hasPosition();
        }
        return false;
    }

    /** Keep the target's true position and facing current from every update, held or not. */
    private void trackRealPosition(Packet<?> packet, Entity target) {
        if (target == null) return;
        if (packet instanceof ClientboundEntityPositionSyncPacket sync) {
            if (sync.id() == target.getId()) {
                realPosition = sync.values().position();
                realYaw = sync.values().yRot();
                realPitch = sync.values().xRot();
            }
        } else if (packet instanceof ClientboundTeleportEntityPacket tp) {
            if (tp.id() == target.getId()) {
                realPosition = tp.change().position();
                realYaw = tp.change().yRot();
                realPitch = tp.change().xRot();
            }
        } else if (packet instanceof ClientboundMoveEntityPacket move) {
            if (mc.level == null || move.getEntity(mc.level) != target) return;
            if (move.hasPosition()) {
                realPosition = realPosition.add(move.getXa() / 4096.0, move.getYa() / 4096.0, move.getZa() / 4096.0);
            }
            if (move.hasRotation()) {
                realYaw = move.getYRot();
                realPitch = move.getXRot();
            }
        } else if (packet instanceof ClientboundRotateHeadPacket head) {
            if (mc.level != null && head.getEntity(mc.level) == target) realHeadYaw = head.getYHeadRot();
        }
    }

    // ========================
    //   REAL-POSITION GHOST
    // ========================

    /**
     * Draw the target where they really are, for as long as we are holding them somewhere else.
     *
     * <p>Runs on the tick's POST, after the world has ticked the ghost, so the previous position it
     * just recorded is the render interpolation's start — the same reason as FakeLag's ghost.</p>
     *
     * <p>The server sends a player's movement every other tick, so placing the ghost straight on
     * realPosition would walk it in hops. Instead it closes half the remaining gap each tick, which
     * smooths those hops out much as vanilla smooths the real model. It is born on top of the held
     * model, so it visibly slides out of them rather than popping in somewhere else.</p>
     */
    private void updateGhost() {
        Entity t = currentTarget;
        Vec3 real = realPosition;
        String style = showReal.getCurrentMode();
        boolean want = !style.equals("Off") && active
                && mc.player != null && mc.level != null
                && t instanceof AbstractClientPlayer && t.isAlive()
                && real.distanceToSqr(t.position()) > 0.15 * 0.15;
        if (!want) { removeGhost(); return; }
        AbstractClientPlayer source = (AbstractClientPlayer) t;

        if (ghost == null || ghost.level() != mc.level || ghost.source() != source) {
            removeGhost();
            ghost = new GhostPlayer(mc.level, source, GhostPlayer.TARGET_ID);
            ghost.setTranslucent(style.equals("Ghost"));
            ghost.sync(source.position(), source.getYRot(), source.getXRot(), source.getYHeadRot(), source.yBodyRot);
            ghost.setOldPosAndRot();   // first frame: no streak in from wherever it was constructed
            mc.level.addEntity(ghost);
            return;
        }
        ghost.setTranslucent(style.equals("Ghost"));

        Vec3 cur = ghost.position();
        Vec3 pos = cur.distanceToSqr(real) > 8 * 8 ? real : cur.add(real.subtract(cur).scale(0.5));
        // Render-side only, nothing here goes on the wire — but still step by the wrapped error, so a
        // turn across the 180 seam goes the short way round instead of spinning the long way.
        float yaw = ghost.getYRot() + Mth.wrapDegrees(realYaw - ghost.getYRot()) * 0.5f;
        float pitch = ghost.getXRot() + (realPitch - ghost.getXRot()) * 0.5f;
        float head = ghost.yHeadRot + Mth.wrapDegrees(realHeadYaw - ghost.yHeadRot) * 0.5f;

        // Vanilla turns a player's body from their movement inside the tick the ghost skips. Stand in
        // for it: while moving the body swings round under the head, and while standing still it only
        // turns when the head gets too far ahead of it, as a real player's does.
        float body = ghost.yBodyRot;
        float diff = Mth.wrapDegrees(head - body);
        boolean moving = pos.subtract(cur).horizontalDistanceSqr() > 0.05 * 0.05;
        if (moving) body += diff * 0.4f;
        else if (Math.abs(diff) > 50f) body += diff - Math.copySign(50f, diff);

        ghost.sync(pos, yaw, pitch, head, body);
    }

    private void removeGhost() {
        if (ghost == null) return;
        ghost.despawn();
        ghost = null;
    }

    /**
     * Replay everything held, in arrival order. Main thread only.
     *
     * <p>{@code active} drops FIRST, so the network thread stops queuing before we start draining;
     * anything it queued in the instant before is still in the queue and goes out in order. The
     * per-tick sweep catches the vanishingly rare packet that lands after the drain finishes.</p>
     */
    @SuppressWarnings("unchecked")
    private void releaseAll() {
        active = false;
        holdAll = false;
        if (held.isEmpty()) return;
        if (mc.player == null || mc.player.connection == null) {
            held.clear();
            heldCount.set(0);
            return;
        }
        ClientGamePacketListener listener = mc.player.connection;
        Packet<?> p;
        while ((p = held.poll()) != null) {
            heldCount.decrementAndGet();
            try {
                ((Packet<ClientGamePacketListener>) p).handle(listener);
            } catch (Exception ignored) {
                // A stale packet referencing an entity that has since gone; dropping it is correct.
            }
        }
        heldCount.set(0);
        // A trap has let go of a target it may have held for seconds. Grim has them where they really
        // are from now on (in a Sync trap, from the ping answers just sent), but our model slides
        // there over the next three ticks and Aura's aim follows it — so no hits till they've arrived.
        if (trapMode()) noAttackUntil = mc.player.tickCount + RECATCH_TICKS;
    }

    /** Aura holds its swings until this tick: a trap has just let go (see releaseAll). */
    public static volatile int noAttackUntil = Integer.MIN_VALUE;
    /** The game slides a moved player to its new spot over 3 ticks; one more for the aim to settle. */
    private static final int RECATCH_TICKS = 4;

    // ========================
    //   DISTANCE HELPERS
    // ========================
    private double boxDist(Vec3 point, AABB box) {
        double cx = Math.max(box.minX, Math.min(point.x, box.maxX));
        double cy = Math.max(box.minY, Math.min(point.y, box.maxY));
        double cz = Math.max(box.minZ, Math.min(point.z, box.maxZ));
        return point.distanceTo(new Vec3(cx, cy, cz));
    }
    private double boxDistAtPos(Vec3 point, Entity entity, Vec3 pos) {
        float hw = entity.getBbWidth() / 2.0f;
        float h = entity.getBbHeight();
        AABB box = new AABB(pos.x - hw, pos.y, pos.z - hw, pos.x + hw, pos.y + h, pos.z + hw);
        return boxDist(point, box);
    }

    // ========================
    //   TARGET FINDING
    // ========================
    private Entity findTarget() {
        if (mc.player == null || mc.level == null) return null;
        // Prefer Aura's locked target. Aura aims silently, so the real crosshair never points at who
        // we're actually fighting — the hitResult path below would keep missing them.
        if (Aura.enabled && Aura.currentTarget != null
                && !Aura.currentTarget.isDeadOrDying()
                && mc.player.distanceTo(Aura.currentTarget) <= range.getNum()) {
            return Aura.currentTarget;
        }
        HitResult hit = mc.hitResult;
        if (hit instanceof EntityHitResult eResult) {
            if (eResult.getEntity() instanceof LivingEntity target && target != mc.player) {
                if (!target.isDeadOrDying() && mc.player.distanceTo(target) <= range.getNum()) return target;
            }
        }
        Entity closest = null;
        double closestDist = Double.MAX_VALUE;
        for (Player player : mc.level.players()) {
            if (player == mc.player) continue;
            if (player.isDeadOrDying()) continue;
            double dist = mc.player.distanceTo(player);
            if (dist < closestDist && dist <= range.getNum()) {
                closestDist = dist;
                closest = player;
            }
        }
        return closest;
    }

    // ========================
    //   RESET
    // ========================
    private void resetState() {
        currentTarget = null;
        realPosition = Vec3.ZERO;
        active = false;
        holdAll = false;
        releaseRequested = false;
        dis = 0;
        holdTimer.reset();
    }

    @Override
    public void OnDisable() {
        // Toggling off happens on the main thread, so replay rather than drop — a dropped
        // relative-move packet would leave that entity offset until its next absolute update. Not
        // right now though: a keybind toggles mid-tick, after this tick's hit, and held pings answered
        // there are Grim's Post. At the start of the next frame, before any tick's actions, they're not.
        active = false;
        holdAll = false;
        mc.schedule(this::releaseAll);
        resetState();
        removeGhost();
        dropRequested = false;
        trapResumeAt = 0L;
    }

    // Keep these for FakeLag compatibility (other modules may reference them)
    public static final List<Packet<?>> sharedQueue = new ArrayList<>();
    public static boolean sending = false;
    public static void flushQueue() {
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
        }
        sending = false;
    }
}
