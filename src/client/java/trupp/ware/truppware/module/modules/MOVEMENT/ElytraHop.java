package trupp.ware.truppware.module.modules.MOVEMENT;

import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Items;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventMovementInput;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.interfaces.IKeyMappingExt;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;

/**
 * ElytraHop — jump off the ground, then open the elytra the instant you are airborne.
 *
 * <p>Two steps with nothing between them. Jump only works from the ground, so holding it means you
 * leave again on the first frame you touch down; and a glide can only start off the ground, so the
 * frame after the jump is the earliest one that can deploy. Together that is a hop that turns into
 * flight immediately rather than a hop followed by a fall.</p>
 *
 * <p>The deploy is a packet we send ourselves, not a key press — vanilla only offers glide-start as
 * a side effect of holding jump in mid-air, which costs the timing. It fires once per hop, guarded
 * on not already gliding, so a running glide is never asked for twice.</p>
 */
public class ElytraHop extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    /** Only run while an elytra is actually on. */
    public BooleanSetting requireElytra = new BooleanSetting("RequireElytra", true);
    /** Open the elytra straight after the jump. Off leaves it as a plain jump spam. */
    public BooleanSetting instantFly = new BooleanSetting("InstantFly", true);
    /** Hold sprint, so every hop leaves the ground as a sprint jump. */
    public BooleanSetting sprint = new BooleanSetting("Sprint", true);

    public ElytraHop() {
        super("ElytraHop", Category.MOVEMENT, "Jump and instantly open the elytra", -1);
        addSettings(requireElytra, instantFly, sprint);
    }

    @Override
    public void OnDisable() {
        // Hand the sprint key back; leaving it forced down would keep you sprinting after the module
        // is off.
        if (mc.options != null) ((IKeyMappingExt) mc.options.keySprint).truppware$setPressed(false);
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (mc.player == null) return;
        if (requireElytra.isEnabled()
                && !mc.player.getItemBySlot(EquipmentSlot.CHEST).is(Items.ELYTRA)) return;

        // Hold jump on the ground so we leave on the first frame we land, and hold sprint so that
        // departure is a SPRINT jump — that is where the bounce comes from. A sprint jump carries a
        // forward boost vanilla does not give a standing one, and the elytra then keeps it instead
        // of it bleeding off; without the sprint you hop on the spot.
        //
        // The KEY is held rather than setSprinting() being forced. Forcing the state fights vanilla
        // every tick it disagrees — no forward input, no hunger — and each disagreement is another
        // sprint command on the wire. Holding the key lets vanilla decide and sends nothing extra.
        if (e instanceof EventMovementInput mi) {
            if (sprint.isEnabled()) {
                ((IKeyMappingExt) mc.options.keySprint).truppware$setPressed(true);
            }
            if (mc.player.onGround()) mi.setJump(true);
            return;
        }

        if (!(e instanceof EventTick) || time == Timing.POST) return;
        if (!instantFly.isEnabled()) return;
        if (mc.player.onGround() || mc.player.isFallFlying()) return;

        // Airborne and not gliding — the first frame a deploy is legal, so take it.
        if (mc.player.connection != null) {
            mc.player.connection.send(new ServerboundPlayerCommandPacket(
                    mc.player, ServerboundPlayerCommandPacket.Action.START_FALL_FLYING));
        }
        // Start it locally too, so we are flying on this frame instead of waiting for the server's
        // flag to come back — that round trip is the only thing that could put a delay in this.
        mc.player.startFallFlying();
    }
}
