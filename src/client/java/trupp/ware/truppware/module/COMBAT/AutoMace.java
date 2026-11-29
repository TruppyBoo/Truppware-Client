package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.Minecraft;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MaceItem;
import net.minecraft.world.phys.EntityHitResult;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.interfaces.IKeyMappingExt;
import trupp.ware.interfaces.IMultiPlayerGameModeExt;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.util.PacketOrder;

public class AutoMace extends Module {

    private static AutoMace INSTANCE;

    public AutoMace() {
        super("AutoMace", Category.COMBAT, "Auto attacks with mace when falling", -1);
        INSTANCE = this;
    }

    private final Minecraft mc = Minecraft.getInstance();
    private int previousSlot = -1;
    private boolean switched = false;

    /**
     * The hotbar slot this module is about to want, or -1. AutoChestplate hands the slot straight to
     * the mace after its swap rather than restoring one that gets swapped away again next tick.
     */
    public static int wantsMaceSlot() {
        if (INSTANCE == null || !INSTANCE.toggled) return -1;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || !(mc.player.fallDistance > 0.1f) || combatTarget() == null) return -1;
        return INSTANCE.findMaceInHotbar();
    }

    /**
     * A mace fall with ShieldDestroyer on: Aura and ShieldBreaker leave a blocking target to
     * AutoMace's burst.
     *
     * <p>A shield takes its durability hit before the hurt cooldown is checked, and a smash it blocks
     * doesn't reset your fall, so each click of the burst strips a full smash's worth off it. An axe
     * hit first would only disable the shield, and any hit it blocks knocks you back 0.5.</p>
     */
    public static boolean ownsShield() {
        if (INSTANCE == null || !INSTANCE.toggled || !ShieldDestroyer.on()) return false;
        Minecraft mc = Minecraft.getInstance();
        return mc.player != null && mc.player.fallDistance > 0.1f && INSTANCE.findMaceInHotbar() != -1;
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventTick)) return;
        if (mc.player == null) return;
        if (time == Timing.POST) return;

        LivingEntity target = combatTarget();
        boolean falling = mc.player.fallDistance > 0.1f;

        if (!falling || target == null) {
            if (switched) {
                switchSlot(previousSlot);
                flushCarriedItem();
                previousSlot = -1;
                switched = false;
            }
            return;
        }

        int maceSlot = findMaceInHotbar();
        if (maceSlot == -1) return;

        if (mc.player.tickCount == AutoChestplate.noAttackTick) return;

        // AutoChestplate owns the hotbar slot while its swap plays out. Swapping on top of it would
        // both lose the chestplate and put a second held-item change into one of its packet groups —
        // the exact thing the sequence is spread over three ticks to avoid.
        if (AutoChestplate.swapping) return;

        if (!switched) {
            // The slot change has to LEAD its packet group or it is PacketOrderE. Aura's swings go
            // out on render frames and land in the same group a tick-head slot change would, so this
            // defers past them rather than swapping in behind one.
            if (!PacketOrder.canChangeSlot()) return;
            // Instant: we run BEFORE Aura this tick (see Manager order), so our slot change is the
            // first packet of the group — ahead of Aura's attack — which keeps it out of Grim
            // PacketOrderE. Flush it as its own packet right after the swap to lock that ordering.
            previousSlot = mc.player.getInventory().getSelectedSlot();
            switchSlot(maceSlot);
            flushCarriedItem();
            // One swing, or ShieldDestroyer's click count, all this tick.
            int clicks = ShieldDestroyer.clickCount();
            for (int i = 0; i < clicks; i++) {
                if (Aura.enabled && Aura.currentTarget == target && mc.gameMode != null) {
                    // Aura aims silently, so hit the locked target directly instead of a crosshair click.
                    mc.gameMode.attack(mc.player, target);
                    mc.player.swing(InteractionHand.MAIN_HAND);
                } else {
                    ((IKeyMappingExt) mc.options.keyAttack).truppware$click();
                }
            }
            switched = true;
        }
    }

    /**
     * Resolves the entity we're aiming at. When Aura is on it uses Aura's silent-aim
     * rotation (since the real crosshair never turns to the target); otherwise it
     * falls back to the normal crosshair hit result for manual aiming. ShieldDestroyer uses it too.
     */
    static LivingEntity combatTarget() {
        Minecraft mc = Minecraft.getInstance();
        if (Aura.enabled && Aura.currentTarget != null
                && Aura.currentTargetInRange && !Aura.currentTarget.isDeadOrDying()) {
            return Aura.currentTarget;
        }
        if (mc.hitResult instanceof EntityHitResult ehr && ehr.getEntity() instanceof LivingEntity le && !le.isDeadOrDying()) {
            return le;
        }
        return null;
    }

    /** Send the held-item-change packet now (its own packet, before any attack) so the slot change
     *  doesn't get flushed bundled with a later attack -> avoids PacketOrderE. */
    private void flushCarriedItem() {
        if (mc.gameMode instanceof IMultiPlayerGameModeExt ext) ext.truppware$ensureCarriedItem();
    }

    private void switchSlot(int slot) {
        // (Original used reflection on a "selected" field — that's "selfectedSlot" in 1.21 and threw
        // every call, so it never actually swapped. setSelecfdtedSlot is the working equivalent.)
        if (mc.player == null || slot < 0 || slot > 8) return;
        mc.player.getInventory().setSelectedSlot(slot);
    }

    private int findMaceInHotbar() {
        for (int i = 0; i < 9; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (!stack.isEmpty() && stack.getItem() instanceof MaceItem) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public void OnDisable() {
        if (switched && previousSlot != -1) {
            switchSlot(previousSlot);
        }
        previousSlot = -1;
        switched = false;
    }
}