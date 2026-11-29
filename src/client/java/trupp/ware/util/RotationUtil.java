package trupp.ware.util;

import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.phys.Vec3;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventMovementFix;
import trupp.ware.event.events.EventMovementInput;
import trupp.ware.event.events.EventPacket;
import trupp.ware.event.events.PacketDih;
import trupp.ware.event.events.Timing;

public class RotationUtil {



    private static final Minecraft mc = Minecraft.getInstance();

    public static float serverYaw;
    public static float serverPitch;

    /**
     * True while the silent rotation should be sent to the server / shown on the model. Stays true
     * during the smooth-out after a module stops aiming, so disabling Aura/Scaffold (or losing a
     * target) eases back to your real rotation instead of snapping. All the rotation mixins gate
     * on this.
     */
    public static boolean active;

    // Separately-eased values for the third-person model so nothing snaps on release: the head
    // eases to your real look yaw, the body to your movement direction, the pitch to real.
    public static float renderHeadYaw;
    public static float renderBodyYaw;
    public static float renderPitch;

    /** A module called {@link #set} this frame (i.e. it is actively aiming). */
    private static boolean claimed;

    /**
     * A rotation to DRAW this frame instead of the one being sent — for a module that turns once a
     * tick (Aura Neural) and wants the model to glide between ticks the way vanilla draws everyone
     * else, while the packets keep the exact per-tick value.
     */
    private static boolean renderOverride;
    private static float overrideYaw, overridePitch;

    /** Call after {@link #set}, each frame. Only affects how the model is drawn. */
    public static void setRender(float yaw, float pitch) {
        overrideYaw = yaw;
        overridePitch = pitch;
        renderOverride = true;
    }

    /**
     * The rotation the last crosshair pick ran with — i.e. the exact rotation that produced the
     * current {@code mc.hitResult}.
     *
     * <p>Worth having because pick() runs EARLIER in a frame than the render event modules aim on,
     * so hitResult is always a frame behind serverYaw. Anything that acts on hitResult and also
     * cares what the server will measure (block placement, above all) has to send THIS rotation,
     * not the newer one, or the packet describes a click along a ray that was never transmitted.</p>
     */
    public static float pickYaw, pickPitch;

    public static float getServerYaw(){
        return serverYaw;
    }

    public static float getServerPitch(){
        return serverPitch;
    }

    public static void setServerYaw(float yaw){
        serverYaw = yaw;
    }

    public static void setServerPitch(float yaw){
        serverPitch = yaw;
    }

    /**
     * The yaw an outgoing movement packet should carry. This is the ONE place the sent yaw is
     * decided, so it is also the one place responsible for keeping that stream continuous.
     *
     * <p>A real client's yaw accumulates and is never wrapped — which is the whole basis of Grim's
     * AimModulo360: a single delta above 320 degrees can only come from a client doing {@code % 360}.
     * After a silent-aim session our accumulated yaw can name the same direction as the player's own
     * a full turn apart in value, so simply switching the packet back to {@code getYRot()} on release
     * emits exactly that ~360 delta while nothing has actually turned. Carrying the offset forward
     * instead keeps every consecutive pair small. The server only ever reads direction, so an offset
     * of whole turns is invisible to it — and to the move-fix, whose sin/cos are unchanged by it.</p>
     *
     * <p>Safe to call more than once per tick: after the first call the wrapped error is zero, so
     * repeat calls return the same value.</p>
     */
    public static float sendYaw(float realYaw) {
        if (active) return serverYaw;
        serverYaw += wrapDegrees(realYaw - serverYaw);
        return serverYaw;
    }

    /**
     * The pitch an outgoing packet should carry. Pitch is clamped to +-90 and never wraps, so unlike
     * {@link #sendYaw} there is no representation to preserve — this exists so that every packet
     * carrying a rotation reads it from the SAME place. Grim's BadPacketsJ compares the use-item
     * packet's rotation against the tick rotation with an exact !=, so two call sites reading two
     * different sources is a flag even when both are "correct".
     */
    public static float sendPitch(float realPitch) {
        if (active) return serverPitch;
        serverPitch = realPitch;
        return serverPitch;
    }

    /** Called by a module each frame it wants to silently aim. */
    public static void set(float yaw, float pitch) {
        serverYaw = yaw;
        serverPitch = pitch;
        active = true;
        claimed = true;
    }

    /**
     * Run once per render frame AFTER modules. If a module aimed this frame, keep going. Otherwise,
     * if we're still active, ease the server rotation back to the player's real rotation and then
     * release (active = false) so we return to normal aiming.
     */
    public static void update() {
        var p = mc.player;
        if (p == null) { active = false; claimed = false; return; }

        boolean drawOverride = renderOverride;
        renderOverride = false;
        if (claimed) {            // a module is driving the rotation this frame -> aim everything
            claimed = false;
            renderHeadYaw = drawOverride ? overrideYaw : serverYaw;
            renderBodyYaw = renderHeadYaw;
            renderPitch   = drawOverride ? overridePitch : serverPitch;
            return;
        }
        if (!active) {            // idle — track the real rotation
            // Stepping the wrapped error rather than assigning keeps the accumulated representation
            // intact (see sendYaw); the direction tracked is identical either way.
            serverYaw  += wrapDegrees(p.getYRot() - serverYaw);
            serverPitch = p.getXRot();
            renderHeadYaw = p.yHeadRot;
            renderBodyYaw = p.yBodyRot;
            renderPitch   = p.getXRot();
            return;
        }

        // Smooth-out: ease the sent rotation toward your real look, and ease the render model
        // toward its vanilla targets (head -> look, body -> movement fdirection) , then release.
        float realYaw    = p.getYRot();
        float realPitch  = p.getXRot();
        float bodyTarget = p.yBodyRot;     // body natu drally follows movement direction
        float headTarget = p.yHeadRot;     // head follows your look (vanilla, clamped to body)

        serverYaw     = approach(serverYaw,     realYaw,    0.12f);
        serverPitch   = approach(serverPitch,   realPitch,  0.12f);
        renderHeadYaw = approach(renderHeadYaw, headTarget, 0.12f);
        renderBodyYaw = approach(renderBodyYaw, bodyTarget, 0.12f);
        renderPitch   = approach(renderPitch,   realPitch,  0.12f);

        boolean done = near(serverYaw, realYaw) && Math.abs(serverPitch - realPitch) < 0.75f
                && near(renderHeadYaw, headTarget) && near(renderBodyYaw, bodyTarget)
                && Math.abs(renderPitch - realPitch) < 0.75f;
        if (done) {
            // Land on the real rotation by stepping the wrapped error rather than assigning it, so
            // the last packet we send before handing control back is continuous with the ones before.
            serverYaw += wrapDegrees(realYaw - serverYaw);
            serverPitch = realPitch;
            active = false;
        }
    }

    private static float approach(float cur, float target, float frac) {
        float d = wrapDegrees(target - cur);
        // cur + d, never target. A yaw accumulates without wrapping (vanilla's does), so cur and
        // target can name the same direction a full turn apart in value; assigning one to the other
        // puts a ~360 delta on the wire, which is all Grim's AimModulo360 looks for. Stepping the
        // wrapped error lands on the same direction continuously. Identical for pitch, which is
        // clamped to +-90 and so can never be a turn apart in the first place.
        if (Math.abs(d) < 0.4f) return cur + d;
        return cur + d * frac;
    }

    private static boolean near(float a, float b) {
        return Math.abs(wrapDegrees(b - a)) < 1.0f;
    }

    private static float wrapDegrees(float v) {
        v %= 360f;
        if (v >= 180f)  v -= 360f;
        if (v < -180f) v += 360f;
        return v;
    }

    /**
     * This tick, let the keys mean what they would to someone really looking along the sent yaw — no
     * rewrite. KnockbackDisplacement's one-tick flick: W stays forward, so the sprint (and its
     * knockback) survives it. Set and cleared within the tick by whoever sets it.
     */
    public static boolean skipMoveFix = false;

    /**
     * While the sent yaw differs from where you look (including the smooth-out), rewrite WASD so you
     * still move where you mean to: Grim simulates your movement with the sent yaw, so keys that mean
     * "forward" to you have to mean forward along it. Off by itself when nothing is rotating.
     */
    public static void moveFix(EventMovementInput e) {
        if (mc.player == null || !active || skipMoveFix) return;

        DirectionalInput input = e.getDirectionalInput();
        if (!input.isMoving()) return;

        float forward = (input.isForward() ? 1f : 0f) - (input.isBackward() ? 1f : 0f);
        float strafe  = (input.isLeft()    ? 1f : 0f) - (input.isRight()    ? 1f : 0f);

        float mag = (float) Math.sqrt(forward * forward + strafe * strafe);
        if (mag > 0) {
            forward /= mag;
            strafe  /= mag;
        }

        float clientYaw = mc.player.getYRot();
        float diff      = (float) Math.toRadians(serverYaw - clientYaw);
        double cos      = Math.cos(diff);
        double sin      = Math.sin(diff);

        float nf = (float) (forward * cos - strafe * sin);
        float ns = (float) (forward * sin + strafe * cos);

        final float DEADZONE = 0.35f;

        e.setDirectionalInput(new DirectionalInput(
                nf >  DEADZONE,
                nf < -DEADZONE,
                ns >  DEADZONE,
                ns < -DEADZONE
        ));
    }

    public static void applyMoveFix(EventMovementFix e, float serverYaw) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;

        float playerYaw = mc.player.getYRot();

        // Difference between where player is looking and where server thinks
        float yawDiff = (float) Math.toRadians(playerYaw - serverYaw);

        Vec3 input = e.getInputVector();

        double forward = input.z;
        double strafe  = input.x;

        // Rotate movement vector
        double cos = Math.cos(yawDiff);
        double sin = Math.sin(yawDiff);

        double fixedX = strafe * cos - forward * sin;
        double fixedZ = forward * cos + strafe * sin;

        e.setInputVector(new Vec3(fixedX, input.y, fixedZ));
    }

}
