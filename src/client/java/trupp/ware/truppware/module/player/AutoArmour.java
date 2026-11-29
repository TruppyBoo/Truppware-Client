package trupp.ware.truppware.module.player;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.inventory.ClickType;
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

import java.util.List;

/**
 * Wears the best armour you have.
 *
 * <p>"Best" is scored from the real numbers ({@link ItemScore}): armour points, toughness (so
 * netherite beats diamond), knockback resistance and Protection, with a piece about to break
 * counting for much less. It works on any armour the game gives stats to — turtle helmets and modded
 * pieces included — and leaves alone what isn't armour, like a pumpkin on your head.</p>
 *
 * <p>Swapping never needs a free slot: a hotbar piece goes on with one swap click, a piece from the
 * main inventory is picked up, swapped with what you're wearing, and the old piece put down where
 * the new one was. One piece per click cycle, paced with InventoryManager so the two never click
 * over each other.</p>
 *
 * <p>It won't take off an elytra you're wearing (KeepElytra — AutoChestplate and ElytraHop rely on
 * it staying put), won't touch a piece with Curse of Binding on (it can't come off), and won't put
 * one on (AvoidBinding).</p>
 */
public class AutoArmour extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    /** OpenInv: only with your inventory open, as a player would. Silent: any time no other screen is up. */
    public ModeSetting mode = new ModeSetting("Mode", List.of("OpenInv", "Silent"));
    public NumberSetting minDelay = new NumberSetting("MinDelay", 0, 1000, 100, 10);
    public NumberSetting maxDelay = new NumberSetting("MaxDelay", 0, 1000, 200, 10);
    /** Silent: only while you aren't pressing a movement key. */
    public BooleanSetting stillOnly = new BooleanSetting("StillOnly", true);
    public BooleanSetting keepElytra = new BooleanSetting("KeepElytra", true);
    public BooleanSetting avoidBinding = new BooleanSetting("AvoidBinding", true);

    private static final EquipmentSlot[] SLOTS = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
    /** A new piece has to beat the worn one by at least this, so near-equal pieces don't swap back and forth. */
    private static final double MARGIN = 0.01;

    public AutoArmour() {
        super("AutoArmour", Category.PLAYER, "Automatically equips best armor", -1);
        addSettings(mode, minDelay, maxDelay, stillOnly, keepElytra, avoidBinding);
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventTick) || time != Timing.PRE) return;
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) return;
        if (AutoChestplate.swapping) return;   // mid elytra/chestplate swap — not ours to touch
        boolean openInv = mode.getCurrentMode().equals("OpenInv");
        if (!InvUtil.canClick(openInv, !openInv && stillOnly.isEnabled())) return;

        for (EquipmentSlot slot : SLOTS) {
            ItemStack worn = p.getItemBySlot(slot);
            if (!worn.isEmpty() && ItemScore.binding(worn)) continue;           // stuck on
            if (slot == EquipmentSlot.CHEST && worn.is(Items.ELYTRA) && keepElytra.isEnabled()) continue;

            double wornScore = worn.isEmpty() ? Double.NEGATIVE_INFINITY : ItemScore.armor(worn, slot)
                    - (ItemScore.lowDurability(worn) ? 3 : 0);

            int best = -1;
            double bestScore = wornScore + MARGIN;
            for (int i = 0; i < 36; i++) {
                ItemStack s = p.getInventory().getItem(i);
                ItemScore.Kind k = ItemScore.kind(s);
                if (!k.armor() || k.slot() != slot) continue;
                if (avoidBinding.isEnabled() && ItemScore.binding(s)) continue;
                double sc = ItemScore.armor(s, slot) - (ItemScore.lowDurability(s) ? 3 : 0);
                if (sc > bestScore) { bestScore = sc; best = i; }
            }
            if (best < 0) continue;

            equip(slot, worn, best);
            InvUtil.clicked(minDelay.getNum(), Math.max(minDelay.getNum(), maxDelay.getNum()));
            return;   // one piece per cycle
        }
    }

    /** Put inventory slot {@code from} on, sending whatever was worn back to where it came from. */
    private void equip(EquipmentSlot slot, ItemStack worn, int from) {
        int armorSlot = InvUtil.armorMenuSlot(slot);
        int src = InvUtil.menuSlot(from);
        if (worn.isEmpty()) {
            // Shift-click: the game puts armour straight into its empty slot.
            InvUtil.click(src, 0, ClickType.QUICK_MOVE);
        } else if (from < 9) {
            // From the hotbar: one click swaps it with what's worn.
            InvUtil.click(armorSlot, from, ClickType.SWAP);
        } else {
            // From the main inventory: pick it up, swap it onto the slot, put the old piece down.
            InvUtil.click(src, 0, ClickType.PICKUP);
            InvUtil.click(armorSlot, 0, ClickType.PICKUP);
            InvUtil.click(src, 0, ClickType.PICKUP);
        }
    }
}
