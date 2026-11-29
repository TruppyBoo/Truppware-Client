package trupp.ware.truppware.module.modules.MOVEMENT;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventMovementInput;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.COMBAT.Aura;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.render.Freecam;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.DirectionalInput;
import trupp.ware.util.RotationUtil;

import java.util.List;

/**
 * TargetStrafe — circle Aura's target while Aura hits it.
 *
 * <p>Each tick it works out where you should be heading: round the target, leaning in when you're
 * outside Radius and out when you're inside, so you settle onto the circle. Walls and drops turn you
 * round (AvoidEdges), and A / D pick which way round you go.</p>
 *
 * <p>Legit: it only presses your movement keys. They're chosen against the rotation the server
 * already has for you — Aura's aim — so the server works out exactly the movement you make. Vanilla
 * only lets you sprint with forward held, and forward is towards the target, so sprinting comes in
 * the stretches where you're closing in and going sideways is a walk. That's how a player strafing
 * round someone while looking at them really moves.</p>
 *
 * <p>Blatant: sprints the whole way round. Forward stays held and your movement is turned along the
 * circle. The server sees you sprinting in a direction your rotation doesn't explain; Grim flags it.</p>
 *
 * <p>With Speed (Bhop) or Flight on, they ask {@link #drive} for their sideways velocity instead of
 * reading your keys, and you go round at their speed. Each tick lands a step further round on the
 * circle itself, so the radius holds however fast that is; coming in from outside you join it along
 * the tangent. Flying, drops and lava don't turn you round. The keys above still get pressed along
 * the same line, so the little bit vanilla adds on top goes the same way.</p>
 *
 * <p>Registered right after Aura: Aura's move-fix rewrites the keys first and this has the last word.</p>
 */
public class TargetStrafe extends Module {

    public static TargetStrafe instance;

    private final Minecraft mc = Minecraft.getInstance();

    public ModeSetting mode = new ModeSetting("Mode", List.of("Legit", "Blatant"));
    public NumberSetting radius = new NumberSetting("Radius", 0.5, 6, 2.5, 0.1);
    /** Moving: while you hold a movement key. Jump: while you hold jump. Always: whenever Aura has a target. */
    public ModeSetting when = new ModeSetting("When", List.of("Moving", "Jump", "Always"));
    /** Turn round instead of walking off a drop of more than 3 blocks, or into lava. */
    public BooleanSetting avoidEdges = new BooleanSetting("AvoidEdges", true);
    /** Jump whenever you land while circling. */
    public BooleanSetting autoJump = new BooleanSetting("AutoJump", false);

    /** +1: round to your left, as seen facing the target. -1: to your right. */
    private int dir = 1;
    /** Ticks before a wall or edge can turn us round again, so one corner doesn't flip us every tick. */
    private int flipCooldown = 0;
    /** Blatant: the yaw this tick's movement runs along, or NaN. Read by the move-fix mixins. */
    private float steerYaw = Float.NaN;
    /** Which way Speed or Flight took us round this tick (unit, flat), or null. Used up by the key step. */
    private Vec3 drivenHeading = null;

    private static final double SIN_60 = Math.sin(Math.toRadians(60));

    public TargetStrafe() {
        super("TargetStrafe", Category.MOVEMENT, "Circles Aura's target", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(mode, radius, when, avoidEdges, autoJump);
        instance = this;
    }

    /**
     * EntityMixin (moveRelative) and LivingEntityMixin (jumpFromGround): the yaw to move along this
     * tick instead of the usual one, or NaN to leave movement alone.
     */
    public static float steerYaw() {
        TargetStrafe t = instance;
        return t != null && t.toggled ? t.steerYaw : Float.NaN;
    }

    /**
     * Speed (Bhop) and Flight, at the start of the tick: the flat velocity, at most {@code speed}
     * blocks a tick, that takes you round Aura's target this tick. Null when TargetStrafe isn't
     * circling anyone — move as you normally would.
     *
     * @param flying Flight: drops and lava below don't matter, and creative flight doesn't stop it.
     */
    public static Vec3 drive(double speed, boolean flying) {
        TargetStrafe t = instance;
        if (t == null || !t.toggled) return null;
        Vec3 v = t.circleStep(speed, flying);
        t.drivenHeading = v == null ? null : v.normalize();
        return v;
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (e instanceof EventTick && time == Timing.PRE) {
            if (flipCooldown > 0) flipCooldown--;
            return;
        }
        if (!(e instanceof EventMovementInput mi)) return;
        steerYaw = Float.NaN;
        // Speed or Flight already took us round this tick: press the keys along the same line.
        Vec3 driven = drivenHeading;
        drivenHeading = null;

        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) return;
        LivingEntity target = target();
        if (target == null) return;

        Vec3 want;
        if (driven != null) {
            want = driven;
        } else {
            if (!canStrafe(p, false) || !engaged()) return;
            pickDirection(p);
            want = heading(p, target);
            if (want == null) return;
            if (avoidEdges.isEnabled() && !safeAhead(p, want)) {
                if (flipCooldown == 0) {
                    flip();
                    want = heading(p, target);
                }
                // Both ways round go somewhere bad: leave the keys as they are.
                if (want == null || !safeAhead(p, want)) return;
            }
        }

        float wantYaw = (float) Math.toDegrees(Math.atan2(-want.x, want.z));
        // Aura is dropping sprint for a crit this tick by letting go of forward — don't put it back.
        boolean noForward = Aura.sprintReleased;

        if (mode.getCurrentMode().equals("Blatant")) {
            if (!noForward) {
                mi.setDirectionalInput(DirectionalInput.FORWARDS);
                steerYaw = wantYaw;
            }
        } else {
            // The yaw the physics will really use: the sent rotation while one is active, else your own.
            float moveYaw = RotationUtil.active ? RotationUtil.serverYaw : p.getYRot();
            mi.setDirectionalInput(keysFor(Mth.wrapDegrees(wantYaw - moveYaw), noForward));
        }

        if (autoJump.isEnabled() && p.onGround()) mi.setJump(true);
    }

    /** Aura's target, while Aura is on and has one. */
    private LivingEntity target() {
        LivingEntity t = Aura.enabled ? Aura.currentTarget : null;
        if (t == null || t.isRemoved() || t.isDeadOrDying()) return null;
        return t;
    }

    /** Situations a circle makes no sense in. Flight drives you through water and creative flight alike. */
    private boolean canStrafe(LocalPlayer p, boolean flying) {
        return !p.isFallFlying() && !p.isPassenger() && !Freecam.active && mc.screen == null
                && (flying || (!p.isInWater() && !p.isInLava() && !p.getAbilities().flying));
    }

    /** A or D on its own picks the way round; running into a wall turns you round. */
    private void pickDirection(LocalPlayer p) {
        boolean l = mc.options.keyLeft.isDown(), r = mc.options.keyRight.isDown();
        if (l != r) dir = l ? 1 : -1;
        if (p.horizontalCollision && flipCooldown == 0) flip();
    }

    /** {@link #drive}: this tick's step round, turned round first if it runs off a drop. */
    private Vec3 circleStep(double speed, boolean flying) {
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || speed <= 0) return null;
        LivingEntity target = target();
        if (target == null || !canStrafe(p, flying) || !engaged()) return null;

        pickDirection(p);
        Vec3 v = stepRound(p, target, speed);
        if (v != null && !flying && avoidEdges.isEnabled() && !safeAhead(p, v.normalize())) {
            if (flipCooldown == 0) {
                flip();
                v = stepRound(p, target, speed);
            }
            // Both ways round go somewhere bad: let Speed move you as it normally would.
            if (v == null || !safeAhead(p, v.normalize())) return null;
        }
        return v;
    }

    /**
     * The flat move onto the circle a step further round than you are. It's worked out as seen from
     * the target — {@code speed} round it — and then carried along with it, so a target on the run
     * still gets a clean circle (you go up to its speed faster than {@code speed}). On the circle
     * every step is a chord exactly {@code speed} long, so the radius holds at any speed. Outside it
     * you head for the tangent point on your way round and join the circle along it; inside, out
     * and along.
     */
    private Vec3 stepRound(LocalPlayer p, LivingEntity target, double speed) {
        // The target keeps going as it went last tick, near enough.
        double tvx = target.getX() - target.xo, tvz = target.getZ() - target.zo;
        double cx = target.getX(), cz = target.getZ();
        double ox = p.getX() - cx, oz = p.getZ() - cz;   // from the centre out to us
        double dist = Math.sqrt(ox * ox + oz * oz);
        double r = radius.getNum();
        // Our angle round the centre. It grows going round to the left, as seen facing the target.
        double ang = dist < 1.0e-3 ? Math.toRadians(p.getYRot()) : Math.atan2(oz, ox);
        // Half the angle a chord of `speed` spans. Capped at 60 degrees, a triangle a lap: any wider
        // and each step cuts across the middle, through the target.
        double half = Math.asin(Math.min(speed / (2 * r), SIN_60));
        double reach = dist > r ? Math.acos(r / dist) : 0;
        double a = ang + dir * (reach + 2 * half);
        double mx = cx + Math.cos(a) * r - p.getX();
        double mz = cz + Math.sin(a) * r - p.getZ();
        double len = Math.sqrt(mx * mx + mz * mz);
        double k = len < 1.0e-6 ? 0 : Math.min(1, speed / len);
        double vx = mx * k + tvx, vz = mz * k + tvz;
        return vx * vx + vz * vz < 1.0e-8 ? null : new Vec3(vx, 0, vz);
    }

    private boolean engaged() {
        return switch (when.getCurrentMode()) {
            case "Jump" -> mc.options.keyJump.isDown();
            case "Always" -> true;
            default -> mc.options.keyUp.isDown() || mc.options.keyDown.isDown()
                    || mc.options.keyLeft.isDown() || mc.options.keyRight.isDown();
        };
    }

    private void flip() {
        dir = -dir;
        flipCooldown = 10;
    }

    /**
     * Unit direction to move in, flat: along the circle, leaning towards the target when outside
     * Radius and away when inside. Far off, it's mostly straight in.
     */
    private Vec3 heading(LocalPlayer p, LivingEntity target) {
        double dx = target.getX() - p.getX();
        double dz = target.getZ() - p.getZ();
        double dist = Math.sqrt(dx * dx + dz * dz);
        if (dist < 1.0e-3) return null;
        double inX = dx / dist, inZ = dz / dist;
        // Left of a facing (fx, fz) is (fz, -fx) in Minecraft's axes.
        double tanX = inZ * dir, tanZ = -inX * dir;
        double lean = Mth.clamp((dist - radius.getNum()) * 1.5, -1.5, 2.5);
        double x = tanX + inX * lean, z = tanZ + inZ * lean;
        double len = Math.sqrt(x * x + z * z);
        return len < 1.0e-6 ? null : new Vec3(x / len, 0, z / len);
    }

    /**
     * Legit: the nearest of the eight key combinations to a direction {@code rel} degrees off the
     * movement yaw. Negative is to the left (Minecraft yaw turns clockwise).
     */
    private static DirectionalInput keysFor(float rel, boolean noForward) {
        int sector = Math.round(rel / 45f);
        DirectionalInput d = switch (sector) {
            case 0 -> DirectionalInput.FORWARDS;
            case -1 -> DirectionalInput.FORWARDS_LEFT;
            case -2 -> DirectionalInput.LEFT;
            case -3 -> DirectionalInput.BACKWARDS_LEFT;
            case 1 -> DirectionalInput.FORWARDS_RIGHT;
            case 2 -> DirectionalInput.RIGHT;
            case 3 -> DirectionalInput.BACKWARDS_RIGHT;
            default -> DirectionalInput.BACKWARDS;   // +-4
        };
        if (noForward && d.isForward()) {
            d = new DirectionalInput(false, false, d.isLeft(), d.isRight());
        }
        return d;
    }

    /** A block or so along {@code want}: is there ground within 3 blocks below, and no lava? */
    private boolean safeAhead(LocalPlayer p, Vec3 want) {
        double ahead = 0.6 + p.getDeltaMovement().horizontalDistance() * 3.0;
        double x = p.getX() + want.x * ahead;
        double z = p.getZ() + want.z * ahead;
        int depth = p.onGround() ? 3 : 5;   // mid-jump, the ground is a bit further below the feet
        BlockPos.MutableBlockPos bp = new BlockPos.MutableBlockPos(Mth.floor(x), Mth.floor(p.getY() + 0.5), Mth.floor(z));
        for (int i = 0; i <= depth + 1; i++) {
            BlockState s = mc.level.getBlockState(bp);
            if (s.getFluidState().is(FluidTags.LAVA)) return false;
            if (i > 0 && !s.getCollisionShape(mc.level, bp).isEmpty()) return true;
            bp.move(0, -1, 0);
        }
        return false;
    }

    @Override
    public void OnDisable() {
        steerYaw = Float.NaN;
        drivenHeading = null;
        flipCooldown = 0;
    }
}
