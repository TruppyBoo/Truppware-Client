package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventMovementInput;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.modules.MOVEMENT.HighJump;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.DirectionalInput;
import trupp.ware.util.GhostPlayer;
import trupp.ware.util.PacketOrder;
import trupp.ware.util.PearlCatch;
import trupp.ware.util.RotationUtil;

/**
 * Turn it on: throws an ender pearl and a wind charge so the pearl runs into the charge above the
 * nearest player, which teleports you there to drop on them with the mace. Turns itself off after
 * the throws. The aim and timing come from {@link PearlCatch}.
 *
 * <p>Each throw goes out the way a player's does: its own tick, the slot change first in that
 * tick, the aim on the wire for the whole tick (so the use packet and the movement packet carry
 * the same rotation — Grim's BadPacketsJ), snapped to your mouse's step. The slot goes back a tick
 * after the last throw. Aura and ShieldBreaker hold off while it runs. Registered after Aura so
 * its aim is the one that goes out.</p>
 */
public class AutoPearl extends Module {

    public static AutoPearl instance;

    /**
     * Blocks over their head to land, at the least. Under 3, Aura's 3-block reach hits before
     * you've fallen the 1.5 a smash needs.
     */
    public NumberSetting minHeight = new NumberSetting("MinHeight", 1, 30, 3, 0.5);
    /** ...and at the most. It goes as high as it can up to this: a longer drop is a bigger smash. */
    public NumberSetting maxHeight = new NumberSetting("MaxHeight", 1, 40, 15, 0.5);

    /** How far to the side of them you can land, along x and along z: 2.5 is a 5x5 square around them. */
    public NumberSetting radius = new NumberSetting("Radius", 0.5, 5, 2.5, 0.5);

    private final Minecraft mc = Minecraft.getInstance();
    private PearlCatch.Plan plan;
    /** Ticks since the first throw. */
    private int ticks;
    /** The slot you had before, to go back to; -1 until the first throw. */
    private int back = -1;

    public AutoPearl() {
        super("AutoPearl", Category.COMBAT, "Pearl-catches a wind charge above the nearest player", -1);
        addSettings(minHeight, maxHeight, radius);
        instance = this;
    }

    /** Aura and ShieldBreaker: leave the slot, the aim and attacking alone. */
    public static boolean busy() {
        return instance != null && instance.toggled;
    }

    @Override
    public void onEvent(Event e, Timing time) {
        LocalPlayer p = mc.player;
        if (p == null || mc.gameMode == null || mc.level == null) return;
        // Stand still between the throws: the second is planned from where you threw the first.
        if (e instanceof EventMovementInput mi) {
            if (plan != null) {
                mi.setDirectionalInput(DirectionalInput.NONE);
                mi.setJump(false);
            }
            return;
        }
        if (!(e instanceof EventTick) || time != Timing.PRE) return;
        if (plan == null) {
            start(p);
            return;
        }
        ticks++;
        if (ticks == plan.gap()) {
            // Our own throw a tick ago was in last tick's group, so this slot change leads its own.
            if (!PacketOrder.canChangeSlot()) { fail(p, "something else went out this tick, second throw skipped"); return; }
            if (plan.windFirst()) throwPearl(p); else throwWind(p);
        } else if (ticks > plan.gap()) {
            p.getInventory().setSelectedSlot(back);
            done();
        }
    }

    private void start(LocalPlayer p) {
        // The slot change has to lead this tick's group; if something's already in it, next tick.
        if (!PacketOrder.canChangeSlot()) return;
        Player target = nearest(p);
        if (target == null) { fail(p, "no player nearby"); return; }
        int pearl = slot(p, Items.ENDER_PEARL), wind = slot(p, Items.WIND_CHARGE);
        if (pearl < 0 || wind < 0) { fail(p, "needs ender pearls and wind charges in your hotbar"); return; }
        if (p.getCooldowns().isOnCooldown(p.getInventory().getItem(pearl))
                || p.getCooldowns().isOnCooldown(p.getInventory().getItem(wind))) {
            fail(p, "pearl or wind charge on cooldown");
            return;
        }
        plan = PearlCatch.solve(p.getX(), p.getEyeY(), p.getZ(), p.getX() - p.xo, p.onGround() ? 0 : p.getY() - p.yo, p.getZ() - p.zo,
                target.getX(), target.getY(), target.getZ(), target.getX() - target.xo, target.getZ() - target.zo,
                target.getBbHeight() + Math.min(minHeight.getNum(), maxHeight.getNum()),
                target.getBbHeight() + Math.max(minHeight.getNum(), maxHeight.getNum()), radius.getNum(), 1, 60);
        if (plan == null) { fail(p, "no throw reaches " + target.getName().getString() + " from here"); return; }
        back = p.getInventory().getSelectedSlot();
        ticks = 0;
        if (plan.windFirst()) throwWind(p); else throwPearl(p);
    }

    private void throwPearl(LocalPlayer p) {
        throwItem(p, Items.ENDER_PEARL, plan.pearlYaw(), plan.pearlPitch());
    }

    /** Aimed from where you are now, so a step since the plan doesn't throw it off. */
    private void throwWind(LocalPlayer p) {
        float[] a = plan.windAim(p.getX(), p.getEyeY(), p.getZ(), p.getX() - p.xo, p.onGround() ? 0 : p.getY() - p.yo, p.getZ() - p.zo);
        throwItem(p, Items.WIND_CHARGE, a[0], a[1]);
    }

    /**
     * Select {@code item}, aim, and use it the way vanilla's right click does. The aim stays on for
     * the rest of the tick, so this tick's movement packet carries it too.
     */
    private void throwItem(LocalPlayer p, Item item, float yaw, float pitch) {
        int slot = slot(p, item);
        if (slot < 0) return;
        p.getInventory().setSelectedSlot(slot);
        // On from the yaw already sent (a wrapped one leaps a whole turn on the wire), then onto the
        // mouse's step, like HighJump's aim.
        float y = HighJump.snapGcd(RotationUtil.serverYaw + Mth.wrapDegrees(yaw - RotationUtil.serverYaw));
        RotationUtil.set(y, HighJump.snapGcd(pitch));
        // What vanilla's right click does with an item: use it, then swing if the client is to.
        if (mc.gameMode.useItem(p, InteractionHand.MAIN_HAND) instanceof InteractionResult.Success s) {
            if (s.swingSource() == InteractionResult.SwingSource.CLIENT) p.swing(InteractionHand.MAIN_HAND);
            mc.gameRenderer.itemInHandRenderer.itemUsed(InteractionHand.MAIN_HAND);
        }
    }

    private Player nearest(LocalPlayer p) {
        Player best = null;
        double bestDist = Double.MAX_VALUE;
        for (Player o : mc.level.players()) {
            if (o == p || !o.isAlive() || o.isSpectator() || o instanceof GhostPlayer) continue;
            double d = p.distanceToSqr(o);
            if (d < bestDist) {
                bestDist = d;
                best = o;
            }
        }
        return best;
    }

    private static int slot(LocalPlayer p, Item item) {
        for (int i = 0; i < 9; i++) if (p.getInventory().getItem(i).is(item)) return i;
        return -1;
    }

    private void fail(LocalPlayer p, String why) {
        p.displayClientMessage(Component.literal("§cAutoPearl: §f" + why), false);
        if (back >= 0) p.getInventory().setSelectedSlot(back);
        done();
    }

    private void done() {
        plan = null;
        back = -1;
        if (toggled) toggle();
    }

    @Override
    public void OnDisable() {
        // Turned off mid-throw: put the slot back.
        if (back >= 0 && mc.player != null) mc.player.getInventory().setSelectedSlot(back);
        plan = null;
        back = -1;
    }
}
