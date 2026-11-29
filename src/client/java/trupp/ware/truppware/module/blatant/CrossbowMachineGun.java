package trupp.ware.truppware.module.blatant;

import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Items;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.mixin.client.ClientLevelAccessor;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.NumberSetting;

/**
 * CrossbowMachineGun — hold right click with a crossbow and it fires a use packet every tick.
 *
 * <p>Ported from Trouser Streak (thanks to agreed).</p>
 */
public class CrossbowMachineGun extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    /** Ticks between shots. */
    public NumberSetting delay = new NumberSetting("Delay", 0, 20, 0, 1);
    /** Stamp each packet with the client's real prediction sequence instead of 0. */
    public BooleanSetting correctSequence = new BooleanSetting("CorrectSequence", true);

    private int timer = 0;

    public CrossbowMachineGun() {
        super("CrossbowMachineGun", Category.BLATANT, "Turns your crossbow into a machine gun. Hold right click.", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(delay, correctSequence);
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventTick) || time != Timing.PRE) return;
        if (mc.player == null || mc.level == null || mc.getConnection() == null) return;

        int d = (int) delay.getNum();
        if (d > 0) {
            if (timer++ < d) return;
            timer = 0;
        }

        boolean main = mc.player.getMainHandItem().is(Items.CROSSBOW);
        boolean off = mc.player.getOffhandItem().is(Items.CROSSBOW);
        if ((!main && !off) || !mc.options.keyUse.isDown()) return;

        InteractionHand hand = main ? InteractionHand.MAIN_HAND : InteractionHand.OFF_HAND;
        int sequence = correctSequence.isEnabled()
                ? ((ClientLevelAccessor) mc.level).truppware$getPredictionHandler().currentSequence()
                : 0;

        mc.getConnection().send(new ServerboundUseItemPacket(hand, sequence, mc.player.getYRot(), mc.player.getXRot()));
    }

    @Override
    public void OnDisable() {
        timer = 0;
    }
}
