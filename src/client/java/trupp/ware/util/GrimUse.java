package trupp.ware.util;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import trupp.ware.mixin.client.LivingEntityAccessor;

import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * Whether Grim thinks you're using an item — the state its MultiActionsA (hit while using) and
 * MultiActionsE (swing while using) flag on — worked out from the packets that really cross the wire,
 * in the order Grim reads them, by Grim's own rules (PacketPlayerDigging, PacketSelfMetadataListener).
 * Fed from the connection itself, so every packet counts whoever sent it: Aura, NoSlow, vanilla,
 * FakeLag's held packets when they finally go.
 *
 * <p>Your packets: a use with something usable in that hand sets it, in the slot you're on; a release
 * clears it; a slot change only clears it at the next movement packet, so swapping away and back in
 * one tick leaves it set.</p>
 *
 * <p>The server's: whenever the server tells you your "using" flag, Grim pings you just before and
 * just after. When you answer the first it calls you not using; when you answer the second it sets
 * you to whatever the server said — unless a use or release of yours arrived after the first answer.
 * So a release sent before you've answered an echo that says "using" gets undone a moment later, and
 * the next hit flags. This plays the same pings and answers through, so it's undone here too.</p>
 */
public final class GrimUse {

    private GrimUse() {}

    private static final int NONE = Integer.MIN_VALUE;

    // ---- Grim's packetStateData, once it has read everything we've sent ----
    /** slowedByUsingItemSlot: the slot the use was in, NONE if not using. */
    private static int usingSlot = NONE;
    /** itemInUseHand == OFF_HAND: flags whatever slot you're on. */
    private static boolean offhand = false;
    /** lastSlotSelected. -1 until known. */
    private static int slot = -1;
    /** slowedByUsingItemTransaction, counted in our own answers: how many we'd sent at our last use/release. */
    private static int usedAt = NONE;
    /** Answers to Grim's pings sent so far — Grim's lastTransactionReceived, in our numbering. */
    private static int pongs = 0;

    /** One "using" flag from the server, between the ping before it and the ping after it. */
    private static final class Echo {
        int before, after = NONE;
        boolean active, offhand;
        /** Our answer number for the ping before it, once sent. */
        int beforeAnswered = NONE;
    }

    private static final ArrayDeque<Echo> echoes = new ArrayDeque<>();
    /** The last ping in (network thread). */
    private static int lastPing = NONE;
    /** Ping ids we've answered lately, and the answer number each got — for an echo read after its ping was answered. */
    private static final int[] answeredId = new int[32], answeredAt = new int[32];
    private static int answeredCount = 0;

    /** Grim would flag a hit or a swing right now: using, and in the hand you'd swing with. */
    public static synchronized boolean blocking() {
        return usingSlot != NONE && (offhand || usingSlot == slot);
    }

    /** Grim has you using anything at all — a release is owed before you're clear. */
    public static synchronized boolean using() {
        return usingSlot != NONE;
    }

    // ------------------------------------------------------------------ the wire

    /** Every packet that really leaves, in order. */
    public static void sent(Packet<?> p) {
        if (p instanceof ServerboundPongPacket pong) {
            pong(pong.getId());
        } else if (p instanceof ServerboundUseItemPacket use) {
            LocalPlayer me = Minecraft.getInstance().player;
            ItemStack s = me == null ? ItemStack.EMPTY : me.getItemInHand(use.getHand());
            // Swords too: Grim lets you block with one on a 1.8 server. (Food you're too full to eat
            // counts here when Grim wouldn't — that errs toward "release first", never toward a flag.)
            boolean usable = me != null && !s.isEmpty() && (s.is(ItemTags.SWORDS) || s.getUseDuration(me) > 0);
            use(usable, s.isEmpty(), use.getHand() == InteractionHand.OFF_HAND,
                    me == null ? 0 : me.getInventory().getSelectedSlot());
        } else if (p instanceof ServerboundPlayerActionPacket act
                && act.getAction() == ServerboundPlayerActionPacket.Action.RELEASE_USE_ITEM) {
            release();
        } else if (p instanceof ServerboundSetCarriedItemPacket carried) {
            slot(carried.getSlot());
        } else if (p instanceof ServerboundMovePlayerPacket || p instanceof ServerboundClientTickEndPacket) {
            move();
        }
    }

    /** Every packet that arrives, in arrival order (network thread). */
    public static void received(Packet<?> p) {
        if (p instanceof ClientboundBundlePacket bundle) {
            for (Packet<?> sub : bundle.subPackets()) received(sub);
        } else if (p instanceof ClientboundPingPacket ping) {
            ping(ping.getId());
        } else if (p instanceof ClientboundSetEntityDataPacket data) {
            LocalPlayer me = Minecraft.getInstance().player;
            if (me == null || data.id() != me.getId()) return;
            int flags = LivingEntityAccessor.truppware$livingFlags().id();
            for (SynchedEntityData.DataValue<?> v : data.packedItems()) {
                if (v.id() == flags && v.value() instanceof Byte b) {
                    echo((b & 1) != 0, (b & 2) != 0);
                    return;
                }
            }
        } else if (p instanceof ClientboundLoginPacket || p instanceof ClientboundRespawnPacket) {
            reset();
        }
    }

    // ------------------------------------------------------------------ Grim's rules

    /** A use. {@code empty}: nothing in that hand (Grim clears). {@code selected}: our slot, if Grim's isn't known yet. */
    public static synchronized void use(boolean usable, boolean empty, boolean offhandUse, int selected) {
        usedAt = pongs;
        if (slot < 0) slot = selected;
        if (empty) {
            usingSlot = NONE;
        } else if (usable) {
            usingSlot = slot;
            offhand = offhandUse;
        }
    }

    public static synchronized void release() {
        usingSlot = NONE;
        usedAt = pongs;
    }

    public static synchronized void slot(int s) {
        slot = s;
    }

    /** A movement packet (or tick end): only now does a different slot end the use. */
    public static synchronized void move() {
        if (usingSlot != NONE && !offhand && usingSlot != slot) usingSlot = NONE;
    }

    public static synchronized void ping(int id) {
        for (Echo e : echoes) if (e.after == NONE) e.after = id;
        lastPing = id;
    }

    /** The server's "using" flag for us. */
    public static synchronized void echo(boolean active, boolean offhandUse) {
        if (lastPing == NONE) return;
        Echo e = new Echo();
        e.before = lastPing;
        e.active = active;
        e.offhand = offhandUse;
        // The main thread may have answered that ping already, before this was even read.
        int at = answerOf(e.before);
        if (at != NONE) firstAnswer(e, at);
        echoes.addLast(e);
        while (echoes.size() > 64) echoes.removeFirst();
    }

    /** We answered a ping. */
    public static synchronized void pong(int id) {
        pongs++;
        answeredId[answeredCount % answeredId.length] = id;
        answeredAt[answeredCount % answeredAt.length] = pongs;
        answeredCount++;
        for (Iterator<Echo> it = echoes.iterator(); it.hasNext(); ) {
            Echo e = it.next();
            if (e.beforeAnswered == NONE && e.before == id) {
                firstAnswer(e, pongs);
            } else if (e.beforeAnswered != NONE && e.after == id) {
                it.remove();
                // Grim: set to what the server said, unless a use or release of ours came after the first answer.
                if (usedAt < e.beforeAnswered) {
                    usingSlot = e.active ? slot : NONE;
                    if (e.active) offhand = e.offhand;
                }
            }
        }
    }

    /** The ping before an echo is answered: Grim calls you not using — for now. */
    private static void firstAnswer(Echo e, int at) {
        e.beforeAnswered = at;
        // Our own use/release after that answer stands; one before it is what Grim overrides here.
        if (usedAt < at) usingSlot = NONE;
    }

    private static int answerOf(int id) {
        int n = Math.min(answeredCount, answeredId.length);
        for (int i = 1; i <= n; i++) {
            int k = (answeredCount - i) % answeredId.length;
            if (answeredId[k] == id) return answeredAt[k];
        }
        return NONE;
    }

    public static synchronized void reset() {
        usingSlot = NONE;
        offhand = false;
        slot = -1;
        usedAt = NONE;
        echoes.clear();
        lastPing = NONE;
    }
}
