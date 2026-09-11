package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.Minecraft;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.interfaces.IKeyMappingExt;
import trupp.ware.interfaces.IMultiPlayerGameModeExt;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.TimerUtil;

import java.util.List;

public class AutoAnchor extends Module {

    private final Minecraft mc = Minecraft.getInstance();
    private final TimerUtil timer = new TimerUtil();

    // Normal = one full charge+explode sequence per right-click TAP, stepped across ticks.
    // Spam   = keeps cycling automatically for as long as right click is HELD (no re-tapping).
    public ModeSetting mode = new ModeSetting("Mode", List.of("Normal", "Spam"));
    public NumberSetting delay = new NumberSetting("Delay", 0, 200, 15, 5);

    private enum State { IDLE, CHARGE, EXPLODE, RESTORE }
    private State state = State.IDLE;

    /**
     * Spam runs one step per tick, deliberately alternating "change slot" and "use" so a
     * HELD_ITEM_CHANGE never lands in the same tick as a right-click. That pairing is exactly what
     * Grim's PacketOrderE looks for (slot change while rightClicking), so packing a whole cycle into
     * one tick cannot be made safe — it has to be spread out.
     */
    private enum SpamStep { SWAP_GLOW, USE_GLOW, SWAP_BOOM, USE_BOOM, RESTORE }
    private SpamStep spamStep = SpamStep.SWAP_GLOW;
    private boolean wasRightPressed = false;
    private int previousSlot = -1;
    private int explodeSlot = -1;
    private int anchorSlot = -1;
    private int glowstoneSlot = -1;

    public AutoAnchor() {
        super("AutoAnchor", Category.COMBAT, "Place charge and explode anchor sequence", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(mode, delay);
    }

    private boolean isSpam() {
        return mode.getCurrentMode().equals("Spam");
    }

    @Override
    public void onEvent(Event event, Timing time) {
        if (!(event instanceof EventTick)) return;
        if(time == Timing.POST) return;
        if (mc.player == null || mc.level == null) return;

        IKeyMappingExt use = (IKeyMappingExt) mc.options.keyUse;
        boolean rightPressed = mc.mouseHandler.isRightPressed();
        boolean risingEdge   = rightPressed && !wasRightPressed;
        wasRightPressed = rightPressed;

        // Spam is a completely separate path — the tick-stepped state machine below is Normal-only and
        // is never entered in Spam mode, so the two can't interfere with each other.
        if (isSpam()) {
            handleSpam(rightPressed);
            return;
        }

        // Trigger on right click while holding anchor
        if (risingEdge && state == State.IDLE) {
            ItemStack mainHand = mc.player.getMainHandItem();
            if (!mainHand.isEmpty() && mainHand.getItem() == Items.RESPAWN_ANCHOR) {
                previousSlot  = mc.player.getInventory().getSelectedSlot();
                anchorSlot    = previousSlot;
                glowstoneSlot = findInHotbar(Items.GLOWSTONE);
                explodeSlot   = findExplodeItem();
                state = State.CHARGE;
                timer.reset();
                return;
            }
        }

        if (state == State.IDLE) return;
        if (!timer.hasElapsed((long) delay.getNum())) return;

        switch (state) {
            case CHARGE -> {
                if (glowstoneSlot != -1) {
                    // Switch + use on same tick
                    switchSlot(glowstoneSlot);
                    simulateUse(use);
                }
                timer.reset();
                state = State.EXPLODE;
            }
            case EXPLODE -> {
                // Switch to explode item + use on same tick
                if (explodeSlot != -1) {
                    switchSlot(explodeSlot);
                } else {
                    // No safe item — use anchor (might place but at least detonates)
                    switchSlot(anchorSlot);
                }
                simulateUse(use);
                timer.reset();
                state = State.RESTORE;
            }
            case RESTORE -> {
                restoreSlot();
                state = State.IDLE;
            }
        }
    }

    /**
     * Spam mode: while right click is HELD and an anchor is in hand, run whole charge+explode
     * sequences back-to-back inside this single tick ({@link #repeat} of them), then put the original
     * slot back. Unlike Normal mode there's no per-tick state machine and no rising-edge gate — hold
     * the button and it keeps going.
     */
    private void handleSpam(boolean rightPressed) {
        if (!rightPressed) {
            // Released: never leave the player holding glowstone/the explode item.
            if (previousSlot != -1) {
                switchSlotNow(previousSlot);
                previousSlot = -1;
            }
            spamStep = SpamStep.SWAP_GLOW;
            return;
        }

        // Only START a cycle while the anchor is in hand and we're aimed at one. Mid-cycle we're
        // deliberately holding other items, so these are checked at the start step only.
        if (spamStep == SpamStep.SWAP_GLOW) {
            ItemStack mainHand = mc.player.getMainHandItem();
            if (mainHand.isEmpty() || mainHand.getItem() != Items.RESPAWN_ANCHOR) return;
            if (!aimedAtAnchor()) return;
            if (!timer.hasElapsed((long) delay.getNum())) return;

            // Resolve slots fresh each cycle — the inventory can change between cycles.
            previousSlot  = mc.player.getInventory().getSelectedSlot();
            anchorSlot    = previousSlot;
            glowstoneSlot = findInHotbar(Items.GLOWSTONE);
            explodeSlot   = findExplodeItem();
        }

        switch (spamStep) {
            case SWAP_GLOW -> {
                holdVanillaUse();
                if (glowstoneSlot != -1) switchSlotNow(glowstoneSlot);
                spamStep = SpamStep.USE_GLOW;
            }
            case USE_GLOW -> {                       // use only — no slot packet this tick
                if (glowstoneSlot != -1) useNow();
                spamStep = SpamStep.SWAP_BOOM;
            }
            case SWAP_BOOM -> {
                holdVanillaUse();
                switchSlotNow(explodeSlot != -1 ? explodeSlot : anchorSlot);
                spamStep = SpamStep.USE_BOOM;
            }
            case USE_BOOM -> {                       // use only — no slot packet this tick
                useNow();
                spamStep = SpamStep.RESTORE;
            }
            case RESTORE -> {
                holdVanillaUse();
                if (previousSlot != -1) {
                    switchSlotNow(previousSlot);
                    previousSlot = -1;
                }
                spamStep = SpamStep.SWAP_GLOW;
                timer.reset();                       // Delay paces the gap between cycles
            }
        }
    }

    /**
     * Stop vanilla firing its own right-click this tick. Our EventTick runs at the HEAD of
     * Minecraft.tick(), before handleKeybinds(), so clearing the key here means no USE_ITEM_ON goes
     * out this tick — which is what keeps our HELD_ITEM_CHANGE alone and clear of PacketOrderE even
     * though the player is physically holding the button down.
     */
    private void holdVanillaUse() {
        ((IKeyMappingExt) mc.options.keyUse).truppware$setPressed(false);
    }

    /** True when the crosshair is on a respawn anchor block. */
    private boolean aimedAtAnchor() {
        if (mc.level == null) return false;
        return mc.hitResult instanceof BlockHitResult bhr
                && mc.level.getBlockState(bhr.getBlockPos()).is(Blocks.RESPAWN_ANCHOR);
    }

    /**
     * Immediate slot change for Spam. Normal mode's {@link #switchSlot} queues a hotbar KEYBIND click,
     * which vanilla doesn't consume until its own input phase — long after this burst has finished and
     * restored the slot. That deferral is what made the burst collapse into "glowstone only": every
     * queued use ended up resolving against whichever slot won the race. This applies the swap right
     * now and pushes the slot packet immediately, so each use below runs with the intended item.
     */
    private void switchSlotNow(int slot) {
        if (mc.player == null || slot < 0 || slot > 8) return;
        if (mc.player.getInventory().getSelectedSlot() == slot) return;
        mc.player.getInventory().setSelectedSlot(slot);
        if (mc.gameMode instanceof IMultiPlayerGameModeExt ext) ext.truppware$ensureCarriedItem();
    }

    /**
     * Synchronous right-click on the anchor block we're aimed at — the direct call vanilla's
     * startUseItem() ends up making, minus the deferred keybind queue. Returns false (and does nothing)
     * unless we're actually looking at a respawn anchor, which both keeps the burst correct and stops
     * it spamming interactions with whatever else is under the crosshair.
     */
    private boolean useNow() {
        if (mc.gameMode == null || mc.player == null || mc.level == null) return false;
        if (!aimedAtAnchor()) return false;
        BlockHitResult bhr = (BlockHitResult) mc.hitResult;
        mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, bhr);
        mc.player.swing(InteractionHand.MAIN_HAND);
        return true;
    }

    private int findExplodeItem() {
        // First pass — sword/pickaxe/totem (instant detonate, no risk of placing)
        for (int i = 0; i < 9; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (stack.isEmpty()) continue;
            net.minecraft.world.item.Item it = stack.getItem();
            if (it == Items.NETHERITE_SWORD || it == Items.DIAMOND_SWORD ||
                    it == Items.IRON_SWORD || it == Items.GOLDEN_SWORD ||
                    it == Items.STONE_SWORD || it == Items.WOODEN_SWORD ||
                    it == Items.NETHERITE_PICKAXE || it == Items.DIAMOND_PICKAXE ||
                    it == Items.NETHERITE_AXE || it == Items.DIAMOND_AXE ||
                    it == Items.TOTEM_OF_UNDYING) {
                return i;
            }
        }
        // Second pass — anything non-block that isn't anchor/glowstone
        for (int i = 0; i < 9; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (stack.isEmpty()) continue;
            net.minecraft.world.item.Item it = stack.getItem();
            if (it == Items.RESPAWN_ANCHOR || it == Items.GLOWSTONE) continue;
            if (!(it instanceof net.minecraft.world.item.BlockItem)) {
                return i;
            }
        }
        return -1;
    }

    private void simulateUse(IKeyMappingExt use) {
        use.truppware$setPressed(true);
        use.truppware$click();
        use.truppware$setPressed(false);
    }

    private void switchSlot(int slot) {
        if (mc.player == null || slot < 0 || slot > 8) return;
        // The old reflection targeted a field named "selected"; in 1.21 it's "selectedSlot", so it threw
        // (and printed a stack trace) on EVERY call — which left the slot un-switched until the deferred
        // keybind click ran, breaking the intended "switch + use on the same tick". setSelectedSlot is
        // the working equivalent and applies immediately. (Same fix as AutoMace/ShieldBreaker.)
        mc.player.getInventory().setSelectedSlot(slot);
        // Hotbar key click still sends ServerboundSetCarriedItemPacket so the server knows.
        ((IKeyMappingExt) mc.options.keyHotbarSlots[slot]).truppware$click();
    }

    private void restoreSlot() {
        if (previousSlot != -1) {
            switchSlot(previousSlot);
            previousSlot = -1;
        }
    }

    private int findInHotbar(net.minecraft.world.item.Item item) {
        for (int i = 0; i < 9; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (!stack.isEmpty() && stack.getItem() == item) return i;
        }
        return -1;
    }

    @Override
    public void OnDisable() {
        restoreSlot();
        state = State.IDLE;
        spamStep = SpamStep.SWAP_GLOW;
        wasRightPressed = false;
        timer.reset();
        explodeSlot = -1;
        anchorSlot = -1;
        glowstoneSlot = -1;
    }
}