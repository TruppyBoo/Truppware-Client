package trupp.ware.util;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.Difficulty;
import net.minecraft.world.damagesource.CombatRules;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * End crystal maths shared by both AutoCrystals: where one can go, and how much it will hurt.
 *
 * <p>The damage is the server's own sum, run on our side: the explosion's falloff and how much of
 * the body it can see, the difficulty scaling a player takes, then armour and toughness, Resistance,
 * and Protection / Blast Protection (1 and 2 points a level, capped at 20). Absorption is left to the
 * caller, which compares against health plus absorption.</p>
 */
public final class CrystalUtil {

    private CrystalUtil() {}

    /** A crystal's blast power. */
    public static final float POWER = 6.0f;

    /**
     * Can a crystal go on top of {@code base}? Obsidian or bedrock, an empty block above (two, on
     * pre-1.13 rules), and nothing standing in the 1×2×1 space the crystal needs — the same check the
     * server makes. {@code ignoreCrystals} treats crystals there as gone, for placing into a spot a
     * break this same tick is clearing.
     */
    public static boolean canPlace(Level level, BlockPos base, boolean oldRules, boolean ignoreCrystals) {
        BlockState s = level.getBlockState(base);
        if (!s.is(Blocks.OBSIDIAN) && !s.is(Blocks.BEDROCK)) return false;
        BlockPos up = base.above();
        if (!level.isEmptyBlock(up)) return false;
        if (oldRules && !level.isEmptyBlock(up.above())) return false;
        AABB space = new AABB(up.getX(), up.getY(), up.getZ(), up.getX() + 1, up.getY() + 2, up.getZ() + 1);
        return level.getEntities((Entity) null, space,
                e -> !e.isRemoved() && !(ignoreCrystals && e instanceof EndCrystal)).isEmpty();
    }

    /** As {@link #canPlace(Level, BlockPos, boolean, boolean)}, treating one entity (a crystal being broken) as gone. */
    public static boolean canPlaceIgnoring(Level level, BlockPos base, boolean oldRules, Entity gone) {
        BlockState s = level.getBlockState(base);
        if (!s.is(Blocks.OBSIDIAN) && !s.is(Blocks.BEDROCK)) return false;
        BlockPos up = base.above();
        if (!level.isEmptyBlock(up)) return false;
        if (oldRules && !level.isEmptyBlock(up.above())) return false;
        AABB space = new AABB(up.getX(), up.getY(), up.getZ(), up.getX() + 1, up.getY() + 2, up.getZ() + 1);
        return level.getEntities((Entity) null, space, e -> !e.isRemoved() && e != gone).isEmpty();
    }

    /**
     * Is some entity's hitbox between the eyes and {@code point}? Vanilla's crosshair picks the nearest
     * thing along the ray, entities included — so a player standing in front of the spot steals the
     * click, however clear the block itself is.
     */
    public static boolean entityInWay(Player p, Vec3 point, Entity ignore) {
        Vec3 eye = p.getEyePosition();
        double reach = eye.distanceToSqr(point);
        for (Entity e : p.level().getEntities(p, new AABB(eye, point).inflate(1.0))) {
            if (e == ignore || e.isSpectator() || !e.isPickable()) continue;
            var hit = e.getBoundingBox().inflate(e.getPickRadius()).clip(eye, point);
            if (hit.isPresent() && eye.distanceToSqr(hit.get()) < reach) return true;
        }
        return false;
    }

    /**
     * A point on {@code base} you could click: on a face turned toward you, with nothing — block or
     * entity — in the way, within {@code range}. Tries each face's middle first, then nearer its
     * edges, so a player covering the middle doesn't hide the whole block. Null if there's none.
     */
    public static Vec3 clickPoint(Player p, BlockPos base, double range) {
        Vec3 eye = p.getEyePosition();
        double[] offs = {0.5, 0.2, 0.8};
        // Top first: it's what you'd click from above.
        net.minecraft.core.Direction[] faces = {net.minecraft.core.Direction.UP, net.minecraft.core.Direction.NORTH,
                net.minecraft.core.Direction.SOUTH, net.minecraft.core.Direction.WEST, net.minecraft.core.Direction.EAST,
                net.minecraft.core.Direction.DOWN};
        for (net.minecraft.core.Direction f : faces) {
            Vec3 n = new Vec3(f.getStepX(), f.getStepY(), f.getStepZ());
            Vec3 faceCenter = Vec3.atCenterOf(base).add(n.scale(0.5));
            if (eye.subtract(faceCenter).dot(n) <= 0) continue;   // facing away from us
            for (double a : offs) {
                for (double b : offs) {
                    Vec3 pt = facePoint(base, f, a, b).subtract(n.scale(0.02));   // a hair inside the face
                    if (eye.distanceTo(pt) > range) continue;
                    if (!visibleBlock(p, base, pt) || entityInWay(p, pt, null)) continue;
                    return pt;
                }
            }
        }
        return null;
    }

    /** A point on {@code e}'s hitbox in plain sight, middle first — or null if it's covered. */
    public static Vec3 clickPoint(Player p, Entity e, double range) {
        AABB b = e.getBoundingBox();
        Vec3 eye = p.getEyePosition();
        double[] f = {0.5, 0.25, 0.75};
        for (double fy : f) {
            for (double fx : f) {
                for (double fz : f) {
                    Vec3 pt = new Vec3(b.minX + (b.maxX - b.minX) * fx, b.minY + (b.maxY - b.minY) * fy,
                            b.minZ + (b.maxZ - b.minZ) * fz);
                    if (eye.distanceTo(closest(b, eye)) > range) return null;
                    if (!visible(p, pt) || entityInWay(p, pt, e)) continue;
                    return pt;
                }
            }
        }
        return null;
    }

    private static Vec3 facePoint(BlockPos b, net.minecraft.core.Direction f, double a, double c) {
        double x = b.getX(), y = b.getY(), z = b.getZ();
        return switch (f) {
            case UP -> new Vec3(x + a, y + 1, z + c);
            case DOWN -> new Vec3(x + a, y, z + c);
            case NORTH -> new Vec3(x + a, y + c, z);
            case SOUTH -> new Vec3(x + a, y + c, z + 1);
            case WEST -> new Vec3(x, y + c, z + a);
            case EAST -> new Vec3(x + 1, y + c, z + a);
        };
    }

    /** Every spot within {@code range} of the eyes (to the block's centre) a crystal can go. */
    public static List<BlockPos> spots(Player p, double range, boolean oldRules, boolean ignoreCrystals) {
        List<BlockPos> out = new ArrayList<>();
        Vec3 eye = p.getEyePosition();
        BlockPos c = BlockPos.containing(eye);
        int r = (int) Math.ceil(range);
        double r2 = range * range;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int x = -r; x <= r; x++) {
            for (int y = -r; y <= r; y++) {
                for (int z = -r; z <= r; z++) {
                    m.set(c.getX() + x, c.getY() + y, c.getZ() + z);
                    if (eye.distanceToSqr(m.getX() + 0.5, m.getY() + 0.5, m.getZ() + 0.5) > r2) continue;
                    if (canPlace(p.level(), m, oldRules, ignoreCrystals)) out.add(m.immutable());
                }
            }
        }
        return out;
    }

    /** Where the explosion of a crystal placed on {@code base} would be. */
    public static Vec3 blastAt(BlockPos base) {
        return new Vec3(base.getX() + 0.5, base.getY() + 1.0, base.getZ() + 0.5);
    }

    /** Damage an explosion at {@code center} does to {@code t}, after everything that reduces it. */
    public static float damage(Vec3 center, LivingEntity t) {
        double size = POWER * 2.0;
        double dist = Math.sqrt(t.distanceToSqr(center)) / size;
        if (dist > 1.0) return 0f;
        float seen = ServerExplosion.getSeenPercent(center, t);
        double e = (1.0 - dist) * seen;
        float dmg = (float) ((e * e + e) / 2.0 * 7.0 * size + 1.0);

        if (t instanceof Player) {
            Difficulty d = t.level().getDifficulty();
            if (d == Difficulty.PEACEFUL) return 0f;
            if (d == Difficulty.EASY) dmg = Math.min(dmg / 2f + 1f, dmg);
            else if (d == Difficulty.HARD) dmg = dmg * 3f / 2f;
        }

        DamageSource src = t.level().damageSources().explosion(null, null);
        dmg = CombatRules.getDamageAfterAbsorb(t, dmg, src, t.getArmorValue(),
                (float) t.getAttributeValue(Attributes.ARMOR_TOUGHNESS));

        MobEffectInstance res = t.getEffect(MobEffects.RESISTANCE);
        if (res != null) {
            int k = (res.getAmplifier() + 1) * 5;
            dmg = Math.max(dmg * (25 - k) / 25f, 0f);
        }

        dmg = CombatRules.getDamageAfterMagicAbsorb(dmg, protection(t));
        return Math.max(0f, dmg);
    }

    /** Protection points against an explosion: Protection 1 a level, Blast Protection 2. */
    private static float protection(LivingEntity t) {
        int points = 0;
        for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
            ItemStack s = t.getItemBySlot(slot);
            if (s.isEmpty()) continue;
            for (Object2IntMap.Entry<Holder<Enchantment>> en : s.getEnchantments().entrySet()) {
                if (en.getKey().is(Enchantments.PROTECTION)) points += en.getIntValue();
                else if (en.getKey().is(Enchantments.BLAST_PROTECTION)) points += 2 * en.getIntValue();
            }
        }
        return points;
    }

    public static float health(LivingEntity t) {
        return t.getHealth() + t.getAbsorptionAmount();
    }

    /** Any armour piece missing, or worn down to {@code percent} durability or less. */
    public static boolean armorLow(LivingEntity t, double percent) {
        for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
            ItemStack s = t.getItemBySlot(slot);
            if (s.isEmpty()) return true;
            if (!s.isDamageableItem()) continue;
            double left = (s.getMaxDamage() - s.getDamageValue()) * 100.0 / s.getMaxDamage();
            if (left <= percent) return true;
        }
        return false;
    }

    /** Can the eyes see this point without a block in the way? */
    public static boolean visible(Player p, Vec3 point) {
        BlockHitResult hit = p.level().clip(new ClipContext(p.getEyePosition(), point,
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p));
        return hit.getType() == HitResult.Type.MISS;
    }

    /** Can the eyes see some face of {@code base}? The ray must end on that very block. */
    public static boolean visibleBlock(Player p, BlockPos base, Vec3 point) {
        BlockHitResult hit = p.level().clip(new ClipContext(p.getEyePosition(), point,
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, p));
        return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(base);
    }

    /** Nearest point of a box to {@code v}. */
    public static Vec3 closest(AABB b, Vec3 v) {
        return new Vec3(Math.max(b.minX, Math.min(v.x, b.maxX)),
                Math.max(b.minY, Math.min(v.y, b.maxY)),
                Math.max(b.minZ, Math.min(v.z, b.maxZ)));
    }
}
