package trupp.ware.truppware.module.player;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.interfaces.IKeyMappingExt;
import trupp.ware.interfaces.IMultiPlayerGameModeExt;
import trupp.ware.truppware.module.COMBAT.Aura;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.InvUtil;
import trupp.ware.util.PacketOrder;

import java.util.List;

/**
 * AutoSoup — drink soup when you're low, and keep the hotbar stocked from your inventory.
 *
 * <p>Instant: soup servers (KitPvP and the like), where a right click downs the whole bowl and heals
 * you on the spot. One right click per soup, then straight on to the next until you're above Health,
 * then back to what you were holding. Eat: ordinary Minecraft, where soup is food — eaten over 1.6
 * seconds, only when you're hungry, and it heals through hunger like any food.</p>
 *
 * <p>Packet order, the way Grim wants it: a slot change goes out at the very start of a tick, the
 * right click on the tick after, and Aura doesn't swing on that tick (a use and an attack together is
 * PacketOrderI). So a soup takes two ticks — ten a second.</p>
 *
 * <p>Refill: when the hotbar is short of soup, soup from the main inventory is swapped into empty
 * hotbar slots, one click at a time on the same pacing as InventoryManager and AutoArmour. Silent does
 * it without opening the inventory; OpenInv only while you have it open. DropBowls throws the empties
 * out of the hotbar to make room. Suspicious stew is left alone (its effects are a gamble).</p>
 */
public class AutoSoup extends Module {

    public static AutoSoup instance;

    /** Aura skips its swing on this tick: our right click is in it. */
    public static int noAttackTick = -1;

    private final Minecraft mc = Minecraft.getInstance();

    public ModeSetting mode = new ModeSetting("Mode", List.of("Instant", "Eat"));
    /** Soup at or below this many hearts. */
    public NumberSetting health = new NumberSetting("Health", 1, 10, 6.5, 0.5);
    /** Milliseconds between soups. */
    public NumberSetting delay = new NumberSetting("Delay", 0, 500, 50, 10);
    public ModeSetting refill = new ModeSetting("Refill", List.of("Silent", "OpenInv", "Off"));
    /** Refill tops the hotbar up to this many soups. */
    public NumberSetting hotbarSoups = new NumberSetting("HotbarSoups", 1, 9, 7, 1);
    /** Milliseconds between inventory clicks (a random gap up to half as long again). */
    public NumberSetting refillDelay = new NumberSetting("RefillDelay", 0, 500, 80, 10);
    public BooleanSetting dropBowls = new BooleanSetting("DropBowls", true);

    /** The slot to go back to once we're done, or -1. */
    private int returnTo = -1;
    /** The slot change went out last tick; the right click goes this tick. */
    private boolean useNext = false;
    /** Eat mode: holding right click on a soup. */
    private boolean eating = false;
    private int eatSlot = -1;
    private long eatStarted = 0;
    private long nextSoupAt = 0;
    /**
     * Instant: the slot we just right-clicked, still showing soup until the server's bowl arrives.
     * Skipped until then, so the next soup doesn't wait a round trip on the one already drunk.
     */
    private int spentSlot = -1;
    private long spentUntil = 0;

    public AutoSoup() {
        super("AutoSoup", Category.COMBAT, "Drinks soup when you're low and refills the hotbar", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(mode, health, delay, refill, hotbarSoups, refillDelay, dropBowls);
        instance = this;
    }

    @Override
    public void onEvent(Event e, Timing time) {
        // PRE: ahead of vanilla's clicks and Aura's swing, so a slot change leads its packet group.
        if (!(e instanceof EventTick) || time != Timing.PRE) return;
        LocalPlayer p = mc.player;
        if (p == null || mc.gameMode == null || p.isSpectator()) return;
        long now = System.currentTimeMillis();

        if (spentSlot >= 0 && (now > spentUntil || !isSoup(p.getInventory().getItem(spentSlot)))) spentSlot = -1;

        if (eating) {
            tickEating(p, now);
            return;
        }
        if (useNext) {
            use(p, now);
            return;
        }

        boolean want = wantSoup(p, now);
        if (want) {
            int slot = hotbarSoup(p);
            if (slot >= 0) {
                int held = p.getInventory().getSelectedSlot();
                if (slot == held) {
                    use(p, now);
                } else if (PacketOrder.canChangeSlot()) {
                    if (returnTo < 0) returnTo = held;
                    select(p, slot);
                    useNext = true;   // the click goes next tick, on its own
                }
                return;
            }
        }

        // Healthy again, or out of soup altogether: back to whatever we were holding. Still low with
        // soup in the inventory: refill first, rather than a round trip to the sword and back.
        boolean refillFirst = want && refill.getCurrentMode().equals("Silent") && inventorySoup(p);
        if (returnTo >= 0 && !refillFirst) {
            if (!PacketOrder.canChangeSlot()) return;
            select(p, returnTo);
            returnTo = -1;
            return;
        }
        tidy(p);
    }

    /** Low enough, and free to do something about it. */
    private boolean wantSoup(LocalPlayer p, long now) {
        if (mc.screen != null || now < nextSoupAt || p.isDeadOrDying()) return false;
        if (p.getHealth() > health.getNum() * 2) return false;
        if (mode.getCurrentMode().equals("Eat") && !p.getFoodData().needsFood()) return false;
        // Mid-way through eating or drinking something else with the main hand: let it finish.
        return !(p.isUsingItem() && p.getUsedItemHand() == InteractionHand.MAIN_HAND && !isSoup(p.getUseItem()));
    }

    /** The right click on the soup in hand. */
    private void use(LocalPlayer p, long now) {
        useNext = false;
        if (!isSoup(p.getMainHandItem()) || mc.screen != null) return;   // it moved; decide again next tick
        int tc = p.tickCount;
        // A hit already went out since the last movement packet: a use beside it is PacketOrderI. Next tick.
        if (PacketOrder.lastAttackTick == tc || Aura.lastAttackTick == tc) {
            useNext = true;
            return;
        }
        noAttackTick = tc;

        if (mode.getCurrentMode().equals("Eat")) {
            if (!p.canEat(false)) return;
            // Hold right click and let vanilla eat it — its own packets, its own timing.
            ((IKeyMappingExt) mc.options.keyUse).truppware$setPressed(true);
            eating = true;
            eatSlot = p.getInventory().getSelectedSlot();
            eatStarted = now;
            return;
        }

        mc.gameMode.useItem(p, InteractionHand.MAIN_HAND);
        // The server drinks it in one go. Our client thinks a 1.6 s eat just started and would slow
        // us down for it; drop that here (no packet — this is only our own idea of it).
        if (p.isUsingItem()) p.stopUsingItem();
        spentSlot = p.getInventory().getSelectedSlot();
        spentUntil = now + 750;
        nextSoupAt = now + (long) delay.getNum();
    }

    /** Eat mode: keep holding until the bowl's empty, the slot changes, or it's plainly not happening. */
    private void tickEating(LocalPlayer p, long now) {
        boolean done = p.getInventory().getSelectedSlot() != eatSlot
                || !isSoup(p.getMainHandItem())
                || now - eatStarted > 3000
                || (!p.isUsingItem() && now - eatStarted > 500);
        if (!done) return;
        releaseUse();
        nextSoupAt = now + (long) delay.getNum();
    }

    private void releaseUse() {
        if (!eating) return;
        eating = false;
        eatSlot = -1;
        // Hand right click back as it really is.
        ((IKeyMappingExt) mc.options.keyUse).truppware$setPressed(mc.screen == null && mc.mouseHandler.isRightPressed());
    }

    /** Throw out an empty bowl, or pull a soup into the hotbar. One click, then wait. */
    private void tidy(LocalPlayer p) {
        String r = refill.getCurrentMode();
        if (r.equals("Off") && !dropBowls.isEnabled()) return;
        if (!InvUtil.canClick(r.equals("OpenInv"), false)) return;
        double gap = refillDelay.getNum();

        if (dropBowls.isEnabled()) {
            for (int i = 0; i < 9; i++) {
                if (p.getInventory().getItem(i).is(Items.BOWL)) {
                    InvUtil.click(InvUtil.menuSlot(i), 1, ClickType.THROW);
                    InvUtil.clicked(gap, gap * 1.5);
                    return;
                }
            }
        }
        if (r.equals("Off")) return;

        int soups = 0;
        int free = -1;
        for (int i = 0; i < 9; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (isSoup(s)) soups++;
            else if (free < 0 && s.isEmpty()) free = i;
        }
        // Without DropBowls, a bowl's slot is as good as empty: the swap puts the bowl where the soup was.
        if (free < 0 && !dropBowls.isEnabled()) {
            for (int i = 0; i < 9 && free < 0; i++) {
                if (p.getInventory().getItem(i).is(Items.BOWL)) free = i;
            }
        }
        if (free < 0 || soups >= (int) hotbarSoups.getNum()) return;

        for (int i = 9; i < 36; i++) {
            if (isSoup(p.getInventory().getItem(i))) {
                InvUtil.click(InvUtil.menuSlot(i), free, ClickType.SWAP);
                InvUtil.clicked(gap, gap * 1.5);
                return;
            }
        }
    }

    /** The soup to drink next: the one in hand if it's soup, else the first in the hotbar. -1 if none. */
    private int hotbarSoup(LocalPlayer p) {
        int held = p.getInventory().getSelectedSlot();
        if (held != spentSlot && isSoup(p.getInventory().getItem(held))) return held;
        for (int i = 0; i < 9; i++) {
            if (i != spentSlot && isSoup(p.getInventory().getItem(i))) return i;
        }
        return -1;
    }

    private static boolean inventorySoup(LocalPlayer p) {
        for (int i = 9; i < 36; i++) {
            if (isSoup(p.getInventory().getItem(i))) return true;
        }
        return false;
    }

    private void select(LocalPlayer p, int slot) {
        p.getInventory().setSelectedSlot(slot);
        ((IMultiPlayerGameModeExt) mc.gameMode).truppware$ensureCarriedItem();
    }

    private static boolean isSoup(ItemStack s) {
        return s.is(Items.MUSHROOM_STEW) || s.is(Items.BEETROOT_SOUP) || s.is(Items.RABBIT_STEW);
    }

    @Override
    public void OnDisable() {
        releaseUse();
        useNext = false;
        spentSlot = -1;
        if (returnTo >= 0 && mc.player != null && mc.gameMode != null) select(mc.player, returnTo);
        returnTo = -1;
    }
}
