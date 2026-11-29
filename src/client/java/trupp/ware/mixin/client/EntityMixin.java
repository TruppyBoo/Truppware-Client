package trupp.ware.mixin.client;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import trupp.ware.TruppWareClient;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.COMBAT.Aura;
import trupp.ware.truppware.module.modules.MOVEMENT.TargetStrafe;
import trupp.ware.truppware.module.player.Scaffold;
import trupp.ware.truppware.module.render.Freecam;
import trupp.ware.util.RotationUtil;

@Mixin(Entity.class)
public class EntityMixin {

    @Unique
    private float truppware$storedYaw;

    @Unique
    private boolean truppware$applying = false;







    /**
     * While Freecam is on, the mouse steers the CAMERA and the player's own head does not move at all.
     * Cancelling here rather than letting the player turn and copying its rotation is deliberate: the
     * server would otherwise watch you spin on the spot for as long as you were scouting, which is
     * both a tell and pointless — the whole appeal of a camera freecam is that your body does nothing.
     */
    @Inject(method = "turn", at = @At("HEAD"), cancellable = true)
    private void truppware$freecamTurn(double yawDelta, double pitchDelta, CallbackInfo ci) {
        if (!Freecam.active) return;
        if (!((Entity) (Object) this instanceof LocalPlayer)) return;
        Freecam.applyLook(yawDelta, pitchDelta);
        ci.cancel();
    }

    @Inject(method = "moveRelative", at = @At("HEAD"))
    private void onMoveRelativeHead(float speed, Vec3 input, CallbackInfo ci) {
        Entity self = (Entity)(Object)this;
        if (!(self instanceof LocalPlayer player)) return;
        if (input.x == 0 && input.z == 0) return;
        if (truppware$applying) return;

        // Gate on the central 'active' flag so the move-fix keeps running through the smooth-out
        // and eases (serverYaw eases back to real) instead of cutting out and lurching.
        // TargetStrafe Blatant steers the move itself, rotation or not.
        float steer = TargetStrafe.steerYaw();
        if (!RotationUtil.active && Float.isNaN(steer)) return;

        truppware$storedYaw = player.getYRot();
        truppware$applying  = true;
        player.setYRot(Float.isNaN(steer) ? RotationUtil.serverYaw : steer);
    }

    @Inject(method = "moveRelative", at = @At("RETURN"))
    private void onMoveRelativeReturn(float speed, Vec3 input, CallbackInfo ci) {
        Entity self = (Entity)(Object)this;
        if (!(self instanceof LocalPlayer player)) return;
        if (!truppware$applying) return;

        player.setYRot(truppware$storedYaw);
        truppware$applying = false;
    }
}