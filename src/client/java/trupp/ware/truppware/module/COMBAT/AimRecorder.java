package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventPacket;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.PacketDih;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.player.Scaffold;
import trupp.ware.truppware.module.render.Freecam;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.GhostPlayer;
import trupp.ware.util.RotationUtil;
import trupp.ware.util.aim.AimData;
import trupp.ware.util.aim.AimModel;
import trupp.ware.util.aim.NeuralAim;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * AimRecorder — records how YOU aim, so Aura's Neural aim can do it the same way.
 *
 * <p>Turn it on and aim. Every tick it notes the situation (how far off the target you are, how
 * you've been moving, how the target's moving) and the turn your hand made next. Turn it off and it
 * trains the network on everything recorded so far (AutoTrain), in the background, in a few seconds.
 * Recordings add up across sessions — five minutes or more makes a much better copy of you.</p>
 *
 * <p>Trainer: a dummy of you appears in front of you and strafes, jumps, closes in and backs off, and
 * every few seconds vanishes and reappears somewhere else for you to flick to. Just keep your
 * crosshair on it like you would on a real opponent. It's only on your screen, can't be hit, and is
 * never a target for anything. The action bar shows how much of the time you're on it and how fast
 * your flicks land. Live: no dummy — records your real fights, against players (and mobs, with Mobs
 * on); whoever you're on 0.4 s later is taken as who you were going for.</p>
 *
 * <p>Bridge: a separate recording, and a separate network, for Scaffold. Bridge by hand — any style
 * — and every block you place teaches it: the ticks leading up to the click (up to a second, back to
 * your last block) are labelled with the face you clicked. Turning round onto the bridge, holding
 * while you back up, the little corrections between blocks. Only blocks placed below your eyes count,
 * so building a wall in front of you doesn't. Turn it off and it trains the bridging aim.</p>
 *
 * <p>Nothing is recorded while any module is turning you (Aura, Scaffold...) or a screen is open —
 * it only ever learns from your own hand. Commands: {@code .aim stats}, {@code .aim train},
 * {@code .aim clear} (delete the recordings), {@code .aim reset} (delete the trained aim); add
 * {@code bridge} for the bridging ones ({@code .aim train bridge}).</p>
 */
public class AimRecorder extends Module {

    public static AimRecorder instance;

    private final Minecraft mc = Minecraft.getInstance();
    private final Random random = new Random();

    public ModeSetting mode = new ModeSetting("Mode", List.of("Trainer", "Live", "Bridge"));
    /** Live: mobs count as targets too, not just players. */
    public BooleanSetting mobs = new BooleanSetting("Mobs", true);
    /** Trainer: about how often (seconds) the dummy reappears somewhere new for a flick. */
    public NumberSetting flickEvery = new NumberSetting("FlickEvery", 1, 8, 3, 0.5);
    /** Trainer: the dummy's top strafing speed, blocks per tick (sprinting is about 0.28). */
    public NumberSetting dummySpeed = new NumberSetting("DummySpeed", 0.05, 0.4, 0.26, 0.01);
    /** Train as soon as recording is turned off. */
    public BooleanSetting autoTrain = new BooleanSetting("AutoTrain", true);
    /**
     * Aura Neural: how much of your hand's variation to keep. 1 = as much as you have, 0 = always your
     * average move (smooth, but every turn from the same spot is identical).
     */
    public NumberSetting randomness = new NumberSetting("Randomness", 0, 2, 1, 0.05);
    /**
     * Aura Neural: how smoothly the hand's wobble moves from tick to tick. 0 = every tick's wobble is
     * fresh (jittery), 1 = it carries over strongly from the tick before (glides, but drifts more).
     */
    public NumberSetting smooth = new NumberSetting("Smooth", 0, 1, 0.5, 0.05);

    /** Lookahead for Live: whoever you're on this many ticks later is who you were going for. */
    private static final int HINDSIGHT = 8;
    private static final int TRAINER_ID = -1_337_422;

    /** One tick as recorded: your rotation, your eye, and every candidate target {cx, cy, cz, width}. */
    private record Tick(float yaw, float pitch, Vec3 eye, boolean valid, Map<Integer, double[]> targets, boolean teleport) {}

    /** Bridge: one tick as recorded, numbered. */
    private record BridgeTick(int no, float yaw, float pitch, Vec3 eye, boolean valid) {}

    /** Bridge: a block you placed — the block clicked (its outline) and the face. */
    private record Click(AABB box, Direction face) {}

    /** Bridge: label at most this many ticks before a click (a second). */
    private static final int BRIDGE_RUN = 20;

    private boolean started = false;
    /** Where this session's recordings go — follows Mode, flushing the old one if it changes. */
    private AimModel recordingTo = AimModel.COMBAT;
    private final List<Tick> window = new ArrayList<>();
    private final List<float[]> pending = new ArrayList<>();
    private int recorded = 0;
    private int lastId = Integer.MIN_VALUE;
    private int acq = 0;

    // ---- Trainer dummy ----
    private GhostPlayer dummy;
    private double dx, dy, dz, vx, vy, vz, baseY;
    private int phaseTicks, flickIn;
    private double strafeDir = 1, wantSpeed, wantDist = 3.5;
    private boolean teleported;
    // stats
    private int onTicks, allTicks, flickTicks = -1, flicks;
    private long flickTotalTicks;

    // ---- Bridge ----
    private final List<BridgeTick> bridge = new ArrayList<>();
    private int bridgeNo = 0, lastClickNo = Integer.MIN_VALUE, blocks = 0;
    /** The block you placed since the last tick, waiting to label the ticks before it. */
    private Click click;

    public AimRecorder() {
        super("AimRecorder", Category.COMBAT, "Records your aim (fights, or Bridge mode for Scaffold) so Neural aim can copy it", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(mode, mobs, flickEvery, dummySpeed, autoTrain, randomness, smooth);
        instance = this;
    }

    /** Aura Neural reads this. */
    public static double randomnessNow() {
        AimRecorder r = instance;
        return r == null ? 1.0 : r.randomness.getNum();
    }

    public static double smoothNow() {
        AimRecorder r = instance;
        return r == null ? 0.5 : r.smooth.getNum();
    }

    @Override
    public void onEnable() {
        started = true;
        window.clear();
        pending.clear();
        resetBridge();
        recorded = 0;
        blocks = 0;
        lastId = Integer.MIN_VALUE;
        onTicks = allTicks = flicks = 0;
        flickTicks = -1;
        flickTotalTicks = 0;
        recordingTo = target();
        if (bridgeMode()) {
            if (Scaffold.enabled) AimModel.say("Scaffold is on — I only learn from your own hand, so turn it off while recording.");
            AimModel.say("recording your bridging. Bridge by hand, any style — every block you place teaches me. Turn me off to train.");
            return;
        }
        if (Aura.enabled) AimModel.say("Aura is on — I only learn while nothing is turning you, so turn it off while recording.");
        AimModel.say(mode.getCurrentMode().equals("Trainer")
                ? "recording. Keep your crosshair on the dummy like it's a real fight. Turn me off to train."
                : "recording your real fights. Turn me off to train.");
    }

    private boolean bridgeMode() {
        return mode.getCurrentMode().equals("Bridge");
    }

    /** The recordings (and network) the current Mode feeds. */
    private AimModel target() {
        return bridgeMode() ? AimModel.BRIDGE : AimModel.COMBAT;
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (e instanceof EventPacket ep) {
            if (started && ep.getPacketDih() == PacketDih.OUTGOING && ep.getPacket() instanceof ServerboundUseItemOnPacket use) {
                placed(use);
            }
            return;
        }
        if (!(e instanceof EventTick)) return;
        // Turned on by a saved config at startup, not by you: don't start recording behind your back.
        if (!started) {
            toggled = false;
            return;
        }
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) {
            removeDummy();
            window.clear();
            resetBridge();
            return;
        }
        if (target() != recordingTo) {
            // Mode switched while recording: what's waiting belongs with the old recordings.
            flush();
            window.clear();
            resetBridge();
            lastId = Integer.MIN_VALUE;
            recordingTo = target();
        }
        boolean trainer = mode.getCurrentMode().equals("Trainer");

        if (time == Timing.POST) {
            // After the world ticked: moving the dummy now makes its motion draw smoothly.
            if (trainer) moveDummy(p);
            else removeDummy();
            return;
        }

        if (bridgeMode()) {
            bridgeTick(p);
        } else {
            window.add(snapshot(p, trainer));
            if (window.size() > HINDSIGHT + 3) window.remove(0);
            emit(trainer);
            if (trainer) trainerStats(p);
        }
        if (pending.size() >= 400) flush();
    }

    // ------------------------------------------------------------------ recording

    private Tick snapshot(LocalPlayer p, boolean trainer) {
        boolean valid = mc.screen == null && !RotationUtil.active && !Freecam.active && p.isAlive();
        Map<Integer, double[]> targets = new HashMap<>();
        boolean tp = false;
        if (trainer) {
            if (dummy != null && dummy.level() == mc.level) targets.put(TRAINER_ID, NeuralAim.box(dummy));
            tp = teleported;
            teleported = false;
        } else {
            for (Entity en : mc.level.entitiesForRendering()) {
                if (en == p || !(en instanceof LivingEntity le) || !le.isAlive() || en instanceof ArmorStand) continue;
                if (en instanceof GhostPlayer) continue;
                if (!(en instanceof Player) && !mobs.isEnabled()) continue;
                if (en.distanceToSqr(p) > 12 * 12) continue;
                targets.put(en.getId(), NeuralAim.box(en));
            }
        }
        return new Tick(p.getYRot(), p.getXRot(), p.getEyePosition(), valid, targets, tp);
    }

    /** Turn the window into a sample for the tick that's now far enough back to know the answer. */
    private void emit(boolean trainer) {
        int lookahead = trainer ? 1 : HINDSIGHT;
        int i = window.size() - 1 - lookahead;   // the tick being labelled
        if (i < 2) return;
        Tick t = window.get(i), tm1 = window.get(i - 1), tm2 = window.get(i - 2), tp1 = window.get(i + 1);
        int id = trainer ? TRAINER_ID : intended(window.get(window.size() - 1));

        if (id == Integer.MIN_VALUE || !t.valid || !tm1.valid || !tm2.valid || !tp1.valid) {
            lastId = Integer.MIN_VALUE;
            return;
        }
        double[] t0 = t.targets.get(id);
        if (t0 == null) { lastId = Integer.MIN_VALUE; return; }
        // Reappeared somewhere new this tick: it hasn't been sliding anywhere, and you've only just seen it.
        double[] tPrev = t.teleport ? null : tm1.targets.get(id);
        acq = (id == lastId && !t.teleport) ? acq + 1 : 0;
        lastId = id;
        if (!trainer && Math.sqrt(t.eye.distanceToSqr(t0[0], t0[1], t0[2])) > 8) return;

        float[] s = AimData.situation(t.yaw, tm1.yaw, tm2.yaw, t.pitch, tm1.pitch, tm2.pitch,
                t.eye, t0, tm1.eye, tPrev, acq);
        s[AimData.OUT_YAW] = tp1.yaw - t.yaw;
        s[AimData.OUT_PITCH] = tp1.pitch - t.pitch;
        if (!AimData.sane(s)) return;
        pending.add(s);
        recorded++;
    }

    /** Live: the target closest to your crosshair, if you're within 30 degrees of anyone. */
    private int intended(Tick at) {
        int best = Integer.MIN_VALUE;
        double bestErr = 30;
        for (Map.Entry<Integer, double[]> en : at.targets.entrySet()) {
            double[] t = en.getValue();
            double ey = Mth.wrapDegrees(AimData.yawTo(at.eye, t) - at.yaw);
            double ep = AimData.pitchTo(at.eye, t) - at.pitch;
            double err = Math.hypot(ey, ep);
            if (err < bestErr) { bestErr = err; best = en.getKey(); }
        }
        return best;
    }

    private void flush() {
        if (pending.isEmpty()) return;
        try {
            recordingTo.append(new ArrayList<>(pending));
        } catch (IOException ex) {
            AimModel.say("couldn't save recordings: " + ex.getMessage());
        }
        pending.clear();
    }

    // ------------------------------------------------------------------ bridge

    /** Bridge: you placed a block. Note it; the next tick labels the run up to it. */
    private void placed(ServerboundUseItemOnPacket use) {
        LocalPlayer p = mc.player;
        if (!bridgeMode() || p == null || mc.level == null || !mc.isSameThread()) return;
        if (RotationUtil.active || !(p.getItemInHand(use.getHand()).getItem() instanceof BlockItem)) return;
        BlockHitResult hit = use.getHitResult();
        AABB box = NeuralAim.outline(mc.level, hit.getBlockPos());
        double[] t = AimData.faceTarget(box, hit.getDirection());
        Vec3 eye = p.getEyePosition();
        // Bridging is placing below you, close by — not building a wall in front of you.
        if (t[1] > eye.y - 1.0 || Math.hypot(t[0] - eye.x, t[2] - eye.z) > 3.0) return;
        click = new Click(box, hit.getDirection());
    }

    /** Bridge, each tick: label the run up to a block placed last tick, then note this tick. */
    private void bridgeTick(LocalPlayer p) {
        if (click != null) {
            label(click);
            click = null;
        }
        boolean valid = mc.screen == null && !RotationUtil.active && !Freecam.active && p.isAlive();
        bridge.add(new BridgeTick(++bridgeNo, p.getYRot(), p.getXRot(), p.getEyePosition(), valid));
        if (bridge.size() > BRIDGE_RUN + 3) bridge.remove(0);
        if (bridgeNo % 10 == 0) {
            mc.gui.setOverlayMessage(Component.literal("§bBridge recorder§r  " + (AimModel.BRIDGE.count() + pending.size())
                    + " ticks recorded  ·  " + blocks + " blocks this session"), false);
        }
    }

    /**
     * Bridge: every tick since your last block (a second at most) paired with the turn you made next,
     * all aimed at the face you just clicked — measured the way Scaffold will measure it
     * ({@link AimData#faceEye}). The first of them, the tick of your last block, is where it became
     * the target: it's seen fresh there, as Scaffold sees a new face.
     */
    private void label(Click c) {
        if (bridge.isEmpty()) return;
        int last = bridge.get(bridge.size() - 1).no();   // the tick the click went out on
        int start = Math.max(lastClickNo, last - BRIDGE_RUN);
        lastClickNo = last;
        blocks++;
        double[] t = AimData.faceTarget(c.box(), c.face());
        for (int i = start; i < last; i++) {
            BridgeTick t0 = at(i), m1 = at(i - 1), m2 = at(i - 2), p1 = at(i + 1);
            if (t0 == null || m1 == null || m2 == null || p1 == null) continue;
            if (!t0.valid() || !m1.valid() || !m2.valid() || !p1.valid()) continue;
            int acq = i - start;
            Vec3 eye0 = AimData.faceEye(t0.eye(), c.box(), c.face());
            Vec3 eyeM1 = acq == 0 ? null : AimData.faceEye(m1.eye(), c.box(), c.face());
            float[] s = AimData.situation(t0.yaw(), m1.yaw(), m2.yaw(), t0.pitch(), m1.pitch(), m2.pitch(),
                    eye0, t, eyeM1, acq == 0 ? null : t, acq);
            s[AimData.OUT_YAW] = p1.yaw() - t0.yaw();
            s[AimData.OUT_PITCH] = p1.pitch() - t0.pitch();
            if (!AimData.sane(s)) continue;
            pending.add(s);
            recorded++;
        }
    }

    private BridgeTick at(int no) {
        if (bridge.isEmpty()) return null;
        int i = no - bridge.get(0).no();
        return i >= 0 && i < bridge.size() ? bridge.get(i) : null;
    }

    private void resetBridge() {
        bridge.clear();
        click = null;
        lastClickNo = Integer.MIN_VALUE;
    }

    // ------------------------------------------------------------------ trainer dummy

    private void moveDummy(LocalPlayer p) {
        if (p.onGround()) baseY = p.getY();
        if (dummy == null || dummy.level() != mc.level) {
            removeDummy();
            dummy = new GhostPlayer(mc.level, p, TRAINER_ID);
            baseY = p.getY();
            teleport(p, 0);
            dummy.sync(new Vec3(dx, dy, dz), 0, 0);
            dummy.setOldPosAndRot();
            mc.level.addEntity(dummy);
            flickIn = nextFlick();
            return;
        }

        if (--flickIn <= 0) {
            teleport(p, (25 + random.nextDouble() * 125) * (random.nextBoolean() ? 1 : -1));
            flickIn = nextFlick();
        } else {
            if (--phaseTicks <= 0) {
                // A new burst: which way, how fast, how close. Sometimes a jump.
                strafeDir = random.nextDouble() < 0.6 ? -strafeDir : strafeDir;
                wantSpeed = dummySpeed.getNum() * (0.3 + random.nextDouble() * 0.7);
                wantDist = 2.2 + random.nextDouble() * 2.8;
                phaseTicks = 6 + random.nextInt(25);
                if (dy <= baseY + 1e-3 && random.nextDouble() < 0.3) vy = 0.42;
            }
            double rx = dx - p.getX(), rz = dz - p.getZ();
            double dist = Math.max(0.3, Math.sqrt(rx * rx + rz * rz));
            double nx = rx / dist, nz = rz / dist;
            double radial = Mth.clamp((wantDist - dist) * 0.25, -0.2, 0.2);
            double wvx = -nz * strafeDir * wantSpeed + nx * radial;
            double wvz = nx * strafeDir * wantSpeed + nz * radial;
            vx += (wvx - vx) * 0.3;   // momentum, like a player turning round
            vz += (wvz - vz) * 0.3;
            vy = (vy - 0.08) * 0.98;
            dx += vx;
            dz += vz;
            dy += vy;
            if (dy <= baseY) { dy = baseY; vy = 0; }
        }

        float face = (float) Math.toDegrees(Math.atan2(p.getZ() - dz, p.getX() - dx)) - 90f;
        dummy.sync(new Vec3(dx, dy, dz), face, 0, face, face);
    }

    /** Put the dummy {@code angle} degrees round from where you're looking, 2.5-5.5 blocks out. */
    private void teleport(LocalPlayer p, double angle) {
        double yaw = Math.toRadians(p.getYRot() + angle);
        double dist = 2.5 + random.nextDouble() * 3.0;
        dx = p.getX() - Math.sin(yaw) * dist;
        dz = p.getZ() + Math.cos(yaw) * dist;
        dy = baseY;
        vx = vz = vy = 0;
        phaseTicks = 0;
        teleported = true;
        if (dummy != null) dummy.setOldPosAndRot();
        flickTicks = 0;   // start the flick stopwatch
    }

    private int nextFlick() {
        return (int) (flickEvery.getNum() * 20 * (0.6 + random.nextDouble() * 0.8));
    }

    /** On the dummy this tick? Feeds the action-bar readout. */
    private void trainerStats(LocalPlayer p) {
        if (dummy == null || mc.screen != null) return;
        Vec3 eye = p.getEyePosition();
        Vec3 end = eye.add(p.getViewVector(1.0f).scale(10));
        AABB box = dummy.getBoundingBox().inflate(0.05);
        boolean on = box.contains(eye) || box.clip(eye, end).isPresent();
        allTicks++;
        if (on) onTicks++;
        if (flickTicks >= 0) {
            if (on) {
                flicks++;
                flickTotalTicks += flickTicks;
                flickTicks = -1;
            } else if (++flickTicks > 60) {
                flickTicks = -1;   // gave up on that one
            }
        }
        if (allTicks % 10 == 0) {
            int pct = allTicks == 0 ? 0 : onTicks * 100 / allTicks;
            String flick = flicks == 0 ? "-" : (flickTotalTicks * 50 / flicks) + " ms";
            mc.gui.setOverlayMessage(Component.literal("§bAim trainer§r  " + (AimModel.COMBAT.count() + pending.size())
                    + " ticks recorded  ·  on target " + pct + "%  ·  avg flick " + flick), false);
        }
    }

    private void removeDummy() {
        if (dummy != null) dummy.despawn();
        dummy = null;
    }

    @Override
    public void OnDisable() {
        removeDummy();
        if (!started) return;
        started = false;
        flush();
        window.clear();
        resetBridge();
        AimModel m = recordingTo;
        long total = m.count();
        AimModel.say("saved " + recorded + " ticks this session" + (m == AimModel.BRIDGE ? " from " + blocks + " blocks" : "")
                + " (" + total + " of " + m.name + " in all).");
        if (autoTrain.isEnabled()) {
            if (total >= AimModel.MIN_SAMPLES) m.trainAsync();
            else AimModel.say("need " + AimModel.MIN_SAMPLES + " to train — record a bit more.");
        }
    }
}
