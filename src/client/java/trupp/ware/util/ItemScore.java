package trupp.ware.util;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.equipment.Equippable;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * What an item is, and how good it is — for AutoArmour and InventoryManager.
 *
 * <p>Scores come from the item's real numbers, not its material name: the armour, toughness,
 * knockback resistance and attack damage its attributes actually give (the same values the game
 * uses, so modded and odd items like the turtle helmet score right), how fast it really mines, then
 * its enchantments. A piece under a tenth of its durability takes a heavy penalty, so a fresh copy
 * wins over one about to break.</p>
 */
public final class ItemScore {

    private ItemScore() {}

    public enum Kind {
        SWORD, AXE, PICKAXE, SHOVEL, HOE, MACE, TRIDENT, BOW, CROSSBOW, SHIELD, ROD, ELYTRA,
        HELMET, CHESTPLATE, LEGGINGS, BOOTS, OTHER;

        public boolean armor() {
            return this == HELMET || this == CHESTPLATE || this == LEGGINGS || this == BOOTS;
        }

        public boolean weapon() {
            return this == SWORD || this == MACE || this == TRIDENT || this == BOW || this == CROSSBOW;
        }

        public boolean tool() {
            return this == AXE || this == PICKAXE || this == SHOVEL || this == HOE || this == SHIELD || this == ROD;
        }

        public EquipmentSlot slot() {
            return switch (this) {
                case HELMET -> EquipmentSlot.HEAD;
                case CHESTPLATE, ELYTRA -> EquipmentSlot.CHEST;
                case LEGGINGS -> EquipmentSlot.LEGS;
                case BOOTS -> EquipmentSlot.FEET;
                default -> null;
            };
        }
    }

    public static Kind kind(ItemStack s) {
        if (s.isEmpty()) return Kind.OTHER;
        if (s.is(Items.ELYTRA)) return Kind.ELYTRA;
        if (s.is(ItemTags.SWORDS)) return Kind.SWORD;
        if (s.is(ItemTags.AXES)) return Kind.AXE;
        if (s.is(ItemTags.PICKAXES)) return Kind.PICKAXE;
        if (s.is(ItemTags.SHOVELS)) return Kind.SHOVEL;
        if (s.is(ItemTags.HOES)) return Kind.HOE;
        if (s.is(Items.MACE)) return Kind.MACE;
        if (s.is(Items.TRIDENT)) return Kind.TRIDENT;
        if (s.is(Items.BOW)) return Kind.BOW;
        if (s.is(Items.CROSSBOW)) return Kind.CROSSBOW;
        if (s.is(Items.SHIELD)) return Kind.SHIELD;
        if (s.is(Items.FISHING_ROD)) return Kind.ROD;
        // Armour: anything worn in an armour slot that actually gives armour — so a carved pumpkin
        // or a mob head, which are wearable but protect nothing, isn't treated as a helmet.
        Equippable eq = s.get(DataComponents.EQUIPPABLE);
        if (eq != null && attr(s, Attributes.ARMOR, eq.slot()) > 0) {
            return switch (eq.slot()) {
                case HEAD -> Kind.HELMET;
                case CHEST -> Kind.CHESTPLATE;
                case LEGS -> Kind.LEGGINGS;
                case FEET -> Kind.BOOTS;
                default -> Kind.OTHER;
            };
        }
        return Kind.OTHER;
    }

    /** How good {@code s} is at being what it is. Higher is better; only compare within a kind. */
    public static double score(ItemStack s) {
        Kind k = kind(s);
        double v = switch (k) {
            case HELMET, CHESTPLATE, LEGGINGS, BOOTS -> armor(s, k.slot());
            case SWORD -> weapon(s);
            case AXE -> tool(s, Blocks.OAK_LOG.defaultBlockState()) + weapon(s) * 0.25;
            case PICKAXE -> tool(s, Blocks.STONE.defaultBlockState());
            case SHOVEL -> tool(s, Blocks.DIRT.defaultBlockState());
            case HOE -> tool(s, Blocks.HAY_BLOCK.defaultBlockState());
            case MACE -> weapon(s) + level(s, Enchantments.DENSITY) * 1.0 + level(s, Enchantments.BREACH) * 1.0
                    + level(s, Enchantments.WIND_BURST) * 0.8;
            case TRIDENT -> weapon(s) + level(s, Enchantments.IMPALING) * 0.5 + level(s, Enchantments.LOYALTY) * 0.6
                    + level(s, Enchantments.CHANNELING) * 0.5 + level(s, Enchantments.RIPTIDE) * 0.4;
            case BOW -> 1 + level(s, Enchantments.POWER) * 1.0 + level(s, Enchantments.PUNCH) * 0.4
                    + level(s, Enchantments.FLAME) * 0.6 + level(s, Enchantments.INFINITY) * 1.5;
            case CROSSBOW -> 1 + level(s, Enchantments.QUICK_CHARGE) * 0.8 + level(s, Enchantments.MULTISHOT) * 1.0
                    + level(s, Enchantments.PIERCING) * 0.4;
            default -> 0;
        };
        // Lasting longer is a tiebreak, never a reason on its own.
        v += level(s, Enchantments.UNBREAKING) * 0.05 + level(s, Enchantments.MENDING) * 0.1;
        if (lowDurability(s)) v -= 3;
        return v;
    }

    /**
     * Armour worth for {@code slot}: points, then toughness (what keeps netherite ahead of diamond),
     * then knockback resistance, then Protection — the one enchantment that cuts every hit — with the
     * situational protections counting for less.
     */
    public static double armor(ItemStack s, EquipmentSlot slot) {
        double v = attr(s, Attributes.ARMOR, slot)
                + attr(s, Attributes.ARMOR_TOUGHNESS, slot) * 0.5
                + attr(s, Attributes.KNOCKBACK_RESISTANCE, slot) * 4
                + level(s, Enchantments.PROTECTION) * 0.8
                + (level(s, Enchantments.BLAST_PROTECTION) + level(s, Enchantments.PROJECTILE_PROTECTION)
                   + level(s, Enchantments.FIRE_PROTECTION)) * 0.25
                + level(s, Enchantments.THORNS) * 0.05;
        if (slot == EquipmentSlot.FEET) v += level(s, Enchantments.FEATHER_FALLING) * 0.2;
        return v;
    }

    /** Damage a hit does with it: the attack damage it gives a player, plus Sharpness. */
    public static double weapon(ItemStack s) {
        double dmg = attr(s, Attributes.ATTACK_DAMAGE, EquipmentSlot.MAINHAND) + 1.0;
        int sharp = level(s, Enchantments.SHARPNESS);
        if (sharp > 0) dmg += 0.5 * sharp + 0.5;
        return dmg + level(s, Enchantments.FIRE_ASPECT) * 0.5 + level(s, Enchantments.KNOCKBACK) * 0.2
                + level(s, Enchantments.SWEEPING_EDGE) * 0.1;
    }

    /** How fast it mines what it's for, Efficiency included (level² + 1 on top, as the game adds). */
    public static double tool(ItemStack s, BlockState sample) {
        double speed = s.getDestroySpeed(sample);
        int eff = level(s, Enchantments.EFFICIENCY);
        if (speed > 1 && eff > 0) speed += eff * eff + 1;
        return speed + level(s, Enchantments.FORTUNE) * 0.3 + level(s, Enchantments.SILK_TOUCH) * 0.3;
    }

    public static double attr(ItemStack s, Holder<net.minecraft.world.entity.ai.attributes.Attribute> a, EquipmentSlot slot) {
        return s.getOrDefault(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY).compute(a, 0, slot);
    }

    public static int level(ItemStack s, ResourceKey<Enchantment> key) {
        for (Object2IntMap.Entry<Holder<Enchantment>> e : s.getEnchantments().entrySet()) {
            if (e.getKey().is(key)) return e.getIntValue();
        }
        return 0;
    }

    public static boolean binding(ItemStack s) {
        return level(s, Enchantments.BINDING_CURSE) > 0;
    }

    /** Under a tenth of its durability left. */
    public static boolean lowDurability(ItemStack s) {
        return s.isDamageableItem() && s.getMaxDamage() > 0
                && (s.getMaxDamage() - s.getDamageValue()) < s.getMaxDamage() * 0.1;
    }

    /** A block you'd bridge with: a full solid cube, no gravity, no container or other block entity. */
    public static boolean buildingBlock(ItemStack s) {
        if (!(s.getItem() instanceof BlockItem bi)) return false;
        Block b = bi.getBlock();
        if (b instanceof EntityBlock || b instanceof FallingBlock || b == Blocks.TNT) return false;
        BlockState st = b.defaultBlockState();
        return Block.isShapeFullBlock(st.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
    }
}
