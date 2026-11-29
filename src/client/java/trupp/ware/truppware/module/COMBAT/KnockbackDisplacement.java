package trupp.ware.truppware.module.COMBAT;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventMovementInput;
import trupp.ware.event.events.EventPacket;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.PacketDih;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.DirectionalInput;
import trupp.ware.util.RotationUtil;
import trupp.ware.util.aim.NeuralAim;

import java.util.List;
import java.util.Random;

/**
 * KnockbackDisplacement — with Aura, send them flying where you choose instead of straight away
 * from you.
 *
 * <p>A hit's knockback comes in two parts. The base push always goes directly away from where you
 * stand. The extra push — sprinting, or Knockback on the weapon, and the bigger of the two — goes the
 * way YOU face. And "the way you face" is the server's: your last movement packet's rotation, from
 * before the hit, because the hit is read before that tick's movement. So on the tick before Aura's
 * swing, this sends a rotation turned off them — the flick — and Aura's own aim on them goes out
 * with the hit. They fly mostly along the flick. Your screen never moves; only the server sees it.</p>
 *
 * <p>The turn is between MinAngle and MaxAngle off the normal line, either side. 180 is straight
 * back: they come at you (the base push still goes away, so it's gentler than a normal hit — but the
 * wrong way). Min = Max = 90 is square sideways. <b>Random</b>: anywhere in that range, a fresh pick
 * every hit. <b>Edge</b>: toward a drop of three or more, lava or a cobweb if one's within a sprint
 * hit's push of them in that range; otherwise as Random. <b>Void</b>: every hit toward the void (no
 * blocks under them at all) if it's within 16 blocks any way round, else toward the nearest drop,
 * lava or cobweb within 16; the angle range doesn't apply, and with neither it's a plain hit. Chance:
 * how many of the hits get it.</p>
 *
 * <p>ForceSprint: only a sprint hit (or a Knockback weapon) has an extra push to turn at all, and
 * the game takes your sprint away after every sprint hit. So on the flick tick it's put back, and W
 * is held along the flick so it stays — a sprint reset, every hit. Not while sneaking, hungry, blind,
 * blocking, against a wall, gliding or in water (Grim's Sprint checks). On a 1.21 server a sprint hit
 * can't crit, so it costs Aura's crits.</p>
 *
 * <p>Grim: its reach and hitbox check accepts a hit if either the rotation before it or the one after
 * lands on them, so a flick may sit between two of Aura's aims — but never two flicks in a row, or a
 * hit would have neither. A flick of 180 at most is nowhere near AimModulo360's 320. The keys keep
 * their meaning for the flick tick (no move-fix), as a real flick's would, so you drift a step along
 * it; if that would carry the next hit out of Aura's range, that hit's left alone.</p>
 */
public class KnockbackDisplacement extends Module {

    private final Minecraft mc = Minecraft.getInstance();
    private final Random random = new Random();

    public ModeSetting mode = new ModeSetting("Mode", List.of("Random", "Edge", "Void"));
    /** % of Aura's hits that get displaced. */
    public NumberSetting chance = new NumberSetting("Chance", 1, 100, 100, 1);
    /** The flick turns the push at least this far off its normal line, degrees. */
    public NumberSetting minAngle = new NumberSetting("MinAngle", 0, 180, 60, 5);
    /** ...and at most this far. 180 = straight back toward you. */
    public NumberSetting maxAngle = new NumberSetting("MaxAngle", 0, 180, 180, 5);
    /** Sprint back on for the flick, so every hit has a push to turn. */
    public BooleanSetting forceSprint = new BooleanSetting("ForceSprint", true);

    /** A sprint hit's push, near enough, blocks — how far to look for somewhere to send them. */
    private static final double PUSH = 4.0;
    /** Void: how far to look, blocks. Several hits' worth: each one sends them on toward it. */
    private static final double VOID_RANGE = 16.0;
    /** What a sprinting tick adds along your facing, blocks — the drift a flick tick costs. */
    private static final double SPRINT_STEP = 0.13;

    /** The tick a use packet last went out on: its rotation is this tick's, so no flick then. */
    private int lastUseTick = Integer.MIN_VALUE;
    /** The tick the last flick went out on: never two in a row. */
    private int lastFlickTick = Integer.MIN_VALUE;
    /** This tick is a flick that needs W held along it to keep the sprint. */
    private boolean holdForward = false;

    public KnockbackDisplacement() {
        super("KnockbackDisplacement", Category.COMBAT, "Aura's hits knock them the way you choose", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(mode, chance, minAngle, maxAngle, forceSprint);
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (e instanceof EventPacket pe) {
            if (pe.getPacketDih() == PacketDih.OUTGOING && pe.getPacket() instanceof ServerboundUseItemPacket && mc.player != null) {
                lastUseTick = mc.player.tickCount;
            }
            return;
        }
        if (e instanceof EventMovementInput mi) {
            // After Aura's (and TargetStrafe's) say: forward along the flick, so the sprint holds.
            if (holdForward) {
                DirectionalInput in = mi.getDirectionalInput();
                mi.setDirectionalInput(new DirectionalInput(true, false, in.isLeft(), in.isRight()));
            }
            return;
        }
        if (!(e instanceof EventTick)) return;
        if (time == Timing.POST) {
            RotationUtil.skipMoveFix = false;
            holdForward = false;
            return;
        }
        holdForward = false;
        // PRE, after Aura's (Manager order): its rotation for this tick is set, its swing decided.
        LocalPlayer p = mc.player;
        Aura aura = Aura.instance;
        LivingEntity t = Aura.currentTarget;
        if (p == null || mc.level == null || aura == null || !aura.toggled || t == null || !RotationUtil.active) return;
        if (lastFlickTick == p.tickCount - 1) return;   // last tick's hit needs this tick's rotation on them
        // A use this tick already carried this tick's rotation; the movement packet must match it.
        if (lastUseTick == p.tickCount) return;
        if (!aura.swingNextTick()) return;

        boolean resprint = forceSprint.isEnabled() && sprintAllowed(p);
        if (!p.isSprinting() && !resprint && !knockbackWeapon(p.getMainHandItem())) return;   // nothing to turn
        if (random.nextDouble() * 100 >= chance.getNum()) return;

        // The push's own line: from you to them.
        double nx = t.getX() - p.getX(), nz = t.getZ() - p.getZ();
        double len = Math.sqrt(nx * nx + nz * nz);
        if (len < 1e-2) return;
        float baseYaw = (float) (Math.toDegrees(Math.atan2(nz, nx)) - 90.0);
        double turn = pickTurn(t, baseYaw);
        if (Double.isNaN(turn)) return;

        // This tick you move along the flick. If that would take the next hit out of Aura's range,
        // leave this one be.
        double fr = Math.toRadians(baseYaw + turn);
        Vec3 v = p.getDeltaMovement();
        double stepX = v.x - Math.sin(fr) * SPRINT_STEP, stepZ = v.z + Math.cos(fr) * SPRINT_STEP;
        double away = -(stepX * nx + stepZ * nz) / len;
        if (reach(p, t) + Math.max(0, away) > aura.range.getNum()) return;

        // Stepped from what's on the wire, in whole mouse steps (the yaw accumulates; never assign).
        double g = NeuralAim.gcd();
        float cur = RotationUtil.serverYaw;
        float d = (float) (Math.round(Mth.wrapDegrees(baseYaw + (float) turn - cur) / g) * g);
        RotationUtil.set(cur + d, RotationUtil.serverPitch);
        RotationUtil.skipMoveFix = true;
        if (resprint) {
            if (!p.isSprinting()) p.setSprinting(true);
            holdForward = true;
        }
        lastFlickTick = p.tickCount;
    }

    /** Degrees to turn the push off its line (+ = the way a larger yaw turns), or NaN for a plain hit. */
    private double pickTurn(LivingEntity t, float baseYaw) {
        if (mode.getCurrentMode().equals("Void")) {
            double yaw = toVoid(t);
            if (Double.isNaN(yaw)) return Double.NaN;
            double turn = Mth.wrapDegrees(yaw - baseYaw);
            return Math.abs(turn) < 5 ? Double.NaN : turn;   // already their way: a plain hit sends them
        }
        double lo = Math.min(minAngle.getNum(), maxAngle.getNum());
        double hi = Math.max(minAngle.getNum(), maxAngle.getNum());
        if (mode.getCurrentMode().equals("Edge")) {
            double best = Double.NaN, bestAt = Double.MAX_VALUE;
            for (double a = lo; a <= hi + 1e-6; a = a >= hi ? hi + 1 : Math.min(hi, a + 15)) {
                for (double s : a == 0 ? new double[]{0} : new double[]{a, -a}) {
                    double at = hazard(t, baseYaw + s);
                    if (at < bestAt) {
                        bestAt = at;
                        best = s;
                    }
                }
            }
            if (!Double.isNaN(best)) return best == 0 ? Double.NaN : best;   // 0: a plain hit sends them there
            // nowhere to send them: weird anyway
        }
        double a = lo + random.nextDouble() * (hi - lo);
        if (a < 1) return Double.NaN;
        return random.nextBoolean() ? a : -a;
    }

    /**
     * Sprinting here is something a real client could be doing: none of Grim's Sprint checks' reasons
     * (hunger, sneaking or crawling, using an item, blindness, a wall, gliding, water), and not riding.
     * Mid-block is fine only on the tick it's let go (the key's up: vanilla releases before the move).
     */
    private boolean sprintAllowed(LocalPlayer p) {
        return (p.getFoodData().getFoodLevel() > 6 || p.getAbilities().mayfly)
                && !p.isShiftKeyDown() && !p.isCrouching() && !p.isVisuallyCrawling()
                && (!p.isUsingItem() || !mc.options.keyUse.isDown())
                && !p.hasEffect(MobEffects.BLINDNESS)
                && !p.horizontalCollision && !p.isFallFlying() && !p.isInWater() && !p.isPassenger();
    }

    /**
     * How far, blocks, a push along {@code yaw} carries them before a drop of three or more, lava or
     * a cobweb — MAX_VALUE if a wall stops them first or there's none within a sprint hit's push.
     */
    private double hazard(LivingEntity t, double yaw) {
        double r = Math.toRadians(yaw), dx = -Math.sin(r), dz = Math.cos(r);
        AABB box = t.getBoundingBox();
        for (double k = 0.5; k <= PUSH; k += 0.5) {
            AABB moved = box.move(dx * k, 0, dz * k);
            if (!mc.level.noCollision(t, moved)) return Double.MAX_VALUE;   // a wall stops them first
            if (dropAt(moved)) return k;
        }
        return Double.MAX_VALUE;
    }

    /** Their box here: over a drop of three or more, or in or over lava or a cobweb? */
    private boolean dropAt(AABB moved) {
        Vec3 c = moved.getCenter();
        BlockPos feet = BlockPos.containing(c.x, moved.minY + 0.01, c.z);
        if (trap(feet) || trap(feet.above())) return true;
        for (int i = 1; i <= 3; i++) {
            BlockPos below = feet.below(i);
            if (trap(below)) return true;
            if (!mc.level.getBlockState(below).getCollisionShape(mc.level, below).isEmpty()) return false;
        }
        return true;
    }

    /**
     * Void: the yaw to push them along, toward the void if there's any within VOID_RANGE, else
     * toward the nearest drop, lava or cobweb; NaN if neither.
     */
    private double toVoid(LivingEntity t) {
        double best = Double.NaN, bestScore = Double.MAX_VALUE;
        for (int deg = 0; deg < 360; deg += 10) {
            double s = voidAlong(t, deg);
            if (s < bestScore) {
                bestScore = s;
                best = deg;
            }
        }
        return best;
    }

    /**
     * Along {@code yaw}: blocks to the void, or 100 + blocks to a drop (so any void beats any drop);
     * MAX_VALUE if a wall comes first or there's neither within VOID_RANGE.
     */
    private double voidAlong(LivingEntity t, double yaw) {
        double r = Math.toRadians(yaw), dx = -Math.sin(r), dz = Math.cos(r);
        AABB box = t.getBoundingBox();
        double drop = Double.MAX_VALUE;
        for (double k = 0.5; k <= VOID_RANGE; k += 0.5) {
            AABB moved = box.move(dx * k, 0, dz * k);
            if (!mc.level.noCollision(t, moved)) break;   // a wall stops them
            int x = Mth.floor(moved.getCenter().x), z = Mth.floor(moved.getCenter().z);
            if (!mc.level.hasChunkAt(x, z)) break;   // an unloaded chunk reads as empty, not as void
            // Nothing in the column at all: the height map's top is the bottom of the world.
            if (mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) <= mc.level.getMinY()) return k;
            if (drop == Double.MAX_VALUE && dropAt(moved)) drop = 100 + k;
        }
        return drop;
    }

    private boolean trap(BlockPos pos) {
        BlockState s = mc.level.getBlockState(pos);
        return s.is(Blocks.COBWEB) || s.getFluidState().is(FluidTags.LAVA);
    }

    /** Eye to the nearest point of their box. */
    private static double reach(LocalPlayer p, LivingEntity t) {
        Vec3 eye = p.getEyePosition();
        AABB b = t.getBoundingBox();
        double dx = Math.max(b.minX - eye.x, Math.max(0, eye.x - b.maxX));
        double dy = Math.max(b.minY - eye.y, Math.max(0, eye.y - b.maxY));
        double dz = Math.max(b.minZ - eye.z, Math.max(0, eye.z - b.maxZ));
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static boolean knockbackWeapon(ItemStack s) {
        for (Object2IntMap.Entry<Holder<Enchantment>> en : s.getEnchantments().entrySet()) {
            if (en.getKey().is(Enchantments.KNOCKBACK) && en.getIntValue() > 0) return true;
        }
        return false;
    }

    @Override
    public void OnDisable() {
        RotationUtil.skipMoveFix = false;
        holdForward = false;
    }
}
