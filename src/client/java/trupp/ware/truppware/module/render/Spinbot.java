package trupp.ware.truppware.module.render;

import net.minecraft.client.Minecraft;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;

/** Spins your model in third person. Visual only: the rotation you send is untouched. */
public class Spinbot extends Module {

    public static Spinbot instance;

    public Spinbot() {
        super("Spinbot", Category.RENDER, "Spins your model in third person (visual only)", -1);
        instance = this;
    }

    /** LivingEntityRendererMixin: the yaw to draw your body and head at, or NaN when off. */
    public static float yaw(float partialTick) {
        var p = Minecraft.getInstance().player;
        if (instance == null || !instance.toggled || p == null) return Float.NaN;
        // 30 degrees a tick, one turn every 12 ticks; the modulo first keeps the float small.
        return (p.tickCount % 12 + partialTick) * 30f;
    }
}
