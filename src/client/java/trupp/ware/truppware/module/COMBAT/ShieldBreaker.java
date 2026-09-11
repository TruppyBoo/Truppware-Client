package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.EntityHitResult;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.interfaces.IKeyMappingExt;
import trupp.ware.interfaces.IMultiPlayerGameModeExt;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.util.RotationUtil;

/**
 * Swaps to an axe and bursts the target while they're blocking, then swaps back.
 *
 * <p>Kept clear of Grim's PacketOrderE ("held item slot changed during another action") by two
 * rules. First, this module is registered BEFORE Aura, so its slot change is the first packet in
 * the tick group, ahead of Aura's attack. Second, when Aura's autoblock has the sword block raised
 * the server considers us to be right-clicking, and a slot change during that flags too — so in
 * that case the swap is spread over three ticks: RELEASE the block on its own tick, swap+attack the
 * next, then re-raise the block on its own tick. Aura is told to keep its hands off the block (and
 * off attacking, on the re-raise tick) while this runs. ~100ms end to end, so still effectively
 * instant, but every slot change lands with no conflicting action in its group.</p>
 */
public class ShieldBreaker extends Module {

    public ShieldBreaker() {
        super("ShieldBreaker", Category.COMBAT, "Breaks shields", -1);
    }

    /** True while the axe is out (read by AutoMace so it doesn't swap slots on top of us). */
    public static boolean shield = false;
    /** Aura: leave the block alone this tick — don't press OR release the use key. */
    public static boolean suppressAuraBlock = false;
    /** Aura: don't attack while this is > 0 (a USE is going out; a USE+ATTACK tick is PacketOrderI). */
    public static int suppressAuraAttackTicks = 0;

    private final Minecraft mc = Minecraft.getInstance();

    private enum Phase { IDLE, RELEASED, AXE_OUT, SWAPPED_BACK }
    private Phase phase = Phase.IDLE;

    private int previousSlot = -1;
    private int pendingAxeSlot = -1;
    private LivingEntity pendingTarget = null;
    /** We sent a RELEASE for Aura's block, so we owe it a USE when the sword is back. */
    private boolean didRelease = false;

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventTick)) return;
        if (mc.player == null) return;
        if (time == Timing.POST) return;

        // The attack hold is only ever a single tick (the re-raise tick). Aura runs after us, so
        // decrementing here means it sees the hold on exactly the tick we set it and not the next.
        if (suppressAuraAttackTicks > 0) suppressAuraAttackTicks--;

        LivingEntity target = getCombatTarget();

        switch (phase) {
            case RELEASED -> {
                // RELEASE went out last tick with nothing else. Now the slot change leads this tick's
                // group — no rightClicking, no releasing, and Aura's attack comes after us.
                switchSlot(pendingAxeSlot);
                if (pendingTarget != null && !pendingTarget.isDeadOrDying()) attackBurst(pendingTarget);
                shield = true;
                phase = Phase.AXE_OUT;
                return;
            }
            case SWAPPED_BACK -> {
                // The sword's slot change went out last tick. Re-raise the block on its own tick, with
                // Aura held off attacking so this USE never shares a group with an ATTACK.
                if (didRelease) {
                    suppressAuraAttackTicks = 1;
                    sendUse();
                }
                finish();
                return;
            }
            default -> { /* IDLE / AXE_OUT fall through */ }
        }

        boolean wantBreak = target != null
                && !mc.player.isUsingItem()
                && target.isBlocking()
                && findAxeInHotbar() != -1;

        if (phase == Phase.AXE_OUT) {
            if (wantBreak) return;          // keep the axe out while they're still blocking
            beginSwapBack();                // done — put the sword back
            return;
        }

        // IDLE
        if (!wantBreak) return;

        int axeSlot = findAxeInHotbar();
        previousSlot = mc.player.getInventory().getSelectedSlot();

        if (Aura.enabled && Aura.watchdogBlocking) {
            // Block is up -> the server thinks we're right-clicking. Drop it on ITS OWN tick first.
            sendRelease();
            suppressAuraBlock = true;
            didRelease = true;
            pendingAxeSlot = axeSlot;
            pendingTarget = target;
            phase = Phase.RELEASED;
        } else {
            // Not blocking -> nothing conflicts; swap and hit right now.
            switchSlot(axeSlot);
            attackBurst(target);
            shield = true;
            phase = Phase.AXE_OUT;
        }
    }

    private void beginSwapBack() {
        if (previousSlot != -1) switchSlot(previousSlot);   // not blocking -> clean swap
        if (didRelease) {
            phase = Phase.SWAPPED_BACK;                       // re-raise next tick, alone
        } else {
            finish();
        }
    }

    private void finish() {
        suppressAuraBlock = false;
        didRelease = false;
        shield = false;
        previousSlot = -1;
        pendingAxeSlot = -1;
        pendingTarget = null;
        phase = Phase.IDLE;
    }

    private void attackBurst(LivingEntity target) {
        if (Aura.enabled && Aura.currentTarget == target && mc.gameMode != null) {
            // Aura aims silently, so hit the locked target directly instead of crosshair clicks.
            for (int i = 0; i < 3; i++) {
                mc.gameMode.attack(mc.player, target);
                mc.player.swing(InteractionHand.MAIN_HAND);
            }
        } else {
            for (int i = 0; i < 3; i++) {
                ((IKeyMappingExt) mc.options.keyAttack).truppware$click();
            }
        }
    }

    /** Drop the sword block server-side, directly — the client's use key is left untouched so
     *  vanilla can't emit its own competing release. */
    private void sendRelease() {
        if (mc.player == null || mc.player.connection == null) return;
        mc.player.connection.send(new ServerboundPlayerActionPacket(
                ServerboundPlayerActionPacket.Action.RELEASE_USE_ITEM, BlockPos.ZERO, Direction.DOWN));
    }

    /** Re-raise the sword block server-side, directly, with the silent rotation. */
    private void sendUse() {
        if (mc.player == null || mc.player.connection == null) return;
        mc.player.connection.send(new ServerboundUseItemPacket(
                InteractionHand.MAIN_HAND, 0, RotationUtil.serverYaw, RotationUtil.serverPitch));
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
        if (mc.player == null || slot < 0 || slot > 8) return;
        mc.player.getInventory().setSelectedSlot(slot);
        // Flush the slot change as its own packet NOW, so it leads the group rather than being
        // bundled into whatever attack happens to flush it later.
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
        if (previousSlot != -1) switchSlot(previousSlot);
        suppressAuraAttackTicks = 0;
        finish();
    }
}
