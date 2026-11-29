package trupp.ware.truppware.module.COMBAT;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.component.PiercingWeapon;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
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
import trupp.ware.util.PacketOrder;

import java.util.List;

/**
 * SpearFly — hold right click with a spear in your hotbar and it lunges, again and again.
 *
 * <p>The lunge is the Lunge enchantment's push, given by the server when it accepts a stab. It only
 * accepts one on a charged spear — and that's where the trick is. The server judges "charged" by your
 * attack speed, but it only refreshes attack speed (and resets the charge for a new item) at the end
 * of each tick, after your packets. Switch to the spear from an item with no attack-speed penalty —
 * an empty hand, a block, food — and stab in that same tick, and the server measures the charge by
 * that item: a 5-tick charge, which its own 5-tick head start makes always full. The spear's real
 * cooldown never comes into it.</p>
 *
 * <p>Legit: onto the spear and stab, back the next tick, and again — every packet where a vanilla
 * client would put it, every slot change leading its tick. A lunge every 2 ticks, 10 a second.</p>
 *
 * <p>Blatant: onto the spear, stab, swing and back, all inside one tick, every Interval ticks. The
 * server never ends a tick holding the spear, so the fast item's charge never goes anywhere: up to a
 * lunge every tick. Grim's experimental PacketOrderE (a slot change behind an attack) can see it.</p>
 *
 * <p>Every stab goes out with its swing right behind it, as vanilla's does (Grim PacketOrderB). No
 * item without the penalty in the hotbar: it holds the spear and stabs Early ticks before its charge
 * fills instead — the slow way. Each lunge costs a point of durability and 4 exhaustion per Lunge
 * level, and the server gives none at 6 food or less (unless you can fly), in water, gliding or
 * riding — then it doesn't stab at all.</p>
 */
public class SpearFly extends Module {

    public static SpearFly instance;

    private final Minecraft mc = Minecraft.getInstance();

    public ModeSetting mode = new ModeSetting("Mode", List.of("Legit", "Blatant"));
    /** Blatant: ticks between lunges. 1 = every tick. */
    public NumberSetting interval = new NumberSetting("Interval", 1, 10, 1, 1);
    /**
     * Only with nothing to swap from: stab this many ticks before the spear itself is charged. The
     * server accepts up to 5; 4 leaves a tick of margin.
     */
    public NumberSetting early = new NumberSetting("Early", 0, 5, 4, 1);

    /** The slot you were holding when right click went down — handed back when it lets go. */
    private int returnTo = -1;
    private int lastStabTick = Integer.MIN_VALUE;
    /** We've taken the use key off vanilla, so right click doesn't start a spear charge. */
    private boolean tookUse = false;
    /** When the last stab went out. Read by Velocity on the network thread. */
    private volatile long lastStab = 0;

    public SpearFly() {
        super("SpearFly", Category.COMBAT, "Hold right click with a spear in your hotbar to lunge over and over", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(mode, interval, early);
        instance = this;
    }

    /**
     * Velocity: a lunge's push comes back as an ordinary motion packet, which every knockback mode
     * would eat. Shortly after a stab, Velocity stands aside.
     */
    public static boolean lunging() {
        SpearFly s = instance;
        return s != null && s.toggled && System.currentTimeMillis() - s.lastStab < 1500;
    }

    @Override
    public void onEvent(Event e, Timing time) {
        // PRE runs before vanilla handles this tick's clicks, so the use key can be taken here, and a
        // slot change sent here leads the tick.
        if (!(e instanceof EventTick) || time != Timing.PRE) return;
        LocalPlayer p = mc.player;
        if (p == null || mc.gameMode == null || p.connection == null) return;

        boolean want = mc.screen == null && mc.mouseHandler.isRightPressed() && !p.isSpectator();
        int spear = want ? spearSlot(p) : -1;
        if (spear == -1) {
            stop(p);
            return;
        }
        if (returnTo < 0) returnTo = p.getInventory().getSelectedSlot();

        // Let go of anything in use — and if that took a release packet, nothing else this tick
        // (a release and an attack in one tick is Grim PacketOrderI).
        if (takeUseKey(p)) return;
        if (!canLunge(p)) return;   // the server would take the stab and give no lunge: save the spear

        int base = baseSlot(p, spear);
        if (base < 0) {
            slowWay(p, spear);
        } else if (mode.getCurrentMode().equals("Blatant")) {
            blatant(p, spear, base);
        } else {
            legit(p, spear, base);
        }
    }

    /** On the spear and stab; back to the fast item next tick; repeat. One slot change a tick, each first. */
    private void legit(LocalPlayer p, int spear, int base) {
        int held = p.getInventory().getSelectedSlot();
        if (!PacketOrder.canChangeSlot()) return;
        if (held != base) {
            // Stabbed last tick (or not on the fast item yet): back onto it, on a tick of its own.
            select(p, base);
            return;
        }
        // The server ended last tick on the fast item: this stab is judged by its charge.
        select(p, spear);
        stab(p);
    }

    /** On the spear, stab, swing, back — inside one tick. The server never ends a tick on the spear. */
    private void blatant(LocalPlayer p, int spear, int base) {
        int held = p.getInventory().getSelectedSlot();
        if (held != base) {
            // Holding the spear (or something slow): a tick on the fast item first, so it's the one
            // the server's charge is measured by.
            if (PacketOrder.canChangeSlot()) select(p, base);
            return;
        }
        if (p.tickCount - lastStabTick < (int) interval.getNum()) return;
        if (!PacketOrder.canChangeSlot()) return;
        select(p, spear);
        stab(p);
        select(p, base);
        lastStabTick = p.tickCount;
    }

    /** Nothing fast to swap from: hold the spear, stab just as its own charge allows. */
    private void slowWay(LocalPlayer p, int spear) {
        if (p.getInventory().getSelectedSlot() != spear) {
            if (PacketOrder.canChangeSlot()) select(p, spear);
            return;
        }
        if (p.cannotAttackWithItem(p.getMainHandItem(), (int) early.getNum())) return;
        stab(p);
    }

    /** The stab, with its swing right behind it — the order vanilla sends them in, and Grim checks. */
    private void stab(LocalPlayer p) {
        PiercingWeapon pw = p.getMainHandItem().get(DataComponents.PIERCING_WEAPON);
        if (pw == null || p.isHandsBusy()) return;
        mc.gameMode.piercingAttack(pw);
        p.swing(InteractionHand.MAIN_HAND);
        lastStab = System.currentTimeMillis();
    }

    private void select(LocalPlayer p, int slot) {
        p.getInventory().setSelectedSlot(slot);
        ((IMultiPlayerGameModeExt) mc.gameMode).truppware$ensureCarriedItem();
    }

    /**
     * The hotbar slot to stand on between stabs: one whose item carries no attack-speed penalty.
     * Yours first if it qualifies, then an empty slot, then any such item. -1 if there's none.
     */
    private int baseSlot(LocalPlayer p, int spear) {
        if (returnTo >= 0 && returnTo != spear && fast(p, p.getInventory().getItem(returnTo))) return returnTo;
        int held = p.getInventory().getSelectedSlot();
        if (held != spear && fast(p, p.getInventory().getItem(held))) return held;
        for (int i = 0; i < 9; i++) {
            if (i != spear && p.getInventory().getItem(i).isEmpty()) return i;
        }
        for (int i = 0; i < 9; i++) {
            if (i != spear && fast(p, p.getInventory().getItem(i))) return i;
        }
        return -1;
    }

    /** Attack speed in the main hand at least your base 4 — a charge of 5 ticks or less. */
    private static boolean fast(LocalPlayer p, ItemStack s) {
        if (s.isEmpty()) return true;
        if (s.has(DataComponents.PIERCING_WEAPON)) return false;
        double base = p.getAttributeBaseValue(Attributes.ATTACK_SPEED);
        double speed = s.getOrDefault(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY)
                .compute(Attributes.ATTACK_SPEED, base, EquipmentSlot.MAINHAND);
        return speed >= 4.0 - 1e-6;
    }

    /** What the server needs to give a lunge at all. */
    private static boolean canLunge(LocalPlayer p) {
        return !p.isPassenger() && !p.isFallFlying() && !p.isInWater()
                && (p.getFoodData().getFoodLevel() > 6 || p.getAbilities().mayfly);
    }

    /**
     * Right click belongs to the lunges: no spear charge, and anything already in use is let go.
     * Returns true if letting go sent a release this tick.
     */
    private boolean takeUseKey(LocalPlayer p) {
        KeyMapping use = mc.options.keyUse;
        while (use.consumeClick()) { }
        ((IKeyMappingExt) use).truppware$setPressed(false);
        tookUse = true;
        if (!p.isUsingItem()) return false;
        mc.gameMode.releaseUsingItem(p);
        return true;
    }

    private void stop(LocalPlayer p) {
        if (tookUse) {
            tookUse = false;
            // Hand the key back as it really is, so a right click still held works on whatever's next.
            ((IKeyMappingExt) mc.options.keyUse).truppware$setPressed(mc.screen == null && mc.mouseHandler.isRightPressed());
        }
        // Back to what you were holding — leading its tick like any slot change; else next tick.
        if (returnTo >= 0 && PacketOrder.canChangeSlot()) {
            if (p.getInventory().getSelectedSlot() != returnTo) select(p, returnTo);
            returnTo = -1;
        }
    }

    /** The hotbar spear with the most Lunge. -1 if none. */
    private int spearSlot(LocalPlayer p) {
        int best = -1;
        int bestLunge = -1;
        for (int i = 0; i < 9; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (s.isEmpty() || !s.has(DataComponents.PIERCING_WEAPON)) continue;
            int lunge = lungeLevel(s);
            if (lunge > bestLunge) { bestLunge = lunge; best = i; }
        }
        return best;
    }

    private static int lungeLevel(ItemStack s) {
        for (Object2IntMap.Entry<Holder<Enchantment>> en : s.getEnchantments().entrySet()) {
            if (en.getKey().is(Enchantments.LUNGE)) return en.getIntValue();
        }
        return 0;
    }

    @Override
    public void OnDisable() {
        if (mc.player != null) {
            stop(mc.player);
            // Turned off: there's no next tick to wait for — put the slot back now.
            if (returnTo >= 0) mc.player.getInventory().setSelectedSlot(returnTo);
        }
        returnTo = -1;
        lastStabTick = Integer.MIN_VALUE;
        lastStab = 0;
    }
}
