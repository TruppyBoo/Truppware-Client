package trupp.ware.truppware.module.modules.MOVEMENT;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetHealthPacket;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventPacket;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.PacketDih;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.NumberSetting;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * KBFly — bank the knockback you take, then spend it one hit per tick and fly on it.
 *
 * <p><b>Banking.</b> The first knockback that would lift you starts it: from then on everything the
 * server sends is held, in order, Grim's pings included — the world freezes for you while you keep
 * taking hits, and every hit's knockback goes in the bank. It stops banking once the hits stop for
 * Settle, after HoldTime at most, or once MaxStored knockbacks are in.</p>
 *
 * <p><b>Flying.</b> Then the held packets are let through a slice at a time: everything up to and
 * including the next knockback, one knockback every Spacing ticks. Each one sets your motion again —
 * up and away — so you're carried along for as long as the bank lasts. Anything new that arrives
 * meanwhile joins the back of the queue, so order is kept and fresh hits extend the flight.</p>
 *
 * <p>To Grim it reads as a slow connection catching up: every knockback is acknowledged (its ping
 * answered) the tick you actually take it, so what you do matches what it expects. Your own
 * teleport or death lets everything go at once. While this is on, Velocity stands aside — otherwise
 * it would cancel or delay the knockback before it got banked.</p>
 */
public class KBFly extends Module {

    public static KBFly instance;

    private final Minecraft mc = Minecraft.getInstance();

    /** The longest it banks for, in ms. */
    public NumberSetting holdTime = new NumberSetting("HoldTime", 500, 10000, 3000, 100);
    /** Stop banking once no new knockback has come for this long (ms). */
    public NumberSetting settle = new NumberSetting("Settle", 100, 3000, 600, 50);
    /** Stop banking once this many knockbacks are held. */
    public NumberSetting maxStored = new NumberSetting("MaxStored", 2, 60, 20, 1);
    /** Ticks between released knockbacks. 1 = one every tick, the smoothest flight. */
    public NumberSetting spacing = new NumberSetting("Spacing", 1, 10, 1, 1);

    private enum State { IDLE, BANK, SPEND }

    private volatile State state = State.IDLE;
    private final Queue<Packet<?>> held = new ConcurrentLinkedQueue<>();
    /** Own knockbacks waiting in the queue. */
    private final AtomicInteger banked = new AtomicInteger();
    private volatile long startedAt, lastKbAt;
    /** Netty: our teleport, death or a full queue — let it all go at once. */
    private volatile boolean flushAll = false;
    /** Netty: the world is going away — bin the queue. */
    private volatile boolean drop = false;
    private int wait = 0;

    private static final int MAX_HELD = 8192;

    public KBFly() {
        super("KBFly", Category.MOVEMENT, "Holds the knockback you take, then releases it one hit per tick so you fly", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(holdTime, settle, maxStored, spacing);
        instance = this;
    }

    /** Velocity checks this and stays out of the way. */
    public static boolean on() {
        return instance != null && instance.toggled;
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (e instanceof EventPacket pe) {
            if (pe.getPacketDih() == PacketDih.INCOMING) onIncoming(pe);
            return;
        }
        if (!(e instanceof EventTick) || time != Timing.PRE) return;

        LocalPlayer p = mc.player;
        if (p == null || drop) {
            held.clear();
            reset();
            return;
        }
        if (flushAll || p.isDeadOrDying()) {
            releaseAll();
            reset();
            return;
        }

        long now = System.currentTimeMillis();
        switch (state) {
            case BANK -> {
                if (now - startedAt >= (long) holdTime.getNum() || now - lastKbAt >= (long) settle.getNum()
                        || banked.get() >= (int) maxStored.getNum()) {
                    state = State.SPEND;
                    wait = 0;
                }
            }
            case SPEND -> {
                if (wait > 0) { wait--; return; }
                spendOne(p);
                wait = (int) spacing.getNum() - 1;
                if (held.isEmpty()) reset();
            }
            default -> { }
        }
    }

    /** Netty thread: queue, cancel, flag — never replay here. */
    private void onIncoming(EventPacket pe) {
        Packet<?> packet = pe.getPacket();
        LocalPlayer p = mc.player;
        if (p == null) return;

        if (packet instanceof ClientboundDisconnectPacket || packet instanceof ClientboundLoginPacket
                || packet instanceof ClientboundRespawnPacket || packet instanceof ClientboundStartConfigurationPacket) {
            if (state != State.IDLE) drop = true;
            return;
        }
        if (pe.canceled || packet instanceof ClientboundKeepAlivePacket) return;

        boolean ownKb = packet instanceof ClientboundSetEntityMotionPacket m && m.getId() == p.getId();
        if (state == State.IDLE) {
            // Only a push that would lift us starts a bank.
            if (!ownKb || ((ClientboundSetEntityMotionPacket) packet).getMovement().y <= 0) return;
            startedAt = System.currentTimeMillis();
            state = State.BANK;
        }

        held.add(packet);
        pe.canceled = true;
        if (ownKb) {
            banked.incrementAndGet();
            lastKbAt = System.currentTimeMillis();
        }
        if (packet instanceof ClientboundPlayerPositionPacket
                || (packet instanceof ClientboundSetHealthPacket hp && hp.getHealth() <= 0)
                || held.size() >= MAX_HELD) {
            flushAll = true;
        }
    }

    /** Replay up to and including the next knockback of ours — one hit's worth. Main thread. */
    @SuppressWarnings("unchecked")
    private void spendOne(LocalPlayer p) {
        if (p.connection == null) { held.clear(); return; }
        ClientGamePacketListener listener = p.connection;
        Packet<?> packet;
        while ((packet = held.poll()) != null) {
            replay(packet, listener);
            if (packet instanceof ClientboundSetEntityMotionPacket m && m.getId() == p.getId()) {
                banked.decrementAndGet();
                return;
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void releaseAll() {
        LocalPlayer p = mc.player;
        if (p == null || p.connection == null) { held.clear(); return; }
        ClientGamePacketListener listener = p.connection;
        Packet<?> packet;
        while ((packet = held.poll()) != null) replay(packet, listener);
    }

    @SuppressWarnings("unchecked")
    private static void replay(Packet<?> packet, ClientGamePacketListener listener) {
        try {
            ((Packet<ClientGamePacketListener>) packet).handle(listener);
        } catch (Exception ignored) {
            // A stale packet about something that's gone; dropping it is correct.
        }
    }

    private void reset() {
        state = State.IDLE;
        banked.set(0);
        flushAll = false;
        drop = false;
        wait = 0;
    }

    @Override
    public void OnDisable() {
        releaseAll();
        reset();
    }
}
