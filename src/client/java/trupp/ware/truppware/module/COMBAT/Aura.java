package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundSwingPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import trupp.ware.util.GhostPlayer;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;
import trupp.ware.event.Event;
import trupp.ware.event.events.*;
import trupp.ware.interfaces.IKeyMappingExt;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.modules.MOVEMENT.Fly;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.DirectionalInput;
import trupp.ware.util.GrimUse;
import trupp.ware.util.RaycastUtil;
import trupp.ware.util.RotationUtil;
import trupp.ware.util.TimerUtil;
import trupp.ware.util.aim.AimModel;
import trupp.ware.util.aim.NeuralAim;

import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;

public class Aura extends Module {

    private final Minecraft mc = Minecraft.getInstance();
    private final Random random = new Random();
    private final TimerUtil attackTimer = new TimerUtil();
    private final TimerUtil critTimer   = new TimerUtil();
    private long   currentDelay = 0;
    private long   nextAttackAt = 0;   // accumulator timestamp for the next allowed attack (ms)
    private double lastCps      = 0;

    private float   yawVelocity   = 0f;
    private float   pitchVelocity = 0f;
    private boolean smoothingOut  = false;

    private boolean inCrit       = false;
    private boolean critHit      = false;
    private long    critClickAt  = 0;
    private long    critResumeAt = 0;
    public static boolean sprintReleased = false;   // we cut forward input to drop sprint for a crit (TargetStrafe reads it)
    /** One click-timer bypass per time off the ground, so a descent fires a crit and not a burst. */
    private boolean critArmed = true;

    private long nextOffsetChange = 0;
    private float currentSpeedMult = 1.0f;

    // Smooth aim-point wander, expressed as ANGLES/FRACTIONS rather than a positional offset. A fixed
    // positional lateral offset turns into a huge yaw the moment you're point-blank (a 0.16-block
    // offset over a 0.3-block separation is ~28 deg) — that's what made the aim spin a whole turn to
    // reach someone right beside you. Driving the wander as a fraction of how big the target looks
    // keeps it a few degrees at every range, so it never spins and always stays on the body.
    private float  aimYawOff;          // horizontal wander, fraction of the target's angular half-width [-0.6..0.6]
    private float  aimYawAnchor;       // value aimYawOff eases toward
    private double aimHeight = 0.6;    // vertical aim point, fraction of hitbox height (chest..head)
    private double aimHeightAnchor = 0.6;

    // --- Human aim model: discrete min-jerk submovements (ballistic flick -> corrective settles ->
    //     closed-loop tracking), a reaction delay before big flicks, and band-limited hand tremor.
    //     This reproduces the accelerate-peak-decelerate velocity profile of a real hand, which is
    //     what ML/heuristic aim checks key on, while still settling tight on the target (accurate). ---
    private float moveStartYaw, moveStartPitch;   // where the current submovement began
    private float moveEndYaw,   moveEndPitch;     // point captured when it began (ballistic target)
    private long  moveStartMs;                    // when it began (ms)
    private long  moveDurMs;                      // its planned duration (ms)
    private boolean moving;                        // a ballistic submovement is in flight
    private boolean reacting;                      // counting down a reaction delay before a flick
    private long  reactUntil;                     // flick may start once now >= this
    private double tremorPhase1, tremorPhase2;     // band-limited tremor oscillator phases
    private long  lastFrameMs;                     // previous frame time, for tremor dt

    public static boolean lookingAt;

    // BlockHit state
    private long nextBlockTime = 0L;
    private long unblockTime   = 0L;
    private boolean blocking   = false;
    private boolean lastAttacking = false;

    // Watchdog blockhit state
    private int watchdogBlockTicks = 0;

    public static boolean attacking;
    public static boolean targetInRange;
    public static LivingEntity currentTarget;         // the entity Aura is currently locked onto (null if none)
    public static boolean currentTargetInRange;   // true when currentTarget is within actual attack range
    public static float   yaw, pitch;
    public static boolean enabled;
    public static boolean rotationReleased = true;

    private static final double GRIM_GCD = 0.009600000008940697D;

    public BooleanSetting team = new BooleanSetting("ignore team", true);
    public NumberSetting range    = new NumberSetting("Range",    1,   10,  5,   0.1);
    public NumberSetting preRange = new NumberSetting("PreRange", 0,   3,   1.0, 0.1);
    public NumberSetting minCPS   = new NumberSetting("MinCPS",   1,   20,  8,   1);
    public NumberSetting maxCPS   = new NumberSetting("MaxCPS",   1,   20,  14,  1);
    /**
     * How hard the Human aim snaps. HIGHER IS FASTER — 1.0 is a near-instant flick, low values are a
     * slow, lazy drag. If it feels too quick at the top of the slider, come DOWN, not up.
     * Neural: how much of a miss gets pulled back onto the hitbox each tick — 1.0 = every settled
     * tick on the body (pair with HitChance 100 for every swing to land), still moving like you.
     */
    public NumberSetting strength = new NumberSetting("Strength", 0.1, 1.0, 0.15, 0.01);
    /**
     * Human = flicks, tremor and reaction delay. Instant = on target the same frame, every frame.
     * Neural = your own aim, learned by AimRecorder (falls back to Human until one is trained).
     */
    public ModeSetting rotMode = new ModeSetting("RotMode", List.of("Human", "Instant", "Neural"));
    /** Neural: the per-engagement state that feeds the trained aim. */
    private final NeuralAim neural = new NeuralAim();
    /** Shed sprint on the way up so jump hits actually crit. Costs a little forward momentum. */
    public BooleanSetting crits = new BooleanSetting("Crits", true);
    public NumberSetting blockMin = new NumberSetting("BlockMin", 1,   20,  8,   1);
    public NumberSetting blockMax = new NumberSetting("BlockMax", 1,   20,  12,  1);
    public BooleanSetting blockHit = new BooleanSetting("BlockHit", true);
    /**
     * Watchdog: open every exchange with a hit. No block on someone until the first hit has gone out
     * on them, and that first hit goes the moment you're aimed — no waiting for the click timer.
     */
    public BooleanSetting firstHit = new BooleanSetting("FirstHit", true);
    /**
     * Watchdog: how often (%) the block goes up behind a hit when the next hit is under two ticks off
     * — that hit then waits for it (hit, block, let go, hit needs two). With more time than that it
     * always blocks. 0 = never costs a hit, 100 = block after every hit.
     */
    public NumberSetting blockChance = new NumberSetting("BlockChance", 0, 100, 50, 5);
    // Normal / Watchdog = sword block-hit (Hypixel only — these FLAG Grim, by design).
    // Shield = Grim-safe: hold an offhand shield and attack with the mainhand while it's up.
    public ModeSetting blockMode = new ModeSetting("BlockMode", List.of("Shield", "Watchdog", "Normal", "Spam"));
    public BooleanSetting moveFix  = new BooleanSetting("MoveFix",  true);
    public BooleanSetting mode1_21 = new BooleanSetting("1.21Mode", false);
    public BooleanSetting antiBot  = new BooleanSetting("AntiBot", false);
    // % of swings that actually connect. The rest are genuine whiffs (arm swings, no damage), so a
    // perfect 100%-hit pattern never shows up — that robotic tell is what gets a legit-aim flagged.
    public NumberSetting hitChance = new NumberSetting("HitChance", 1, 100, 92, 1);
    // Hard cap on how far up/down the aim tilts. Real players don't pin the crosshair straight
    // down/up in a fight — a dead-centre steep pitch (esp. point-blank / on top of someone) is the
    // obvious killaura tell. 90 = no cap (vanilla full range).
    public NumberSetting maxPitch = new NumberSetting("MaxPitch", 30, 90, 75, 1);
    // How fast the vertical aim moves relative to the horizontal. <1 makes pitch lag yaw (a real
    // hand snaps left/right and the wrist catches the up/down a beat later). 1 = pitch keeps pace.
    public NumberSetting pitchSpeed = new NumberSetting("PitchSpeed", 0.2, 1.0, 0.6, 0.05);
    // Raycast: ON = only swing when the silent-aim ray actually lands on the target's hitbox with a
    // clear line of sight (legit — won't hit through walls or when the aim isn't on them yet). OFF =
    // attack on range alone (aggressive; ignores aim/line-of-sight).
    public BooleanSetting raycast = new BooleanSetting("Raycast", true);
    /**
     * Keep attacking while you eat or drink. Normally a swing waits for the bite to finish, and the
     * block-hit's key/packet handling would cut a meal short. With this on, the hits keep coming and
     * nothing Aura does releases the item you're eating. A vanilla client can't swing mid-bite, so a
     * strict anticheat (Grim) can flag it.
     */
    public BooleanSetting eatAttack = new BooleanSetting("EatAttack", false);
    // Smarter target picking (ported from the 1.8 aura). Sort = how to choose among several in-range
    // players: nearest, lowest health, least hurt-time (most attackable), or closest to your crosshair.
    public ModeSetting sort = new ModeSetting("Sort", List.of("Distance", "Health", "HurtTime", "FOV"));
    // FOV cone: only lock players within this many degrees of where you're really looking. 360 = off.
    public NumberSetting fov = new NumberSetting("FOV", 30, 360, 360, 5);
    // Targets: who Aura goes for. Mobs = hostile ones (zombies, skeletons, creepers, slimes, endermen,
    // piglins...). Animals = passive ones (cows, pigs, sheep, horses, wolves...), never your own pets.
    public BooleanSetting players = new BooleanSetting("Players", true);
    public BooleanSetting mobs    = new BooleanSetting("Mobs", false);
    public BooleanSetting animals = new BooleanSetting("Animals", false);

    /** The one Aura — its {@code toggled} is the truth even when a config turned it on (no onEnable). */
    public static Aura instance;

    public Aura() {
        super("Aura", Category.COMBAT, "Attacks nearest target", 0);
        addSettings(range, preRange, minCPS, maxCPS, rotMode, strength, crits, hitChance, maxPitch, pitchSpeed, raycast, sort, fov, players, mobs, animals, blockHit, blockMode, firstHit, blockChance, blockMin, blockMax, moveFix, mode1_21, team, antiBot, eatAttack);
        instance = this;
    }

    /**
     * Heuristic anti-bot: server-spawned "aura bots" (the fake players that fly around to bait a
     * hit) almost always lack a tab-list (player-info) entry, and often have an abnormal hitbox.
     * Real players are in the tab list with a normal-sized body.
     */
    public static boolean isBot(AbstractClientPlayer p) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.getConnection() == null) return false;
        // Not in the tab list -> almost certainly a fake/bot player.
        if (mc.getConnection().getPlayerInfo(p.getUUID()) == null) return true;
        // Weird hitbox (too small / squashed). Normal player is ~0.6 x 1.8.
        if (p.getBbWidth() < 0.5f || p.getBbHeight() < 1.6f) return true;
        return false;
    }

    private LivingEntity getTarget() {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null) {
            targetInRange = false;
            return null;
        }

        Vec3 eyePos = player.getEyePosition(1.0f);
        double acquireRange = range.getNum() + preRange.getNum();

        // Players only: the player list is all there is to look through. Mobs or animals too: every
        // entity around.
        Iterable<? extends Entity> pool = mobs.isEnabled() || animals.isEnabled()
                ? mc.level.entitiesForRendering() : mc.level.players();
        Comparator<LivingEntity> order = targetComparator(eyePos);
        LivingEntity target = null;
        for (Entity en : pool) {
            if (!(en instanceof LivingEntity le) || !validTarget(player, le)) continue;
            if (boxDist(eyePos, le) > acquireRange) continue;
            if (fov.getNum() < 360 && angleToTarget(eyePos, le) > fov.getNum()) continue;
            if (target == null || order.compare(le, target) < 0) target = le;
        }

        targetInRange = target != null;
        currentTarget = target;
        currentTargetInRange = inAttackRange(target);
        return target;
    }

    /**
     * One of the kinds picked in Targets, alive and not invisible. Players: "ignore team" ON skips your
     * own team (OFF attacks everyone), AntiBot skips the server's bait bots. Animals: never your pets.
     */
    private boolean validTarget(LocalPlayer self, LivingEntity e) {
        if (e == self || e.isDeadOrDying() || e.isInvisible() || e instanceof GhostPlayer) return false;
        if (e instanceof Player p) {
            if (!players.isEnabled() || p.isSpectator()) return false;
            if (antiBot.enabled && p instanceof AbstractClientPlayer acp && isBot(acp)) return false;
            return !team.enabled || !isTeammate(self, p);
        }
        if (e instanceof Enemy) return mobs.isEnabled();
        if (e instanceof Animal a) return animals.isEnabled() && !(a instanceof TamableAnimal pet && pet.isOwnedBy(self));
        return false;
    }

    /** Orders candidate targets by the chosen Sort mode, with distance as the tiebreaker (so equal
     *  health/hurt-time still prefers the closer one). */
    private Comparator<LivingEntity> targetComparator(Vec3 eye) {
        Comparator<LivingEntity> c;
        switch (sort.getCurrentMode()) {
            case "Health":   c = Comparator.comparingDouble(p -> p.getHealth());        break; // lowest HP first
            case "HurtTime": c = Comparator.comparingInt(p -> p.hurtTime);              break; // least invuln first
            case "FOV":      c = Comparator.comparingDouble(p -> angleToTarget(eye, p)); break; // nearest crosshair
            default:         c = Comparator.comparingDouble(p -> boxDist(eye, p));       break; // Distance
        }
        return c.thenComparingDouble(p -> boxDist(eye, p));
    }

    /** Angle (degrees) between where we're REALLY looking (the crosshair) and the direction to the
     *  target's centre. Used for the FOV cone and the FOV sort. */
    private double angleToTarget(Vec3 eye, LivingEntity p) {
        Vec3 to = p.getBoundingBox().getCenter().subtract(eye);
        if (to.lengthSqr() < 1.0e-6) return 0.0;
        to = to.normalize();
        double yawR   = Math.toRadians(mc.player.getYRot());
        double pitchR = Math.toRadians(mc.player.getXRot());
        Vec3 look = new Vec3(-Math.sin(yawR) * Math.cos(pitchR), -Math.sin(pitchR), Math.cos(yawR) * Math.cos(pitchR));
        double dot = Math.max(-1.0, Math.min(1.0, to.dot(look)));
        return Math.toDegrees(Math.acos(dot));
    }

    /**
     * Are we and {@code other} on the same team? Uses the scoreboard team (vanilla alliance) and, as
     * a fallback for servers that just colour each team's names, a matching real team colour.
     */
    public static boolean isTeammate(Player self, Player other) {
        if (self.isAlliedTo(other)) return true;                 // same scoreboard team

        net.minecraft.world.scores.Team myTeam = self.getTeam();
        net.minecraft.world.scores.Team theirTeam = other.getTeam();
        if (myTeam != null && theirTeam != null) {
            net.minecraft.ChatFormatting c = myTeam.getColor();
            if (c != null && c.isColor() && c != net.minecraft.ChatFormatting.WHITE
                    && c == theirTeam.getColor()) {
                return true;                                     // same team colour
            }
        }
        return false;
    }

    private boolean inAttackRange(LivingEntity target) {
        if (target == null || mc.player == null) return false;
        Vec3 eye = mc.player.getEyePosition(1.0f);
        return boxDist(eye, target) <= range.getNum();
    }

    /**
     * Forgiving "am I aimed at the target" test. Instead of a hair-thin entity raycast (which
     * misses whenever the human-like aim jitter lands a pixel off the hitbox), this clips a ray
     * from the eye along the silent-aim yaw/pitch against the TARGET'ds bounding box inflated by a
     * small margin, then checks no block is in the way. Much more reliable, so it actually swings
     * when you're visibly looking at them.
     */
    private boolean lookingAtTarget(LivingEntity target) {
        if (mc.player == null || mc.level == null || target == null) return false;

        Vec3 eye = mc.player.getEyePosition(1.0f);
        double reach = range.getNum();   // ray length = the range: nothing beyond it can be a hit

        // Use the EXACT silent-aim direction we send to the server.
        // Build the ray from the rotation the SERVER has — not our internal aim — so this measures
        // exactly what the server will measure.
        double yawR   = Math.toRadians(RotationUtil.serverYaw);
        double pitchR = Math.toRadians(RotationUtil.serverPitch);
        double lx = -Math.sin(yawR) * Math.cos(pitchR);
        double ly = -Math.sin(pitchR);
        double lz =  Math.cos(yawR) * Math.cos(pitchR);
        Vec3 end = eye.add(lx * reach, ly * reach, lz * reach);

        // Test against a SLIGHTLY SHRUNK hitbox. The server raycasts the rotation we send dwaagainst
        // the REAL box (plus its own small tolerance), so by only counting a hit when our aim is
        // solidly INSIDE the real box, the serdver is guaranteed to agree — no hitbox flags. (The
        // old code inflated the box, which let a swing fire up to 0.05 OUTSIDE the real body, which
        // is exactly what anticheats flag.)
        if (target.getBoundingBox().contains(eye)) return true;   // point-blank, ray starts inside
        AABB box = target.getBoundingBox().inflate(-0.001);
        if (box.contains(eye)) return true;

        Optional<Vec3> hit = box.clip(eye, end);
        if (hit.isEmpty()) return false;

        // EXACT reach: the distance from the eye to where the server's rotation actually enters the
        // hitbox. This is the number the server measures, so it's the number we gate on. Closest-
        // point-of-box distance (inAttackRange) is smaller than this whenever the aim isn't dead-
        // centre — that gap is what let "in range" and "actually reachable" disagree.
        if (hit.get().distanceTo(eye) > range.getNum()) return false;

        // Don't see them through walls. dwad f
        Vec3 hitPos = hit.get();
        HitResult block = mc.level.clip(new ClipContext(eye, hitPos,
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mc.player));
        if (block.getType() != HitResult.Type.BLOCK) return true;
        return block.getLocation().distanceToSqr(eye) >= hitPos.distanceToSqr(eye) - 0.01;
    }

    /**
     * True if ANY part of {@code target} is visible from our eye (no solid block fully blocking the
     * way). Checked at the head, centre and feet, so a target merely peeking counts as visible. Used
     * to gate 1.8 pre-range clicking — so it never swings into a wall when the target is behind blocks.
     */
    private boolean targetVisible(LivingEntity target) {
        if (mc.player == null || mc.level == null || target == null) return false;
        Vec3 eye = mc.player.getEyePosition(1.0f);
        AABB box = target.getBoundingBox();
        Vec3 c = box.getCenter();
        Vec3[] points = {
                target.getEyePosition(1.0f),                 // head
                c,                                           // centre mass
                new Vec3(c.x, box.minY + 0.1, c.z)           // feet
        };
        for (Vec3 p : points) {
            HitResult r = mc.level.clip(new ClipContext(eye, p,
                    ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mc.player));
            if (r.getType() != HitResult.Type.BLOCK) return true;   // this point is in the clear
        }
        return false;
    }

    /** Whether we're "aimed" enough to swing, honouring the Raycast toggle. Raycast ON requires the
     *  silent-aim ray to land on the hitbox (with line of sight); OFF treats us as always aimed so the
     *  attack is gated by range alone. */
    private boolean aimedAtTarget(LivingEntity target) {
        return !raycast.isEnabled() || lookingAtTarget(target);
    }

    private double boxDist(Vec3 eye, LivingEntity p) {
        double dx = Math.max(p.getBoundingBox().minX - eye.x, Math.max(0, eye.x - p.getBoundingBox().maxX));
        double dy = Math.max(p.getBoundingBox().minY - eye.y, Math.max(0, eye.y - p.getBoundingBox().maxY));
        double dz = Math.max(p.getBoundingBox().minZ - eye.z, Math.max(0, eye.z - p.getBoundingBox().maxZ));
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private void calculateRotation(LivingEntity target) {
        LocalPlayer player = mc.player;
        Vec3 eyePos = player.getEyePosition(1.0f);

        long now = System.currentTimeMillis();

        // ---- Aim point. A real player's aim wanders instead of pinning dead-centre, so we pick a
        //      fresh random wander now and then and EASE toward it (smooth, never a snap). But the
        //      wander is kept as an ANGLE, scaled to how big the target looks, NOT a fixed position
        //      on the body — a positional offset becomes a wild angle point-blank and spins the aim.
        if (now >= nextOffsetChange) {
            aimYawAnchor    = (random.nextFloat() - 0.5f) * 1.2f;            // +-0.6 of the body's half-width
            aimHeightAnchor = 0.52 + random.nextDouble() * 0.32;            // chest..head, fraction of height
            nextOffsetChange = now + 380 + (long) (random.nextDouble() * 620);
        }
        aimYawOff += (aimYawAnchor - aimYawOff) * 0.05f;                     // smooth horizontal wander
        aimHeight += (aimHeightAnchor - aimHeight) * 0.05;                  // smooth vertical wander

        // Yaw aims at the target's CENTRE LINE (x,z) — always well-defined — plus the small angular
        // wander; pitch aims at the wandering height. distXZ is floored so a point-blank target can't
        // blow the pitch (and the centre line keeps the yaw stable) — no more 360s when you're beside them.
        double dx     = target.getX() - eyePos.x;
        double dz     = target.getZ() - eyePos.z;
        double aimY   = target.getY() + target.getBbHeight() * aimHeight;
        double dy     = aimY - eyePos.y;
        double distXZ = Math.sqrt(dx * dx + dz * dz);

        float maxP = (float) maxPitch.getNum();
        float truePitch = (float) (-Math.toDegrees(Math.atan2(dy, Math.max(distXZ, 0.15))));
        truePitch = clamp(truePitch, -maxP, maxP);

        float trueYaw;
        if (distXZ < 0.08) {
            // Essentially standing inside them: the horizontal angle is undefined, so don't chase it
            // (that's the degenerate case that spins). Hold the current yaw.
            trueYaw = this.yaw;
        } else {
            float centerYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
            // Half the target's apparent width in degrees -> the wander (a fraction of it) is a few
            // degrees up close and less at range, always landing inside the body. Accurate everywhere.
            float halfAngle = (float) Math.toDegrees(Math.atan2(target.getBbWidth() * 0.5, distXZ));
            trueYaw = centerYaw + aimYawOff * halfAngle;
        }

        // ---- Angular error from where we currently aim to that point. ----
        float errYaw   = wrapDegrees(trueYaw - this.yaw);
        float errPitch = truePitch - this.pitch;
        float err      = (float) Math.sqrt(errYaw * errYaw + errPitch * errPitch);

        float baseYaw, basePitch;

        // INSTANT: land on the target this frame and stop. No flick planning, no tremor, no reaction
        // delay — the aim is simply already there, so a hit can never be lost to a rotation that had
        // not arrived yet. Obviously the least human option there is; it is here for when landing
        // every hit matters more than looking like a person.
        //
        // Still stepped rather than assigned, and still GCD-snapped: this.yaw accumulates the way a
        // real client's does, so writing a wrapped angle onto it would leap ~360 on the wire, and an
        // off-grid value is its own giveaway regardless of how fast the turn was.
        if (rotMode.getCurrentMode().equals("Instant")) {
            moving = false;
            reacting = false;
            float ny = this.yaw + errYaw;
            float np = clamp(this.pitch + errPitch, -90f, 90f);
            ny -= ny % GRIM_GCD;
            np -= np % GRIM_GCD;
            this.yaw = ny;
            this.pitch = np;
            return;
        }

        // Below TRACK we follow continuously (closed-loop, always moving); a bigger gap is a quick
        // flick. Only a GENUINELY large gap (fresh target / big reposition) gets an occasional, short
        // reaction — and even then the aim keeps creeping, never freezing, so it's always rotating.
        final float TRACK_THRESH = 10.0f;
        final float BIG_THRESH   = 28.0f;

        if (moving) {
            // Ballistic submovement to the point captured when the flick began. It ramps up quickly
            // from rest, then HOLDS a high speed across the travel and only eases off in the final
            // stretch — the way a real fast flick covers most of the distance at speed and brakes
            // just as it arrives, instead of coasting down the whole way in. Smooth ramps at both
            // ends keep the acceleration continuous (no robotic jerk for ML checks to catch).
            float tau = moveDurMs <= 0 ? 1f : clamp((now - moveStartMs) / (float) moveDurMs, 0f, 1f);
            baseYaw   = moveStartYaw + wrapDegrees(moveEndYaw - moveStartYaw) * flickEase(tau);
            // Pitch runs a beat behind yaw (PitchSpeed), on the same profile so it's smooth too.
            float tauP = clamp(tau * (float) pitchSpeed.getNum(), 0f, 1f);
            basePitch  = moveStartPitch + (moveEndPitch - moveStartPitch) * flickEase(tauP);
            if (tau >= 1f) moving = false;
        } else if (err <= TRACK_THRESH) {
            // Locked on: closed-loop micro-tracking. Cover a chunk of the (small) error each frame so
            // we sit tight on a strafing target — this is what keeps the aim accurate between flicks.
            reacting = false;
            float fy = 0.36f + random.nextFloat() * 0.22f;   // snappier -> stays glued -> swings far more
            float fp = fy * (float) pitchSpeed.getNum();   // vertical correction gentler than yaw
            baseYaw   = this.yaw   + errYaw   * fy;
            basePitch = this.pitch + errPitch * fp;
        } else if (err > BIG_THRESH) {
            // Large gap: a real player sometimes reacts before a big flick, but not every time. Only
            // occasionally arm a SHORT reaction, and creep toward the target meanwhile (no dead pause).
            if (!reacting && random.nextFloat() < 0.35f) {
                reacting = true; reactUntil = now + 40 + (long) (random.nextDouble() * 90);
            }
            if (reacting && now < reactUntil) {
                baseYaw   = this.yaw   + errYaw   * 0.14f;                 // keep rotating, just slowly
                basePitch = this.pitch + errPitch * 0.14f * (float) pitchSpeed.getNum();
            } else {
                planFlick(now, errYaw, errPitch, err);
                reacting = false;
                baseYaw = this.yaw; basePitch = this.pitch;               // the flick takes over next frame
            }
        } else {
            // Moderate gap (the bulk of combat): flick immediately, no reaction -> continuous motion.
            planFlick(now, errYaw, errPitch, err);
            baseYaw = this.yaw; basePitch = this.pitch;
        }

        // ---- Physiological hand tremor: band-limited (~9 & ~11 Hz sinusoids), NOT white noise, so
        //      the frequency content matches a real hand. Tiny amplitude (well inside the hitbox),
        //      growing slightly with motion and fading when settled. ----
        float dt = (lastFrameMs == 0L) ? 0.016f : Math.min(0.05f, (now - lastFrameMs) / 1000f);
        lastFrameMs = now;
        tremorPhase1 += 2.0 * Math.PI * 9.0  * dt;
        tremorPhase2 += 2.0 * Math.PI * 11.3 * dt;
        float amp = 0.035f + 0.06f * Math.min(1f, err / 30f);
        baseYaw   += (float) (Math.sin(tremorPhase1) * amp + Math.sin(tremorPhase2) * amp * 0.5);
        basePitch += (float) (Math.cos(tremorPhase1 * 1.07) * amp * 0.55);

        // Snap to the rotation GCD (consecutive deltas stay GCD multiples -> no GcdRotation flag).
        float newYaw   = baseYaw;
        float newPitch = basePitch;
        newYaw   -= newYaw   % GRIM_GCD;
        newPitch -= newPitch % GRIM_GCD;

        this.yaw   = newYaw;
        this.pitch = clamp(newPitch, -90f, 90f);
    }

    /**
     * Flick position profile s(t), 0->1. Unlike a symmetric min-jerk (which starts braking at the
     * halfway point, so you feel it slow the whole way in), this holds a near-constant high speed
     * across the middle of the travel and only decelerates in the final stretch: a quick ease-in from
     * rest, a fast plateau, then a short ease-out as it lands on the target. The ease ramps are
     * smoothstep, so acceleration stays continuous at both ends (no detectable jerk).
     */
    private float flickEase(float t) {
        if (t <= 0f) return 0f;
        if (t >= 1f) return 1f;
        final float a = 0.16f;                       // accel fraction: quick speed-up from rest
        final float d = 0.22f;                       // decel fraction: short, at the very end ("over them")
        final float plateauEnd = 1f - d;
        final float n = 1f - 0.5f * a - 0.5f * d;    // area under the velocity profile (normaliser)
        float area;
        if (t < a) {
            area = rampArea(t / a) * a;                                       // within the accel ramp
        } else if (t < plateauEnd) {
            area = 0.5f * a + (t - a);                                        // accel done + plateau so far
        } else {
            float td = (t - plateauEnd) / d;                                  // progress through the decel ramp
            area = 0.5f * a + (plateauEnd - a) + (td - rampArea(td)) * d;
        }
        return area / n;
    }

    /** Integral of the smoothstep velocity ramp u^2(3-2u) from 0..x (x in [0,1]) = x^3 - 0.5 x^4. */
    private float rampArea(float x) {
        return x * x * x - 0.5f * x * x * x * x;
    }

    /** Begin a ballistic submovement toward the current error. It undershoots only slightly so a
     *  natural corrective follows without dragging, and — crucially — sizes the duration by the LOG
     *  of the distance (Fitts's law), not linearly: a full 180 turn-around takes only a little longer
     *  than a 60, so spinning to face someone behind you is quick instead of a slow grind. Capped so
     *  it can never take "forever", and scaled by the Strength knob. */
    private void planFlick(long now, float errYaw, float errPitch, float err) {
        float cover = 0.90f + random.nextFloat() * 0.07f;               // land 90-97% (small correction)
        moveStartYaw   = this.yaw;
        moveStartPitch = this.pitch;
        moveEndYaw     = this.yaw   + errYaw   * cover;
        moveEndPitch   = this.pitch + errPitch * cover;

        float strengthMul = 1.9f - 1.5f * (float) strength.getNum();   // higher Strength -> shorter
        // Logarithmic growth: big angles cost only a bit more time than small ones (a 180 ~ 230ms at
        // default Strength, a 45 ~ 160ms), so turn-arounds are fast yet still ease in/out smoothly.
        float dur = (55f + 55f * (float) Math.log1p(err / 12.0)) * Math.max(0.30f, strengthMul);
        dur = Math.min(dur, 420f * Math.max(0.30f, strengthMul));        // hard cap -> never drags
        moveDurMs   = (long) dur + (long) (random.nextDouble() * 40);    // organic spread
        moveStartMs = now;
        moving      = true;
    }

    /** RotMode Neural, with a trained aim to use, that hasn't lost this target. */
    private boolean neuralAim() {
        return rotMode.getCurrentMode().equals("Neural") && AimModel.COMBAT.get() != null && !neural.failed();
    }

    private boolean smoothBackToPlayer() {
        if (mc.player == null) return true;

        float realYaw   = mc.player.getYRot();
        float realPitch = mc.player.getXRot();

        float yawDiff   = wrapDegrees(realYaw   - yaw);
        float pitchDiff = realPitch - pitch;

        if (Math.abs(yawDiff) < 1.5f && Math.abs(pitchDiff) < 1.5f) {
            yaw   = realYaw;
            pitch = realPitch;
            yawVelocity   = 0f;
            pitchVelocity = 0f;
            return true;
        }

        float yawSpeed   = Math.min(Math.abs(yawDiff)   * 0.35f, 8.0f);
        float pitchSpeed = Math.min(Math.abs(pitchDiff) * 0.35f, 8.0f);

        float yawAccel   = yawDiff   > 0 ? yawSpeed   : -yawSpeed;
        float pitchAccel = pitchDiff > 0 ? pitchSpeed : -pitchSpeed;

        yawVelocity   = yawVelocity   * 0.35f + yawAccel   * 0.65f;
        pitchVelocity = pitchVelocity * 0.35f + pitchAccel * 0.65f;

        if (Math.abs(yawVelocity)   > Math.abs(yawDiff))   yawVelocity   = yawDiff;
        if (Math.abs(pitchVelocity) > Math.abs(pitchDiff)) pitchVelocity = pitchDiff;

        float newYaw   = yaw   + yawVelocity;
        float newPitch = pitch + pitchVelocity;

        newYaw   -= newYaw   % GRIM_GCD;
        newPitch -= newPitch % GRIM_GCD;

        yaw   = newYaw;
        pitch = clamp(newPitch, -90f, 90f);
        return false;
    }

    private long generateDelay() {
        double min = Math.min(minCPS.getNum(), maxCPS.getNum());
        double max = Math.max(minCPS.getNum(), maxCPS.getNum());

        // nextDouble(min, max) throws if min >= max, so handle the equal case.
        double cps = (max - min) < 0.01 ? min : ThreadLocalRandom.current().nextDouble(min, max);
        if (lastCps != 0) {
            double drift = ThreadLocalRandom.current().nextDouble(-0.5, 0.5);
            cps = Math.max(min, Math.min(max, lastCps + drift));
        }
        lastCps = cps;
        if (cps < 0.1) cps = 0.1;

        long delay = (long) (1000.0 / cps);
        delay += ThreadLocalRandom.current().nextLong(-3, 4);
        return Math.max(1, delay);
    }

    /** True when it's time to attack again. Timing uses an ACCUMULATOR ({@link #nextAttackAt}) so the
     *  average CPS matches the setting even though attacks can only land on 50ms ticks — without this
     *  a 14-CPS delay (71ms) always rounded up to the next tick (100ms = 10 CPS), capping you at 10. */
    private boolean canAttack() {
        return System.currentTimeMillis() >= nextAttackAt;
    }

    /** Schedule the next attack by ADVANCING the target time by the delay (not resetting to now), so
     *  the timing error carries over and the real average CPS hits the setting. */
    private void scheduleNextAttack() {
        long now = System.currentTimeMillis();
        long d = generateDelay();
        nextAttackAt += d;
        if (nextAttackAt <= now) nextAttackAt = now + d;   // fell behind (idle/lag) -> resync
    }

    /**
     * Hit-chance roll, evaluated once per click. True = this click deals damage; false = a clean
     * whiff (no attack packet, so there's no reach/hitbox event for the server to validate). The arm
     * still swings either way — see {@link #clickAttack} — so a miss never interrupts the clicking.
     */
    private boolean rollHitChance() {
        double hc = hitChance.getNum();
        if (hc >= 100.0) return true;
        return random.nextDouble() * 100.0 < hc;
    }

    /**
     * Single point of truth for a click. Whenever it's CALLED the arm swings and the CPS cadence
     * advances; the attack packet (the actual damage) is sent only when {@code aimed} is true AND the
     * hit-chance roll passes — so a miss still swings, it just deals no damage. Returns true if damage
     * was dealt, so callers can chain the bits that only pair with a real hit (block-hit interact).
     *
     * <p>Whether it's called every cycle (continuous clicking) or only when on-target is the caller's
     * choice: 1.8/legacy calls it every cycle so the arm spams like a real 1.8 player; 1.21 is
     * cooldown-gated, so it's only called when we can actually hit — no extra arm-resetting clicks.
     */
    private boolean clickAttack(LivingEntity target, boolean aimed) {
        if (!claimAttackTick()) return false;
        boolean hit = aimed && rollHitChance();
        if (hit && mc.gameMode != null) mc.gameMode.attack(mc.player, target);
        mc.player.swing(InteractionHand.MAIN_HAND);
        attacking = true;
        scheduleNextAttack();
        return hit;
    }

    /** The tick our last click went out on. -1 = none yet this session.
     *  Public because slot-changing modules must know whether an attack is already sitting in this
     *  packet group — a held-item change behind one is PacketOrderE. */
    public static int lastAttackTick = -1;

    /**
     * Claim this tick for a click, at most once per tick.
     *
     * <p>The attack logic runs on the RENDER FRAME, not the tick — that is what keeps the aim and the
     * decision to swing in step. But the CPS timer is wall-clock, so at a high frame rate two clicks
     * could fall inside a single tick, and vanilla can never do that: {@code startAttack} runs once
     * per tick, so a real client emits exactly one attack-and-swing pair per tick and never two.</p>
     *
     * <p>Two pairs in one tick is what produced the NoSwing hits. The checks that pair an attack with
     * its swing are tick-scoped, so the second attack of a tick has no swing of its own left to match
     * against — and whether the timer lands two clicks in one tick depends on frame rate and phase,
     * which is exactly why it only happened sometimes. Refusing the second one restores vanilla's
     * invariant; the click is not lost, it simply goes out on the next tick, and at 20 CPS that is
     * the cadence anyway.</p>
     */
    private boolean claimAttackTick() {
        if (mc.player == null) return false;
        if (mc.player.tickCount == lastAttackTick) return false;
        lastAttackTick = mc.player.tickCount;
        return true;
    }

    private void resetCrit() {
        if (mc.player != null)
            ((IKeyMappingExt) mc.options.keyUp).truppware$setPressed(true);
        inCrit  = false;
        critHit = false;
    }

    /** Re-press the forward key if we released it to drop sprint for a crit, so movement resumes. */
    private void restoreForward() {
        if (sprintReleased) {
            if (mc.player != null) ((IKeyMappingExt) mc.options.keyUp).truppware$setPressed(true);
            sprintReleased = false;
        }
    }

    private long getBlockDelay() {
        double min = Math.min(blockMin.getNum(), blockMax.getNum());
        double max = Math.max(blockMin.getNum(), blockMax.getNum());
        double cps = ThreadLocalRandom.current().nextDouble(min, max);
        return (long) (1000D / cps);
    }

    /** Eating or drinking right now — what EatAttack keeps us from interrupting. */
    private boolean eating() {
        if (mc.player == null || !mc.player.isUsingItem()) return false;
        var anim = mc.player.getUseItem().getUseAnimation();
        return anim == net.minecraft.world.item.ItemUseAnimation.EAT || anim == net.minecraft.world.item.ItemUseAnimation.DRINK;
    }

    /** EatAttack is on and you're mid-meal: Aura must leave the use key and use packets alone. */
    private boolean protectMeal() {
        return eatAttack.isEnabled() && eating();
    }

    private void stopBlocking() {
        nextBlockTime = 0L;   // next Spam cycle taps immediately instead of waiting out a stale gap
        if (!blocking) return;
        // Watchdog block Grim still counts, and our client isn't running a use (so vanilla won't
        // release it): drop it on the server too, or it stays up after the fight.
        if (GrimUse.using() && blockMode.getCurrentMode().equals("Watchdog")
                && mc.player != null && !mc.player.isUsingItem()) {
            sendRelease();
        }
        KeyMapping useKey = mc.options.keyUse;
        // EatAttack: if you're holding right click with food (not a sword), that's your meal, not our
        // block — leave the key held. Releasing it here is what used to cut eating short.
        boolean keep = eatAttack.isEnabled() && mc.player != null && mc.mouseHandler.isRightPressed()
                && !mc.player.getMainHandItem().is(net.minecraft.tags.ItemTags.SWORDS);
        if (useKey instanceof IKeyMappingExt ext) ext.truppware$setPressed(keep);
        blocking = false;
        watchdogBlocking = false;   // NoSlow reads this to know the sword block is up
    }


    private void handleNormalBlockHit(LivingEntity target) {
        if (mc.player == null) return;
        long now = System.currentTimeMillis();

        // Release during swing so our hits register
        if (mc.player.swingTime >= 1 && mc.player.swingTime <= 2) {
            stopBlocking();
            return;
        }

        // Just attacked — start fresh block cycle
        boolean justAttacked = attacking && !lastAttacking;
        lastAttacking = attacking;

        if (justAttacked && !blocking && now >= nextBlockTime) {
            KeyMapping useKey = mc.options.keyUse;
            if (useKey instanceof IKeyMappingExt ext) {
                ext.truppware$setPressed(true);
                blocking = true;
            }
            unblockTime   = now + ThreadLocalRandom.current().nextLong(75, 110);
            nextBlockTime = now + getBlockDelay();
            return;
        }

        if (blocking) {
            KeyMapping useKey = mc.options.keyUse;
            if (useKey instanceof IKeyMappingExt ext) ext.truppware$setPressed(true);
        }

        if (blocking && now >= unblockTime) {
            stopBlocking();
        }

        if (mc.player.swingTime <= 2 || mc.player.swingTime > 5) return;
        if (blocking || now < nextBlockTime) return;

        KeyMapping useKey = mc.options.keyUse;
        if (useKey instanceof IKeyMappingExt ext) {
            ext.truppware$setPressed(true);
            blocking = true;
        }

        unblockTime   = now + ThreadLocalRandom.current().nextLong(75, 110);
        nextBlockTime = now + getBlockDelay();
    }


    /**
     * Watchdog: 0 = as usual, 1 = let go last tick, the swing goes this tick,
     * 2 = the block couldn't go up beside last tick's swing, so it goes up now, on its own.
     */
    private int wdPhase = 0;
    /** Watchdog: put the block back up right after this tick's swing — if there's time for it. */
    private boolean wdReblock = false;
    /** Watchdog FirstHit: the target the opening hit has landed on (no block on anyone else yet). */
    private int wdOpenedOn = Integer.MIN_VALUE;
    /** Watchdog FirstHit: this tick is an opening swing — block only if it actually went out. */
    private boolean wdOpening = false;

    /**
     * Watchdog block-hit — what a player block-hitting by hand does, in the packet order Grim allows.
     *
     * <p>Hit, block, let go, hit. The block goes up straight behind a swing — as the packets a vanilla
     * right click ON THE TARGET sends: interact, interact, use — comes down on a tick of its own the
     * tick before the next swing is due, and the swing goes out on time. Grim reads that exact order as
     * legal after an attack (PacketOrderJ wants the interaction; MultiActionsA/E want no hit or swing
     * while the use is running; PacketOrderI wants the release on its own tick).</p>
     *
     * <p>The block only goes up behind a swing that actually went out — always when the next one is two
     * ticks off or more, which costs nothing; closer than that, BlockChance of the time, and that next
     * swing waits for it ({@link #wdRoom}).</p>
     *
     * <p>"Blocking" is Grim's opinion, not ours: {@link GrimUse} works it out from what really crosses
     * the wire — NoSlow's swaps and uses, the server's echoes that can undo a release, all of it. While
     * it says so, nothing swings, and coming down again is just another release (a tick later).</p>
     *
     * <p>The block is never put up with vanilla's own right click. Vanilla re-picks what you're
     * aiming at mid-tick, after Aura's turn — and a right click that lands on the ground behind them
     * is a BLOCK click in the same tick as the attack (MultiActionsF), one on nothing is a bare use
     * after an attack (PacketOrderJ), one on somebody else is a second target (MultiInteractA). So
     * Aura sends it itself, only when the sent rotation is truly on this target, in reach, with
     * nothing in the way; otherwise the block waits a tick, where there's no attack to clash with.</p>
     *
     * <p>Returns true when this tick must not swing.</p>
     */
    private boolean watchdogGate(LivingEntity target) {
        if (!watchdogKeyMode()) {
            wdPhase = 0;
            return false;
        }
        boolean up = blocking || GrimUse.using();
        // Only ever blocks inside Range. Out in PreRange it's plain aura: let go first, on a tick of
        // its own, then swing as normal from the next one.
        if (!inAttackRange(target)) {
            wdPhase = 0;
            wdOpenedOn = Integer.MIN_VALUE;   // out of range: the next time in opens with a hit again
            if (up) {
                wdUnblock();
                return true;
            }
            return false;
        }
        // FirstHit: open every exchange with a hit — no block on them until the first one has gone
        // out, and that one doesn't wait for the click timer, only for the aim (and 1.21's cooldown).
        // Whoever lands first in 1.8 PvP gets the combo.
        if (firstHit.isEnabled() && wdOpenedOn != target.getId()) {
            wdPhase = 0;
            if (up) {   // still up from before: down first, on its own tick
                wdUnblock();
                return true;
            }
            if (aimedAtTarget(target)) nextAttackAt = Math.min(nextAttackAt, System.currentTimeMillis());
            wdOpening = true;
            return false;
        }
        if (wdPhase == 2) {   // the block that couldn't go up beside last tick's swing
            wdPhase = 0;
            if (!up && wdRoom()) {
                wdBlockOn(target, false);
                return true;
            }
        }
        if (!up) {
            // Not blocking: swing whenever one's due; the block goes back up behind it (after
            // attackTick). Let go last tick for this one? Then if the click timer is a millisecond
            // short of it (ticks are never exactly 50 ms apart), don't waste the unblock — the average
            // CPS still holds, the timer advances from where it was due.
            if (wdPhase == 1) nextAttackAt = Math.min(nextAttackAt, System.currentTimeMillis());
            wdPhase = 0;
            wdReblock = true;
            return false;
        }
        // Blocking: let go the tick BEFORE the next hit is due, on a tick of its own, so the hit itself
        // goes out the moment it's due. If Grim still has us using after that — an echo undid the
        // release — this just comes round again: another release, then the hit.
        if (attackDue(target, true)) {
            wdUnblock();
            wdPhase = 1;
            return true;
        }
        wdHold();
        return true;
    }

    /**
     * Block behind this swing? Hit, block, let go, hit takes two ticks at the least, so with the next
     * swing that far off it costs nothing and always goes up. Closer than that it's BlockChance: the
     * block goes up and the next swing waits for it.
     */
    private boolean wdRoom() {
        return msToNextHit() >= 100 || random.nextDouble() * 100 < blockChance.getNum();
    }

    /**
     * KnockbackDisplacement: a swing is due by next tick — so the rotation this tick sends is the one
     * that swing's knockback will be aimed by. (One may have gone out this tick too; that one was
     * aimed by last tick's.)
     */
    public boolean swingNextTick() {
        LivingEntity t = currentTarget;
        return t != null && mc.player != null && inAttackRange(t) && attackDue(t, true);
    }

    /** Milliseconds until the next swing could go out: the click timer, and in 1.21 mode the cooldown. */
    private long msToNextHit() {
        long t = Math.max(0, nextAttackAt - System.currentTimeMillis());
        if (mode1_21.isEnabled() && mc.player != null) {
            float left = 1f - mc.player.getAttackStrengthScale(0f);
            t = Math.max(t, (long) (left * mc.player.getCurrentItemAttackStrengthDelay() * 50f));
        }
        return t;
    }

    /**
     * Put the block up: interact with the target (if the sent rotation is on them) then use, as a
     * vanilla right click on them would. {@code afterAttack}: this tick already has a hit in it, so
     * the use MUST come behind an interaction — if the rotation isn't cleanly on them, returns false
     * and sends nothing. Animals are never clicked: a right click on a horse, llama, camel or saddled
     * pig gets on it. Theirs goes up on a tick of its own instead.
     */
    private boolean wdBlockOn(LivingEntity target, boolean afterAttack) {
        if (mc.player == null || mc.gameMode == null) return true;
        boolean clickable = target instanceof Player || target instanceof Enemy;
        EntityHitResult hit = clickable ? wdTargetHit(target) : null;
        if (hit == null && afterAttack) return false;
        if (hit != null) {
            InteractionResult r = mc.gameMode.interactAt(mc.player, target, hit, InteractionHand.MAIN_HAND);
            if (!r.consumesAction()) r = mc.gameMode.interact(mc.player, target, InteractionHand.MAIN_HAND);
            if (r.consumesAction()) return true;   // the click went to them, not the sword — as in vanilla
        }
        mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND);
        blocking = true;
        watchdogBlocking = true;   // NoSlow reads this
        wdHold();
        return true;
    }

    /**
     * Where the rotation going out this tick enters the target's hitbox — what vanilla's own pick
     * would hand a right click. Null unless it's on them, within interaction reach, unobstructed.
     */
    private EntityHitResult wdTargetHit(LivingEntity target) {
        if (!lookingAtTarget(target)) return null;   // on the body, in Range, nothing in the way
        Vec3 eye = mc.player.getEyePosition(1.0f);
        AABB box = target.getBoundingBox();
        if (box.contains(eye)) return new EntityHitResult(target, eye);
        double yawR = Math.toRadians(RotationUtil.serverYaw), pitchR = Math.toRadians(RotationUtil.serverPitch);
        double reach = mc.player.entityInteractionRange();
        Vec3 look = new Vec3(-Math.sin(yawR) * Math.cos(pitchR), -Math.sin(pitchR), Math.cos(yawR) * Math.cos(pitchR));
        Optional<Vec3> at = box.clip(eye, eye.add(look.scale(reach)));
        return at.map(v -> new EntityHitResult(target, v)).orElse(null);
    }

    /**
     * Right click held exactly while our own client is running the use. Held, vanilla neither
     * releases a running block nor (with nothing running) fires a fresh right click every 4 ticks.
     */
    private void wdHold() {
        if (mc.options.keyUse instanceof IKeyMappingExt ext) {
            ext.truppware$setPressed(mc.player != null && mc.player.isUsingItem());
        }
    }

    /** Grim has us blocking (GrimUse): nothing may swing or hit until it's down. */
    private boolean watchdogGuard() {
        return GrimUse.blocking() && blockHit.isEnabled() && blockMode.getCurrentMode().equals("Watchdog");
    }

    /** Every outgoing packet: stop any swing or hit that would go out while Grim has us blocking. */
    private void watchdogPacket(EventPacket pe) {
        Packet<?> p = pe.getPacket();
        if ((p instanceof ServerboundSwingPacket || isAttack(p)) && watchdogGuard()) {
            pe.canceled = true;
        }
    }

    private static boolean isAttack(Packet<?> p) {
        if (!(p instanceof ServerboundInteractPacket ip)) return false;
        boolean[] attack = {false};
        ip.dispatch(new ServerboundInteractPacket.Handler() {
            @Override public void onInteraction(InteractionHand hand) { }
            @Override public void onInteraction(InteractionHand hand, Vec3 pos) { }
            @Override public void onAttack() { attack[0] = true; }
        });
        return attack[0];
    }

    /**
     * Let go of the block. Vanilla only sends the release for a use its own client is running (it
     * does that this tick, now the key's up). Grim counting a use our client isn't running — NoSlow's,
     * or one an echo put back — gets the release from us, on this tick, with nothing beside it.
     */
    private void wdUnblock() {
        boolean clientUsing = mc.player != null && mc.player.isUsingItem();
        wdKeyUp();
        if (GrimUse.using() && !clientUsing) sendRelease();
    }

    private void sendRelease() {
        if (mc.player == null || mc.player.connection == null) return;
        mc.player.connection.send(new ServerboundPlayerActionPacket(
                ServerboundPlayerActionPacket.Action.RELEASE_USE_ITEM, net.minecraft.core.BlockPos.ZERO, net.minecraft.core.Direction.DOWN));
    }

    /** BlockHit on, Watchdog mode, a sword in hand, and nothing else needing the use key right now. */
    private boolean watchdogKeyMode() {
        return blockHit.isEnabled() && blockMode.getCurrentMode().equals("Watchdog")
                && mc.player != null && mc.player.getMainHandItem().is(net.minecraft.tags.ItemTags.SWORDS)
                && !protectMeal() && mc.screen == null;
    }

    /** Right click up: our block is coming down. */
    private void wdKeyUp() {
        if (mc.options.keyUse instanceof IKeyMappingExt ext) ext.truppware$setPressed(false);
        blocking = false;
        watchdogBlocking = false;   // NoSlow reads this
    }

    /**
     * Would a swing go out this tick — or, with {@code nextTick}, by the next one — block aside?
     * Mirrors the two paths in {@link #attackTick}.
     */
    private boolean attackDue(LivingEntity target, boolean nextTick) {
        if (mc.player == null || mc.gameMode == null) return false;
        boolean timer = System.currentTimeMillis() + (nextTick ? 50 : 0) >= nextAttackAt;
        if (mode1_21.isEnabled()) {
            boolean flying = mc.player.getAbilities().flying || (Fly.instance != null && Fly.instance.toggled);
            boolean openAir = !flying && !mc.player.onGround() && !mc.player.isInWater() && !mc.player.onClimbable();
            // Next tick's swing sees this tick's movement: falling by then if we're moving down now.
            boolean falling = openAir && (mc.player.fallDistance > 0.0f || (nextTick && mc.player.getDeltaMovement().y < 0));
            if (openAir && !falling && crits.isEnabled()) return false;   // the 1.21 path holds the swing for the way down
            boolean critWindow = crits.isEnabled() && critArmed && falling && !mc.player.isSprinting();
            return (timer || critWindow) && inAttackRange(target)
                    && mc.player.getAttackStrengthScale(nextTick ? 1.0f : 0.0f) >= 1.0f && aimedAtTarget(target);
        }
        boolean los = !raycast.isEnabled() || targetVisible(target);
        return timer && los;
    }

    /**
     * SPAM block: tap right-click over and over instead of holding it, through the ordinary vanilla
     * input path — the same call a real click makes.
     *
     * <p>The key is never forced DOWN, only clicked. That is what makes this a genuine spam rather
     * than a stuck block: because keyUse reads as up, vanilla releases the item every tick on its own,
     * so each click lands on a released hand and starts a fresh use. Holding the key instead would
     * make every extra click a no-op, since vanilla skips startUseItem() while you are already using
     * something — you would get one block and silence after it.</p>
     *
     * <p>Rate comes from BlockMin/BlockMax. One tap per tick is the game's ceiling, so setting both
     * to 20 just pins it there.</p>
     */
    private void handleSpamBlockHit(LivingEntity target) {
        if (mc.player == null) return;
        if (!(mc.options.keyUse instanceof IKeyMappingExt ext)) return;

        long now = System.currentTimeMillis();
        if (now >= nextBlockTime) {
            nextBlockTime = now + Math.max(1L, getBlockDelay());
            ext.truppware$click();
        }
        // Report what the client is ACTUALLY doing rather than what we asked for — the block only
        // exists on the ticks vanilla has the use running, and NoSlow keys off this.
        blocking = mc.player.isUsingItem();
    }

    /**
     * Watchdog block driven by RAW PACKETS instead of the use key. Pressing keyUse makes the vanilla
     * client emit the use/release packet during its own input phase — a different point in the tick
     * than our attack — so we could never guarantee which Grim-tick they landed in. Sending the
     * packets ourselves, edge-triggered, from the same spot as the attack gives full control: the
     * USE goes out exactly on the BLOCK tick, the RELEASE exactly on the RELEASE tick.
     *
     * Over ViaFabric a ServerboundUseItemPacket with a sword becomes a 1.8 bFlock-place (sword block),
     * and RELEASE_USE_ITEM ends it — exactly the 1.8 block mechanic, with no client input timing.
     */
    private boolean wdBlocking = false;
    /** True while the watchdog block is held (server-side). NoSlow reads this for its sword mode. */
    public static boolean watchdogBlocking = false;
    /** True only on a "safe" blocked tick (no attack/release this tick) — when NoSlow may slot-swap. */
    public static boolean watchdogHolding = false;

    private void wdSetBlock(boolean block) {
        if (block == wdBlocking) return;                       // edge only — one packet per change
        // A RELEASE_USE_ITEM ends whatever is being used — the food included. Mid-meal, just forget
        // the block (switching off the sword already ended it server-side).
        if (!block && protectMeal()) { wdBlocking = false; watchdogBlocking = false; return; }
        if (mc.player == null || mc.player.connection == null) { wdBlocking = block; watchdogBlocking = block; return; }
        if (block) {
            mc.player.connection.send(new net.minecraft.network.protocol.game.ServerboundUseItemPacket(
                    InteractionHand.MAIN_HAND, 0, RotationUtil.serverYaw, RotationUtil.serverPitch));
        } else {
            mc.player.connection.send(new net.minecraft.network.protocol.game.ServerboundPlayerActionPacket(
                    net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action.RELEASE_USE_ITEM,
                    net.minecraft.core.BlockPos.ZERO, net.minecraft.core.Direction.DOWN));
        }
        wdBlocking = block;
        watchdogBlocking = block;
    }

    private boolean shieldUp = false;

    /** Raise/lower an OFFHAND shield via packets, edge-triggered (one packet per change). */
    private void shieldSet(boolean up) {
        if (up == shieldUp) return;
        if (!up && protectMeal()) { shieldUp = false; return; }
        if (mc.player == null || mc.player.connection == null) { shieldUp = up; return; }
        if (up) {
            mc.player.connection.send(new net.minecraft.network.protocol.game.ServerboundUseItemPacket(
                    InteractionHand.OFF_HAND, 0, RotationUtil.serverYaw, RotationUtil.serverPitch));
        } else {
            mc.player.connection.send(new net.minecraft.network.protocol.game.ServerboundPlayerActionPacket(
                    net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action.RELEASE_USE_ITEM,
                    net.minecraft.core.BlockPos.ZERO, net.minecraft.core.Direction.DOWN));
        }
        shieldUp = up;
    }

    /**
     * GRIM-SAFE block. A shield is raised once (one USE_ITEM, offhand) and you may attack with the
     * mainhand WHILE it is up — that is legal vanilla behaviour, so there is no per-hit release and
     * nothing for Grim's packet-order checks to catch. Requires a shield in your offhand. (Does not
     * work on a 1.8 server via Via — there is no offhand there; use Watchdog for Hypixel.)
     */
    private void runShield(LivingEntity target) {
        if (mc.player == null || mc.gameMode == null) return;

        // Hold the shield up through the whole melee exchange (a little beyond attack range), not
        // just at the exact attack distance — so you're actually protected while trading hits.
        boolean nearTarget = boxDist(mc.player.getEyePosition(1.0f), target) <= range.getNum() + 1.5;
        boolean canShield = blockHit.isEnabled()
                && mc.player.getOffhandItem().is(net.minecraft.world.item.Items.SHIELD)
                && nearTarget
                && mc.player.hurtTime < 8;

        boolean wasUp = shieldUp;
        shieldSet(canShield);   // raise once / hold while eligible; lower automatically otherwise
        // If we raised or lowered the shield THIS tick, don't also attack this tick — a use/release
        // sharing a tick with an attack is exactly PacketOrderI (attack-while-rightClicking, or the
        // release setback). Attack only on ticks where the shield state was unchanged.
        boolean changedThisTick = wasUp != shieldUp;

        if (!changedThisTick && canAttack() && inAttackRange(target)) {
            boolean aimed = aimedAtTarget(target);
            lookingAt = aimed;
            clickAttack(target, aimed);   // attacking with a raised shield is legal
        } else {
            attacking = false;
        }
    }

    /** Interact (right-click) the target entity — sent between an attack and a block so Grim's
     *  PacketOrderJ allows the use-after-attack. Vanilla (and Grim's PacketOrderC) require the pair
     *  INTERACT_AT then matching INTERACT, so we send both. */
    private void sendInteract(LivingEntity target) {
        if (mc.player == null || mc.player.connection == null) return;
        boolean sneak = mc.player.isShiftKeyDown();
        Vec3 loc = new Vec3(0, target.getBbHeight() * 0.5, 0);   // interaction point, relative to entity
        mc.player.connection.send(net.minecraft.network.protocol.game.ServerboundInteractPacket
                .createInteractionPacket(target, sneak, InteractionHand.MAIN_HAND, loc));   // INTERACT_AT
        mc.player.connection.send(net.minecraft.network.protocol.game.ServerboundInteractPacket
                .createInteractionPacket(target, sneak, InteractionHand.MAIN_HAND));        // INTERACT
    }

    /**
     * Grim-safe block-hit, modelled on Unfair's KillAura (case 2 + interactAttack). Maps to Grim's
     * packet-order checks exactly so nothing flags:
     *   - hold the block with ONE use packet (never re-sent while held);
     *   - to hit you must be unblocked, and a RELEASE can't share a tick with an attack, so we
     *     RELEASE on its own tick (phase 1)...
     *   - ...then the next tick (phase 2) ATTACK -> INTERACT -> USE(re-block): the INTERACT between
     *     the attack and the use is what lets PacketOrderJ permit a use right after an attack.
     *   - NEVER swap held-item slots (PacketOrderE setbacks on a swap while using/sprinting).
     *
     * Phases (watchdogBlockTicks): 0 = blocked & waiting for CPS, 1 = release, 2 = attack + re-block.
     */
    private void runWatchdog(LivingEntity target) {
        if (mc.player == null || mc.gameMode == null) return;

        boolean canBlock = blockHit.isEnabled()
                && mc.player.getMainHandItem().is(net.minecraft.tags.ItemTags.SWORDS)
                && inAttackRange(target)
                && mc.player.hurtTime < 8;

        // Not eligible to block-hit (no sword / out of range / heavy damage): plain aura, no block.
        if (!canBlock) {
            boolean wasBlocking = wdBlocking;
            wdSetBlock(false);
            watchdogBlockTicks = 0;
            watchdogHolding = false;
            // Don't attack the same tick we released — that's attack-while-releasing (PacketOrderI).
            if (!wasBlocking && canAttack() && inAttackRange(target)) {
                boolean aimed = aimedAtTarget(target);
                lookingAt = aimed;
                clickAttack(target, aimed);
            } else {
                attacking = false;
            }
            return;
        }

        boolean aimed = aimedAtTarget(target);
        lookingAt = aimed;

        switch (watchdogBlockTicks) {
            case 0:                          // BLOCKED — hold the block up, wait for the CPS delay
                wdSetBlock(true);
                watchdogHolding = true;      // safe tick for NoSlow's slot-swap (no attack/release)
                if (aimed && canAttack()) {
                    watchdogBlockTicks = 1;
                }
                break;
            case 1:                          // RELEASE — on its own tick (no attack/use alongside)
                wdSetBlock(false);
                watchdogHolding = false;
                watchdogBlockTicks = 2;
                break;
            case 2:                          // ATTACK -> INTERACT -> USE, all this tick
                watchdogHolding = false;
                boolean hit = clickAttack(target, aimed);          // always clicks; deals damage if aimed
                if (hit) sendInteract(target);                     // interact only pairs a real hit (lets J allow the use)
                wdSetBlock(true);                                   // re-block
                watchdogBlockTicks = 0;
                break;
            default:
                watchdogBlockTicks = 0;
        }
    }

    private void handleBlockHit(LivingEntity target) {
        if (mc.player == null) return;

        // Hard requirements — these cancel the block in EVERY mode.
        if (!blockHit.isEnabled()
                || !mc.player.getMainHandItem().is(net.minecraft.tags.ItemTags.SWORDS)) {
            stopBlocking();
            watchdogBlockTicks = 0;
            watchdogBlocking = false;
            return;
        }

        if (blockMode.getCurrentMode().equals("Watchdog")) {
            // The tick drives the key (watchdogGate): held between swings, let go around each one.
            // Pressing it here as well would put it back down on the release tick.
            watchdogBlocking = blocking;
            return;
        }

        if (blockMode.getCurrentMode().equals("Spam")) {
            // Like Watchdog, none of Normal's situational releases apply — we spam for as long as
            // there is a target and a sword, and the caller has already checked both.
            handleSpamBlockHit(target);
            watchdogBlocking = blocking;
            return;
        }

        // --- Normal mode keeps its original situational gating, untouched. ---
        HitResult h = RaycastUtil.raycast(mc, 2.9, yaw, pitch);
        if (h == null){
            stopBlocking();
            watchdogBlocking = false;
            return;
        }

        if(target.hurtTime == 0){
            stopBlocking();
            watchdogBlocking = false;
            return;
        }

        if (!inAttackRange(target)) {
            stopBlocking();
            watchdogBlockTicks = 0;
            watchdogBlocking = false;
            return;
        }
        if (mc.player.hurtTime >= 8) {
            stopBlocking();
            watchdogBlocking = false;
            return;
        }

        handleNormalBlockHit(target);
        // Publish the real (live) block state so NoSlow's Prediction mode actually activates while the
        // sword block is held — the keyUse-based handlers never set this, so it used to be stuck false
        // and NoSlow never ran on Hypixel.
        watchdogBlocking = blocking;
    }

    private float wrapDegrees(float value) {
        value %= 360f;
        if (value >= 180f)  value -= 360f;
        if (value < -180f) value += 360f;
        return value;
    }

    private float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    @Override
    public void onEvent(Event event, Timing time) {
        if(mc.player.isDeadOrDying()) toggle();
        // Hard guard: if we're between worlds / disconnecting the player or level can be null.
        // Touching them here (or letting a later branch touch them) throws an NPE that the game
        // turns into a disconnect, so bail out completely until we're back in a world.
        if (mc.player == null || mc.level == null || mc.player.isDeadOrDying()) {
            return;
        }

        // Watchdog: no swing or hit goes out while Grim has us blocking (GrimUse keeps its view)...
        if (event instanceof EventPacket pe) {
            if (pe.getPacketDih() == PacketDih.OUTGOING) watchdogPacket(pe);
            return;
        }
        // ...and turn away any attack — ours, another module's, or your own click — while it's up.
        if (event instanceof EventAttack ea && watchdogGuard()) {
            ea.canceled = true;
            return;
        }

        // Keep the static 'enabled' flag in sync with being on. onEnable() (which used to set it) is
        // NOT called when the config restores us via setToggled(), so it was stuck false on a fresh
        // game -> ShieldBreaker/AutoMace fell back to the crosshair path and ran slow. We tick only
        // while toggled, so setting it here makes it reliably true without a manual re-toggle.
        enabled = true;

        // Only act on the main-thread events we actually handle. The packet event is dispatched
        // on the NETWORK thread; doing world iteration (getTarget -> mc.levdwadsael.pld ayers()) there
        // races the main thread and throws ConcurrentModificationException -> disconnect.
        if(event instanceof EventUpdate){
            if (mc.player == null || mc.level == null) return;
            LivingEntity target = getTarget();
            targetInRange = target != null;
            if(target == null) return;
            if (!protectMeal()) handleBlockHit(target);
        }

        // EventFrame, not EventRender: the render event is dispatched from inside the HUD render,
        // which vanilla skips completely while the HUD is hidden — so on F1 the aim used to freeze
        // mid-flick and stay frozen. This one fires every frame regardless, and fires before the
        // crosshair pick, so the rotation set here is the one mc.hitResult is built from.
        if (event instanceof EventFrame) {
            if (mc.player == null || mc.level == null) return;

            LivingEntity target = getTarget();
            targetInRange = target != null;

            if (targetInRange) {
                // Neural turns once a tick, in the tick handler — the frames just keep claiming it.
                // Until its first turn, hold the rotation already on the wire (same representation,
                // so taking over can't jump a whole turn).
                if (!neuralAim()) {
                    calculateRotation(target);
                } else if (!neural.engaged()) {
                    yaw = RotationUtil.serverYaw;
                    pitch = RotationUtil.serverPitch;
                }
                rotationReleased = false;
                // Claim the silent rotation tdhis frame. RotationUtil eases it back to real and
                // releases on its own once we stop claiming (target lost / module disabled).
                RotationUtil.set(yaw, pitch);
                // Neural: the packets keep the exact per-tick turn; the model glides between ticks.
                if (neuralAim() && neural.engaged()) {
                    float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
                    RotationUtil.setRender(neural.renderYaw(pt), neural.renderPitch(pt));
                }
                //mc.player.setYRot(yaw);
                //mc.player.setXRot(pitch);
            } else {
                // Idle: keep our aim synced to the real rotation so re-acquiring starts smoothly
                // (and the move-fix is a no-op). The central smooth-out handles the server yaw.
                yaw   = mc.player.getYRot();
                pitch = mc.player.getXRot();
                yawVelocity = 0f;
                pitchVelocity = 0f;
                moving   = false;
                reacting = false;
                rotationReleased = true;
            }
        }
        if (event instanceof EventMovementInput moveEvent) {

            // Only correct movement while the silent rotation is actually being sent (incl. the
            // smooth-out), and correct against the REAL sent yaw so it stays aligned as it eases.
            RotationUtil.moveFix(moveEvent);
            return;

        }
        // Combat runs on EventUpdate (sendPosition HEAD = right before the flying packet) so the
        // block-hit's release/attack/use packets are cleanly grouped before it (correct packet
        // order). The aim is still computed in EventRender above, so rotation is unaffected.
        if (event instanceof EventTick) {
            if(time == Timing.POST) return;
            if (mc.player == null || mc.level == null) return;

            // Neural's rotation history: what's about to go out, every tick, target or not.
            neural.observe(RotationUtil.serverYaw, RotationUtil.serverPitch, mc.player.tickCount);

            LivingEntity target = getTarget();
            targetInRange = target != null;
            // Not aiming with it this tick: let go of the engagement, so coming back to Neural later
            // starts from the rotation on the wire then, not from wherever it last left off.
            if (target == null || !rotMode.getCurrentMode().equals("Neural")) neural.reset();





            if (target == null) {
                // No target: stop driving the rotation and let the central smooth-out ease the
                // server yaw back to real. Keep our aim synced to real for a clean re-acquire.
                stopBlocking();
                wdSetBlock(false);
                shieldSet(false);
                watchdogBlockTicks = 0;
                watchdogHolding = false;
                wdPhase = 0;
                wdReblock = false;
                wdOpenedOn = Integer.MIN_VALUE;
                wdOpening = false;
                lastAttacking = false;
                yaw   = mc.player.getYRot();
                pitch = mc.player.getXRot();
                yawVelocity   = 0f;
                pitchVelocity = 0f;
                moving   = false;
                reacting = false;
                rotationReleased = true;
                attacking = false;
                if (inCrit) resetCrit();
                restoreForward();
                return;
            }


            rotationReleased = false;

            // Neural: one turn per tick, the one your hand would make here. This is what gets sent.
            if (neuralAim()) {
                float[] r = neural.step(mc.player, target, AimModel.COMBAT.get(), AimRecorder.randomnessNow(),
                        AimRecorder.smoothNow(), strength.getNum());
                if (r != null) {
                    yaw = r[0];
                    pitch = r[1];
                }
            }

            RotationUtil.set(yaw, pitch);

            // ShieldDestroyer has this fall and they're blocking: a hit now only knocks us back off
            // them before the smash burst (see AutoMace.ownsShield). Rotation still ran.
            // A Backtrack trap just let go: the target is sliding back to where they really are, and our
            // aim with it — hits until they're there are aimed at a spot Grim no longer has them (Hitboxes).
            if ((AutoMace.ownsShield() && target.isBlocking())
                    || mc.player.tickCount == AutoChestplate.noAttackTick
                    || mc.player.tickCount == trupp.ware.truppware.module.player.AutoSoup.noAttackTick
                    || mc.player.tickCount < Backtrack.noAttackUntil
                    || AutoPearl.busy()) {   // its throws: a use and an attack in one tick is PacketOrderI
                attacking = false;
                return;
            }

            // Watchdog: right click held between hits, let go for each one (see watchdogGate).
            if (watchdogGate(target)) {
                attacking = false;
                return;
            }
            attackTick(target);
            int tc = mc.player.tickCount;
            boolean clicked = lastAttackTick == tc;                              // a swing went out
            boolean hit = trupp.ware.util.PacketOrder.lastAttackTick == tc;     // and an attack with it
            if (wdOpening) {
                // The opener: the block only goes up once a hit has actually gone out on them (a
                // whiff from HitChance, or no aim yet, keeps us swinging unblocked).
                wdOpening = false;
                if (hit) {
                    wdOpenedOn = target.getId();
                    wdReblock = true;
                }
            }
            if (wdReblock) {
                // Straight back up behind the swing, this same tick — interact, interact, use — but
                // only behind a swing that went out, and only with time to come down again before the
                // next one. If the sent rotation isn't cleanly on them it can't be paired with the
                // hit, so it goes up next tick instead.
                wdReblock = false;
                if (clicked && wdRoom() && !wdBlockOn(target, hit)) wdPhase = 2;
            }


        }
    }

    /** One tick of swinging — the 1.21 cooldown path or the 1.8 clicking path. */
    private void attackTick(LivingEntity target) {
        if (mode1_21.isEnabled()) {

            if (mc.gameMode == null) { attacking = false; return; }

            boolean aimed = aimedAtTarget(target);
            lookingAt = aimed;

            // A crit needs you airborne with fall distance, in open air (not water / not a ladder),
            // and — crucially — NOT sprinting (a sprint hit overrides the crit). "rising" is the
            // jump going up / the apex, where fallDistance is still 0 so a hit can't crit yet.
            //
            // Flying is not a jump. Flight holds you in the air and zeroes your fall distance every
            // tick, which is exactly what the rise of a jump looks like — so the rise branch held
            // every swing for as long as you flew and you could never hit anyone. In flight there
            // is no descent coming to save the hit for, so it attacks like it does on the ground.
            boolean flying = mc.player.getAbilities().flying || (Fly.instance != null && Fly.instance.toggled);
            boolean openAir = !flying && !mc.player.onGround() && !mc.player.isInWater() && !mc.player.onClimbable();
            boolean falling = openAir && mc.player.fallDistance > 0.0f;
            boolean rising  = openAir && !falling;

            // Back on the ground: re-arm the one free crit, and hand forward back unconditionally.
            // Nothing below this point should ever leave the key released while grounded, and
            // restoring it here means a crit interrupted by landing early can't strand your
            // movement — the symptom being "it stopped sprinting even on the ground".
            if (mc.player.onGround()) {
                critArmed = true;
                restoreForward();
            }

            // THE CRIT WINDOW BYPASSES THE CLICK TIMER.
            //
            // fallDistance goes above zero on one specific tick, and the descent of a jump is only
            // a handful of ticks long. Making that moment queue behind the CPS timer is what turned
            // jump hits into ordinary hits: by the time the timer came up, the window had closed.
            // Here the first falling frame fires immediately instead.
            //
            // critArmed keeps it to ONE bypass per jump. Without it, "falling" stays true for the
            // whole descent and we would hammer a click every tick until landing, which is both a
            // burst no player produces and a waste of the cooldown. clickAttack still reschedules
            // the timer afterwards, so the normal cadence picks up from the crit rather than
            // stacking a second click on top of it.
            boolean critWindow = crits.isEnabled() && critArmed && falling && !mc.player.isSprinting();

            boolean ready = (canAttack() || critWindow) && inAttackRange(target)
                    && mc.player.getAttackStrengthScale(0.0f) >= 1.0f
                    && aimed && (!mc.player.isUsingItem() || protectMeal()) && !mc.player.isBlocking();

            if (rising && crits.isEnabled()) {
                // Crits off doesn't wait: it hits on the way up, and only crits if already falling.
                // Hold the swing through the rise so the charged cooldown is spent on the crit on
                // the way DOWN — but do NOT touch sprint here.
                //
                // Shedding it on the way up dropped sprint on every single jump, and getting it
                // back is not symmetric: vanilla only re-enters a sprint on a fresh trigger, so
                // if you sprint by toggle or by double-tapping forward rather than holding the
                // key, re-pressing forward does not start it again and you stay walking after you
                // land. Sprint is only worth breaking in the one frame it actually blocks a crit,
                // which is on the way down.
                restoreForward();
                attacking = false;
            } else if (!ready) {
                restoreForward();
                attacking = false;
            } else if (falling && mc.player.isSprinting()) {
                // Crits on or off: a descent we entered without a rise — walking off a ledge, a
                // target acquired mid-air, or (crits off) any jump already past its apex. Drop sprint and cut forward input so we don't instantly
                // re-sprint; vanilla sends STOP_SPRINTING this tick and we land the crit NEXT tick,
                // once the server has the non-sprint state (attacking now would register as a
                // sprint hit, not a crit).
                mc.player.setSprinting(false);
                ((IKeyMappingExt) mc.options.keyUp).truppware$setPressed(false);
                sprintReleased = true;
                attacking = false;
            } else {
                // falling + not sprinting -> CRIT; or grounded / water / ladder -> normal hit.
                boolean droppedSprint = sprintReleased;
                clickAttack(target, true);
                boolean hitWent = lastAttackTick == mc.player.tickCount;
                // Spend the jump's bypass only if a click actually left — clickAttack refuses a
                // second click in the same tick, and consuming the arm on a refusal would throw
                // the crit away without ever swinging for it.
                if (falling && hitWent) critArmed = false;
                restoreForward();
                // We dropped sprint for this crit: take it straight back. Pressing forward alone
                // doesn't restart a toggle or double-tap sprint. The attack is already out, so the
                // START_SPRINTING lands after it.
                if (droppedSprint && hitWent) mc.player.setSprinting(true);
            }

        } else {

            // 1.8: click throughout the whole pre-range (you keep swinging as they close in).
            // With Raycast ON we only click with a real line of sight (never into a wall) and only
            // deal damage when actually aimed; with Raycast OFF there are NO aim/LOS checks at all
            // — when the timer is up we just attack (still bounded by real reach). Damage is dealt
            // only at TRUE attack range and when the hit-chance roll passes.
            boolean los = !raycast.isEnabled() || targetVisible(target);   // Raycast off -> no LOS gate
            // claimAttackTick keeps this to one click per tick like the 1.21 path — see the note
            // there. It matters just as much here: a bare pre-range swing is still an animation
            // packet, and two of those in a tick is no more vanilla than two attacks.
            if (mc.gameMode != null && canAttack() && los && claimAttackTick()) {
                boolean aimed = aimedAtTarget(target);
                lookingAt = aimed;
                boolean hit = aimed && inAttackRange(target) && rollHitChance();
                if (hit) {
                    mc.player.magicCrit(target);
                    mc.gameMode.attack(mc.player, target);
                    mc.player.swing(InteractionHand.MAIN_HAND);
                    mc.player.magicCrit(target);
                } else {
                    mc.player.swing(InteractionHand.MAIN_HAND);   // pre-range click (no damage out of true reach / not yet aimed)
                }
                attacking = true;
                scheduleNextAttack();
            } else {
                attacking = false;
            }

        }
    }

    public static boolean isEnabledStatic() { return enabled; }

    @Override
    public void onEnable() {
        lookingAt = false;
        enabled          = true;
        smoothingOut     = false;
        rotationReleased = true;
        lastCps          = 0;
        nextAttackAt     = System.currentTimeMillis();   // allow an attack right away on enable
        yawVelocity   = 0f;
        pitchVelocity = 0f;
        inCrit        = false;
        critArmed     = true;
        critHit       = false;
        nextBlockTime = 0L;
        unblockTime   = 0L;
        blocking      = false;
        wdBlocking    = false;
        lastAttacking = false;
        watchdogBlockTicks = 0;
        wdPhase = 0;
        wdReblock = false;
        wdOpenedOn = Integer.MIN_VALUE;
        wdOpening = false;
        nextOffsetChange = 0;
        currentSpeedMult = 1.0f;
        aimYawOff       = 0f;
        aimYawAnchor    = 0f;
        aimHeight       = 0.6;
        aimHeightAnchor = 0.6;
        moving      = false;
        reacting    = false;
        reactUntil  = 0;
        moveStartMs = 0;
        lastFrameMs = 0;
        sprintReleased = false;
        neural.restart();
        if (mc.player != null) {
            // Carry on from the rotation already on the wire — your own look, or wherever the last
            // aim is still easing back from. Writing your real look over it snapped the aim there in
            // one frame, and could put a whole-turn jump on the wire.
            yaw   = RotationUtil.serverYaw;
            pitch = RotationUtil.serverPitch;
        }
    }

    @Override
    public void OnDisable() {
        lookingAt = false;
        enabled          = false;
        attacking        = false;
        targetInRange    = false;
        currentTarget    = null;
        currentTargetInRange = false;
        rotationReleased = true;
        lastCps          = 0;
        smoothingOut     = true;
        stopBlocking();
        wdSetBlock(false);
        shieldSet(false);
        watchdogBlockTicks = 0;
        watchdogHolding = false;
        wdPhase = 0;
        wdReblock = false;
        wdOpenedOn = Integer.MIN_VALUE;
        wdOpening = false;
        lastAttacking = false;
        if (inCrit) resetCrit();
        restoreForward();
        neural.restart();
    }
}