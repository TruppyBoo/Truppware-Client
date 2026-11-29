package trupp.ware.truppware.module.blatant;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.world.entity.LivingEntity;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventAttack;
import trupp.ware.event.events.Timing;
import trupp.ware.mixin.client.LocalPlayerAccessor;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;

/**
 * Crits (Blatant) — every hit a critical, by telling the server you are falling.
 *
 * <p>The server decides a crit from what your packets have told it: some fall distance, not on the
 * ground, not sprinting — and not in water, on a ladder, blind or riding. So right before the attack
 * packet this sends a hop that never happened: up {@value #HOP}, then back down to where you are,
 * both marked airborne. Going up costs no fall distance and coming back down earns {@value #HOP} of
 * it, which is all a crit needs. If the server has you sprinting, sprint goes off before the hit and
 * back on after it, because a sprint hit never crits.</p>
 *
 * <p>Blatant: a vanilla server takes it, but any anticheat that checks your movement sees you hop on
 * the spot with no jump, and flags it.</p>
 *
 * <p>No fall damage: you land with {@value #HOP} blocks of fall, and damage starts at three.</p>
 */
public class BlatantCrits extends Module {

    public static BlatantCrits instance;

    private static final double HOP = 0.0625;

    private final Minecraft mc = Minecraft.getInstance();

    /** Turn a server-side sprint off for the hit. Off = sprint hits stay sprint hits (no crit). */
    public BooleanSetting stopSprint = new BooleanSetting("StopSprint", true);

    /** We turned sprint off for this hit and owe the server a START once the attack has gone. */
    private boolean resprint = false;

    public BlatantCrits() {
        super("Crits(Blatant)", Category.BLATANT, "Every hit crits using fake fall packets. Flags anticheats.", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(stopSprint);
        instance = this;
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventAttack attack)) return;
        LocalPlayer p = mc.player;
        if (p == null || p.connection == null) return;
        if (!(attack.getEntity() instanceof LivingEntity)) return;   // only living things take crits
        // The server's own no-crit list. Inside any of these no packet makes it a crit.
        if (p.isInWater() || p.onClimbable() || p.isPassenger() || p.isMobilityRestricted()) return;

        boolean serverSprinting = ((LocalPlayerAccessor) p).truppware$wasSprinting();
        if (serverSprinting && !stopSprint.isEnabled()) return;

        // A mace one-shot's drop already leaves you airborne with fall distance — a crit in itself.
        // Hopping as well would add move packets ahead of its climb and push that over the server's
        // per-tick budget, so the climb fails.
        boolean maceHandles = MaceOneShot.willSpoof(p, attack.getEntity());
        // Already coming down for real: the server has the fall distance, nothing to fake.
        boolean falling = !p.onGround() && p.fallDistance > 0;

        if (!maceHandles && !falling) {
            // A ceiling within the hop stops the server short of it, which reads as moving wrongly
            // and gets you set back instead of a crit.
            if (!p.level().noCollision(p, p.getBoundingBox().move(0, HOP, 0))) return;
            double x = p.getX(), y = p.getY(), z = p.getZ();
            p.connection.send(new ServerboundMovePlayerPacket.Pos(x, y + HOP, z, false, p.horizontalCollision));
            p.connection.send(new ServerboundMovePlayerPacket.Pos(x, y, z, false, p.horizontalCollision));
        }

        if (serverSprinting) {
            p.connection.send(new ServerboundPlayerCommandPacket(p, ServerboundPlayerCommandPacket.Action.STOP_SPRINTING));
            resprint = true;
        }
    }

    /**
     * Called by MultiPlayerGameModeMixin once the attack packet has gone (or the attack was
     * cancelled). Puts the server's sprint back the way it was, so it agrees with the client again.
     * If the client's own sprint hit ends its sprint, vanilla sends that STOP next tick as usual.
     */
    public static void afterAttack() {
        BlatantCrits c = instance;
        if (c == null || !c.resprint) return;
        c.resprint = false;
        LocalPlayer p = c.mc.player;
        if (p == null || p.connection == null) return;
        p.connection.send(new ServerboundPlayerCommandPacket(p, ServerboundPlayerCommandPacket.Action.START_SPRINTING));
    }

    @Override
    public void OnDisable() {
        afterAttack();
    }
}
