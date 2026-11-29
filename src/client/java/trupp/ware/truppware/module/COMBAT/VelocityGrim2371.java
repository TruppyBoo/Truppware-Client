package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundDamageEventPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundTeleportToEntityPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import trupp.ware.event.events.EventPacket;
import trupp.ware.event.events.PacketDih;
import trupp.ware.util.RotationUtil;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Velocity "Grim2371" — ported from LiquidBounce.
 *
 * <ol>
 *   <li>After we take damage, the knockback that follows is dropped, and everything else coming in
 *       is held from then on, Grim's pings included.</li>
 *   <li>Next tick we're standing on something (and not attacking, interacting or using an item), it
 *       lets the held packets go and right-clicks the top of the block under our feet, then sends
 *       a look straight down — the click's rotation.</li>
 *   <li>The player is frozen — no tick, no movement packets — until the server answers with the
 *       block update for our feet and Grim's next ping has been answered, or 20 ticks pass.</li>
 * </ol>
 *
 * <p>Differences from the original: 1.21.11 has no ServerboundAttackPacket (attacks are
 * ServerboundInteractPacket, already covered) or ServerboundSpectatorActionPacket (its job is
 * ServerboundTeleportToEntityPacket here). The coroutine's one-tick waits are tick counters. And
 * the hold gives up after two seconds if we never land, rather than holding the world forever.</p>
 */
final class VelocityGrim2371 {

    private final Minecraft mc = Minecraft.getInstance();

    // Touched from the netty thread (incoming) and the main thread (tick, outgoing).
    private volatile boolean cancelNextVelocity = false;
    private volatile boolean delay = false;
    private volatile boolean needClick = false;
    private volatile boolean waitForPing = false;
    private volatile boolean waitForUpdate = false;
    /** Netty: the block update for our feet arrived — the next tick starts waiting for a ping. */
    private volatile boolean blockUpdateSeen = false;

    private boolean shouldSkip = false;
    private int freezeTicks = 0;
    private int delayTicks = 0;
    private int tick = 0;
    /** The tick on which the post-pong wait ends, or -1. */
    private int pongDoneAt = -1;

    private final Queue<Packet<?>> held = new ConcurrentLinkedQueue<>();

    private static final int MAX_FREEZE_TICKS = 20;
    private static final int MAX_DELAY_TICKS = 40;

    void reset() {
        cancelNextVelocity = false;
        delay = false;
        needClick = false;
        waitForPing = false;
        waitForUpdate = false;
        blockUpdateSeen = false;
        shouldSkip = false;
        freezeTicks = 0;
        delayTicks = 0;
        pongDoneAt = -1;
    }

    /** Main thread: let go of everything held, then reset. */
    void stop() {
        flush();
        reset();
    }

    /** LocalPlayer.tick is skipped while this is true. */
    boolean freezePlayer() {
        return waitForUpdate;
    }

    void onPacket(EventPacket pe) {
        Packet<?> p = pe.getPacket();
        LocalPlayer player = mc.player;
        if (player == null) return;

        if (pe.getPacketDih() == PacketDih.OUTGOING) {
            if (p instanceof ServerboundInteractPacket || p instanceof ServerboundTeleportToEntityPacket
                    || p instanceof ServerboundUseItemOnPacket) {
                shouldSkip = true;
            }
            if (p instanceof ServerboundMovePlayerPacket m && m.hasPosition() && waitForUpdate) {
                pe.canceled = true;
                return;
            }
            if (p instanceof ServerboundPongPacket && waitForPing && pongDoneAt < 0) {
                pongDoneAt = tick + 1;
            }
            return;
        }

        // ── Incoming (netty thread) ──
        if (p instanceof ClientboundDisconnectPacket || p instanceof ClientboundLoginPacket
                || p instanceof ClientboundRespawnPacket || p instanceof ClientboundStartConfigurationPacket) {
            held.clear();   // the world we'd replay into is going away
            reset();
            return;
        }
        if (pe.canceled) return;

        if (p instanceof ClientboundBlockUpdatePacket bu && waitForUpdate && bu.getPos().equals(player.blockPosition())) {
            blockUpdateSeen = true;
            needClick = false;
            return;
        }

        if (waitForUpdate) return;
        if (delay) {
            // Hold everything until the click — except a keep-alive, which is a timeout, not a packet.
            if (!(p instanceof ClientboundKeepAlivePacket)) {
                held.add(p);
                pe.canceled = true;
            }
            return;
        }

        // Only the knockback that follows damage — other velocity (pistons, explosions, plugins) is left alone.
        if (p instanceof ClientboundDamageEventPacket dmg && dmg.entityId() == player.getId()) {
            cancelNextVelocity = true;
        } else if (cancelNextVelocity && p instanceof ClientboundSetEntityMotionPacket m && m.getId() == player.getId()) {
            pe.canceled = true;
            delay = true;
            delayTicks = 0;
            cancelNextVelocity = false;
            needClick = true;
        }
    }

    /** Main thread, once per client tick, before the player ticks. */
    void onTick() {
        LocalPlayer p = mc.player;
        if (p == null || mc.gameMode == null || mc.level == null) {
            held.clear();
            reset();
            return;
        }
        tick++;

        // The coroutine's waitTicks(1) after each reply, as tick counters.
        if (blockUpdateSeen) {
            blockUpdateSeen = false;
            waitForPing = true;
        }
        if (pongDoneAt >= 0 && tick >= pongDoneAt) {
            pongDoneAt = -1;
            waitForUpdate = false;
            waitForPing = false;
        }

        // Never landed to click: stop holding the world, the knockback is gone anyway.
        if (delay && ++delayTicks > MAX_DELAY_TICKS) {
            delay = false;
            needClick = false;
            flush();
        }

        BlockHitResult hit = null;
        if (needClick && !shouldSkip && !p.isUsingItem()) {
            // Straight down from the eyes — the top of the block we're standing on.
            Vec3 eye = p.getEyePosition();
            BlockHitResult r = mc.level.clip(new ClipContext(eye, eye.add(0, -p.blockInteractionRange(), 0),
                    ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
            if (r.getType() == HitResult.Type.BLOCK && r.getBlockPos().relative(r.getDirection()).equals(p.blockPosition())) {
                hit = r;
            }
        }

        if (hit != null) {
            delay = false;
            flush();

            InteractionResult res = mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, hit);
            if (res.consumesAction()) p.swing(InteractionHand.MAIN_HAND);

            float yaw = RotationUtil.sendYaw(p.getYRot());
            if (RotationUtil.sendPitch(p.getXRot()) != 90f) {
                p.connection.send(new ServerboundMovePlayerPacket.Rot(yaw, 90f, p.onGround(), p.horizontalCollision));
            } else {
                p.connection.send(new ServerboundMovePlayerPacket.StatusOnly(p.onGround(), p.horizontalCollision));
            }

            freezeTicks = 0;
            waitForUpdate = true;
            needClick = false;
        }

        if (waitForUpdate && ++freezeTicks > MAX_FREEZE_TICKS) {
            waitForUpdate = false;
            waitForPing = false;
            needClick = false;
            pongDoneAt = -1;
        }

        shouldSkip = false;
    }

    /** Replay the held packets, in order. Main thread only. */
    @SuppressWarnings("unchecked")
    private void flush() {
        LocalPlayer p = mc.player;
        if (p == null || p.connection == null) { held.clear(); return; }
        ClientGamePacketListener listener = p.connection;
        Packet<?> packet;
        while ((packet = held.poll()) != null) {
            try {
                ((Packet<ClientGamePacketListener>) packet).handle(listener);
            } catch (Exception ignored) {
                // A stale packet about something that's gone; dropping it is correct.
            }
        }
    }
}
