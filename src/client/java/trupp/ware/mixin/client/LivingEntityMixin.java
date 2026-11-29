package trupp.ware.mixin.client;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import trupp.ware.TruppWareClient;
import trupp.ware.event.events.EventSwingSpeed;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.COMBAT.Aura;
import trupp.ware.truppware.module.modules.MOVEMENT.TargetStrafe;
import trupp.ware.truppware.module.player.Scaffold;
import trupp.ware.util.RotationUtil;

@Mixin(LivingEntity.class)
public class LivingEntityMixin {

    @Shadow
    public float yHeadRot;

    @Shadow
    public float yHeadRotO;

    @Shadow
    public float yBodyRot;

    @Shadow
    public float yBodyRotO;

    @Redirect(
            method = "jumpFromGround",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/LivingEntity;getYRot()F")
    )






    private float hookJumpYaw(LivingEntity instance) {
        if (!(instance instanceof LocalPlayer)) return instance.getYRot();
        float steer = TargetStrafe.steerYaw();   // TargetStrafe Blatant: the sprint-jump boost goes round the circle too
        if (!Float.isNaN(steer)) return steer;
        return RotationUtil.active ? RotationUtil.serverYaw : instance.getYRot();
    }

    // ── Elytra move-fix ──────────────────────────────────────────────────────
    //
    // The existing move-fix hooks moveRelative, which is how WALKING turns an input vector into
    // motion. Elytra flight does not go through it at all: travelFallFlying reads getLookAngle()
    // and getXRot() straight off the entity and steers by them. So while gliding, the client flew
    // along the REAL look while the server predicted along the silent one we send — a divergence
    // that grows every tick you hold a target, which is why Aura on an elytra flagged and Aura on
    // foot did not.
    //
    // Same remedy as moveRelative: wear the server rotation for the duration of the physics, then
    // put the real one back so rendering and the camera are untouched.

    @Unique private float truppware$flyYaw, truppware$flyPitch;
    @Unique private boolean truppware$flyFixing = false;

    @Inject(method = "travelFallFlying", at = @At("HEAD"))
    private void truppware$elytraFixHead(Vec3 input, CallbackInfo ci) {
        if (!((Object) this instanceof LocalPlayer player)) return;
        if (!RotationUtil.active || truppware$flyFixing) return;
        truppware$flyYaw = player.getYRot();
        truppware$flyPitch = player.getXRot();
        truppware$flyFixing = true;
        player.setYRot(RotationUtil.serverYaw);
        player.setXRot(RotationUtil.serverPitch);
    }

    @Inject(method = "travelFallFlying", at = @At("RETURN"))
    private void truppware$elytraFixReturn(Vec3 input, CallbackInfo ci) {
        if (!truppware$flyFixing) return;
        if (!((Object) this instanceof LocalPlayer player)) return;
        player.setYRot(truppware$flyYaw);
        player.setXRot(truppware$flyPitch);
        truppware$flyFixing = false;
    }

    @Inject(method = "getCurrentSwingDuration", at = @At("HEAD"), cancellable = true)
    private void truppware$swingSpeed(CallbackInfoReturnable<Integer> cir) {
        EventSwingSpeed event = new EventSwingSpeed(cir.getReturnValueI());
        TruppWareClient.trupp.onEvent(event, Timing.PRE);
        if (event.canceled) {
            cir.setReturnValue(event.getDuration());
        }
    }

    // NOTE: we intentionally do NOT force yHeadRot/yBodyRot here anymore. Writing the real entity
    // fields left the body stuck at the aim yaw, so on release vanilla snapped it back to the
    // movement direction. The visible model is driven entirely (and smoothly) by the render-state
    // override in LivingEntityRendererMixin, gated on RotationUtil.active.
}