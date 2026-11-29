package trupp.ware.mixin.client;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractButton;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import trupp.ware.gui.TitleMenu;

/**
 * On the title screen, buttons TitleMenu has laid out draw as tiles instead of vanilla's bars. Only
 * the drawing is replaced; the button is untouched, so hovering, clicking, sounds and tooltips are
 * all still vanilla's. Every other button in the game is left alone.
 */
@Mixin(AbstractButton.class)
public abstract class AbstractButtonMixin {

    @Inject(method = "renderWidget", at = @At("HEAD"), cancellable = true)
    private void truppware$tile(GuiGraphics g, int mouseX, int mouseY, float partialTick, CallbackInfo ci) {
        AbstractButton self = (AbstractButton) (Object) this;
        if (!TitleMenu.owns(self)) return;
        TitleMenu.drawTile(g, self, ((AbstractWidgetAccessor) self).truppware$alpha());
        ci.cancel();
    }
}
