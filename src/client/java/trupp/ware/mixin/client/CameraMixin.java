package trupp.ware.mixin.client;

import net.minecraft.client.Camera;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import trupp.ware.truppware.module.render.Freecam;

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

    @Inject(method = "setup", at = @At("RETURN"))
    private void truppware$freecam(Level level, Entity entity, boolean detached,
                                   boolean thirdPersonReverse, float partialTick, CallbackInfo ci) {
        if (!Freecam.active || Freecam.camPos == null) return;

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
}
