package trupp.ware.mixin.client;

import net.minecraft.client.gui.components.AbstractWidget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(AbstractWidget.class)
public interface AbstractWidgetAccessor {

    /** The widget's fade — vanilla's title screen fades its buttons in through this. */
    @Accessor("alpha")
    float truppware$alpha();
}
