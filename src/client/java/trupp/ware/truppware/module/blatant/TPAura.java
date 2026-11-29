package trupp.ware.truppware.module.blatant;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventPacket;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.PacketDih;
import trupp.ware.event.events.Timing;
import trupp.ware.interfaces.IMultiPlayerGameModeExt;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.HopPathfinder;
import trupp.ware.util.PacketOrder;
import trupp.ware.util.RotationUtil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * TPAura (Blatant) — hit people from far away by hopping to them and back inside one tick.
 *
 * <p><b>The trip.</b> One batch of packets: a chain of short teleports (none longer than Step) to a
 * spot within Reach of the target, the attack and swing, and the same chain back. On your screen you
 * never move.</p>
 *
 * <p><b>The route.</b> A real pathfinder ({@link HopPathfinder}): it walks open space around walls,
 * over and under things, then cuts the path into hops the way the server actually moves you — up or
 * down first, then across — checked both ways, since the trip home runs them backwards. Every hop
 * claims the ground and drops under three blocks, so fall distance never builds up. Vanilla takes
 * hits from up to 6 blocks (3 of reach plus 3 of lag allowance), so a longer Reach stops further
 * out and saves hops.</p>
 *
 * <p><b>The budget.</b> The server measures every move packet from where you stood when its tick
 * began: 100 squared-blocks per move packet so far that tick, and from the sixth on, back to 100 —
 * those must land within ten blocks of home. The trip is simulated against that, packet by packet,
 * and only sent if every hop passes, allowing for some of your own packets reaching the server the
 * same tick. Paper is far looser.</p>
 *
 * <p><b>When a hop is refused anyway</b>, the server sets you back to the last hop it accepted — out
 * in the middle of the route. Left alone that yanks you there on screen. Instead the setback is
 * caught, confirmed to the server quietly, and the server is walked home one hop per tick (your own
 * movement held meanwhile so it doesn't contradict that) — you never see it. It also learns: after a
 * refusal it plans more cautiously (shorter hops, more slack), and loosens again after clean trips.</p>
 *
 * <p>The attack is sent raw rather than through a normal click, so Crits(Blatant)/MaceOneShot don't
 * send movement from where you really stand mid-trip. Turn FakeLag off while using it — held packets
 * reach the server in one lump and blow the budget.</p>
 */
public class TPAura extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    public ModeSetting server = new ModeSetting("Server", List.of("Vanilla", "Paper"));
    /** How far away a target can be. The route decides what is actually reachable. */
    public NumberSetting range = new NumberSetting("Range", 3, 60, 20, 1);
    /** The longest single teleport. */
    public NumberSetting step = new NumberSetting("Step", 1, 10, 5, 0.5);
    /** How close the trip has to get. Vanilla accepts up to 6; anticheats only 3. */
    public NumberSetting reach = new NumberSetting("Reach", 2.5, 5.8, 4.5, 0.1);
    /** Only swing on a full attack cooldown — full damage every hit. Off: every Delay ticks. */
    public BooleanSetting waitCooldown = new BooleanSetting("WaitCooldown", true);
    public NumberSetting delay = new NumberSetting("Delay", 0, 20, 2, 1);
    public BooleanSetting mobs = new BooleanSetting("Mobs", false);

    /** The most any one hop drops — under the three blocks where fall damage starts. */
    private static final double MAX_DROP = 2.9;
    /** Where Vanilla's packet count resets, and an estimate of Paper's. */
    private static final int VANILLA_LIMIT = 5, PAPER_LIMIT = 10;
    /** Pathfinder effort per target, and targets tried per tick. */
    private static final int MAX_NODES = 2500, SEARCHES_PER_TICK = 2;
    /** Margin kept off Reach for the target moving between our view and the server's. */
    private static final double REACH_MARGIN = 0.3;

    private int ticksSinceHit = 0;
    /** Targets with no route recently, by entity id → client tick to try again. */
    private final Map<Integer, Integer> noRouteUntil = new HashMap<>();

    // ── Learning ──
    /** Own packets we assume may reach the server the same tick as a trip. Grows after refusals. */
    private int priorPackets = 1;
    /** Cap on hop length below Step. Shrinks after refusals. */
    private double stepCap = 10;
    private int cleanTrips = 0;

    // ── The last trip, for spotting a setback onto one of its hops ──
    private volatile List<Vec3> tripHops = null;
    private volatile Vec3 tripStart = null;
    /** Netty thread: the server set us back to where the trip began — refused on its first hop. */
    private volatile boolean refusedAtStart = false;
    private volatile long tripAt = 0L;
    private volatile boolean tripRefused = false;

    // ── Recovery: walking the server home after a refused hop ──
    /** Set on the netty thread: a setback to hop {@code recoverFrom} with this teleport id. */
    private volatile int recoverId = -1;
    private volatile int recoverFrom = -1;
    private volatile float recoverYaw, recoverPitch;
    /** Main thread: hops left to walk home, nearest first. Non-null while recovering. */
    private List<Vec3> homeward = null;
    /** True while we send our own packets, so they aren't held. */
    private boolean sending = false;

    public TPAura() {
        super("TPAura(Blatant)", Category.BLATANT, "Teleports to targets in short hops, hits them and hops back. Flags anticheats.", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(server, range, step, reach, waitCooldown, delay, mobs);
    }

    private boolean recovering() {
        return homeward != null || recoverId >= 0;
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (e instanceof EventPacket pe) {
            onPacket(pe);
            return;
        }
        if (!(e instanceof EventTick) || time != Timing.PRE) return;
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || p.connection == null || mc.gameMode == null) {
            resetTrip();
            return;
        }
        ticksSinceHit++;

        if (recovering()) {
            tickRecovery(p);
            return;
        }
        judgeLastTrip();

        if (p.isPassenger() || p.isDeadOrDying() || p.isSpectator()) return;
        boolean ready = waitCooldown.isEnabled()
                ? p.getAttackStrengthScale(0.5f) >= 1.0f
                : ticksSinceHit > (int) delay.getNum();
        if (!ready) return;

        int searches = 0;
        for (LivingEntity target : candidates(p)) {
            Integer until = noRouteUntil.get(target.getId());
            if (until != null && p.tickCount < until) continue;
            if (searches++ >= SEARCHES_PER_TICK) break;
            if (strike(p, target)) {
                ticksSinceHit = 0;
                return;
            }
            noRouteUntil.put(target.getId(), p.tickCount + 10);
        }
    }

    // ========================
    //   TARGETS
    // ========================

    /** Everything in range worth hitting, nearest first. */
    private List<LivingEntity> candidates(LocalPlayer p) {
        double r = range.getNum();
        AABB area = p.getBoundingBox().inflate(r);
        List<Player> real = mc.level.players().stream().map(pl -> (Player) pl).toList();
        return mc.level.getEntitiesOfClass(LivingEntity.class, area, t -> {
                    if (t == p || !t.isAlive() || t.isSpectator() || t.distanceTo(p) > r) return false;
                    if (p.isAlliedTo(t)) return false;   // same team
                    if (t instanceof Player pl) {
                        // players() is the real list — FakeLag/Backtrack ghosts aren't in it.
                        return real.contains(pl) && !pl.isCreative();
                    }
                    return mobs.isEnabled();
                })
                .stream()
                .sorted((a, b) -> Double.compare(a.distanceToSqr(p), b.distanceToSqr(p)))
                .toList();
    }

    // ========================
    //   THE TRIP
    // ========================

    /** Hit {@code target}: from here if it's in reach, otherwise by the round trip. False = no route. */
    private boolean strike(LocalPlayer p, LivingEntity target) {
        double hitReach = reach.getNum() - REACH_MARGIN;
        // The first hop lands us — with real fall distance already built up, that landing hurts.
        if (p.fallDistance > 2.5 && HopPathfinder.distTo(target.getBoundingBox(), p.getEyePosition()) > hitReach) {
            return false;
        }
        double hop = Math.min(step.getNum(), stepCap);
        List<Vec3> out = HopPathfinder.route(p, target.getBoundingBox(), hitReach, range.getNum() + 2,
                hop, MAX_DROP, MAX_NODES);
        if (out == null) return false;
        if (out.isEmpty()) {
            attack(p, target);   // already in reach
            return true;
        }

        Vec3 start = p.position();
        List<Vec3> moves = new ArrayList<>(out);
        for (int j = out.size() - 2; j >= 0; j--) moves.add(out.get(j));
        moves.add(start);
        int pads = padsFor(moves, start);
        if (pads < 0) return false;

        send(p, target, start, out, pads);
        tripHops = out;
        tripStart = start;
        tripAt = System.currentTimeMillis();
        tripRefused = false;
        return true;
    }

    /**
     * How many empty "still here" packets to send first so that every move passes the server's
     * distance rule — or -1 if no number of them does. Checked for every count of our own packets
     * that might have reached the server ahead of it this tick (each also moving the tick-start spot
     * a little).
     */
    private int padsFor(List<Vec3> moves, Vec3 start) {
        boolean paper = server.getCurrentMode().equals("Paper");
        int limit = paper ? PAPER_LIMIT : VANILLA_LIMIT;
        for (int pads = 0; pads <= 4; pads++) {
            boolean ok = true;
            for (int prior = 0; prior <= priorPackets && ok; prior++) {
                double slack = 0.05 + 0.6 * prior;
                int count = prior + pads;
                for (Vec3 m : moves) {
                    count++;
                    int eff = count > limit ? 1 : count;
                    double allowed = paper ? Math.max(100.0, 100.0 * eff * eff) : 100.0 * eff;
                    double d = m.distanceTo(start) + slack;
                    if (d * d > allowed) { ok = false; break; }
                }
            }
            if (ok) return pads;
        }
        return -1;
    }

    private void send(LocalPlayer p, LivingEntity target, Vec3 start, List<Vec3> out, int pads) {
        float baseYaw = RotationUtil.sendYaw(p.getYRot());
        float basePitch = RotationUtil.sendPitch(p.getXRot());
        Vec3 dest = out.get(out.size() - 1);

        // Face them from where we'll stand. Step from the current sent yaw by the wrapped difference so
        // the yaw stream never jumps a whole turn.
        Vec3 aim = target.getBoundingBox().getCenter().subtract(dest.add(0, p.getEyeHeight(), 0));
        float wantYaw = (float) Math.toDegrees(Math.atan2(aim.z, aim.x)) - 90f;
        float yaw = baseYaw + Mth.wrapDegrees(wantYaw - baseYaw);
        float pitch = (float) -Math.toDegrees(Math.atan2(aim.y, Math.sqrt(aim.x * aim.x + aim.z * aim.z)));

        boolean ground = p.onGround(), hc = p.horizontalCollision;
        sending = true;
        for (int i = 0; i < pads; i++) {
            p.connection.send(new ServerboundMovePlayerPacket.StatusOnly(ground, hc));
        }
        // Every hop claims the ground, so each one's drop is settled on the spot and never adds up.
        for (int i = 0; i < out.size() - 1; i++) sendPos(p, out.get(i));
        p.connection.send(new ServerboundMovePlayerPacket.PosRot(dest.x, dest.y, dest.z, yaw, pitch, true, false));
        attack(p, target);
        for (int i = out.size() - 2; i >= 0; i--) sendPos(p, out.get(i));
        p.connection.send(new ServerboundMovePlayerPacket.PosRot(start.x, start.y, start.z, baseYaw, basePitch, ground, hc));
        sending = false;
    }

    private static void sendPos(LocalPlayer p, Vec3 v) {
        p.connection.send(new ServerboundMovePlayerPacket.Pos(v.x, v.y, v.z, true, false));
    }

    /** The attack and swing, raw — see the class note. */
    private void attack(LocalPlayer p, Entity target) {
        ((IMultiPlayerGameModeExt) mc.gameMode).truppware$ensureCarriedItem();
        p.connection.send(ServerboundInteractPacket.createAttackPacket(target, p.isShiftKeyDown()));
        p.swing(InteractionHand.MAIN_HAND);
        p.resetAttackStrengthTicker();
        PacketOrder.lastAttackTick = p.tickCount;
    }

    // ========================
    //   LEARNING
    // ========================

    /** A trip with no setback for a second and a half went through. Loosen up after a run of them. */
    private void judgeLastTrip() {
        if (refusedAtStart) {
            refusedAtStart = false;
            List<Vec3> hops = tripHops;
            Vec3 s0 = tripStart;
            learnFromRefusal(hops != null && !hops.isEmpty() && s0 != null ? hops.get(0).distanceTo(s0) : step.getNum());
        }
        if (tripHops == null || System.currentTimeMillis() - tripAt < 1500) return;
        if (!tripRefused && ++cleanTrips >= 5) {
            cleanTrips = 0;
            priorPackets = Math.max(1, priorPackets - 1);
            stepCap = Math.min(10, stepCap + 1);
        }
        tripHops = null;
    }

    /** A hop got refused: plan more cautiously from now on. */
    private void learnFromRefusal(double hopLength) {
        cleanTrips = 0;
        priorPackets = Math.min(3, priorPackets + 1);
        stepCap = Math.max(1, Math.min(stepCap, hopLength) - 1);
    }

    // ========================
    //   RECOVERY
    // ========================

    private void onPacket(EventPacket pe) {
        Packet<?> packet = pe.getPacket();

        if (pe.getPacketDih() == PacketDih.OUTGOING) {
            // While the server is being walked home, our own movement would contradict it ("I'm back
            // at home" from a server that has us at a hop) and earn another setback. Hold it off.
            if (!sending && recovering() && packet instanceof ServerboundMovePlayerPacket) pe.canceled = true;
            return;
        }

        if (!(packet instanceof ClientboundPlayerPositionPacket tp)) return;
        List<Vec3> hops = tripHops;
        if (hops == null || System.currentTimeMillis() - tripAt > 3000) return;
        if (!tp.relatives().isEmpty()) return;   // a setback is absolute; anything else is a real teleport
        Vec3 to = tp.change().position();
        Vec3 s0 = tripStart;
        if (s0 != null && s0.distanceToSqr(to) < 0.01) {
            // Refused on the very first hop: the server just put us back where we stand. Nothing to
            // hide — vanilla handles it — but plan more carefully next time.
            tripRefused = true;
            refusedAtStart = true;
            return;
        }
        for (int i = 0; i < hops.size(); i++) {
            if (hops.get(i).distanceToSqr(to) < 0.01) {
                // The server put us back on one of our own hops — a refused hop, not a real teleport.
                // Swallow it: the client never moves, and the tick walks the server home.
                pe.canceled = true;
                recoverYaw = tp.change().yRot();
                recoverPitch = tp.change().xRot();
                recoverFrom = i;
                recoverId = tp.id();
                tripRefused = true;
                return;
            }
        }
    }

    /**
     * Main thread. First confirm the setback (as vanilla would, with the position it gave us), then
     * one hop per tick back toward home — a single hop is always inside the per-tick allowance — and
     * finally onto wherever the player stands now.
     */
    private void tickRecovery(LocalPlayer p) {
        int id = recoverId;
        if (id >= 0) {
            List<Vec3> hops = tripHops;
            int from = recoverFrom;
            recoverId = -1;
            if (hops == null || from < 0 || from >= hops.size()) { homeward = null; return; }
            Vec3 at = hops.get(from);
            learnFromRefusal(from > 0 ? hops.get(from).distanceTo(hops.get(from - 1)) : step.getNum());

            sending = true;
            p.connection.send(new ServerboundAcceptTeleportationPacket(id));
            p.connection.send(new ServerboundMovePlayerPacket.PosRot(at.x, at.y, at.z, recoverYaw, recoverPitch, true, false));
            sending = false;

            homeward = new ArrayList<>();
            for (int i = from - 1; i >= 0; i--) homeward.add(hops.get(i));
            return;
        }

        if (homeward == null) return;
        sending = true;
        if (!homeward.isEmpty()) {
            sendPos(p, homeward.remove(0));
        } else {
            // Home: wherever the player really is now, with the rotation the client would send.
            float yaw = RotationUtil.sendYaw(p.getYRot());
            float pitch = RotationUtil.sendPitch(p.getXRot());
            p.connection.send(new ServerboundMovePlayerPacket.PosRot(p.getX(), p.getY(), p.getZ(), yaw, pitch, p.onGround(), p.horizontalCollision));
            homeward = null;
        }
        sending = false;
    }

    private void resetTrip() {
        tripHops = null;
        tripStart = null;
        refusedAtStart = false;
        recoverId = -1;
        homeward = null;
        sending = false;
    }

    @Override
    public void OnDisable() {
        // Mid-recovery: finish the walk home in one go rather than leave the server out on a hop.
        LocalPlayer p = mc.player;
        if (p != null && p.connection != null && homeward != null) {
            sending = true;
            for (Vec3 v : homeward) sendPos(p, v);
            p.connection.send(new ServerboundMovePlayerPacket.PosRot(p.getX(), p.getY(), p.getZ(),
                    RotationUtil.sendYaw(p.getYRot()), RotationUtil.sendPitch(p.getXRot()), p.onGround(), p.horizontalCollision));
            sending = false;
        }
        resetTrip();
        noRouteUntil.clear();
        ticksSinceHit = 0;
    }
}
