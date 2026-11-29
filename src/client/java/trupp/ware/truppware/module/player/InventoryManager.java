package trupp.ware.truppware.module.player;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.COMBAT.AutoChestplate;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.InvUtil;
import trupp.ware.util.ItemScore;
import trupp.ware.util.ItemScore.Kind;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Keeps your inventory clean and your hotbar where you want it.
 *
 * <p><b>Cleaning.</b> Of every kind of gear — sword, axe, pickaxe, shovel, hoe, mace, trident, bow,
 * crossbow, shield, fishing rod, elytra and each armour piece — it keeps the single best and throws
 * the rest. "Best" is the real thing ({@link ItemScore}): a Sharpness V iron sword beats a plain
 * diamond one, an Efficiency V iron pickaxe beats a plain diamond one, netherite beats diamond, and
 * a nearly broken copy loses to a fresh one. What you're wearing and holding in your offhand count
 * too — a spare chestplate worse than the one on your back goes. Optionally it also throws low-tier
 * gear (wood, stone, gold, leather, chain) even when it's all you have, and plain trash.</p>
 *
 * <p><b>Sorting.</b> Give a hotbar slot (1–9) to any of sword, pickaxe, axe, bow, blocks, golden
 * apples and pearls, and the best one you own is kept there — one swap click, no empty slot needed.
 * 0 leaves that kind wherever it is.</p>
 *
 * <p>One action per click cycle, at a random gap between MinDelay and MaxDelay, paced together with
 * AutoArmour. Never the item in your hand.</p>
 */
public class InventoryManager extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    /** OpenInv: only with your inventory open, as a player would. Silent: any time no other screen is up. */
    public ModeSetting mode = new ModeSetting("Mode", List.of("OpenInv", "Silent"));
    public NumberSetting minDelay = new NumberSetting("MinDelay", 0, 1000, 120, 10);
    public NumberSetting maxDelay = new NumberSetting("MaxDelay", 0, 1000, 250, 10);
    /** Silent: only while you aren't pressing a movement key. */
    public BooleanSetting stillOnly = new BooleanSetting("StillOnly", true);

    public BooleanSetting weapons = new BooleanSetting("Weapons", true);
    public BooleanSetting tools = new BooleanSetting("Tools", true);
    public BooleanSetting armor = new BooleanSetting("Armor", true);
    public BooleanSetting junk = new BooleanSetting("Drop Low-Tier", false);
    public BooleanSetting trash = new BooleanSetting("DropTrash", false);

    public NumberSetting swordSlot = new NumberSetting("SwordSlot", 0, 9, 1, 1);
    public NumberSetting pickSlot = new NumberSetting("PickaxeSlot", 0, 9, 0, 1);
    public NumberSetting axeSlot = new NumberSetting("AxeSlot", 0, 9, 0, 1);
    public NumberSetting bowSlot = new NumberSetting("BowSlot", 0, 9, 0, 1);
    public NumberSetting blockSlot = new NumberSetting("BlockSlot", 0, 9, 0, 1);
    public NumberSetting gappleSlot = new NumberSetting("GappleSlot", 0, 9, 0, 1);
    public NumberSetting pearlSlot = new NumberSetting("PearlSlot", 0, 9, 0, 1);

    /** Never worth carrying. */
    private static final Set<Item> TRASH = Set.of(Items.ROTTEN_FLESH, Items.POISONOUS_POTATO, Items.SPIDER_EYE,
            Items.PUFFERFISH, Items.DEAD_BUSH);
    private static final String[] LOW_TIER = {"wooden_", "stone_", "golden_", "leather_", "chainmail_"};

    private enum Sort { SWORD, PICKAXE, AXE, BOW, BLOCKS, GAPPLE, PEARL }

    public InventoryManager() {
        super("InventoryManager", Category.PLAYER, "Throws out worse gear and sorts your hotbar", -1);
        addSettings(mode, minDelay, maxDelay, stillOnly, weapons, tools, armor, junk, trash,
                swordSlot, pickSlot, axeSlot, bowSlot, blockSlot, gappleSlot, pearlSlot);
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventTick) || time != Timing.PRE) return;
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) return;
        if (AutoChestplate.swapping) return;
        boolean openInv = mode.getCurrentMode().equals("OpenInv");
        if (!InvUtil.canClick(openInv, !openInv && stillOnly.isEnabled())) return;

        int toss = findThrow(p);
        if (toss >= 0) {
            InvUtil.click(InvUtil.menuSlot(toss), 1, ClickType.THROW);   // button 1: the whole stack
            InvUtil.clicked(minDelay.getNum(), Math.max(minDelay.getNum(), maxDelay.getNum()));
            return;
        }
        if (sort(p)) InvUtil.clicked(minDelay.getNum(), Math.max(minDelay.getNum(), maxDelay.getNum()));
    }

    // ========================
    //   CLEANING
    // ========================

    private boolean managed(Kind k) {
        if (k == Kind.OTHER) return false;
        if (k.armor() || k == Kind.ELYTRA) return armor.isEnabled();
        if (k.weapon()) return weapons.isEnabled();
        return tools.isEnabled();
    }

    /** The first inventory slot worth throwing, or -1. */
    private int findThrow(LocalPlayer p) {
        Inventory inv = p.getInventory();
        int selected = inv.getSelectedSlot();

        // The keeper of each kind. What's worn and in the offhand are candidates too (index -1), so a
        // spare that's worse than what you already have on is a spare.
        Map<Kind, Double> bestScore = new EnumMap<>(Kind.class);
        Map<Kind, Integer> bestAt = new EnumMap<>(Kind.class);
        for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS,
                EquipmentSlot.FEET, EquipmentSlot.OFFHAND}) {
            ItemStack s = p.getItemBySlot(slot);
            Kind k = ItemScore.kind(s);
            if (!managed(k)) continue;
            double sc = ItemScore.score(s);
            if (!bestScore.containsKey(k) || sc > bestScore.get(k)) { bestScore.put(k, sc); bestAt.put(k, -1); }
        }
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            Kind k = ItemScore.kind(s);
            if (!managed(k)) continue;
            double sc = ItemScore.score(s);
            // Strictly better only: of two identical copies, the one found first stays.
            if (!bestScore.containsKey(k) || sc > bestScore.get(k) + 1e-9) { bestScore.put(k, sc); bestAt.put(k, i); }
        }

        for (int i = 0; i < 36; i++) {
            if (i == selected) continue;   // never what's in your hand
            ItemStack s = inv.getItem(i);
            if (s.isEmpty()) continue;
            if (trash.isEnabled() && TRASH.contains(s.getItem())) return i;
            Kind k = ItemScore.kind(s);
            if (!managed(k)) continue;
            if (bestAt.getOrDefault(k, -2) != i) return i;   // a worse (or duplicate) copy
            if (junk.isEnabled() && lowTier(s)) return i;
        }
        return -1;
    }

    private static boolean lowTier(ItemStack s) {
        String id = s.getItem().getDescriptionId();
        String name = id.substring(id.lastIndexOf('.') + 1);
        for (String t : LOW_TIER) if (name.startsWith(t)) return true;
        return false;
    }

    // ========================
    //   SORTING
    // ========================

    /** Move one item into its hotbar slot, if any isn't where it should be. True if it clicked. */
    private boolean sort(LocalPlayer p) {
        Inventory inv = p.getInventory();
        boolean[] taken = new boolean[9];
        Object[][] plan = {
                {Sort.SWORD, swordSlot}, {Sort.PICKAXE, pickSlot}, {Sort.AXE, axeSlot}, {Sort.BOW, bowSlot},
                {Sort.BLOCKS, blockSlot}, {Sort.GAPPLE, gappleSlot}, {Sort.PEARL, pearlSlot},
        };
        for (Object[] entry : plan) {
            Sort what = (Sort) entry[0];
            int slot = (int) ((NumberSetting) entry[1]).getNum() - 1;
            if (slot < 0 || slot > 8 || taken[slot]) continue;   // off, or another kind already owns it
            taken[slot] = true;

            int best = -1;
            double bestScore = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < 36; i++) {
                double sc = sortScore(what, inv.getItem(i));
                if (sc > bestScore) { bestScore = sc; best = i; }
            }
            if (best < 0 || bestScore == Double.NEGATIVE_INFINITY || best == slot) continue;
            if (sortScore(what, inv.getItem(slot)) >= bestScore) continue;   // already as good there
            if (slot == inv.getSelectedSlot() && p.isUsingItem()) continue;

            InvUtil.click(InvUtil.menuSlot(best), slot, ClickType.SWAP);
            return true;
        }
        return false;
    }

    /** How well {@code s} fills a slot meant for {@code what}; -infinity if it doesn't belong there. */
    private static double sortScore(Sort what, ItemStack s) {
        if (s.isEmpty()) return Double.NEGATIVE_INFINITY;
        Kind k = ItemScore.kind(s);
        return switch (what) {
            case SWORD -> k == Kind.SWORD ? ItemScore.score(s) : Double.NEGATIVE_INFINITY;
            case PICKAXE -> k == Kind.PICKAXE ? ItemScore.score(s) : Double.NEGATIVE_INFINITY;
            case AXE -> k == Kind.AXE ? ItemScore.score(s) : Double.NEGATIVE_INFINITY;
            // A bow if there is one, a crossbow otherwise.
            case BOW -> k == Kind.BOW ? 100 + ItemScore.score(s) : k == Kind.CROSSBOW ? ItemScore.score(s) : Double.NEGATIVE_INFINITY;
            case BLOCKS -> ItemScore.buildingBlock(s) ? s.getCount() : Double.NEGATIVE_INFINITY;
            case GAPPLE -> s.is(Items.ENCHANTED_GOLDEN_APPLE) ? 1000 + s.getCount()
                    : s.is(Items.GOLDEN_APPLE) ? s.getCount() : Double.NEGATIVE_INFINITY;
            case PEARL -> s.is(Items.ENDER_PEARL) ? s.getCount() : Double.NEGATIVE_INFINITY;
        };
    }
}
