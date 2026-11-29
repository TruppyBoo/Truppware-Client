package trupp.ware.mixin.client;

import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import trupp.ware.truppware.module.render.ESP;
import trupp.ware.truppware.module.render.ItemGlow;

/**
 * GlowEsp's colour. Vanilla decides whether an entity glows, and in what colour, right here — so
 * setting it here makes the game draw its own glowing outline around the player, through walls,
 * with the body still rendered as normal.
 */
@Mixin(EntityRenderer.class)
public abstract class EntityRendererMixin {

    @Inject(method = "extractRenderState(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/entity/state/EntityRenderState;F)V",
            at = @At("TAIL"))
    private void truppware$espOutline(Entity entity, EntityRenderState state, float partialTick, CallbackInfo ci) {
        int c = ESP.outlineFor(entity);
        if (c == 0) c = ItemGlow.outlineFor(entity);
        if (c != 0) state.outlineColor = c;
    }
}
