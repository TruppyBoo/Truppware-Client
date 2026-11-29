package trupp.ware.util;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.inventory.ClickType;

import java.util.Random;

/**
 * Shared inventory clicking for AutoArmour and InventoryManager.
 *
 * <p>One pacing clock for both, so they never click over each other — a burst of two modules'
 * clicks in the same instant is what no player does, and two half-finished moves can tangle the
 * cursor. Each action waits a random gap between the module's MinDelay and MaxDelay.</p>
 */
public final class InvUtil {

    private InvUtil() {}

    private static final Minecraft mc = Minecraft.getInstance();
    private static final Random random = new Random();
    private static long nextAt = 0L;

    /** Inventory index (hotbar 0-8, main 9-35) → slot number in the player's inventory screen. */
    public static int menuSlot(int inv) {
        return inv < 9 ? inv + 36 : inv;
    }

    /** The inventory screen's slot for an armour piece. */
    public static int armorMenuSlot(EquipmentSlot s) {
        return switch (s) {
            case HEAD -> 5;
            case CHEST -> 6;
            case LEGS -> 7;
            case FEET -> 8;
            default -> -1;
        };
    }

    /**
     * Free to click in our own inventory right now? Never with a chest or other container open (the
     * server would ignore it), with something on the cursor, while eating/blocking, or in creative.
     * {@code openInvOnly}: only with the inventory screen open, like a player. {@code stillOnly}:
     * only while not pressing a movement key.
     */
    public static boolean canClick(boolean openInvOnly, boolean stillOnly) {
        LocalPlayer p = mc.player;
        if (p == null || mc.gameMode == null || p.isCreative() || p.isSpectator()) return false;
        if (p.containerMenu != p.inventoryMenu) return false;
        if (openInvOnly) {
            if (!(mc.screen instanceof InventoryScreen)) return false;
        } else if (mc.screen != null && !(mc.screen instanceof InventoryScreen)) {
            return false;
        }
        if (p.isUsingItem() || !p.inventoryMenu.getCarried().isEmpty()) return false;
        if (stillOnly && moving()) return false;
        return System.currentTimeMillis() >= nextAt;
    }

    /** Start the wait before the next click, anywhere between {@code minMs} and {@code maxMs}. */
    public static void clicked(double minMs, double maxMs) {
        double span = Math.max(0, maxMs - minMs);
        nextAt = System.currentTimeMillis() + (long) (minMs + random.nextDouble() * span);
    }

    public static void click(int menuSlot, int button, ClickType type) {
        LocalPlayer p = mc.player;
        if (p == null || mc.gameMode == null) return;
        mc.gameMode.handleInventoryMouseClick(p.inventoryMenu.containerId, menuSlot, button, type, p);
    }

    private static boolean moving() {
        return mc.options.keyUp.isDown() || mc.options.keyDown.isDown() || mc.options.keyLeft.isDown()
                || mc.options.keyRight.isDown() || mc.options.keyJump.isDown();
    }
}
