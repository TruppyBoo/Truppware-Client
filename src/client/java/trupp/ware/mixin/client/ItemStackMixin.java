package trupp.ware.mixin.client;

import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import trupp.ware.truppware.module.render.ItemGlow;

/** ItemGlow's Shimmer: the enchantment glint on your held items, only while the hand draws them. */
@Mixin(ItemStack.class)
public abstract class ItemStackMixin {

    @Inject(method = "hasFoil", at = @At("HEAD"), cancellable = true)
    private void truppware$shimmer(CallbackInfoReturnable<Boolean> cir) {
        if (ItemGlow.forceFoil()) cir.setReturnValue(true);
    }
}
