package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventFrame;
import trupp.ware.event.events.EventMovementInput;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.interfaces.IKeyMappingExt;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.player.FastTower;
import trupp.ware.truppware.module.player.Scaffold;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.Ballistics;
import trupp.ware.util.GhostPlayer;
import trupp.ware.util.RotationUtil;
import trupp.ware.util.aim.NeuralAim;

import java.util.ArrayDeque;
import java.util.List;

/**
 * BowAimbot — silent bow aim. The server gets the shot; your screen stays where you put it.
 *
 * <p>The target is whoever's nearest your crosshair, within FOV degrees of it and Range blocks,
 * that you can see. The aim is the real arrow's flight (see {@link Ballistics}): the drop, the
 * drag, the speed your draw gives it, your own movement carried into it, and — with Predict — where
 * they'll be by the time it gets there, counting the tick to let go, the game drawing them a tick or
 * so behind, and your ping.</p>
 *
 * <p>A bow fires along the rotation of the last movement packet before the release, and vanilla
 * lets go before it sends that tick's movement — so it's last tick's rotation that counts.</p>
 *
 * <p><b>Aura:</b> like Aura with a bow. Hold one and anyone in your FOV gets it: it draws for you,
 * turns onto them a share of the way each tick (Speed — 1 is straight on), and lets go once the draw
 * reaches Charge and the rotation the server has would really hit, path clear of blocks. Then draws
 * again, on a later tick — a release and a draw in one tick is Grim's PacketOrderI. Lose them
 * mid-draw and it holds on a moment in case they come back, then lets go. Grab right click yourself
 * with nobody around and the bow is yours.</p>
 *
 * <p><b>Instant:</b> nothing at all until the last moment. You draw; your rotation is never touched.
 * When you let go it holds the bow one more tick — that tick's packet carries the aim, a single
 * snap — then lets go along it and eases back. Costs a tick. AutoRelease: lets go for you once the
 * draw reaches Charge with a clean shot on someone, and keeps doing it while you hold right click.</p>
 *
 * <p>Grim has no aim heuristics: AimModulo360 only takes yaw jumps over 320 degrees (a snap here is
 * 180 at most) and AimDuplicateLook an unchanged rotation sent twice (never sent). Every turn is
 * whole steps of your mouse sensitivity, and your movement keys are rewritten to the sent yaw, which
 * is what Grim simulates you with.</p>
 */
public class BowAimbot extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    public ModeSetting mode = new ModeSetting("Mode", List.of("Aura", "Instant"));
    /** How far off your crosshair, degrees, a target can be. 360 = anywhere. */
    public NumberSetting fov = new NumberSetting("FOV", 10, 360, 90, 5);
    public NumberSetting range = new NumberSetting("Range", 5, 100, 60, 1);
    /** Ticks of draw before letting go (Aura, Instant's AutoRelease). 20 is full power; 21 leaves a tick spare. */
    public NumberSetting charge = new NumberSetting("Charge", 3, 25, 21, 1);
    /** Aura: share of the remaining turn made each tick. 1 = straight on. */
    public NumberSetting speed = new NumberSetting("Speed", 0.05, 1, 0.35, 0.05);
    /** Lead moving targets. */
    public BooleanSetting predict = new BooleanSetting("Predict", true);
    /** Instant: let go for you at Charge. */
    public BooleanSetting autoRelease = new BooleanSetting("AutoRelease", false);
    /** Hostile mobs count as targets too. */
    public BooleanSetting mobs = new BooleanSetting("Mobs", false);
    public BooleanSetting team = new BooleanSetting("ignore team", true);
    public BooleanSetting antiBot = new BooleanSetting("AntiBot", false);

    /** Aura: ticks a draw is kept after losing the target, in case they come back. */
    private static final int GRACE = 10;

    private LivingEntity target;
    /** Where the target was the last few ticks — how it's moving. */
    private final ArrayDeque<Vec3> trail = new ArrayDeque<>();
    /** Where it lands if it's in the air. */
    private double groundY;

    /** We've taken the use key over from vanilla (and owe it back). */
    private boolean ownKey = false;
    /** Our rotation is on the wire, or still easing back from it: the move-fix is ours to do. */
    private boolean rotated = false;

    // ---- Aura ----
    private boolean aiming = false;
    /** This tick's rotation (what goes out) and last tick's (what the frames glide from). */
    private float aimYaw, aimPitch, prevYaw, prevPitch;
    private int lostTicks = 0;

    // ---- Instant ----
    /** The aim went out this tick: let go next tick. */
    private boolean releaseNext = false;
    /** Let go last tick: hand right click back as it really is. */
    private boolean handBackNext = false;

    public BowAimbot() {
        super("BowAimbot", Category.COMBAT, "Silent bow aim at whoever's nearest your crosshair", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(mode, fov, range, charge, speed, predict, autoRelease, mobs, team, antiBot);
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (e instanceof EventFrame) {
            frame();
            return;
        }
        if (e instanceof EventMovementInput mi) {
            // While Aura's on it fixes movement for any silent rotation; otherwise it's ours to do.
            if (rotated && !auraOn()) RotationUtil.moveFix(mi);
            return;
        }
        // PRE: before vanilla handles this tick's clicks (so the use key can still be decided) and
        // before this tick's movement packet (so a rotation set here is the one it carries).
        if (!(e instanceof EventTick) || time != Timing.PRE) return;
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || mc.gameMode == null) {
            target = null;
            aiming = false;
            return;
        }
        if (!RotationUtil.active) rotated = false;

        // A release already under way finishes, whatever else is going on.
        if (releaseNext) {
            releaseNext = false;
            pressUse(false);        // vanilla lets go this tick, along last tick's rotation: the aim
            handBackNext = true;
            return;
        }
        if (handBackNext) {
            handBackNext = false;
            handBack();
        }

        if (busy()) {
            aiming = false;
            handBack();
            return;
        }
        track(p);
        if (mode.getCurrentMode().equals("Aura")) aura(p);
        else instant(p);
    }

    // ------------------------------------------------------------------ Aura

    private void aura(LocalPlayer p) {
        boolean drawing = drawingBow(p);
        if (target == null || !bowReady(p) || mc.screen != null) {
            aiming = false;
            // Drawn at nobody: hold it a moment in case they're back, then let go. Yours the
            // moment you're holding right click yourself.
            if (ownKey && (!drawing || mc.mouseHandler.isRightPressed() || ++lostTicks > GRACE)) handBack();
            return;
        }
        lostTicks = 0;

        // Let go first: the release flies along LAST tick's rotation — what the server has now.
        int drawn = drawing ? p.getTicksUsingItem() : 0;
        boolean fire = drawing && aiming && drawn >= (int) charge.getNum()
                && Ballistics.hits(mc.level, p, aimYaw, aimPitch, Ballistics.arrowSpeed(drawn), push(p), boxes(lead(0)));
        pressUse(!fire);   // up: vanilla lets go this tick. Down: it draws (or keeps drawing)

        // Then this tick's turn, for a release next tick at the earliest.
        double spd = Ballistics.arrowSpeed(Math.max(drawn + 1, (int) charge.getNum()));
        Ballistics.Aim want = aimAt(p, spd, lead(1));
        if (want != null) turn(want);
    }

    /** A share of the way there (Speed), the last few steps all at once, in whole mouse steps. */
    private void turn(Ballistics.Aim want) {
        if (!aiming) {
            // Start from what's on the wire: no jump on taking over.
            aimYaw = RotationUtil.serverYaw;
            aimPitch = RotationUtil.serverPitch;
            aiming = true;
        }
        prevYaw = aimYaw;
        prevPitch = aimPitch;
        double g = NeuralAim.gcd(), k = speed.getNum();
        double ey = Mth.wrapDegrees(want.yaw() - aimYaw), ep = want.pitch() - aimPitch;
        double dy = Math.abs(ey) <= 3 * g ? ey : ey * k;
        double dp = Math.abs(ep) <= 3 * g ? ep : ep * k;
        // Stepped, never assigned: the sent yaw accumulates, and a wrapped value written onto it is
        // a ~360 leap on the wire (AimModulo360).
        aimYaw += (float) (Math.round(dy / g) * g);
        aimPitch = Mth.clamp(aimPitch + (float) (Math.round(dp / g) * g), -90f, 90f);
        RotationUtil.set(aimYaw, aimPitch);
        rotated = true;
    }

    /** Every frame: hold the tick's rotation for the packets, glide the model between ticks. */
    private void frame() {
        if (!aiming || mc.player == null) return;
        RotationUtil.set(aimYaw, aimPitch);
        float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
        RotationUtil.setRender(prevYaw + (aimYaw - prevYaw) * pt, prevPitch + (aimPitch - prevPitch) * pt);
    }

    // ------------------------------------------------------------------ Instant

    private void instant(LocalPlayer p) {
        if (target == null || !drawingBow(p)) return;
        // Vanilla lets go this tick if right click is up — unless we hold it one more.
        boolean letGo = mc.screen != null || !mc.mouseHandler.isRightPressed();
        int drawn = p.getTicksUsingItem() + 1;   // the draw when it does let go, a tick from now
        boolean auto = autoRelease.isEnabled() && drawn >= (int) charge.getNum();
        if (!letGo && !auto) return;
        double spd = Ballistics.arrowSpeed(drawn);
        if (spd <= 0) return;   // too short a draw to fire anything: let vanilla do as it does

        Ballistics.Aim aim = aimAt(p, spd, lead(1));
        if (aim == null) return;
        // AutoRelease waits for a shot that lands; a release of yours goes now regardless.
        if (!letGo && (!aim.reachable()
                || !Ballistics.hits(mc.level, p, aim.yaw(), aim.pitch(), spd, push(p), boxes(lead(1))))) return;

        // One more tick drawn: its packet carries the aim, and next tick lets go along it.
        pressUse(true);
        double g = NeuralAim.gcd();
        float y0 = RotationUtil.serverYaw, p0 = RotationUtil.serverPitch;
        float dy = (float) (Math.round(Mth.wrapDegrees(aim.yaw() - y0) / g) * g);
        float dp = (float) (Math.round((aim.pitch() - p0) / g) * g);
        RotationUtil.set(y0 + dy, Mth.clamp(p0 + dp, -90f, 90f));
        rotated = true;
        releaseNext = true;
    }

    // ------------------------------------------------------------------ aiming

    /**
     * The rotation that lands an arrow of {@code speed} on the target, {@code lead} ticks before it
     * leaves. With Predict, worked out three times over: each flight time moves where they'll be,
     * which moves the flight time.
     */
    private Ballistics.Aim aimAt(LocalPlayer p, double speed, double lead) {
        if (target == null || speed <= 0) return null;
        Vec3 from = Ballistics.origin(p);
        Vec3 push = push(p);
        Vec3 centre = target.getBoundingBox().getCenter();
        double flight = from.distanceTo(centre) / speed;
        Ballistics.Aim aim = null;
        for (int i = 0; i < 3; i++) {
            Vec3 at = predict.isEnabled() ? centre.add(predicted(lead + flight).subtract(target.position())) : centre;
            aim = Ballistics.solve(from, at, speed, push);
            if (!predict.isEnabled()) break;
            flight = aim.ticks();
        }
        return aim;
    }

    /** The target's box, arrow tick by arrow tick, for a release {@code lead} ticks ahead of what we see. */
    private Ballistics.BoxPath boxes(double lead) {
        AABB box = target.getBoundingBox();
        Vec3 now = target.position();
        return k -> box.move(predicted(lead + k).subtract(now));
    }

    /**
     * Ticks between what we see of them and the server firing: {@code releaseIn} ticks to let go,
     * about a tick and a half the game draws everyone behind where they are, and the round trip.
     */
    private double lead(int releaseIn) {
        if (!predict.isEnabled() || mc.player == null) return 0;
        PlayerInfo info = mc.getConnection() == null ? null : mc.getConnection().getPlayerInfo(mc.player.getUUID());
        return releaseIn + 1.5 + (info == null ? 0 : info.getLatency() / 50.0);
    }

    /**
     * Where the target will be in {@code ticks}: carrying on as it's been going across the ground; in
     * the air, falling the way players fall, down to whatever's under it.
     */
    private Vec3 predicted(double ticks) {
        Vec3 now = target.position();
        if (!predict.isEnabled() || trail.size() < 2) return now;
        Vec3 first = trail.peekFirst(), last = trail.peekLast();
        double n = trail.size() - 1;
        double x = now.x + (last.x - first.x) / n * ticks, z = now.z + (last.z - first.z) / n * ticks, y = now.y;
        if (!target.onGround()) {
            Vec3[] t = trail.toArray(new Vec3[0]);
            double vy = t[t.length - 1].y - t[t.length - 2].y;
            for (int i = 0, steps = (int) Math.round(ticks); i < steps; i++) {
                y += vy;
                vy = (vy - 0.08) * 0.98;
                if (y <= groundY) {
                    y = groundY;
                    break;
                }
            }
        }
        return new Vec3(x, y, z);
    }

    /** Your movement the arrow inherits: your last move, not the up/down part on the ground. */
    private static Vec3 push(LocalPlayer p) {
        Vec3 d = p.position().subtract(p.xo, p.yo, p.zo);
        return new Vec3(d.x, p.onGround() ? 0 : d.y, d.z);
    }

    // ------------------------------------------------------------------ targets

    /** Keep the target while it's still fair game; otherwise whoever's nearest the crosshair. */
    private void track(LocalPlayer p) {
        LivingEntity t = target != null && valid(p, target) ? target : pick(p);
        if (t != target) trail.clear();
        target = t;
        if (t == null) return;
        trail.addLast(t.position());
        while (trail.size() > 5) trail.removeFirst();
        groundY = ground(t);
    }

    private LivingEntity pick(LocalPlayer p) {
        LivingEntity best = null;
        double bestAngle = Double.MAX_VALUE;
        Iterable<? extends Entity> pool = mobs.isEnabled() ? mc.level.entitiesForRendering() : mc.level.players();
        for (Entity en : pool) {
            if (!(en instanceof LivingEntity le) || !valid(p, le)) continue;
            double a = angle(p, le);
            if (a < bestAngle) {
                bestAngle = a;
                best = le;
            }
        }
        return best;
    }

    private boolean valid(LocalPlayer p, LivingEntity e) {
        if (e == p || !e.isAlive() || e instanceof GhostPlayer) return false;
        if (e instanceof Player pl) {
            // Arrows don't hurt creative or spectating players.
            if (pl.isInvisible() || pl.isSpectator() || pl.isCreative()) return false;
            if (team.isEnabled() && Aura.isTeammate(p, pl)) return false;
            if (antiBot.isEnabled() && pl instanceof AbstractClientPlayer acp && Aura.isBot(acp)) return false;
        } else if (!(mobs.isEnabled() && e instanceof Enemy)) {
            return false;
        }
        if (p.getEyePosition().distanceTo(e.getBoundingBox().getCenter()) > range.getNum()) return false;
        if (fov.getNum() < 360 && angle(p, e) > fov.getNum()) return false;
        return visible(p, e);
    }

    /** Degrees between where you're really looking and the target's centre. */
    private static double angle(LocalPlayer p, LivingEntity e) {
        Vec3 to = e.getBoundingBox().getCenter().subtract(p.getEyePosition());
        if (to.lengthSqr() < 1.0e-6) return 0;
        double dot = Mth.clamp(to.normalize().dot(Ballistics.direction(p.getYRot(), p.getXRot())), -1, 1);
        return Math.toDegrees(Math.acos(dot));
    }

    /** Any of head, middle or feet in sight. */
    private boolean visible(LocalPlayer p, LivingEntity e) {
        Vec3 eye = p.getEyePosition();
        AABB box = e.getBoundingBox();
        Vec3 c = box.getCenter();
        for (Vec3 point : new Vec3[]{e.getEyePosition(), c, new Vec3(c.x, box.minY + 0.1, c.z)}) {
            HitResult r = mc.level.clip(new ClipContext(eye, point, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p));
            if (r.getType() != HitResult.Type.BLOCK) return true;
        }
        return false;
    }

    /** Where an airborne target comes down: the first thing under its box. */
    private double ground(LivingEntity t) {
        if (t.onGround()) return t.getY();
        AABB box = t.getBoundingBox();
        for (int i = 1; i <= 64; i++) {
            if (!mc.level.noCollision(t, box.move(0, -i * 0.5, 0))) return t.getY() - (i - 1) * 0.5;
        }
        return t.getY() - 32;
    }

    // ------------------------------------------------------------------ the bow and the key

    private static boolean drawingBow(LocalPlayer p) {
        return p.isUsingItem() && p.getUseItem().getItem() instanceof BowItem;
    }

    /** A bow right click would draw — main hand, or the offhand with nothing in the main — and arrows for it. */
    private static boolean bowReady(LocalPlayer p) {
        ItemStack main = p.getMainHandItem();
        if (main.getItem() instanceof BowItem) return !p.getProjectile(main).isEmpty();
        ItemStack off = p.getOffhandItem();
        return main.isEmpty() && off.getItem() instanceof BowItem && !p.getProjectile(off).isEmpty();
    }

    private void pressUse(boolean down) {
        ((IKeyMappingExt) mc.options.keyUse).truppware$setPressed(down);
        ownKey = true;
    }

    /** Right click back to vanilla, as it really is. */
    private void handBack() {
        if (!ownKey) return;
        ownKey = false;
        ((IKeyMappingExt) mc.options.keyUse).truppware$setPressed(mc.screen == null && mc.mouseHandler.isRightPressed());
    }

    private static boolean auraOn() {
        return Aura.instance != null && Aura.instance.toggled;
    }

    /** Someone else is aiming: Scaffold, FastTower, or Aura on a melee target. */
    private static boolean busy() {
        return Scaffold.rotating || FastTower.towering() || (auraOn() && Aura.currentTarget != null);
    }

    @Override
    public void onEnable() {
        target = null;
        trail.clear();
        aiming = false;
        releaseNext = handBackNext = false;
        lostTicks = 0;
    }

    @Override
    public void OnDisable() {
        // A release under way still goes: a tick from now vanilla lets go along the aim already sent.
        handBack();
        target = null;
        trail.clear();
        aiming = false;
        releaseNext = handBackNext = false;
    }
}
