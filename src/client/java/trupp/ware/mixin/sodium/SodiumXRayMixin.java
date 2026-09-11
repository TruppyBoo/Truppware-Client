package trupp.ware.mixin.sodium;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import trupp.ware.truppware.module.render.XRay;

/**
 * XRay, Sodium edition.
 *
 * <p>Sodium replaces the whole chunk meshing pipeline, so vanilla's {@code Block.shouldRenderFace} is
 * simply never called while it is installed — the vanilla hook applies cleanly and then sits there
 * doing nothing, which is why XRay appeared completely dead rather than partly broken.</p>
 *
 * <p>Sodium's equivalent is {@code BlockOcclusionCache.shouldDrawSide}, called from
 * AbstractBlockRenderContext with the block being rendered as the first argument — the same question
 * and the same semantics, so the same answer works. Both hooks are kept: whichever renderer is
 * actually meshing the chunk asks its own, and the other one lies dormant.</p>
 *
 * <p>Targeted by name with {@code remap = false} because this is a mod class, not a Minecraft one.
 * Its config is marked optional, so with Sodium absent this is skipped rather than fatal.</p>
 */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.BlockOcclusionCache",
       remap = false)
public class SodiumXRayMixin {

    @Inject(method = "shouldDrawSide", at = @At("HEAD"), cancellable = true, remap = false)
    private void truppware$xray(BlockState state, BlockGetter level, BlockPos pos, Direction direction,
                                CallbackInfoReturnable<Boolean> cir) {
        if (!XRay.active) return;
        cir.setReturnValue(XRay.isVisible(state));
    }
}
