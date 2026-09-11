package trupp.ware.mixin.client;

import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import trupp.ware.truppware.module.render.XRay;

/**
 * XRay's entire mechanism.
 *
 * <p>{@code shouldRenderFace} is the single question the chunk mesher asks about every block face:
 * given this block and the one next to it, does this face get geometry? Answering it ourselves gets
 * both halves of an x-ray at once — ordinary blocks answer "no" and disappear completely, ores
 * answer "yes" and draw all six faces even fully encased, which vanilla would otherwise cull.</p>
 *
 * <p>Because the answer is baked into the chunk mesh, changing it only shows up after a rebuild;
 * the module calls LevelRenderer#allChanged whenever the answer would differ.</p>
 */
@Mixin(Block.class)
public class BlockXRayMixin {

    @Inject(
            method = "shouldRenderFace(Lnet/minecraft/world/level/block/state/BlockState;"
                    + "Lnet/minecraft/world/level/block/state/BlockState;"
                    + "Lnet/minecraft/core/Direction;)Z",
            at = @At("HEAD"),
            cancellable = true)
    private static void truppware$xray(BlockState state, BlockState neighbour, Direction direction,
                                       CallbackInfoReturnable<Boolean> cir) {
        if (!XRay.active) return;
        cir.setReturnValue(XRay.isVisible(state));
    }
}
