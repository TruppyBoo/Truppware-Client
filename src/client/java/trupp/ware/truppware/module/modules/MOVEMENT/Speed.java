package trupp.ware.truppware.module.modules.MOVEMENT;

import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.EventUpdate;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.GhostPlayer;
import trupp.ware.util.GrimSlack;

import java.util.List;

/**
 * <b>Bhop</b> — velocity bunny-hop: auto-jumps and drives your horizontal motion vector directly so
 * you move fast and can air-strafe — turn your view (and hold strafe) mid-air to redirect your
 * momentum. With TargetStrafe circling Aura's target, the hops go round it instead (see
 * {@link TargetStrafe#drive}).
 *
 * <p><b>GrimCollide</b> — ported from LiquidBounce. When you are touching another entity, Grim's
 * movement simulation allows up to 0.08 blocks/tick of extra speed per entity, because entities
 * push each other and it can't know exactly how hard. This takes that allowance as a boost toward
 * where you're facing, every tick you're moving and touching someone. Needs a 1.9+ client version
 * (it is, on 1.21.11). ShrinkBox is how far around you counts as touching — 0.5 for current Grim
 * (2.3.73), 1.0 for older versions.</p>
 *
 * <p><b>GrimBoat</b> — Grim 2.0, from its source. Within a block of a boat, shulker or happy ghast
 * (and for 2 ticks after), Grim forgives up to 1.2 blocks a tick between where it predicted you'd be
 * and where you are (see {@link GrimSlack}). This spends that: each tick you're moving there, after
 * your normal movement, you're carried an extra Boost blocks the way you're going. Your velocity is
 * left exactly as vanilla has it — Grim predicts each tick from its own idea of your velocity, so
 * raising ours would stack the extra up tick after tick until it outgrew the allowance; a separate
 * push keeps the miss at exactly Boost, every tick. Leaving the boat behind still gives you the
 * 2-tick tail — a dash.</p>
 */
public class Speed extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    public ModeSetting mode     = new ModeSetting("Mode", List.of("Bhop", "GrimCollide", "GrimBoat"));
    public NumberSetting speed  = new NumberSetting("Speed", 0.1, 2.0, 0.42, 0.01); // blocks/tick
    public NumberSetting jump   = new NumberSetting("JumpHeight", 0.1, 1.0, 0.42, 0.01);
    public BooleanSetting autoJump = new BooleanSetting("AutoJump", true);
    /** GrimCollide: boost per entity touched, blocks/tick. Grim allows up to 0.08. */
    public NumberSetting boostSpeed = new NumberSetting("BoostSpeed", 0.01, 0.15, 0.08, 0.005);
    /** GrimCollide: how far around you counts as touching. */
    public NumberSetting shrinkBox  = new NumberSetting("ShrinkBox", 0.1, 2.0, 0.5, 0.05);
    /** GrimBoat: extra blocks a tick. Grim forgives up to 1.2; 1.0 keeps a margin. */
    public NumberSetting boost      = new NumberSetting("Boost", 0.1, 1.0, 0.5, 0.05);

    public Speed() {
        super("Speed", Category.MOVEMENT, "Bhop, GrimCollide and GrimBoat speeds", 0);
        addSettings(mode, speed, jump, autoJump, boostSpeed, shrinkBox, boost);
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (mc.player == null) return;
        if (mode.getCurrentMode().equals("GrimBoat")) {
            if (e instanceof EventTick && time == Timing.PRE) GrimSlack.tick();
            // sendPosition HEAD: this tick's own movement is done, the packet hasn't gone yet.
            if (e instanceof EventUpdate && time == Timing.PRE) grimBoat();
            return;
        }
        if (!(e instanceof EventTick) || time == Timing.POST) return;

        if (mode.getCurrentMode().equals("GrimCollide")) {
            grimCollide();
            return;
        }
        if (mc.player.isInWater() || mc.player.onClimbable()) return;

        double sp = speed.getNum();
        double vx, vz;
        // TargetStrafe circling Aura's target: go round it at this speed instead of where you face.
        Vec3 circle = TargetStrafe.drive(sp, false);
        if (circle != null) {
            vx = circle.x;
            vz = circle.z;
        } else {
            float forward = (key(mc.options.keyUp) ? 1f : 0f)  - (key(mc.options.keyDown) ? 1f : 0f);
            float strafe  = (key(mc.options.keyLeft) ? 1f : 0f) - (key(mc.options.keyRight) ? 1f : 0f); // left positive

            if (forward == 0 && strafe == 0) return; // only act while trying to move

            double yawRad = Math.toRadians(mc.player.getYRot());
            double sin = Math.sin(yawRad);
            double cos = Math.cos(yawRad);

            double mag = Math.sqrt(forward * forward + strafe * strafe);
            double f = forward / mag, s = strafe / mag;
            vx = (s * cos - f * sin) * sp;
            vz = (f * cos + s * sin) * sp;
        }

        Vec3 m = mc.player.getDeltaMovement();
        double vy = m.y;

        if (mc.player.onGround() && autoJump.isEnabled()) {
            vy = jump.getNum();
        }

        // Drive horizontal momentum toward where we're aiming — this is the air-strafe control.
        mc.player.setDeltaMovement(vx, vy, vz);
        mc.player.fallDistance = 0;
    }

    /** GrimBoat — see the class note. */
    private void grimBoat() {
        var p = mc.player;
        if (mc.level == null || !GrimSlack.slack() || p.input.getMoveVector().equals(Vec2.ZERO)) return;
        if (p.isPassenger() || p.isFallFlying() || p.getAbilities().flying || p.isInWater() || p.isInLava()
                || p.onClimbable() || p.isSpectator()) return;
        // Just hit: a knockback ignored this tick already uses some of the allowance — sit it out.
        if (p.hurtTime > 7) return;

        // The way we're actually going (move-fix and strafing included); our facing if barely moving.
        Vec3 v = p.getDeltaMovement();
        double hx = v.x, hz = v.z;
        double len = Math.sqrt(hx * hx + hz * hz);
        if (len < 0.01) {
            double yaw = Math.toRadians(p.getYRot());
            hx = -Math.sin(yaw);
            hz = Math.cos(yaw);
            len = 1;
        }
        double b = boost.getNum();
        // A hair downward on the ground so the extra step still ends standing on it (vanilla's own
        // ground movement presses down every tick); flat in the air.
        double dy = p.onGround() ? -0.04 : 0.0;
        // Position only — collisions, steps and edges as normal; the velocity stays vanilla's.
        p.move(MoverType.SELF, new Vec3(hx / len * b, dy, hz / len * b));
    }

    /** GrimCollide — see the class note. */
    private void grimCollide() {
        if (mc.level == null || mc.player.input.getMoveVector().equals(Vec2.ZERO)) return;

        AABB box = mc.player.getBoundingBox().inflate(shrinkBox.getNum());
        // Living things only, no armour stands — and not our own ghosts, which the server has never
        // heard of, so a boost off one is a boost Grim never allowed.
        long touching = mc.level.getEntities(mc.player, box, en ->
                        en instanceof LivingEntity && !(en instanceof ArmorStand) && !(en instanceof GhostPlayer))
                .stream()
                .filter(en -> box.intersects(en.getBoundingBox()))
                .count();
        if (touching == 0) return;

        double yaw = Math.toRadians(mc.player.getYRot());
        double boost = boostSpeed.getNum() * touching;
        mc.player.push(-Math.sin(yaw) * boost, 0.0, Math.cos(yaw) * boost);
    }

    private boolean key(net.minecraft.client.KeyMapping k) {
        return k.isDown();
    }
}
