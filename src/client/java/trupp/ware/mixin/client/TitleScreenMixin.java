package trupp.ware.mixin.client;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.realmsclient.gui.screens.RealmsNotificationsScreen;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.LogoRenderer;
import net.minecraft.client.gui.components.SplashRenderer;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import trupp.ware.gui.TitleMenu;

/**
 * Restyles the title screen without taking it over — see {@link TitleMenu}. Nothing here cancels
 * the screen's render or init, so other mods hooking either still run; only the panorama, logo,
 * splash, version line and Realms notification icon are swapped for our own drawing.
 */
@Mixin(TitleScreen.class)
public abstract class TitleScreenMixin extends Screen {

    protected TitleScreenMixin(Component title) {
        super(title);
    }

    @Inject(method = "added", at = @At("HEAD"))
    private void truppware$opened(CallbackInfo ci) {
        TitleMenu.opened();
    }

    /** Before anything draws: lay the buttons out as tiles, picking up any a mod added after init. */
    @Inject(method = "render", at = @At("HEAD"))
    private void truppware$layout(GuiGraphics g, int mouseX, int mouseY, float partialTick, CallbackInfo ci) {
        TitleMenu.layout(this);
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/screens/TitleScreen;renderPanorama(Lnet/minecraft/client/gui/GuiGraphics;F)V"))
    private void truppware$background(TitleScreen self, GuiGraphics g, float partialTick, Operation<Void> original) {
        TitleMenu.renderBackground(this, g);
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/components/LogoRenderer;renderLogo(Lnet/minecraft/client/gui/GuiGraphics;IF)V"))
    private void truppware$logo(LogoRenderer logo, GuiGraphics g, int width, float alpha, Operation<Void> original) {
        TitleMenu.renderTitle(this, g, alpha);
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/components/SplashRenderer;render(Lnet/minecraft/client/gui/GuiGraphics;ILnet/minecraft/client/gui/Font;F)V"))
    private void truppware$splash(SplashRenderer splash, GuiGraphics g, int width, Font font, float alpha, Operation<Void> original) {
        // No splash — it would sit on the title.
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/GuiGraphics;drawString(Lnet/minecraft/client/gui/Font;Ljava/lang/String;III)V"))
    private void truppware$footer(GuiGraphics g, Font font, String text, int x, int y, int color, Operation<Void> original) {
        TitleMenu.renderFooter(this, g, text);
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE",
            target = "Lcom/mojang/realmsclient/gui/screens/RealmsNotificationsScreen;render(Lnet/minecraft/client/gui/GuiGraphics;IIF)V"))
    private void truppware$realmsIcons(RealmsNotificationsScreen screen, GuiGraphics g, int mouseX, int mouseY, float partialTick,
                                       Operation<Void> original) {
        // Its icons are pinned to where vanilla's Realms button used to be; on the tile grid they'd
        // float in the wrong place, so they're left out.
    }
}
