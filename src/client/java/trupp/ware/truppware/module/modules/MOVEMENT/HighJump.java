package trupp.ware.truppware.module.modules.MOVEMENT;

import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetHealthPacket;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventFrame;
import trupp.ware.event.events.EventMovementInput;
import trupp.ware.event.events.EventPacket;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.PacketDih;
import trupp.ware.event.events.Timing;
import trupp.ware.interfaces.IKeyMappingExt;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.DirectionalInput;
import trupp.ware.util.RotationUtil;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * HighJump — aim at your feet, blink, right-click a burst of wind charges into the ground, unblink.
 *
 * <p>For the whole burst EVERY packet is held, both ways. Inbound, that includes the explosions and
 * Grim's pings, so none of the knockback reaches you until the end and you stay standing exactly
 * where the server last saw you. Outbound, it includes the throws themselves — each is a real right
 * click, and the packets it makes wait in the queue with everything else.</p>
 *
 * <p>The one thing that has to happen mid-burst: right after each throw, what is held outbound goes
 * to the server as one batch. Not optional — the server will not use a wind charge while the last
 * one's cooldown is running, and it counts that cooldown in its own ticks. Release every throw at
 * the end in one go and they all arrive in the same tick, and only the first one fires. Sent a
 * throw at a time, each lands in its own tick. And because you have not moved (the knockback is
 * still held), every batch just says you are standing on the same spot — so every charge goes off
 * right at your feet and pushes with full force.</p>
 *
 * <p>Once every charge has come back as an explosion, it lets go: the rest of the outbound in one
 * batch, then the inbound — all the knockback at once, one enormous launch. Outbound goes first
 * because replaying the inbound answers Grim's held pings, and those answers have to land after the
 * movement that came before them.</p>
 *
 * <p>Before the hold starts, it swaps to the charges and settles the aim straight down, so neither
 * happens during the burst.</p>
 *
 * <p><b>Fireball</b> is the same jump with fire charges, for servers that make them throwable — the
 * BedWars fireball jump. Vanilla can't throw a fire charge (right-clicking one just lights the block
 * you're looking at), so it needs a server plugin that launches a fireball on right click. Fire
 * charges have no vanilla cooldown for the client to wait on, so FireballDelay spaces the throws to
 * whatever the server's own cooldown is. A plugin that launches you by setting your velocity instead
 * of a vanilla explosion counts too — though a set velocity replaces rather than adds, so those
 * jumps don't stack the way explosions do.</p>
 *
 * <p><b>Angle</b> tilts the throws back from straight down to behind you. The blasts then land a
 * little behind your feet and push you forward as well as up — a long jump instead of a high one.
 * You go the way you were facing when you turned it on.</p>
 *
 * <p><b>TNT</b> throws nothing. Place and light your TNT, stand by it, turn HighJump on: everything
 * is held while you wait, so the server keeps you standing right there when it goes off — every
 * block of TNT that blows is another explosion's worth of knockback, all landing at once. It lets go
 * a moment after the last blast (AfterBoom) or when TNTTimer runs out, whichever comes first, and
 * turns itself off, and you fly.</p>
 */
public class HighJump extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    public ModeSetting mode = new ModeSetting("Mode", List.of("WindCharge", "Fireball", "TNT"));
    public NumberSetting charges = new NumberSetting("Charges", 1, 20, 5, 1);
    /** Ticks between throws, on top of the item's own cooldown. */
    public NumberSetting delay = new NumberSetting("Delay", 0, 10, 0, 1);
    /** How fast the aim drops to straight down, in degrees per frame. */
    public NumberSetting rotSpeed = new NumberSetting("RotSpeed", 5, 90, 35, 5);
    /** Fireball: ticks between throws — fire charges have no client cooldown, so this stands in for the server's. */
    public NumberSetting fireballDelay = new NumberSetting("FireballDelay", 0, 40, 10, 1);
    /** Degrees back from straight down that the charges are thrown, behind you. 0 = straight up. */
    public NumberSetting angle = new NumberSetting("Angle", 0, 75, 0, 5);
    /** TNT: the longest it holds, in seconds, waiting for the blast. */
    public NumberSetting tntTimer = new NumberSetting("TNTTimer", 0.5, 10, 4, 0.1);
    /** TNT: let go a moment after the last blast instead of waiting out the whole timer. */
    public BooleanSetting afterBoom = new BooleanSetting("AfterBoom", true);

    private enum Phase { AIM, THROW, LAND, TNT_HOLD, DONE }

    private volatile Phase phase = Phase.AIM;
    private int thrown;
    private int waitTicks;
    private int aliveTicks;
    private int settleTicks;
    private int landTicks;
    private float lastAimPitch = Float.NaN;
    private int prevSlot = -1;
    private float curYaw, curPitch;
    /** Where the throws aim: behind and down by Angle. Fixed at enable. */
    private float aimYaw, aimPitch;
    private long tntStartedAt;
    private int lastBoomCount, boomTicks;

    /** Our own packets. Main thread only — outgoing packets are sent from it. */
    private final Deque<Packet<?>> held = new ArrayDeque<>();
    private boolean sending = false;
    /** A right click's use-item packet went into the queue this tick — send the batch at tick end. */
    private boolean throwQueued = false;

    /** What the server sent us. Filled on the NETTY thread, drained on the MAIN thread. */
    private final Queue<Packet<?>> heldIn = new ConcurrentLinkedQueue<>();
    private volatile boolean replaying = false;
    /** Explosions that knocked us, counted on the netty thread. */
    private volatile int explosionsSeen;
    /** Netty thread: a buffer is full — let it all go next tick. */
    private volatile boolean releaseRequested;
    /** Netty thread: the world is going away — bin the inbound and stop. */
    private volatile boolean dropRequested;

    private static final int MAX_HELD_IN = 8192;
    private static final int MAX_HELD_OUT = 4096;
    /** Hard stop. We must never sit on the player's connection indefinitely. */
    private static final int MAX_TICKS = 400;
    /** How long to wait after the last throw for its explosion before letting go anyway. */
    private static final int MAX_LAND_TICKS = 30;

    public HighJump() {
        super("HighJump", Category.MOVEMENT, "Stacked wind-charge launch", -1);
        addSettings(mode, charges, delay, rotSpeed, fireballDelay, angle, tntTimer, afterBoom);
    }

    @Override
    public void onEnable() {
        held.clear();
        heldIn.clear();
        sending = false;
        replaying = false;
        throwQueued = false;
        phase = Phase.AIM;
        thrown = 0;
        waitTicks = 0;
        aliveTicks = 0;
        settleTicks = 0;
        landTicks = 0;
        explosionsSeen = 0;
        releaseRequested = false;
        dropRequested = false;
        lastAimPitch = Float.NaN;
        prevSlot = -1;
        lastBoomCount = 0;
        boomTicks = 0;
        if (mc.player != null) {
            curYaw = mc.player.getYRot();
            curPitch = mc.player.getXRot();
            // Straight down, or tilted back by Angle to land the blasts behind you. The yaw turns half a
            // circle from where you face — stepped from the current value, so it never wraps.
            double tilt = angle.getNum();
            aimPitch = (float) (90.0 - tilt);
            aimYaw = tilt > 0 ? curYaw + 180f : curYaw;
        }
        if (tntMode()) {
            // Nothing to aim or throw: hold from this moment on.
            phase = Phase.TNT_HOLD;
            tntStartedAt = System.currentTimeMillis();
        } else if (mc.player != null) {
            prevSlot = mc.player.getInventory().getSelectedSlot();
        }
    }

    @Override
    public void OnDisable() {
        phase = Phase.DONE;
        sendHeld();          // outgoing first — see the class note
        releaseIncoming();
        if (mc.player != null && prevSlot >= 0 && prevSlot < 9) {
            mc.player.getInventory().setSelectedSlot(prevSlot);
        }
        prevSlot = -1;
    }

    private boolean bursting() {
        return phase == Phase.THROW || phase == Phase.LAND || phase == Phase.TNT_HOLD;
    }

    @Override
    public void onEvent(Event e, Timing time) {

        // Input is dead for the whole sequence — anything pressed would move us off the spot the
        // server has us on.
        if (e instanceof EventMovementInput mi) {
            mi.setDirectionalInput(new DirectionalInput(false, false, false, false));
            mi.setJump(false);
            mi.setSneak(false);
            return;
        }

        if (e instanceof EventPacket pe) {
            Packet<?> p = pe.getPacket();

            if (pe.getPacketDih() == PacketDih.INCOMING) {
                if (replaying || !bursting()) return;
                // The world we would replay into is going away. Let it through and stop.
                if (p instanceof ClientboundDisconnectPacket || p instanceof ClientboundLoginPacket
                        || p instanceof ClientboundRespawnPacket || p instanceof ClientboundStartConfigurationPacket) {
                    dropRequested = true;
                    return;
                }
                if (e.canceled || !holdableIncoming(p)) return;
                if (p instanceof ClientboundExplodePacket ex && ex.playerKnockback().isPresent()) explosionsSeen++;
                // A fireball plugin may launch us with a plain velocity instead of an explosion.
                else if (fireball() && p instanceof ClientboundSetEntityMotionPacket m && mc.player != null
                        && m.getId() == mc.player.getId() && m.getMovement().y > 0) explosionsSeen++;
                heldIn.add(p);
                e.canceled = true;
                // Full: hold this one too so nothing jumps the queue, and let the lot go next tick.
                if (heldIn.size() >= MAX_HELD_IN) releaseRequested = true;
                return;
            }

            // Outgoing: ALL of it, the throws included.
            if (sending || !bursting()) return;
            // Count the throw even if something earlier in line (FakeLag) already took the packet,
            // or the burst would never know it had thrown and would run to the hard stop.
            if (p instanceof ServerboundUseItemPacket) throwQueued = true;
            if (e.canceled) return;
            held.addLast(p);
            e.canceled = true;
            if (held.size() >= MAX_HELD_OUT) releaseRequested = true;
            return;
        }

        if (e instanceof EventFrame) {
            if (mc.player == null || tntMode()) return;   // TNT: nothing to aim at
            // Only AIM moves the aim. Once the burst starts the rotation is FROZEN, so every throw
            // carries the rotation the server already has.
            if (phase == Phase.AIM) {
                // One turning budget shared by yaw and pitch, so a tilted aim swings round smoothly.
                float step = (float) rotSpeed.getNum();
                float dy = aimYaw - curYaw, dp = aimPitch - curPitch;
                float len = (float) Math.sqrt(dy * dy + dp * dp);
                if (len > step) { dy *= step / len; dp *= step / len; }
                curYaw += dy;
                curPitch = Math.max(-90f, Math.min(90f, curPitch + dp));
                curYaw = snapGcd(curYaw);
                curPitch = snapGcd(curPitch);
            }
            RotationUtil.set(curYaw, curPitch);
            return;
        }

        if (!(e instanceof EventTick)) return;

        // Tick end: the right click from this tick's start has been handled by vanilla by now. If it
        // made a throw, send everything held up to and including it as one batch.
        if (time == Timing.POST) {
            // TNT throws nothing — a right click while waiting is just held like everything else.
            if (tntMode()) { throwQueued = false; return; }
            if (throwQueued) {
                throwQueued = false;
                thrown++;
                sendHeld();
                waitTicks = (int) delay.getNum();
                if (fireball()) waitTicks = Math.max(waitTicks, (int) fireballDelay.getNum());
                if (thrown >= (int) charges.getNum()) phase = Phase.LAND;
            }
            return;
        }

        if (dropRequested) { heldIn.clear(); finish(); return; }
        if (mc.player == null || mc.gameMode == null) { finish(); return; }
        if (++aliveTicks > MAX_TICKS || releaseRequested) { finish(); return; }

        switch (phase) {
            case AIM -> {
                // Settled means the aim has STOPPED MOVING, not that it reached an exact number —
                // snapped to the mouse GCD, straight down is often a fraction short of 90.
                // With an Angle the yaw has half a turn to make as well — wait for both.
                if (Float.isNaN(lastAimPitch) || Math.abs(curPitch - lastAimPitch) > 0.001f
                        || Math.abs(aimYaw - curYaw) > 1.5f) {
                    lastAimPitch = curPitch;
                    settleTicks = 0;
                    return;
                }
                // Give the movement packet carrying this exact rotation a couple of ticks to go out,
                // THEN swap to the charges — both before the hold begins.
                if (++settleTicks < 2) return;

                int slot = findCharge();
                if (slot < 0) { finish(); return; }
                mc.player.getInventory().setSelectedSlot(slot);
                phase = Phase.THROW;
            }
            case THROW -> {
                if (waitTicks > 0) { waitTicks--; return; }
                int slot = findCharge();
                if (slot < 0) { phase = Phase.LAND; return; }
                ItemStack stack = mc.player.getInventory().getItem(slot);
                // The server throws away a use during the cooldown, so don't click into it.
                if (mc.player.getCooldowns().isOnCooldown(stack)) return;

                // A real right click — vanilla handles it later this tick, exactly as if you pressed
                // it. Its packets land in the queue; tick end sends them.
                ((IKeyMappingExt) mc.options.keyUse).truppware$click();
            }
            case LAND -> {
                // Keep holding until the last charge has gone off at our feet — let go early and the
                // server finds us somewhere else for it.
                if (explosionsSeen >= thrown || ++landTicks > MAX_LAND_TICKS) finish();
            }
            case TNT_HOLD -> {
                // Timer's up: go, blast or no blast.
                if (System.currentTimeMillis() - tntStartedAt >= (long) (tntTimer.getNum() * 1000)) { finish(); return; }
                // AfterBoom: a few ticks after the LAST explosion, since more TNT may still be chaining.
                int seen = explosionsSeen;
                if (seen != lastBoomCount) { lastBoomCount = seen; boomTicks = 0; return; }
                if (afterBoom.isEnabled() && seen > 0 && ++boomTicks >= 3) finish();
            }
            case DONE -> finish();
        }
    }

    /**
     * Let go: every held outgoing packet in one batch, THEN the inbound. Replaying the inbound answers
     * the pings it holds, and those answers must follow the movement that came before them.
     */
    private void finish() {
        phase = Phase.DONE;
        sendHeld();
        releaseIncoming();   // all the knockback, at once
        if (toggled) toggle();
    }

    /** Send everything held outbound, in order, as one batch. Main thread. */
    private void sendHeld() {
        if (held.isEmpty()) return;
        if (mc.player == null || mc.player.connection == null) { held.clear(); return; }
        sending = true;
        Packet<?> p;
        while ((p = held.pollFirst()) != null) {
            mc.player.connection.getConnection().send(p);
        }
        sending = false;
    }

    /**
     * What we are willing to sit on: everything, Grim's pings included, except a keep-alive (vanilla's
     * timeout, which is not order-sensitive) and a death, which has to land at once or the client
     * keeps playing a player the server has already killed.
     */
    private boolean holdableIncoming(Packet<?> p) {
        if (p instanceof ClientboundKeepAlivePacket) return false;
        if (p instanceof ClientboundSetHealthPacket h && h.getHealth() <= 0.0f) return false;
        return true;
    }

    /** Replay the inbound buffer. Called from the tick, so we're on the main thread. */
    @SuppressWarnings("unchecked")
    private void releaseIncoming() {
        if (heldIn.isEmpty()) return;
        if (mc.player == null || mc.player.connection == null) { heldIn.clear(); return; }
        ClientGamePacketListener listener = mc.player.connection;
        replaying = true;
        Packet<?> p;
        while ((p = heldIn.poll()) != null) {
            try {
                ((Packet<ClientGamePacketListener>) p).handle(listener);
            } catch (Exception ignored) {
                // Stale packet against a world that moved on under it; dropping it is correct.
            }
        }
        replaying = false;
    }

    private boolean fireball() {
        return mode.getCurrentMode().equals("Fireball");
    }

    private boolean tntMode() {
        return mode.getCurrentMode().equals("TNT");
    }

    private Item chargeItem() {
        return fireball() ? Items.FIRE_CHARGE : Items.WIND_CHARGE;
    }

    private int findCharge() {
        Item want = chargeItem();
        for (int i = 0; i < 9; i++) {
            if (mc.player.getInventory().getItem(i).is(want)) return i;
        }
        return -1;
    }

    /** The real per-mouse-count rotation step, so consecutive deltas stay GCD multiples. AutoPearl uses it too. */
    public static float snapGcd(float v) {
        double sens = Minecraft.getInstance().options.sensitivity().get();
        double f = sens * 0.6 + 0.2;
        double gcd = f * f * f * 1.2;
        if (gcd <= 0) return v;
        return (float) (Math.round(v / gcd) * gcd);
    }
}
