package trupp.ware.mixin.client;

import net.minecraft.client.Camera;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import trupp.ware.truppware.module.render.Freecam;
import trupp.ware.truppware.module.render.ThirdPerson;

/**
 * Freecam's actual mechanism: after vanilla has finished placing the camera on the player, move it
 * somewhere else entirely.
 *
 * <p>This is what makes the camera genuinely free rather than a flying player. The player entity is
 * never touched, so it keeps colliding, keeps falling, keeps sending exactly the packets a standing
 * player sends — and the camera, being only a position and a rotation rather than an entity, passes
 * through geometry because nothing ever asks it not to.</p>
 */
@Mixin(Camera.class)
public abstract class CameraMixin {

    @Invoker("setRotation")
    abstract void truppware$setRotation(float yRot, float xRot);

    @Invoker("setPosition")
    abstract void truppware$setPosition(Vec3 position);

    @Accessor("detached")
    abstract void truppware$setDetached(boolean detached);

    // Vanilla eases the eye height between these two when you crouch or stand; the third-person
    // pivot has to use the same blend or the camera pops on every sneak.
    @Shadow private float eyeHeight;
    @Shadow private float eyeHeightOld;

    @Inject(method = "setup", at = @At("RETURN"))
    private void truppware$freecam(Level level, Entity entity, boolean detached,
                                   boolean thirdPersonReverse, float partialTick, CallbackInfo ci) {
        if (!Freecam.active || Freecam.camPos == null) {
            thirdPerson(level, entity, detached, partialTick);
            return;
        }
        ThirdPerson.reset();

        Freecam.updateCamera();   // fly it here: this runs every frame, HUD hidden or not

        truppware$setRotation(Freecam.camYaw, Freecam.camPitch);
        truppware$setPosition(Freecam.camPos);

        // isDetached() is the flag the renderer checks to decide whether to draw your own body and
        // whether to draw the first-person hand. Forcing it true gives us both halves of what a
        // freecam should look like: you can see yourself standing there, and there's no arm floating
        // in the middle of the shot. Set at RETURN, so vanilla's own detached-camera collision pushback
        // has already run and been discarded along with the position we're replacing.
        truppware$setDetached(true);
    }

    /** Hand the third-person camera to the ThirdPerson module, if it's on and we're detached. */
    private void thirdPerson(Level level, Entity entity, boolean detached, float partialTick) {
        if (!detached || entity == null) {
            ThirdPerson.reset();
            return;
        }
        // The same eye point vanilla orbits, before its move-back: the interpolated position plus
        // the eased eye height.
        Vec3 pivot = new Vec3(
                Mth.lerp(partialTick, entity.xo, entity.getX()),
                Mth.lerp(partialTick, entity.yo, entity.getY()) + Mth.lerp(partialTick, eyeHeightOld, eyeHeight),
                Mth.lerp(partialTick, entity.zo, entity.getZ()));

        Camera self = (Camera) (Object) this;
        ThirdPerson.Result r = ThirdPerson.apply(level, entity, pivot, self.yRot(), self.xRot());
        if (r == null) return;
        truppware$setRotation(r.yaw(), r.pitch());
        truppware$setPosition(r.pos());
    }
}
