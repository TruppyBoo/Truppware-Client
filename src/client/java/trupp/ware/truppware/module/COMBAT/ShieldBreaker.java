package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.Minecraft;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MaceItem;
import net.minecraft.world.phys.EntityHitResult;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.interfaces.IMultiPlayerGameModeExt;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.util.PacketOrder;

/**
 * Target blocking: swap to an axe and hit them, all at the start of the tick. The first hit the
 * shield blocks disables it for 5 seconds. The slot goes back at the start of the next tick.
 *
 * <p>Two ticks, not one, is what keeps it clear of Grim's PacketOrderE: a held-item change must be
 * the first thing in its tick, and the swap back is the first thing in the next one. Registered
 * before Aura, so its swap leads the tick ahead of Aura's attack.</p>
 */
public class ShieldBreaker extends Module {

    public ShieldBreaker() {
        super("ShieldBreaker", Category.COMBAT, "Breaks shields", -1);
    }

    private final Minecraft mc = Minecraft.getInstance();
    /** The slot to go back to while the axe is out, else -1. */
    private int back = -1;
    /** Ticks left before trying again: the client keeps seeing their shield up until the server's word arrives. */
    private int cooldown = 0;

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventTick) || time != Timing.PRE) return;
        if (mc.player == null || mc.gameMode == null) return;

        if (back >= 0) {
            // Holding the axe a tick longer is harmless; a slot change behind an attack is not.
            if (!PacketOrder.canChangeSlot()) return;
            switchSlot(back);
            back = -1;
            return;
        }
        if (cooldown > 0) { cooldown--; return; }

        LivingEntity target = getCombatTarget();
        if (target == null || mc.player.isUsingItem() || !target.isBlocking()) return;
        // The mace breaks shields while ShieldDestroyer's on; AutoPearl has the slot while it throws.
        if (AutoMace.ownsShield() || AutoPearl.busy()
                || (ShieldDestroyer.on() && mc.player.getMainHandItem().getItem() instanceof MaceItem)) return;
        // Aura's block up: the server has us right-clicking, and a slot change during that flags too.
        if (Aura.enabled && Aura.watchdogBlocking) return;
        // The swap has to be the first thing in this tick.
        if (!PacketOrder.canChangeSlot()) return;
        int axe = findAxeInHotbar();
        if (axe == -1) return;

        back = mc.player.getInventory().getSelectedSlot();
        switchSlot(axe);
        for (int i = 0; i < 3; i++) {
            mc.gameMode.attack(mc.player, target);
            mc.player.swing(InteractionHand.MAIN_HAND);
        }
        cooldown = 10;
    }

    /**
     * Resolves the entity we're aiming at. When Aura is on it uses Aura's silent-aim
     * rotation (since the real crosshair never turns to the target); otherwise it
     * falls back to the normal crosshair hit result for manual aiming.
     */
    private LivingEntity getCombatTarget() {
        if (Aura.enabled && Aura.currentTarget != null
                && Aura.currentTargetInRange && !Aura.currentTarget.isDeadOrDying()) {
            return Aura.currentTarget;
        }
        if (mc.hitResult instanceof EntityHitResult ehr && ehr.getEntity() instanceof LivingEntity le && !le.isDeadOrDying()) {
            return le;
        }
        return null;
    }

    private void switchSlot(int slot) {
        mc.player.getInventory().setSelectedSlot(slot);
        // Send the slot change now, as its own packet, ahead of anything else this tick.
        if (mc.gameMode instanceof IMultiPlayerGameModeExt ext) ext.truppware$ensureCarriedItem();
    }

    private int findAxeInHotbar() {
        for (int i = 0; i < 9; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (!stack.isEmpty() && stack.getItem() instanceof AxeItem) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public void OnDisable() {
        if (back >= 0 && mc.player != null) switchSlot(back);
        back = -1;
        cooldown = 0;
    }
}
