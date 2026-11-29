package trupp.ware.truppware.module.player;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.*;
import trupp.ware.interfaces.IKeyMappingExt;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.COMBAT.AimRecorder;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.DirectionalInput;
import trupp.ware.util.RotationUtil;
import trupp.ware.util.aim.AimModel;
import trupp.ware.util.aim.AimNet;
import trupp.ware.util.aim.NeuralAim;

import java.util.List;
import java.util.Random;

public class Scaffold extends Module {

    private final Minecraft mc = Minecraft.getInstance();
    private final Random random = new Random();
    private int groundTicks = 0;
    private int airTicks = 0;
    private int ticksSinceLastPlace = 999;
    public static boolean enabled  = false;
    public static boolean rotating = false;

    private static final double GRIM_GCD = 0.009600000008940697D;

    private float currentYaw   = 0f;
    private float currentPitch = 80f;
    private float yawVelocity   = 0f;
    private float pitchVelocity = 0f;

    private float lockedYaw = 0f;
    private BridgeDir lockedBridgeDirEnum = null;

    private BlockPos  cachedSupport = null;
    private Direction cachedFace    = null;
    private Vec3      cachedHitVec  = null;
    private BlockPos  targetPlacement = null;
    private BlockPos  lastFeet = null;

    private int tellyLockedY = Integer.MIN_VALUE;
    private float tellyMoveYaw = 0f;
    private int tellyPlaceCounter = 0;
    private BlockPos lastBasePlaced = null;
    private boolean wasOnGround = true;
    private BlockPos pendingStackBase = null;
    private boolean tellyHasJumped = false;

    public BooleanSetting telly = new BooleanSetting("Telly", false);
    /**
     * Telly: ticks in the air before placing — a straight bridge, a diagonal one, and with jump held
     * (building upward as you go). The aim starts swinging round two ticks earlier, so it's on the
     * block by the time placing opens. Higher waits longer into the jump: more forward momentum
     * before you commit, less margin to get the block down.
     */
    public NumberSetting tellyStraight = new NumberSetting("TellyStraight", 0, 8, 6, 1);
    public NumberSetting tellyDiagonal = new NumberSetting("TellyDiagonal", 0, 8, 4, 1);
    public NumberSetting tellyUp = new NumberSetting("TellyUp", 0, 8, 1, 1);
    /** Telly: how fast the aim swings round mid-air, on top of RotationSpeed. */
    public NumberSetting tellyRotSpeed = new NumberSetting("TellyRotSpeed", 0.5, 3.0, 1.5, 0.1);
    // Sneak at EVERY edge. Off by default now — this is what made it crouch on every single block.
    // The crouch that matters is the aim-not-ready one in the movement handler, which only fires
    // for a genuine turn (first block / change of direction), the way a real player sneaks to line
    // up and then just bridges.
    public BooleanSetting safeWalk = new BooleanSetting("SafeWalk", false);
    // Randomised gap between placements (ms). A scaffold thatd places on EVERY tick is a perfectly
    // uniform 50ms cadence — the most obvious tell there is. This breaks that up.
    public NumberSetting minPlaceDelay = new NumberSetting("MinPlaceDelay", 0, 300, 30, 5);
    public NumberSetting maxPlaceDelay = new NumberSetting("MaxPlaceDelay", 0, 1000, 110, 5);
    // Occasional longer hesitation + a varied click point on the block face.
    public BooleanSetting humanize = new BooleanSetting("Humanize", true);
    // How fast the aim turns onto the block. 1.0 = the tuned "nice, unhurried" feel; lower is lazier,
    // higher snappier. Scales both the per-frame gain and the speed cap, in every rotation path.
    public NumberSetting rotationSpeed = new NumberSetting("RotationSpeed", 0.3, 3.0, 1.0, 0.1);
    /**
     * Normal: Scaffold's own easing turn. Neural: your own hand, turning onto the face Scaffold picks —
     * your bridging if you've recorded it (AimRecorder Bridge), else your fight aim. Falls back to
     * Normal until either is trained, and for Telly.
     */
    public ModeSetting rotMode = new ModeSetting("RotMode", List.of("Normal", "Neural"));
    /**
     * Neural: how tightly it lines up on the face while you back up. 1 = always lined up, lower = more
     * of your own wander. The click itself is always pulled fully onto the face (only 0 turns that
     * off too).
     */
    public NumberSetting neuralPull = new NumberSetting("NeuralPull", 0, 1, 0.8, 0.05);

    // ---- Neural ----
    private final NeuralAim neural = new NeuralAim();
    /** The frames have a face picked for the tick's turn to go at. */
    private boolean neuralHasTarget = false;
    /** Next tick's click will be from past the edge — the face is there to hit, and has to be. */
    private boolean neuralDue = false;
    /** Crouched at this edge because the click wasn't ready: stays down until the block is in. */
    private boolean neuralCrouch = false;
    /** Last tick's stored velocity — with how far we actually went, gives this tick's push. */
    private Vec3 lastVelocity = Vec3.ZERO;
    /** Where this tick's move is expected to take us (see predictStep). */
    private Vec3 nextStep = Vec3.ZERO;
    /** The tick a block last went down — that tick's rotation is pinned to the click. */
    private int placedTick = Integer.MIN_VALUE;

    /** When the module was turned on — Telly bridges normally for its first moments (see tellyActive). */
    private long enabledAt = 0L;
    /** Telly places normally for this long after enabling, so there's a bridge to jump off. */
    private static final long TELLY_SAFE_MS = 400;

    /**
     * Telly is doing its thing. For the first TELLY_SAFE_MS it bridges the normal way instead — you
     * usually turn scaffold on standing at an edge, and the first block has to go down before there
     * is anything to telly off.
     */
    private boolean tellyActive() {
        return telly.isEnabled() && System.currentTimeMillis() - enabledAt >= TELLY_SAFE_MS;
    }

    /** Jump held on the keyboard — Telly then builds upward as it goes. */
    private boolean jumpHeld() {
        return com.mojang.blaze3d.platform.InputConstants.isKeyDown(mc.getWindow(),
                mc.options.keyJump.getDefaultKey().getValue());
    }

    private boolean moveKeys() {
        return mc.options.keyUp.isDown() || mc.options.keyDown.isDown()
                || mc.options.keyLeft.isDown() || mc.options.keyRight.isDown();
    }

    /** A diagonal bridge: facing between the compass points, or strafing. */
    private boolean tellyDiagonalNow() {
        if (mc.player == null) return false;
        float d = mc.player.getYRot() % 90f;
        if (d < 0) d += 90f;
        return (d > 20f && d < 70f) || mc.options.keyLeft.isDown() || mc.options.keyRight.isDown();
    }

    /** Air ticks before placing opens, for how we're bridging right now. */
    private int tellyNeed() {
        if (jumpHeld()) return (int) tellyUp.getNum();
        return (int) (tellyDiagonalNow() ? tellyDiagonal.getNum() : tellyStraight.getNum());
    }

    /** Wall-clock time the next placement is allowed (ms). */
    private long nextPlaceAt = 0L;

    // Smoothly-wandering aim offset, held as a FRACTION (-0.8..0.8) rather than dan angle. It only
    // becomes degrees at the point of use, scaled by how far we can deviate and still be on the block
    // face — so the crosshair drifts like a real hand but is geometrically incapable of sliding off
    // the target. Storing it as a fraction is what makes "human" and "never miss" compatible.
    private float aimOffYaw, aimOffYawTarget;
    private float aimOffPitch, aimOffPitchTarget;
    private long  nextAimNoiseAt = 0L;

    /** Angular error (deg) between the current aim and the block, refreshed every render frame. The
     *  movement handler reads it to decide whether a crouch is actually warranted. dw*/
    private float aimErrDeg = 999f;

    public Scaffold() {
        super("Scaffold", Category.PLAYER, "Smart scaffold", GLFW.GLFW_KEY_X);
        addSettings(telly, tellyStraight, tellyDiagonal, tellyUp, tellyRotSpeed,
                safeWalk, minPlaceDelay, maxPlaceDelay, humanize, rotationSpeed, rotMode, neuralPull);
    }

    /**
     * Gap until the next placement. Base is a fresh random value in [MinPlaceDelay, MaxPlaceDelay], so
     * no two placements are spaced the same; Humanize adds an occasional longer pause, the way a real
     * player's rhythm stutters every so often rather than running like a metronome.
     */
    private long nextPlaceDelay() {
        long min = (long) Math.min(minPlaceDelay.getNum(), maxPlaceDelay.getNum());
        long max = (long) Math.max(minPlaceDelay.getNum(), maxPlaceDelay.getNum());
        long d = (max <= min) ? min : min + (long) (random.nextDouble() * (max - min));
        if (humanize.isEnabled() && random.nextFloat() < 0.12f) {
            d += 60 + (long) (random.nextDouble() * 120);  // ~12% of placements hesitate — unhurried
        }
        return d;
    }

    /**
     * Nudge the click point around on the face instead of always hitting its exact mathematical
     * centre — real players never click the same sub-pixel twice, and a constant dead-centre hit vec
     * is itself a scaffold signature. The offset is applied on the two axes tangent to the face and
     * kept well inside its bounds, so the block still lands in the same cell.
     */
    /**
     * Advance the wandering aim offset. A fresh random anchor is picked every ~180-600ms and the live
     * value eases toward it, so the drift is continuous and never snaps — a snap would read as a flick.
     */
    private void updateAimNoise() {
        if (!humanize.isEnabled()) { aimOffYaw = 0f; aimOffPitch = 0f; return; }
        long now = System.currentTimeMillis();
        if (now >= nextAimNoiseAt) {
            aimOffYawTarget   = (random.nextFloat() - 0.5f) * 1.9f;   // stays within +-0.95
            aimOffPitchTarget = (random.nextFloat() - 0.5f) * 1.9f;
            nextAimNoiseAt = now + 260 + (long) (random.nextDouble() * 640);
        }
        // Very slow ease -> the drift is an unhurried float across the face, never a twitch.
        aimOffYaw   += (aimOffYawTarget   - aimOffYaw)   * 0.03f;
        aimOffPitch += (aimOffPitchTarget - aimOffPitch) * 0.03f;
    }

    /**
     * How many degrees the aim may deviate from the face centre and still land on the face, from this
     * distance. Uses a quarter block (half of the face's half-width) so there's real margin left over
     * for the placement raycast — this is the term that keeps the wander from ever missing.
     */
    private float aimSlack(Vec3 eye, Vec3 hit) {
        double dist = Math.max(0.5, eye.distanceTo(hit));
        return (float) Math.toDegrees(Math.atan2(0.25, dist));
    }

    // humanizeHit() lived here: it jittered the hit vector of a hand-built BlockHitResult so the click
    // point wasn't always the exact face centre. It is gone because we no longer build the hit result
    // at all — vanilla's own pick supplies it, and that one already varies naturally with the aim,
    // which is both more convincing and guaranteed to agree with the rotation we send.

    public static boolean isEnabledStatic() { return enabled; }

    /**
     * Whether a block may legally be CLICKED as a placement support.
     *
     * <p>Every support test used to be a bare {@code !isAir()}, and that is the direct cause of Grim's
     * AirLiquidPlace. That check fails a placement whose clicked block is air <em>or a liquid</em>
     * server-side — and water and lava are not air, so a bare air test happily hands us a water block
     * to build against. Replaceable blocks are the other half of it: short grass, snow layers, fire
     * and vines aren't air either, but clicking one <em>replaces</em> it, so the block lands in the
     * clicked cell instead of the one beside it. From that moment our idea of the world is wrong and
     * every following placement is aimed at a block the server no longer has there — which is the
     * same flag, one step removed.</p>
     */
    private boolean canPlaceAgainst(BlockPos pos) {
        if (mc.level == null || pos == null) return false;
        BlockState s = mc.level.getBlockState(pos);
        if (s.isAir()) return false;
        // Water / lava — the exact set Grim's Materials.isNoPlaceLiquid rejects.
        if (s.getBlock() instanceof LiquidBlock) return false;
        if (s.canBeReplaced()) return false;  // grass, snow layer, fire, vines...
        return blocksMovement(pos);           // real geometry; slabs and stairs still qualify
    }

    /**
     * Whether a block is solid enough to stand on or build against. {@code blocksMotion()} carries
     * Mojang's soft-deprecation marker (it's an overridable delegate, not a scheduled removal), so it
     * is called in exactly one place rather than sprayed across the module.
     */
    @SuppressWarnings("deprecation")
    private boolean blocksMovement(BlockPos pos) {
        if (mc.level == null || pos == null) return false;
        return mc.level.getBlockState(pos).blocksMotion();
    }

    /** Whether a block can actually be placed INTO this cell (air, or something replaceable). */
    private boolean isFree(BlockPos pos) {
        if (mc.level == null || pos == null) return false;
        BlockState s = mc.level.getBlockState(pos);
        // isAir() is stated separately rather than leaning on air being flagged replaceable: this
        // predicate gates whether we place at all, so it must not be able to fail closed.
        return s.isAir() || s.canBeReplaced();
    }

    /** Drop the cached support so the next render frame rebuilds it from the current world. */
    private void invalidateTarget() {
        cachedSupport   = null;
        cachedFace      = null;
        cachedHitVec    = null;
        targetPlacement = null;
        lastFeet        = null;
    }

    private enum BridgeDir {
        NORTH(180f, false), NORTHEAST(-135f, true), EAST(-90f, false), SOUTHEAST(-45f, true),
        SOUTH(0f, false),   SOUTHWEST(45f, true),   WEST(90f, false), NORTHWEST(135f, true);

        final float yaw;
        /** A diagonal heading never points at the face we have to click — see the aim note below. */
        final boolean diagonal;
        BridgeDir(float yaw, boolean diagonal) { this.yaw = yaw; this.diagonal = diagonal; }
    }

    @Override
    public void onEvent(Event e, Timing time) {
        // FastTower is pillaring: its rotation, its clicks, its jump. Stand aside until it's done.
        if (FastTower.towering()) return;

        if (e instanceof EventMovementInput moveEvent) {
            if (!rotating) return;
            if (mc.player == null) return;

            // SafeWalk: sneak whenever a corner of our hitbox is over air, so a slightly-late
            // placement can't drop us off the edge.
            if (safeWalk.isEnabled() && isOnEdge()) moveEvent.setSneak(true);

            // Rotate-before-place safety — but ONLY for a genuine turn. We crouch at an edge when the
            // aim still has a real swing to make (the first block, or a change of direction). The
            // small per-block correction that happens as we walk onto each new block settles in a
            // frame or two and does NOT trigger a crouch. That's what kills the crouch-every-block
            // flicker (which was also the likeliest source of the Simulation/GroundSpoof hits —
            // every sneak toggle changes the hitbox height). Telly has its own jump logic, so skip.
            //
            // The same hold covers a placement delay that is still running. At default delays this
            // never fires — the gap has already elapsed during the walk to the edge — so it does not
            // reintroduce the crouch-on-every-block behaviour. It only engages once the delay is set
            // longer than a block of travel, where the choice is between shuffling at the edge and
            // walking off the end of the bridge.
            //
            // Neural measures its error as how far next tick's click would be off the face itself, not
            // off a point, so a few degrees there is a real miss (the pull closes ~4 in a tick or two),
            // and once that click is from past the edge, any miss at all is the fall. And once it's
            // crouched at an edge it stays down until that block is in: standing up speeds you up just
            // as the next click is being aimed for the pace you were going.
            boolean edge = isOnEdge();
            boolean aimNotReady;
            if (neuralOn()) {
                if (!edge) neuralCrouch = false;
                else if (aimErrDeg > 4f || (neuralDue && aimErrDeg > 0f)) neuralCrouch = true;
                aimNotReady = neuralCrouch;
            } else {
                aimNotReady = aimErrDeg > 12f;
            }
            if (!tellyActive() && edge
                    && (aimNotReady || System.currentTimeMillis() < nextPlaceAt)) {
                moveEvent.setSneak(true);
            }

            DirectionalInput input = moveEvent.getDirectionalInput();
            if (!input.isMoving()) return;

            float forward = (input.isForward() ? 1f : 0f) - (input.isBackward() ? 1f : 0f);
            float strafe  = (input.isLeft()    ? 1f : 0f) - (input.isRight()    ? 1f : 0f);

            float mag = (float) Math.sqrt(forward * forward + strafe * strafe);
            if (mag > 0) {
                forward /= mag;
                strafe  /= mag;
            }

            float clientYaw = mc.player.getYRot();
            float diff      = (float) Math.toRadians(currentYaw - clientYaw);
            double cos      = Math.cos(diff);
            double sin      = Math.sin(diff);

            float nf = (float) (forward * cos - strafe * sin);
            float ns = (float) (forward * sin + strafe * cos);

            final float DEADZONE = 0.2f;

            moveEvent.setDirectionalInput(new DirectionalInput(
                    nf >  DEADZONE,
                    nf < -DEADZONE,
                    ns >  DEADZONE,
                    ns < -DEADZONE
            ));
            return;
        }

        // EventFrame, not EventRender — the render event lives inside the HUD render and stops firing
        // on F1, which froze the scaffold aim mid-turn. This fires every frame, and before the
        // crosshair pick, so the rotation we settle here is the one mc.hitResult is picked with.
        if (e instanceof EventFrame) {
            if (mc.player == null || mc.level == null) return;
            neuralHasTarget = false;

            if (findBlockSlot() == -1) {
                rotating = false;
                currentYaw = mc.player.getYRot();
                currentPitch = mc.player.getXRot();
                yawVelocity = 0f;
                pitchVelocity = 0f;
                lockedBridgeDirEnum = null;
                lockedYaw = mc.player.getYRot();
                cachedSupport = null;
                cachedFace = null;
                cachedHitVec = null;
                targetPlacement = null;
                lastFeet = null;
                return;
            }

            rotating = true;
            LocalPlayer player = mc.player;

            BlockPos feet = BlockPos.containing(
                    player.getX(),
                    player.getY() - 0.05,
                    player.getZ()
            );

            // A cached support that is no longer a legal support must be rebuilt, not reused. This is
            // what catches a support being broken out from under us, flooded, or rolled back by a
            // server resync — all of which otherwise leave us clicking a block the server sees as air.
            boolean needRefresh = cachedSupport == null
                    || cachedHitVec == null
                    || !canPlaceAgainst(cachedSupport)
                    || (targetPlacement != null && !isFree(targetPlacement))
                    || (lastFeet == null || !lastFeet.equals(feet));

            if (needRefresh) {
                lastFeet = feet;
                cachedSupport = null;
                cachedFace = null;
                cachedHitVec = null;
                targetPlacement = null;

                if (tellyActive() && tellyLockedY != Integer.MIN_VALUE) {
                    Vec3 mot = player.getDeltaMovement();
                    double motLen = Math.sqrt(mot.x * mot.x + mot.z * mot.z);
                    int aheadX = feet.getX();
                    int aheadZ = feet.getZ();
                    if (motLen > 0.05) {
                        aheadX = (int) Math.round(feet.getX() + (mot.x / motLen));
                        aheadZ = (int) Math.round(feet.getZ() + (mot.z / motLen));
                    }
                    // Which cell: jump held builds up — the cell right under us once we've risen above
                    // the bridge. Otherwise the bridge's own level: the cell we're about to land on
                    // first, and only once that's filled, the one ahead of it.
                    BlockPos placeCell = null;
                    if (jumpHeld()) {
                        BlockPos under = BlockPos.containing(player.getX(), player.getY() - 1.0, player.getZ());
                        if (under.getY() > tellyLockedY && isFree(under) && canPlaceAgainst(under.below())) placeCell = under;
                    }
                    if (placeCell == null) {
                        BlockPos landing = new BlockPos(feet.getX(), tellyLockedY, feet.getZ());
                        placeCell = isFree(landing) ? landing : new BlockPos(aheadX, tellyLockedY, aheadZ);
                    }

                    if (isFree(placeCell)) {
                        BlockPos[] supports = {
                                placeCell.below(),
                                placeCell.north(), placeCell.south(),
                                placeCell.east(),  placeCell.west()
                        };
                        Direction[] faces = {
                                Direction.UP,
                                Direction.SOUTH, Direction.NORTH,
                                Direction.WEST,  Direction.EAST
                        };

                        Vec3 motion = player.getDeltaMovement();
                        double mx = -motion.x, mz = -motion.z;
                        double bestScore = -Double.MAX_VALUE;

                        for (int i = 0; i < supports.length; i++) {
                            if (!canPlaceAgainst(supports[i])) continue;
                            if (faces[i] == Direction.UP) continue;

                            int ox = supports[i].getX() - placeCell.getX();
                            int oz = supports[i].getZ() - placeCell.getZ();
                            double score = ox * mx + oz * mz;

                            if (score > bestScore) {
                                bestScore = score;
                                cachedSupport = supports[i];
                                cachedFace = faces[i];
                                cachedHitVec = Vec3.atCenterOf(supports[i])
                                        .add(faces[i].getStepX() * 0.5,
                                                faces[i].getStepY() * 0.5,
                                                faces[i].getStepZ() * 0.5);
                                targetPlacement = placeCell;
                            }
                        }

                        if (cachedSupport == null) {
                            BlockPos belowCell = placeCell.below();
                            if (canPlaceAgainst(belowCell)) {
                                cachedSupport = belowCell;
                                cachedFace = Direction.UP;
                                cachedHitVec = Vec3.atCenterOf(belowCell).add(0, 0.5, 0);
                                targetPlacement = placeCell;
                            }
                        }

                        if (cachedSupport == null) {
                            Vec3 mo = player.getDeltaMovement();
                            double mlen = Math.sqrt(mo.x * mo.x + mo.z * mo.z);
                            if (mlen > 0.05) {
                                double bx = -mo.x / mlen;
                                double bz = -mo.z / mlen;
                                for (int dist = 1; dist <= 3; dist++) {
                                    int sx = (int) Math.round(placeCell.getX() + bx * dist);
                                    int sz = (int) Math.round(placeCell.getZ() + bz * dist);
                                    BlockPos farSupport = new BlockPos(sx, tellyLockedY, sz);
                                    if (canPlaceAgainst(farSupport)) {
                                        int dxs = placeCell.getX() - farSupport.getX();
                                        int dzs = placeCell.getZ() - farSupport.getZ();
                                        Direction fFace;
                                        Vec3 fHit;
                                        if (Math.abs(dxs) >= Math.abs(dzs) && dxs != 0) {
                                            fFace = dxs > 0 ? Direction.EAST : Direction.WEST;
                                            fHit = Vec3.atCenterOf(farSupport)
                                                    .add(fFace.getStepX() * 0.5, 0, 0);
                                        } else {
                                            fFace = dzs > 0 ? Direction.SOUTH : Direction.NORTH;
                                            fHit = Vec3.atCenterOf(farSupport)
                                                    .add(0, 0, fFace.getStepZ() * 0.5);
                                        }
                                        // The block lands against the face we click, which for a support
                                        // up to 3 cells away is NOT placeCell. Binding the target to the
                                        // face keeps our model of the world honest — claiming placeCell
                                        // here is what left the next frame aiming at a cell that never
                                        // got filled, and clicking a cell that is still air.
                                        BlockPos landsAt = farSupport.relative(fFace);
                                        if (!isFree(landsAt)) break;
                                        cachedSupport = farSupport;
                                        cachedFace = fFace;
                                        cachedHitVec = fHit;
                                        targetPlacement = landsAt;
                                        break;
                                    }
                                }
                            }
                        }
                    }
                } else {
                    BlockPos directBelow = feet.below();
                    if (canPlaceAgainst(directBelow)) {
                        cachedSupport = directBelow;
                        cachedFace = Direction.UP;
                        cachedHitVec = Vec3.atCenterOf(directBelow).add(0, 0.5, 0);
                        targetPlacement = feet;
                    }

                    if (cachedSupport == null) {
                        BlockPos nearestBlock = findNearestBlock(feet);
                        if (nearestBlock != null) {
                            BlockPos placeAt = stepTowardFeet(nearestBlock, feet);
                            if (placeAt != null && isFree(placeAt)) {
                                int dxs = placeAt.getX() - nearestBlock.getX();
                                int dys = placeAt.getY() - nearestBlock.getY();
                                int dzs = placeAt.getZ() - nearestBlock.getZ();

                                Direction face;
                                if (dys > 0)       face = Direction.UP;
                                else if (dys < 0)  face = Direction.DOWN;
                                else if (dxs != 0) face = dxs > 0 ? Direction.EAST  : Direction.WEST;
                                else               face = dzs > 0 ? Direction.SOUTH : Direction.NORTH;

                                // stepTowardFeet is allowed to return a DIAGONAL neighbour, but a click
                                // only ever fills the cell directly across the face — so for a diagonal
                                // the block did not land where we recorded it. The next frame then aimed
                                // at a cell that was still air and clicked a support that had already
                                // moved on. Bind the target to the face instead of trusting placeAt, so
                                // the two can never disagree.
                                BlockPos landsAt = nearestBlock.relative(face);
                                if (isFree(landsAt)) {
                                    cachedSupport = nearestBlock;
                                    cachedFace = face;
                                    cachedHitVec = Vec3.atCenterOf(nearestBlock)
                                            .add(face.getStepX() * 0.5,
                                                 face.getStepY() * 0.5,
                                                 face.getStepZ() * 0.5);
                                    targetPlacement = landsAt;
                                }
                            }
                        }
                    }
                }

                if (!tellyActive()) {
                    Float faceYaw = getBridgeFaceYaw(player);
                    if (faceYaw != null) {
                        // HYSTERESIS. A bucket edge sits 22.5 degrees from its centre, so a heading
                        // wobbling on the line — which is exactly what a hand on the keys produces —
                        // would re-bucket on every refresh and swing the lock 45 degrees back and
                        // forth. Only re-lock once the heading is clearly inside a different bucket;
                        // below that we are still on the direction we committed to.
                        boolean first = lockedBridgeDirEnum == null;
                        boolean moved = !first
                                && Math.abs(wrapDegrees(faceYaw - lockedBridgeDirEnum.yaw)) > 30f;
                        if (first || moved) {
                            BridgeDir newBridgeDir = yawToBridgeDir(faceYaw);
                            lockedBridgeDirEnum = newBridgeDir;
                            lockedYaw = newBridgeDir.yaw;
                        }
                    }
                } else {
                    lockedBridgeDirEnum = null;
                }
            }

            if (tellyActive()) {
                LocalPlayer p = mc.player;

                if (pendingStackBase != null
                        && canPlaceAgainst(pendingStackBase)
                        && isFree(pendingStackBase.above())) {

                    Vec3 eye = p.getEyePosition(1.0f);
                    Vec3 topHit = Vec3.atCenterOf(pendingStackBase).add(0, 0.5, 0);
                    double sdx = topHit.x - eye.x;
                    double sdy = topHit.y - eye.y;
                    double sdz = topHit.z - eye.z;
                    double sdistXZ = Math.sqrt(sdx * sdx + sdz * sdz);

                    float stkYaw = (float) (Math.toDegrees(Math.atan2(sdz, sdx)) - 90.0f);
                    float stkPitch = (float) (-Math.toDegrees(Math.atan2(sdy, sdistXZ)));
                    stkPitch = Math.max(-90f, Math.min(90f, stkPitch));

                    float[] yr = smoothTurn(currentYaw, stkYaw, yawVelocity, true);
                    currentYaw = yr[0]; yawVelocity = yr[1];
                    float[] pr = smoothTurn(currentPitch, stkPitch, pitchVelocity, false);
                    currentPitch = pr[0]; pitchVelocity = pr[1];

                    currentYaw = snapGcd(currentYaw);
                    currentPitch = snapGcd(currentPitch);
                    currentPitch = Math.max(-90f, Math.min(90f, currentPitch));

                    RotationUtil.set(currentYaw, currentPitch);
                    return;
                }

                Vec3 motion = p.getDeltaMovement();
                boolean moving = motion.horizontalDistanceSqr() > 0.0015;

                if (moving) {
                    double angle = Math.toDegrees(Math.atan2(motion.z, motion.x));
                    tellyMoveYaw = (float)(angle - 90.0);
                }

                float telTargetYaw;
                float telTargetPitch;
                float turnSpeed = 1.0f;

                // On the ground (and early in the jump): face where we're going, so the jump is a
                // full sprint-jump in the direction we look — that forward push is what telly runs on.
                // From two ticks before placing opens: swing round onto the ACTUAL face we'll click.
                // The old aim went straight back along our motion, which misses the face whenever the
                // support sits off to one side — and since we only click once the crosshair is truly on
                // the block, a miss there meant no block and a fall.
                boolean turnNow = !p.onGround() && airTicks >= Math.max(1, tellyNeed() - 2)
                        && cachedSupport != null && cachedHitVec != null;
                if (turnNow) {
                    Vec3 eye = p.getEyePosition(1.0f);
                    double pdx = cachedHitVec.x - eye.x;
                    double pdy = cachedHitVec.y - eye.y;
                    double pdz = cachedHitVec.z - eye.z;
                    double pdistXZ = Math.sqrt(pdx * pdx + pdz * pdz);
                    telTargetYaw = (float) (Math.toDegrees(Math.atan2(pdz, pdx)) - 90.0);
                    telTargetPitch = (float) (-Math.toDegrees(Math.atan2(pdy, pdistXZ)));
                    telTargetPitch = Math.max(-90f, Math.min(90f, telTargetPitch));
                    turnSpeed = (float) (tellyRotSpeed.getNum() * rotationSpeed.getNum());
                } else {
                    telTargetYaw = tellyMoveYaw;
                    // Looking down ahead rather than at the horizon: the swing back onto the block is
                    // then mostly yaw, and a shorter swing is ready sooner.
                    telTargetPitch = 60f;
                    turnSpeed = (float) (1.6 * rotationSpeed.getNum());
                }

                float[] yawRes = smoothTurn(currentYaw, telTargetYaw, yawVelocity, true, turnSpeed);
                currentYaw = yawRes[0]; yawVelocity = yawRes[1];

                float[] pitchRes = smoothTurn(currentPitch, telTargetPitch, pitchVelocity, false, turnSpeed);
                currentPitch = pitchRes[0]; pitchVelocity = pitchRes[1];

                currentYaw = snapGcd(currentYaw);
                currentPitch = snapGcd(currentPitch);
                currentPitch = Math.max(-90f, Math.min(90f, currentPitch));

                RotationUtil.set(currentYaw, currentPitch);
                return;
            }

            if (cachedSupport == null || cachedHitVec == null) {
                RotationUtil.set(currentYaw, currentPitch);
                return;
            }

            Vec3 eyePos = player.getEyePosition(1.0f);
            double dx = cachedHitVec.x - eyePos.x;
            double dy = cachedHitVec.y - eyePos.y;
            double dz = cachedHitVec.z - eyePos.z;
            double distXZ = Math.sqrt(dx * dx + dz * dz);

            float trueYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0f);

            // Which yaw we hold is decided by the HEADING, never per frame.
            //
            // A cardinal bridge keeps the compass value, dead still — the support is straight behind
            // us, so the heading already points at its face. (Testing per frame whether the lock
            // "still hits" was a mistake: the true yaw to a face centre swings well over ten degrees
            // just from walking across one block, so the test kept failing and passing and the aim
            // hunted between two targets. That was the sliding.)
            //
            // A diagonal keeps the true yaw instead, because there the compass heading points at the
            // corner and never at a face. A click only ever fills the cell across a face, so a
            // diagonal cell is unreachable in one placement and the support is always an ORTHOGONAL
            // neighbour sitting 18-45 degrees off the heading. Aiming at the heading there meant the
            // ray missed, and since we don't place until the aim lands, it just crouched forever.
            //
            // Keying off the heading makes the choice constant for a whole bridge, so neither case
            // can oscillate.
            float targetYaw;
            if (lockedBridgeDirEnum != null && !lockedBridgeDirEnum.diagonal) {
                targetYaw = lockedYaw;
            } else {
                targetYaw = trueYaw;
            }

            float targetPitch = (float) (-Math.toDegrees(Math.atan2(dy, distXZ)));

            // Human wander, bounded to the face so it can never cost us the placement.
            // LOCKED-BRIDGE MODE IS EXEMPT: once we've locked onto one of the eight compass headings
            // the whole point is that the aim is rock-steady on it, so it gets no wander on either
            // axis and stays perfectly consistent. That still holds on the frames where the lock
            // yields to the true yaw above — yielding is about accuracy, not about loosening up, so
            // it stays deterministic either way. Free aiming gets the full drift.
            if (lockedBridgeDirEnum == null) {
                updateAimNoise();
                float slack = aimSlack(eyePos, cachedHitVec);
                targetYaw   += aimOffYaw   * slack;
                targetPitch += aimOffPitch * slack;
            }

            targetPitch = Math.max(-90f, Math.min(90f, targetPitch));

            float yawDiff = wrapDegrees(targetYaw - currentYaw);
            float pitchDiff = targetPitch - currentPitch;

            float absYaw = Math.abs(yawDiff);
            float absPitch = Math.abs(pitchDiff);

            // Neural: the frames only decide WHERE (the face, above); the turn there is made once a
            // tick in the tick handler, by your network, which also scores it (aimErrDeg). Frames
            // hold that tick's rotation and draw the glide.
            if (neuralOn() && cachedFace != null) {
                neuralHasTarget = true;
                if (!neural.engaged()) {
                    // Until its first turn, hold what's on the wire — no jump on taking over.
                    currentYaw = RotationUtil.serverYaw;
                    currentPitch = RotationUtil.serverPitch;
                    aimErrDeg = 999f;
                }
                RotationUtil.set(currentYaw, currentPitch);
                if (neural.engaged()) {
                    float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
                    RotationUtil.setRender(neural.renderYaw(pt), neural.renderPitch(pt));
                }
                return;
            }
            aimErrDeg = (float) Math.sqrt(yawDiff * yawDiff + pitchDiff * pitchDiff);

            if (lockedBridgeDirEnum != null) {
                boolean panic = false;
                BlockPos curFeet = BlockPos.containing(
                        mc.player.getX(),
                        mc.player.getY() - 0.05,
                        mc.player.getZ());

                if (!blocksMovement(curFeet.below())) panic = true;

                Vec3 mo = mc.player.getDeltaMovement();
                if (!panic && mo.lengthSqr() > 0.01) {
                    BlockPos ahead = BlockPos.containing(
                            mc.player.getX() + mo.x * 3,
                            mc.player.getY() - 0.05,
                            mc.player.getZ() + mo.z * 3);
                    if (!blocksMovement(ahead.below())) panic = true;
                }

                float rs = (float) rotationSpeed.getNum();
                float speedMult = (panic ? 1.6f : 1.0f) * rs;
                // Caps re-rolled per frame so a capped step is never the same twice (see the
                // DuplicateRotPlace note in the free-aim path). The locked HEADING itself stays
                // exact — only the speed of the approach to it varies, so it still reads as "locked".
                float capJit = 0.88f + random.nextFloat() * 0.24f;
                float maxYaw = (panic ? 14f : 7f) * rs * capJit;
                float maxPitch = (panic ? 14f : 7f) * rs * capJit;

                // No jitter here by design: while locked to a compass heading the aim is meant to sit
                // dead-still on it, so this path stays fully deterministic.
                if (absYaw < 0.5f) {
                    // STEP the remaining error, never assign the target. currentYaw accumulates the
                    // way a real client's yaw does (vanilla never wraps it), while lockedYaw is a
                    // wrapped compass heading — so assigning it here turned an approach from below
                    // -180 into a +360 leap on the wire: bridge north, arrive at -179.7, snap to
                    // +180. That single ~360 delta after a run of tiny ones is exactly Grim's
                    // AimModulo360 signature ("only a client that % 360's its yaw can do this").
                    // Adding the wrapped error lands on the same direction with no discontinuity.
                    currentYaw += yawDiff;
                    yawVelocity = 0f;
                } else {
                    float yawSpeed = Math.min(absYaw * 0.14f * speedMult, maxYaw);
                    float yawAccel = (yawDiff > 0 ? yawSpeed : -yawSpeed);
                    yawVelocity = yawVelocity * 0.70f + yawAccel * 0.32f;
                    if (Math.abs(yawVelocity) > Math.abs(yawDiff)) yawVelocity = yawDiff;
                    currentYaw += yawVelocity;
                }

                if (absPitch < 1.0f) {
                    currentPitch = targetPitch;
                    pitchVelocity = 0f;
                } else {
                    float pitchSpeed = Math.min(absPitch * 0.15f * speedMult, maxPitch);
                    float pitchAccel = pitchDiff > 0 ? pitchSpeed : -pitchSpeed;
                    pitchVelocity = pitchVelocity * 0.70f + pitchAccel * 0.32f;
                    if (Math.abs(pitchVelocity) > Math.abs(pitchDiff)) pitchVelocity = pitchDiff;
                    currentPitch += pitchVelocity;
                }

                currentYaw = snapGcd(currentYaw);
                currentPitch = snapGcd(currentPitch);
                currentPitch = Math.max(-90f, Math.min(90f, currentPitch));

                RotationUtil.set(currentYaw, currentPitch);
                return;
            }

            if (absYaw < 1.5f && absPitch < 1.5f) {
                // Bleed off speed gently on arrival instead of halving it, so the crosshair coasts to
                // a stop the way a hand does rather than stopping dead the instant it's close.
                yawVelocity *= 0.72f;
                pitchVelocity *= 0.72f;
                currentYaw += yawVelocity;
                currentPitch += pitchVelocity;
                currentYaw = snapGcd(currentYaw);
                currentPitch = snapGcd(currentPitch);
                RotationUtil.set(currentYaw, currentPitch);
                return;
            }

            // Per-frame variation in the turn rate. A fixed proportional gain produces a mathematically
            // smooth, perfectly repeatable approach curve; re-rolling the gain and the momentum blend
            // every frame gives the slightly uneven acceleration a hand actually makes. It still
            // converges, and the overshoot clamp below is untouched, so accuracy is unaffected.
            //
            // The turn is governed by RotationSpeed and is deliberately human — it eases in rather
            // than snapping. An EDGE no longer speeds it up: reaching one before the aim is ready
            // just crouches us until it is (see the movement handler), so there's nothing to rush.
            // Only being already AIRBORNE — past saving by a crouch — kicks in a boost, as a last
            // resort to get the block down before we drop.
            float rs = (float) rotationSpeed.getNum();
            boolean airborne = !player.onGround();
            float boost = airborne ? 2.0f : 1.0f;

            float hz = humanize.isEnabled() ? random.nextFloat() : 0.5f;
            float hp = humanize.isEnabled() ? random.nextFloat() : 0.5f;

            // The speed CAP is re-rolled every frame too. A fixed cap meant that during any real turn
            // the step was exactly the cap, tick after tick — an identical yaw delta at consecutive
            // placements, which is precisely what Grim's DuplicateRotPlace looks for. Wobbling the
            // cap by ±12% (far more than the rotation GCD) means no two deltas can ever match.
            float yawSpeed = Math.min(absYaw * (0.11f + hz * 0.12f) * rs * boost,
                    (airborne ? 14f : 8f) * rs * (0.88f + hz * 0.24f));
            float pitchSpeed = Math.min(absPitch * (0.09f + hp * 0.10f) * rs * boost,
                    (airborne ? 13f : 7.5f) * rs * (0.88f + hp * 0.24f));

            float yawAccel = yawDiff > 0 ? yawSpeed : -yawSpeed;
            float pitchAccel = pitchDiff > 0 ? pitchSpeed : -pitchSpeed;

            yawVelocity = yawVelocity * (0.62f + hz * 0.14f) + yawAccel * (0.18f + hz * 0.11f);
            pitchVelocity = pitchVelocity * (0.62f + hp * 0.14f) + pitchAccel * (0.18f + hp * 0.11f);

            if (Math.abs(yawVelocity) > Math.abs(yawDiff)) yawVelocity = yawDiff;
            if (Math.abs(pitchVelocity) > Math.abs(pitchDiff)) pitchVelocity = pitchDiff;

            currentYaw += yawVelocity;
            currentPitch += pitchVelocity;

            currentYaw = snapGcd(currentYaw);
            currentPitch = snapGcd(currentPitch);
            currentPitch = Math.max(-90f, Math.min(90f, currentPitch));

            RotationUtil.set(currentYaw, currentPitch);
            return;
        }

        if (e instanceof EventTick) {
            if (time == Timing.POST) return;
            if (mc.player == null || mc.level == null) return;
            // Neural's rotation history: what's about to go out, every tick.
            neural.observe(RotationUtil.serverYaw, RotationUtil.serverPitch, mc.player.tickCount);
            predictStep(mc.player);
            // Place first — the click goes along the rotation the last frames picked with — then turn.
            placeTick();
            neuralTick();
        }
    }

    private void placeTick() {
        if (mc.mouseHandler.isRightPressed()) return;

        LocalPlayer player = mc.player;

        int slot = findBlockSlot();
        if (slot == -1) return;

        BlockPos below = BlockPos.containing(
                player.getX(),
                player.getY() - 0.05,
                player.getZ()
        );

        if (tellyActive()) {
            handleTelly(player, below, slot);
            return;
        }

        if (!isFree(below)) return;
        if (cachedSupport == null || cachedHitVec == null || cachedFace == null) return;

        placeBlock(player, slot);
    }

    /** RotMode Neural, a trained aim to use, and not Telly (its timing is its own). */
    private boolean neuralOn() {
        return rotMode.getCurrentMode().equals("Neural") && neuralNet() != null && !neural.failed() && !tellyActive();
    }

    /** Your bridging if it's been trained, else your fight aim, else null. */
    private static AimNet neuralNet() {
        AimNet bridge = AimModel.BRIDGE.get();
        return bridge != null ? bridge : AimModel.COMBAT.get();
    }

    /** Neural: one turn this tick, the one your hand would make toward the face the frames picked. */
    private void neuralTick() {
        if (!neuralOn() || !neuralHasTarget || !rotating || mc.player == null
                || cachedSupport == null || cachedFace == null) {
            neural.reset();
            neuralDue = false;
            neuralCrouch = false;
            return;
        }
        if (placedTick == mc.player.tickCount) {
            // A block went down this tick and its rotation is pinned to the click: no turn this tick.
            neural.hold();
            return;
        }
        LocalPlayer p = mc.player;
        AimNet net = neuralNet();
        AABB box = NeuralAim.outline(mc.level, cachedSupport);
        // The rotation made now is clicked with at the start of next tick, after this tick's move:
        // aim from there.
        Vec3 clickEye = p.getEyePosition().add(nextStep);
        float[] r = neural.stepBlock(p.getEyePosition(), clickEye, box, cachedFace,
                cachedSupport.hashCode() * 31 + cachedFace.ordinal(), net, net == AimModel.BRIDGE.get(),
                AimRecorder.randomnessNow(), AimRecorder.smoothNow(), neuralPull.getNum());
        if (r == null) return;
        currentYaw = r[0];
        currentPitch = r[1];
        yawVelocity = 0f;
        pitchVelocity = 0f;
        RotationUtil.set(currentYaw, currentPitch);
        // For this tick's movement: would that click land? (See the edge crouch.)
        aimErrDeg = (float) NeuralAim.faceMiss(currentYaw, currentPitch, clickEye, box, cachedFace);
        neuralDue = NeuralAim.faceOut(clickEye, box, cachedFace) > 0;
    }

    /**
     * How far this tick's move will take us — Neural aims from there. Vanilla moves by the stored
     * velocity plus the tick's push from the keys; the push isn't known yet, so take last tick's:
     * how far we went, less the velocity we went with. Exact while the keys stay the same, and
     * unlike the stored velocity alone (friction has already taken nearly half off it) it doesn't
     * fall short. Vertically: nothing on the ground, else the stored velocity — gravity comes after.
     */
    private void predictStep(LocalPlayer p) {
        Vec3 v = p.getDeltaMovement();
        Vec3 went = p.position().subtract(p.xo, p.yo, p.zo);
        Vec3 push = went.subtract(lastVelocity);
        lastVelocity = v;
        double x = v.x + push.x, z = v.z + push.z;
        // Pinned at a sneaking edge the estimate can come out backwards: call that standing still.
        if (x * went.x + z * went.z < 0) x = z = 0;
        nextStep = new Vec3(x, p.onGround() ? 0 : v.y, z);
    }

    private float[] smoothTurn(float current, float target, float velocity, boolean isYaw) {
        return smoothTurn(current, target, velocity, isYaw, 1.0f);
    }

    /** As above, with the step and its cap scaled by {@code speed}. */
    private float[] smoothTurn(float current, float target, float velocity, boolean isYaw, float speed) {
        float delta = isYaw ? wrapDegrees(target - current) : (target - current);
        float absDelta = Math.abs(delta);

        if (absDelta < 0.15f) {
            float settled = current + velocity * 0.5f;
            // current + delta, not target — see the AimModulo360 note in the locked-bridge path. The
            // telly targets are wrapped values too, so assigning one straight onto an accumulated
            // yaw is the same ~360 leap across the +-180 seam.
            return new float[]{ Math.abs(velocity) < 0.1f ? current + delta : settled, velocity * 0.4f };
        }

        float t = Math.min(absDelta / 140f, 1.0f);
        float ease = t * t * (3f - 2f * t);

        float step = (absDelta * 0.10f + ease * 4.5f) * speed;
        step = Math.min(step, absDelta);
        step = Math.min(step, 12f * speed);

        float desiredVel = (delta > 0 ? step : -step);

        float newVel = velocity * 0.78f + desiredVel * 0.29f;
        if (Math.abs(newVel) > absDelta) newVel = delta;

        return new float[]{ current + newVel, newVel };
    }

    /**
     * The raw yaw we should be FACING while bridging — opposite our travel. Returns null when there
     * is nothing new to say (standing still with a lock already held), so the caller keeps what it
     * has instead of re-deriving a heading from noise.
     */
    private Float getBridgeFaceYaw(LocalPlayer player) {
        Vec3 motion = player.getDeltaMovement();
        double mx = motion.x;
        double mz = motion.z;

        if (Math.abs(mx) < 0.05 && Math.abs(mz) < 0.05) {
            if (lockedBridgeDirEnum != null) return null;   // barely moving: hold the current lock
            return wrapDegrees(player.getYRot());
        }

        float motionYaw = wrapDegrees((float) (Math.toDegrees(Math.atan2(mz, mx)) - 90.0));
        return wrapDegrees(motionYaw + 180f);
    }

    private BridgeDir yawToBridgeDir(float yaw) {
        yaw = wrapDegrees(yaw);
        if (yaw >= -22.5 && yaw < 22.5) return BridgeDir.SOUTH;
        if (yaw >= 22.5 && yaw < 67.5) return BridgeDir.SOUTHWEST;
        if (yaw >= 67.5 && yaw < 112.5) return BridgeDir.WEST;
        if (yaw >= 112.5 && yaw < 157.5) return BridgeDir.NORTHWEST;
        if (yaw >= 157.5 || yaw < -157.5) return BridgeDir.NORTH;
        if (yaw >= -157.5 && yaw < -112.5) return BridgeDir.NORTHEAST;
        if (yaw >= -112.5 && yaw < -67.5) return BridgeDir.EAST;
        return BridgeDir.SOUTHEAST;
    }

    /**
     * Telly, each tick: sprint-jump off the bridge facing forward, then — once we've been in the air
     * TellyStraight / TellyDiagonal / TellyUp ticks — place every block that's needed until we land.
     * Never places on the ground; that's the point.
     */
    private void handleTelly(LocalPlayer player, BlockPos below, int slot) {
        boolean onGround = player.onGround();
        if (onGround) {
            tellyLockedY = below.getY();
            airTicks = 0;
        } else {
            airTicks++;
        }

        boolean moving = moveKeys();
        boolean facingForward = Math.abs(wrapDegrees(tellyMoveYaw - currentYaw)) < 25f;

        // Sprint only where it can actually hold: on the ground, facing forward. Mid-air we face back
        // at the block, our movement is remapped to "backward", and the game drops sprint — forcing it
        // back on every tick just flipped it on and off and spammed sprint packets.
        ((IKeyMappingExt) mc.options.keySprint).truppware$setPressed(moving);
        if (onGround && moving && facingForward) player.setSprinting(true);

        // Jump: only while moving (or building up with jump held), only facing forward, so every jump
        // is a full sprint-jump in our direction.
        boolean jump = onGround && (jumpHeld() || (moving && facingForward));
        ((IKeyMappingExt) mc.options.keyJump).truppware$setPressed(jump);
        if (jump) tellyHasJumped = true;
        wasOnGround = onGround;

        if (tellyLockedY == Integer.MIN_VALUE) return;
        if (onGround) return;
        if (airTicks < tellyNeed()) return;
        if (cachedSupport == null || cachedHitVec == null || cachedFace == null || targetPlacement == null) return;
        // Building up (jump held) may place above the bridge; otherwise only at its level.
        if (!jumpHeld() && targetPlacement.getY() != tellyLockedY) return;

        Vec3 eye = player.getEyePosition(1.0f);
        double distToHit = eye.distanceTo(cachedHitVec);
        if (distToHit > 5.5) return;

        // Wait until the rotation has actually swung to the support before
        // placing. Compute the target yaw/pitch toward the cached hit vec and
        // require currentYaw/currentPitch to be within a small tolerance.
        // This is what prevents flagging — the place packet only goes out
        // when our rotation actually matches where we're placing.
        double rdx = cachedHitVec.x - eye.x;
        double rdy = cachedHitVec.y - eye.y;
        double rdz = cachedHitVec.z - eye.z;
        double rdistXZ = Math.sqrt(rdx * rdx + rdz * rdz);
        float wantYaw = (float) (Math.toDegrees(Math.atan2(rdz, rdx)) - 90.0f);
        float wantPitch = (float) (-Math.toDegrees(Math.atan2(rdy, rdistXZ)));

        float yawErr = Math.abs(wrapDegrees(wantYaw - currentYaw));
        float pitchErr = Math.abs(wantPitch - currentPitch);

        if (yawErr > 8f || pitchErr > 10f) return;

        ItemStack held = player.getMainHandItem();
        if (held.isEmpty() || !(held.getItem() instanceof BlockItem)) {
            switchSlot(slot);
        }

        placeBlock(player, slot);
    }

    private void placeStackOnTop(LocalPlayer player, int slot, BlockPos base) {
        BlockPos stackCell = base.above();
        if (!isFree(stackCell)) return;
        if (!canPlaceAgainst(base)) return;

        Vec3 stackHit = Vec3.atCenterOf(base).add(0, 0.5, 0);

        switchSlot(slot);
        player.setShiftKeyDown(true);

        BlockHitResult hit = new BlockHitResult(stackHit, Direction.UP, base, false);
        mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        player.swing(InteractionHand.MAIN_HAND);

        player.setShiftKeyDown(false);
    }

    private boolean isAimedAtStackTop(LocalPlayer player, BlockPos base) {
        Vec3 eyePos = player.getEyePosition(1.0f);
        Vec3 topHit = Vec3.atCenterOf(base).add(0, 0.5, 0);

        if (eyePos.distanceTo(topHit) > 4.5) return false;

        double yawRad = Math.toRadians(currentYaw);
        double pitchRad = Math.toRadians(currentPitch);

        double lookX = -Math.sin(yawRad) * Math.cos(pitchRad);
        double lookY = -Math.sin(pitchRad);
        double lookZ =  Math.cos(yawRad) * Math.cos(pitchRad);

        Vec3 end = eyePos.add(lookX * 4.5, lookY * 4.5, lookZ * 4.5);

        BlockHitResult hit = mc.level.clip(new ClipContext(
                eyePos, end,
                ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE,
                player
        ));

        if (hit.getType() != HitResult.Type.BLOCK) return false;
        if (!hit.getBlockPos().equals(base)) return false;
        return hit.getDirection() == Direction.UP;
    }

    private boolean isAimedAtTargetTolerant(LocalPlayer player) {
        if (cachedSupport == null || cachedHitVec == null) return false;

        Vec3 eyePos = player.getEyePosition(1.0f);
        if (eyePos.distanceTo(cachedHitVec) > 5.5) return false;

        double yawRad = Math.toRadians(currentYaw);
        double pitchRad = Math.toRadians(currentPitch);

        double lookX = -Math.sin(yawRad) * Math.cos(pitchRad);
        double lookY = -Math.sin(pitchRad);
        double lookZ =  Math.cos(yawRad) * Math.cos(pitchRad);

        Vec3 end = eyePos.add(lookX * 5.5, lookY * 5.5, lookZ * 5.5);

        BlockHitResult hit = mc.level.clip(new ClipContext(
                eyePos, end,
                ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE,
                player
        ));

        if (hit.getType() != HitResult.Type.BLOCK) return false;
        return hit.getBlockPos().equals(cachedSupport);
    }

    private boolean isAimedAtTarget(LocalPlayer player) {
        if (cachedSupport == null || cachedHitVec == null) return false;

        Vec3 eyePos = player.getEyePosition(1.0f);
        if (eyePos.distanceTo(cachedHitVec) > 4.5) return false;

        double yawRad = Math.toRadians(currentYaw);
        double pitchRad = Math.toRadians(currentPitch);

        double lookX = -Math.sin(yawRad) * Math.cos(pitchRad);
        double lookY = -Math.sin(pitchRad);
        double lookZ =  Math.cos(yawRad) * Math.cos(pitchRad);

        double reach = 4.5;
        Vec3 end = eyePos.add(lookX * reach, lookY * reach, lookZ * reach);

        BlockHitResult hit = mc.level.clip(new ClipContext(
                eyePos, end,
                ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE,
                player
        ));

        if (hit.getType() != HitResult.Type.BLOCK) return false;
        if (!hit.getBlockPos().equals(cachedSupport)) return false;
        if (hit.getDirection() != cachedFace) return false;

        return true;
    }

    private void placeBlock(LocalPlayer player, int slot) {
        if (cachedSupport == null || cachedFace == null || cachedHitVec == null) return;

        // LAST-MOMENT VALIDATION, immediately before the packet leaves. The cache is built on a render
        // frame and by now can be several frames — and a rotation wait — old. In that window the
        // support can be mined out, flooded, or rolled back by a server resync, and the cell we're
        // filling can already be occupied. Clicking anyway is precisely what Grim's AirLiquidPlace
        // fails ("placed against an invalid support"), so re-check the world instead of trusting the
        // cache, and drop the target so the next frame rebuilds it honestly.
        if (!canPlaceAgainst(cachedSupport) || !isFree(cachedSupport.relative(cachedFace))) {
            invalidateTarget();
            return;
        }

        // ROTATE BEFORE PLACING. We only place once the aim has genuinely settled on the block. If it
        // hasn't yet and we're on the ground, we WAIT — the movement handler crouches us at an edge
        // meanwhile, so waiting can't drop us. The one exception is already being airborne: a crouch
        // can't save us there, so as a last resort we place regardless if the block is in reach.
        boolean aimed = isAimedAtTargetTolerant(player);
        if (!aimed) {
            if (player.onGround()) return;
            if (player.getEyePosition(1.0f).distanceTo(cachedHitVec) > 5.0) return;
        }

        // Randomised cadence. This gate used to also bypass on isOnEdge(), which made it dead code:
        // placeBlock is only ever reached with air under our centre, so we are ALWAYS on an edge by
        // the time we get here and the delay never applied once. It now applies whenever we still
        // have ground under us — being AIRBORNE is the one real emergency, since no amount of
        // sneaking saves us there.
        //
        // At sane values this costs nothing: a block of travel is ~175ms sprinting, so a 30-110ms gap
        // has already elapsed while walking to the edge. It only bites once the delay is longer than
        // the walk, which is exactly when you want to see it — and the movement handler then sneaks
        // us through the wait, so a long delay costs speed instead of the drop.
        if (player.onGround() && System.currentTimeMillis() < nextPlaceAt) return;

        // PLACE THROUGH THE VANILLA INPUT PATH, exactly like a player pressing right-click.
        //
        // The old call handed useItemOn a hit result we built ourselves: our chosen face, our own
        // hit vector. Nothing forced that to agree with the rotation we were actually sending, and
        // any disagreement between "where the packet says I clicked" and "where the server's own
        // raycast from my yaw/pitch lands" is a free flag — it is the mismatch, not the timing, that
        // scaffold checks look for.
        //
        // mc.hitResult is vanilla's own pick, and GameRendererMixin already computes it from
        // RotationUtil's server rotation, so it IS the server's raycast. Clicking the use key makes
        // vanilla build the packet from that same result, so the click and the rotation can no longer
        // disagree. EventTick PRE runs at Minecraft.tick() HEAD, ahead of handleKeybinds(), so the
        // click is consumed on this tick — no lost placement.
        if (!(mc.hitResult instanceof BlockHitResult bhr)
                || bhr.getType() != HitResult.Type.BLOCK
                || !bhr.getBlockPos().equals(cachedSupport)
                || bhr.getDirection() != cachedFace) {
            // Vanilla isn't looking where we planned yet. Waiting is safe — the movement handler is
            // crouching us at the edge — and it is the whole point: we only ever click when the
            // client's real crosshair is already on the block.
            return;
        }

        switchSlot(slot);

        // SEND THE ROTATION THE CLICK WAS AIMED WITH — this is what RotationPlace actually measures.
        //
        // Grim ray-traces the placement against the rotation in the flying packet that FOLLOWS it,
        // and accepts only that yaw/pitch or the previous packet's. Our problem was that hitResult
        // is produced by pick(), which runs earlier in a frame than the render event we aim on, so
        // the block we clicked was chosen with one rotation while the flying packet later in this
        // tick carried a newer one. Neither the check's `yaw` nor its `lastYaw` is that intermediate
        // value, so the ray it casts is one Scaffold frame off the ray we actually clicked along —
        // and at up to 14 degrees a frame that is easily a whole block wide at reach. Vanilla has
        // the same one-frame skew, but a hand moves one or two degrees in a frame, not fourteen.
        //
        // Pinning to the pick rotation makes the sent ray the clicked ray by construction: vanilla's
        // own pick already found this block along it, inside the 4.5 interaction range the check
        // uses. It costs one tick of aiming lag on placement ticks and nothing else — the next
        // render frame carries on from currentYaw as usual.
        RotationUtil.set(RotationUtil.pickYaw, RotationUtil.pickPitch);

        // No manual swing: vanilla swings for us when the placement succeeds, and doing both sends a
        // duplicate animation. No sneak either — that only existed to stop the hand-built hit result
        // opening a container, and a real bridging player doesn't sneak to place.
        ((IKeyMappingExt) mc.options.keyUse).truppware$click();
        nextPlaceAt = System.currentTimeMillis() + nextPlaceDelay();
        placedTick = player.tickCount;
        neuralCrouch = false;
    }

    private BlockPos findNearestBlock(BlockPos feet) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;

        for (int dx = -4; dx <= 4; dx++) {
            for (int dz = -4; dz <= 4; dz++) {
                for (int dy = -3; dy <= 0; dy++) {
                    BlockPos pos = feet.offset(dx, dy, dz);
                    // Not just "not air" — a water surface or a patch of grass is not something we can
                    // build against, and picking one is how we ended up clicking air server-side.
                    if (!canPlaceAgainst(pos)) continue;

                    double d = pos.distSqr(feet);
                    if (d < bestDist) {
                        bestDist = d;
                        best = pos;
                    }
                }
            }
        }
        return best;
    }

    private BlockPos stepTowardFeet(BlockPos from, BlockPos feet) {
        int sx = Integer.signum(feet.getX() - from.getX());
        int sy = Integer.signum(feet.getY() - from.getY());
        int sz = Integer.signum(feet.getZ() - from.getZ());

        if (sy > 0 && from.getY() + 1 > feet.getY()) sy = 0;

        int absX = Math.abs(feet.getX() - from.getX());
        int absZ = Math.abs(feet.getZ() - from.getZ());

        BlockPos candidate;

        if (absX >= absZ && sx != 0) {
            candidate = from.offset(sx, 0, 0);
            if (isFree(candidate) && candidate.getY() <= feet.getY()) {
                return candidate;
            }
        }
        if (sz != 0) {
            candidate = from.offset(0, 0, sz);
            if (isFree(candidate) && candidate.getY() <= feet.getY()) {
                return candidate;
            }
        }
        if (sx != 0) {
            candidate = from.offset(sx, 0, 0);
            if (isFree(candidate) && candidate.getY() <= feet.getY()) {
                return candidate;
            }
        }
        if (sx != 0 && sz != 0) {
            candidate = from.offset(sx, 0, sz);
            if (isFree(candidate) && candidate.getY() <= feet.getY()) {
                return candidate;
            }
        }
        if (sy > 0) {
            candidate = from.above();
            if (isFree(candidate) && candidate.getY() <= feet.getY()) {
                return candidate;
            }
        }
        return null;
    }

    private int findBlockSlot() {
        if (mc.player == null) return -1;
        ItemStack held = mc.player.getMainHandItem();
        if (!held.isEmpty() && held.getItem() instanceof BlockItem bi
                && bi.getBlock() != Blocks.AIR) {
            return mc.player.getInventory().getSelectedSlot();
        }
        for (int i = 0; i < 9; i++) {
            ItemStack s = mc.player.getInventory().getItem(i);
            if (!s.isEmpty() && s.getItem() instanceof BlockItem bi
                    && bi.getBlock() != Blocks.AIR) {
                return i;
            }
        }
        return -1;
    }

    /** True when we're standing only partially supported (any corner of the hitbox over air). */
    private boolean isOnEdge() {
        if (mc.player == null || mc.level == null || !mc.player.onGround()) return false;
        AABB box = mc.player.getBoundingBox();
        double y = box.minY - 0.001;
        return !solid(box.minX, y, box.minZ) || !solid(box.minX, y, box.maxZ)
                || !solid(box.maxX, y, box.minZ) || !solid(box.maxX, y, box.maxZ);
    }

    private boolean solid(double x, double y, double z) {
        // blocksMotion, not !isAir — water and grass hold nobody up, and treating them as ground was
        // why we never sneaked when a corner of the hitbox hung over a pool.
        return blocksMovement(BlockPos.containing(x, y, z));
    }

    /** The real per-mouse-count rotation step for the player's sensitivity (Grim's GCD). */
    private double grimGcd() {
        double sens = mc.options.sensitivity().get();
        double f = sens * 0.6 + 0.2;
        return f * f * f * 1.2;   // (sens*0.6+0.2)^3 * 8 * 0.15
    }

    /** Snap a rotation to the nearest multiple of the real mouse GCD so it stays on-grid (bypass). */
    private float snapGcd(float v) {
        double gcd = grimGcd();
        if (gcd <= 0) return v;
        return (float) (Math.round(v / gcd) * gcd);
    }

    private void switchSlot(int slot) {
        if (mc.player == null || slot < 0 || slot > 8) return;
        // The old reflection looked up a field named "selected"; in 1.21 it's "selectedSlot", so this
        // threw (and printed a stack trace) on EVERY placement. setSelectedSlot is the working
        // equivalent and applies immediately. (Same fix as AutoMace/ShieldBreaker/AutoAnchor.)
        mc.player.getInventory().setSelectedSlot(slot);
        ((IKeyMappingExt) mc.options.keyHotbarSlots[slot]).truppware$click();
    }

    private float wrapDegrees(float value) {
        value %= 360f;
        if (value >= 180f)  value -= 360f;
        if (value < -180f) value += 360f;
        return value;
    }


    @Override
    public void onEnable() {
        enabled  = true;
        enabledAt = System.currentTimeMillis();
        rotating = true;
        neural.restart();
        neuralHasTarget = false;
        neuralDue = false;
        neuralCrouch = false;
        lastVelocity = Vec3.ZERO;
        nextStep = Vec3.ZERO;
        if (mc.player != null) {
            // Carry on from the rotation already on the wire (your look, or another module's aim
            // still easing back) instead of writing your look over it — that snapped in one frame.
            currentYaw   = RotationUtil.serverYaw;
            currentPitch = RotationUtil.serverPitch;
            lockedYaw    = mc.player.getYRot();
            tellyMoveYaw = mc.player.getYRot();
            tellyLockedY = (int) Math.floor(mc.player.getY()) - 1;
        }
        yawVelocity   = 0f;
        pitchVelocity = 0f;
        lastFeet = null;
        lockedBridgeDirEnum = null;
        cachedSupport = null;
        cachedFace = null;
        cachedHitVec = null;
        targetPlacement = null;
        tellyPlaceCounter = 0;
        lastBasePlaced = null;
        pendingStackBase = null;
        wasOnGround = true;
        tellyHasJumped = false;
        groundTicks = 0;
        airTicks = 0;
        ticksSinceLastPlace = 999;
        nextPlaceAt = 0L;
        aimOffYaw = 0f; aimOffYawTarget = 0f;
        aimOffPitch = 0f; aimOffPitchTarget = 0f;
        nextAimNoiseAt = 0L;
    }

    @Override
    public void OnDisable() {
        enabled       = false;
        rotating      = false;
        neural.restart();
        neuralHasTarget = false;
        neuralDue = false;
        neuralCrouch = false;
        cachedSupport = null;
        cachedFace    = null;
        cachedHitVec  = null;
        targetPlacement = null;
        lastFeet      = null;
        lockedBridgeDirEnum = null;
        if (mc.player != null) {
            mc.player.setShiftKeyDown(false);
            // Hand the keys back as they physically are, not just "up".
            ((IKeyMappingExt) mc.options.keyJump).truppware$setPressed(jumpHeld());
            ((IKeyMappingExt) mc.options.keySprint).truppware$setPressed(false);
        }
        tellyLockedY = Integer.MIN_VALUE;
        tellyPlaceCounter = 0;
        lastBasePlaced = null;
        pendingStackBase = null;
        tellyHasJumped = false;
        groundTicks = 0;
        airTicks = 0;
        ticksSinceLastPlace = 999;
        nextPlaceAt = 0L;
        aimOffYaw = 0f; aimOffYawTarget = 0f;
        aimOffPitch = 0f; aimOffPitchTarget = 0f;
        nextAimNoiseAt = 0L;
    }
}