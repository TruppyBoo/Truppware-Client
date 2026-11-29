package trupp.ware.mixin.client;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.Minecraft;
import trupp.ware.truppware.module.COMBAT.TickBase;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import trupp.ware.TruppWareClient;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;

@Mixin(Minecraft.class)
public class TickMixin {

    @Inject(at = @At("HEAD"), method = "tick", cancellable = true)
    private void onTickPre(CallbackInfo info) {
        if (TruppWareClient.trupp == null) return;
        EventTick event = new EventTick();
        TruppWareClient.trupp.onEvent(event, Timing.PRE);
        if (event.isCanceled()) {
            info.cancel();
        }
    }

    @Inject(at = @At("RETURN"), method = "tick")
    private void onTickPost(CallbackInfo info) {
        if (TruppWareClient.trupp == null) return;
        TruppWareClient.trupp.onEvent(new EventTick(), Timing.POST);
    }

    /** TickBase: a burst frame runs the banked ticks on top of its own. */
    @ModifyExpressionValue(method = "runTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/DeltaTracker$Timer;advanceTime(JZ)I"))
    private int truppware$tickBaseTicks(int ticks) {
        return TickBase.adjustTicks(ticks);
    }

    /** ...all of them in this one frame, past vanilla's 10-a-frame cap, so no ping reply lands between. */
    @ModifyExpressionValue(method = "runTick", at = @At(value = "INVOKE", target = "Ljava/lang/Math;min(II)I"))
    private int truppware$tickBaseCap(int cap) {
        return TickBase.frameCap(cap);
    }
}