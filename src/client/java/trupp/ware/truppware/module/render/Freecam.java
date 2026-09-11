package trupp.ware.truppware.module.render;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventMovementInput;
import trupp.ware.event.events.EventWorldRender;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.DirectionalInput;
import trupp.ware.util.Render3DUtil;

/**
 * Freecam — detach the camera and fly it around. Your body does not move, and neither does anything
 * else about it.
 *
 * <p>The camera is just a position and a rotation ({@code CameraMixin} overrides both after vanilla
 * has finished aiming it at you), so it noclips for free: there is no entity, no collision box and
 * no physics to opt out of. Nothing about the player is touched — no flight, no noPhysics, no
 * abilities — which means there is nothing to restore on release and, more importantly, nothing to
 * hide. The server sees a player standing still and looking in one direction, because that is
 * exactly what is happening.</p>
 *
 * <p>Movement input is swallowed so you don't walk off anything while scouting, and mouse look is
 * routed into the camera by {@code EntityMixin} so your head stays put too.</p>
 */
public class Freecam extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    /** Read by CameraMixin and EntityMixin. */
    public static boolean active = false;
    public static Vec3 camPos = null;
    public static float camYaw, camPitch;
    private static Freecam INSTANCE;

    /** Blocks per second. Holding sprint multiplies this. */
    public NumberSetting speed = new NumberSetting("Speed", 1, 100, 12, 1);
    public NumberSetting sprintMul = new NumberSetting("SprintBoost", 1, 10, 3, 0.5);
    public BooleanSetting showBody = new BooleanSetting("ShowBody", true);
    public BooleanSetting tracer = new BooleanSetting("Tracer", false);

    private long lastFrameNs = 0L;

    private static final int COL = 0xFF4DA6FF;

    public Freecam() {
        super("Freecam", Category.RENDER, "Detach the camera and fly it; your body stays put", -1);
        addSettings(speed, sprintMul, showBody, tracer);
        INSTANCE = this;
    }

    /**
     * Advance the camera. Called from CameraMixin rather than from a render event on purpose: the
     * client's render event is fired out of the HUD, which vanilla skips entirely while the HUD is
     * hidden — so driving the camera from it would freeze the freecam the moment you pressed F1.
     * The camera setup runs every frame no matter what, and running here also means the position we
     * apply is this frame's rather than last frame's.
     */
    public static void updateCamera() {
        if (active && INSTANCE != null) INSTANCE.moveCamera();
    }

    /** Mouse deltas, redirected here from Entity.turn so the player's own head never moves. */
    public static void applyLook(double yawDelta, double pitchDelta) {
        // Vanilla's own sensitivity factor, so the camera turns at exactly the rate you're used to.
        camYaw   += (float) yawDelta   * 0.15f;
        camPitch += (float) pitchDelta * 0.15f;
        if (camPitch >  90f) camPitch =  90f;
        if (camPitch < -90f) camPitch = -90f;
    }

    @Override
    public void onEnable() {
        LocalPlayer p = mc.player;
        if (p == null) return;
        camPos   = p.getEyePosition(1.0f);
        camYaw   = p.getYRot();
        camPitch = p.getXRot();
        lastFrameNs = 0L;
        active = true;
    }

    @Override
    public void OnDisable() {
        // Nothing to undo: the player was never modified. The camera snaps back the next frame
        // because CameraMixin simply stops overriding it.
        active = false;
        camPos = null;
        lastFrameNs = 0L;
    }

    @Override
    public void onEvent(Event e, Timing time) {

        // Freeze the body. Without this you'd wander off a ledge while looking somewhere else.
        if (e instanceof EventMovementInput mi) {
            mi.setDirectionalInput(new DirectionalInput(false, false, false, false));
            mi.setJump(false);
            mi.setSneak(false);
            return;
        }

        if (e instanceof EventWorldRender ev) {
            LocalPlayer p = mc.player;
            if (p == null) return;
            if (!showBody.isEnabled() && !tracer.isEnabled()) return;

            // The body is simply where the player is — it never left.
            Vec3 at = p.position();
            double w = p.getBbWidth() / 2.0;
            double h = p.getBbHeight();
            AABB box = new AABB(at.x - w, at.y, at.z - w, at.x + w, at.y + h, at.z + w);

            if (showBody.isEnabled()) Render3DUtil.drawBox(ev, box, COL, 1.6f);
            if (tracer.isEnabled()) {
                Vec3 cam = ev.getCameraPos();
                Vector3fc fwd = mc.gameRenderer.getMainCamera().forwardVector();
                Vec3 c = box.getCenter();
                Render3DUtil.drawLine(ev, cam.x + fwd.x(), cam.y + fwd.y(), cam.z + fwd.z(),
                        c.x, c.y, c.z, COL, 1.6f);
            }
        }
    }

    /**
     * Fly the camera. Stepped by real elapsed time rather than per tick — a camera moving 20 times a
     * second is visibly choppy no matter how fast it travels — so Speed reads in blocks per second
     * at any framerate, and it stays correct even if the camera is set up more than once in a frame.
     */
    private void moveCamera() {
        if (camPos == null || mc.player == null) return;

        long now = System.nanoTime();
        float dt = (lastFrameNs == 0L) ? (1f / 60f)
                : Math.min(0.1f, (now - lastFrameNs) / 1_000_000_000f);   // cap: don't leap on a stall
        lastFrameNs = now;

        if (mc.screen != null) return;   // a screen is open; keys are released anyway, but be explicit

        float forward = (mc.options.keyUp.isDown()   ? 1f : 0f) - (mc.options.keyDown.isDown()  ? 1f : 0f);
        float strafe  = (mc.options.keyLeft.isDown() ? 1f : 0f) - (mc.options.keyRight.isDown() ? 1f : 0f);
        float vert    = (mc.options.keyJump.isDown() ? 1f : 0f) - (mc.options.keyShift.isDown() ? 1f : 0f);
        if (forward == 0f && strafe == 0f && vert == 0f) return;

        double yawR = Math.toRadians(camYaw);
        double sin = Math.sin(yawR), cos = Math.cos(yawR);

        // Minecraft's own strafe convention: +strafe is LEFT, and forward is (-sin, cos).
        double dx = strafe * cos - forward * sin;
        double dz = forward * cos + strafe * sin;

        // Normalise so diagonals aren't faster than straight lines; vertical is independent.
        double len = Math.sqrt(dx * dx + dz * dz);
        if (len > 1.0) { dx /= len; dz /= len; }

        double dist = speed.getNum() * dt;
        if (mc.options.keySprint.isDown()) dist *= sprintMul.getNum();

        camPos = camPos.add(dx * dist, vert * dist, dz * dist);
    }
}
