package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.AttackRange;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventAttack;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.interfaces.IKeyMappingExt;
import trupp.ware.interfaces.IMultiPlayerGameModeExt;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.util.GhostPlayer;

import java.util.List;

/**
 * SpearReach — hit with your sword from a spear's distance.
 *
 * <p>How the server measures it, which decides the direction of the swap: a spear's reach isn't one of
 * its stats, it's a property of the spear item ({@code attack_range}), and the server reads it straight
 * off whatever is in your hand the moment the hit arrives. Damage and attack speed ARE stats — and
 * those the server only refreshes once a tick, after the packets. So holding the spear and swapping to
 * the sword for the hit would carry nothing: the server would see a sword in hand and use a sword's
 * reach. The other way round carries everything:</p>
 *
 * <p>Hold your sword. When you hit something past a sword's reach, for that one hit it swaps to the
 * spear, sends the hit, and swaps straight back — all inside one tick. The server checks the hit's
 * range against the spear in your hand, and works out the damage from your sword's stats, which it
 * never got round to swapping out. Spear reach, sword damage, and your cooldown untouched (the item
 * the server saw at the end of the tick never changed).</p>
 *
 * <p>Hits from anything trigger it — Aura (give it a range up to the spear's), or your own clicks:
 * ClickReach lets a click that would miss with the sword find a player out to spear reach along your
 * aim. Swapping back in the same tick is what an anticheat checking packet order can spot; Return
 * NextTick waits a tick instead (Grim-friendlier, but the server then sees the spear for a tick, which
 * resets your cooldown).</p>
 */
public class SpearReach extends Module {

    public static SpearReach instance;

    private final Minecraft mc = Minecraft.getInstance();

    /** OutOfReach: only for hits a sword can't make. Always: every hit. */
    public ModeSetting mode = new ModeSetting("Mode", List.of("OutOfReach", "Always"));
    public ModeSetting returnMode = new ModeSetting("Return", List.of("SameTick", "NextTick"));
    /** A click that misses with the sword reaches for a player out to spear range. */
    public BooleanSetting clickReach = new BooleanSetting("ClickReach", true);

    /** The slot to go back to after the hit, or -1. */
    private int returnTo = -1;

    public SpearReach() {
        super("SpearReach", Category.COMBAT, "Swaps to your spear for the hit so your sword reaches as far as a spear", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(mode, returnMode, clickReach);
        instance = this;
    }

    @Override
    public void onEvent(Event e, Timing time) {
        LocalPlayer p = mc.player;
        if (p == null || mc.gameMode == null) return;

        if (e instanceof EventAttack attack) {
            beforeHit(p, attack.getEntity());
            return;
        }
        if (!(e instanceof EventTick) || time != Timing.PRE) return;

        // NextTick: the hit went out last tick on the spear — back to the sword now.
        if (returnTo >= 0) {
            p.getInventory().setSelectedSlot(returnTo);
            returnTo = -1;
        }

        // ClickReach. EventTick PRE runs before vanilla handles this tick's clicks, so a click that's
        // about to whiff can be taken over here.
        if (clickReach.isEnabled() && mc.screen == null && !(mc.hitResult instanceof EntityHitResult)
                && !p.isUsingItem() && mc.options.keyAttack.consumeClick()) {
            int spear = bestSpear(p);
            if (spear != -1 && !isSpear(p.getMainHandItem())) {
                AttackRange range = p.getInventory().getItem(spear).get(DataComponents.ATTACK_RANGE);
                HitResult far = range.getClosesetHit(p, 1.0f,
                        en -> en instanceof LivingEntity && en != p && en.isPickable() && !en.isSpectator() && !(en instanceof GhostPlayer));
                if (far instanceof EntityHitResult ehr) {
                    mc.gameMode.attack(p, ehr.getEntity());
                    p.swing(InteractionHand.MAIN_HAND);
                    return;
                }
            }
            // Nothing out there: hand the click back to vanilla, untouched.
            ((IKeyMappingExt) mc.options.keyAttack).truppware$click();
        }
    }

    /** EventAttack, right before the hit packet: swap to the spear if this hit needs its reach. */
    private void beforeHit(LocalPlayer p, Entity target) {
        if (returnTo >= 0 || target == null || isSpear(p.getMainHandItem())) return;
        int spear = bestSpear(p);
        if (spear == -1) return;
        AttackRange range = p.getInventory().getItem(spear).get(DataComponents.ATTACK_RANGE);
        // A spear has a minimum reach too — too close and it can't hit at all.
        if (!range.isInRange(p, target.getBoundingBox(), 0)) return;
        if (mode.getCurrentMode().equals("OutOfReach")
                && AttackRange.defaultFor(p).isInRange(p, target.getBoundingBox(), 0)) return;

        returnTo = p.getInventory().getSelectedSlot();
        p.getInventory().setSelectedSlot(spear);
        // The attack call sends the slot change itself, right after this, ahead of the hit.
    }

    /** MultiPlayerGameModeMixin, right after the hit packet. SameTick: back to the sword before the tick ends. */
    public static void afterAttack() {
        SpearReach s = instance;
        if (s == null || s.returnTo < 0 || !s.returnMode.getCurrentMode().equals("SameTick")) return;
        LocalPlayer p = s.mc.player;
        if (p == null || s.mc.gameMode == null) { s.returnTo = -1; return; }
        p.getInventory().setSelectedSlot(s.returnTo);
        ((IMultiPlayerGameModeExt) s.mc.gameMode).truppware$ensureCarriedItem();
        s.returnTo = -1;
    }

    private static boolean isSpear(ItemStack s) {
        return !s.isEmpty() && s.has(DataComponents.ATTACK_RANGE);
    }

    /** The hotbar item with the longest attack range — any spear, or anything else carrying one. */
    private int bestSpear(LocalPlayer p) {
        int best = -1;
        float far = 0;
        for (int i = 0; i < 9; i++) {
            ItemStack s = p.getInventory().getItem(i);
            AttackRange r = s.isEmpty() ? null : s.get(DataComponents.ATTACK_RANGE);
            if (r != null && r.maxRange() > far) { far = r.maxRange(); best = i; }
        }
        return best;
    }

    @Override
    public void OnDisable() {
        if (returnTo >= 0 && mc.player != null) mc.player.getInventory().setSelectedSlot(returnTo);
        returnTo = -1;
    }
}
