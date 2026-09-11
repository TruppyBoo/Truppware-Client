package trupp.ware.truppware.module.player;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventFrame;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.RotationUtil;

import java.util.ArrayList;
import java.util.List;

/**
 * Breaker — mines beds and eggs, including ones you have no line of sight to.
 *
 * <p>Rotation is silent, driven through {@link RotationUtil} exactly like Aura, so the move-fix in
 * EntityMixin applies for free and your movement is unaffected by where the module is looking.</p>
 *
 * <p><b>Normal</b> goes straight for the bed. <b>Watchdog</b> opens it up first: it breaks the ONE
 * block covering the bed on the side we are standing on — not the whole shell, just the single block
 * in the way — and then takes the bed. That ordering is the point of the mode. The cover comes off
 * through the wall, but by the time the bed itself is the target it is sitting in the open, so the
 * break that actually matters is a plainly legitimate one with real line of sight.</p>
 */
public class Breaker extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    public ModeSetting mode = new ModeSetting("Mode", List.of("Normal", "Watchdog"));
    public NumberSetting range = new NumberSetting("Range", 1, 6, 4.5, 0.1);
    public BooleanSetting beds = new BooleanSetting("Beds", true);
    public BooleanSetting eggs = new BooleanSetting("Eggs", true);
    public BooleanSetting rotate = new BooleanSetting("Rotate", true);
    public NumberSetting rotationSpeed = new NumberSetting("RotationSpeed", 0.3, 3.0, 1.0, 0.1);

    private BlockPos target;
    private Direction targetFace = Direction.UP;

    private float curYaw, curPitch;
    /** Angular error to the target, refreshed each frame; the tick reads it to gate the packets. */
    private float aimErr = 999f;

    public Breaker() {
        super("Breaker", Category.PLAYER, "Breaks beds and eggs, through walls", -1);
        addSettings(mode, range, beds, eggs, rotate, rotationSpeed);
    }

    @Override
    public void onEnable() {
        if (mc.player != null) {
            curYaw = mc.player.getYRot();
            curPitch = mc.player.getXRot();
        }
        target = null;
        aimErr = 999f;
    }

    @Override
    public void OnDisable() {
        if (mc.gameMode != null) mc.gameMode.stopDestroyBlock();
        target = null;
        aimErr = 999f;
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (mc.player == null || mc.level == null || mc.gameMode == null) return;

        // Per-frame: turn toward whatever the tick picked. EventFrame rather than EventRender so the
        // aim keeps moving with the HUD hidden.
        if (e instanceof EventFrame) {
            if (target == null || !rotate.isEnabled()) { aimErr = 999f; return; }
            aimAt(faceCentre(target, targetFace));
            return;
        }

        if (!(e instanceof EventTick) || time == Timing.POST) return;

        BlockPos previous = target;
        target = chooseTarget();

        if (target == null) {
            if (previous != null) mc.gameMode.stopDestroyBlock();
            return;
        }

        LocalPlayer p = mc.player;
        targetFace = faceToward(target, p.getEyePosition(1.0f));

        // Don't send a break for a block we are not yet pointing at. Breaking through a wall is the
        // whole feature, but breaking one thing while aimed at another is a different matter — that
        // mismatch is trivially checkable server-side, and free to avoid by just waiting a few ticks
        // for the turn to land.
        if (rotate.isEnabled() && aimErr > 20f) return;

        if (!target.equals(previous)) mc.gameMode.stopDestroyBlock();

        // continueDestroyBlock restarts by itself when the position changes, so this one call covers
        // both beginning a new block and progressing the current one.
        mc.gameMode.continueDestroyBlock(target, targetFace);
        p.swing(InteractionHand.MAIN_HAND);
    }

    /** Watchdog opens a way in first; Normal goes straight for the bed. */
    private BlockPos chooseTarget() {
        List<BlockPos> targets = findTargets();
        if (targets.isEmpty()) return null;

        BlockPos bed = nearest(targets);
        if (mode.getCurrentMode().equals("Watchdog")) {
            BlockPos cover = accessBlock(bed);
            if (cover != null) return cover;
        }
        return bed;
    }

    /** Beds and eggs within reach. */
    private List<BlockPos> findTargets() {
        List<BlockPos> out = new ArrayList<>();
        Vec3 eye = mc.player.getEyePosition(1.0f);
        double r = range.getNum();
        int ri = (int) Math.ceil(r);
        BlockPos origin = mc.player.blockPosition();

        for (int dx = -ri; dx <= ri; dx++) {
            for (int dy = -ri; dy <= ri; dy++) {
                for (int dz = -ri; dz <= ri; dz++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    if (!isTargetBlock(mc.level.getBlockState(pos))) continue;
                    if (blockDist(eye, pos) > r) continue;
                    out.add(pos);
                }
            }
        }
        return out;
    }

    /**
     * The ONE block standing between us and the bed: the block touching it on the face pointing our
     * way. Null once that side is already open, which is the signal to go for the bed itself.
     *
     * <p>Only this one block, never the rest of the shell — the rest is not in our way, and mining
     * blocks we do not need is slower and far more conspicuous than taking the single one that
     * actually gates access. A bed's own other half is excluded by breakable(), so the two halves
     * never treat each other as cover.</p>
     */
    private BlockPos accessBlock(BlockPos bed) {
        Vec3 eye = mc.player.getEyePosition(1.0f);
        BlockPos cover = bed.relative(faceToward(bed, eye));
        if (!breakable(cover)) return null;                       // already open
        if (blockDist(eye, cover) > range.getNum()) return null;  // can't reach it anyway
        return cover;
    }

    private BlockPos nearest(List<BlockPos> list) {
        Vec3 eye = mc.player.getEyePosition(1.0f);
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos p : list) {
            double d = blockDist(eye, p);
            if (d < bestDist) { bestDist = d; best = p; }
        }
        return best;
    }

    private boolean isTargetBlock(BlockState s) {
        Block b = s.getBlock();
        if (beds.isEnabled() && b instanceof BedBlock) return true;
        return eggs.isEnabled() && b == Blocks.DRAGON_EGG;
    }

    /** Breakable cover: something real, not liquid, not bedrock, and not the bed itself. */
    private boolean breakable(BlockPos pos) {
        BlockState s = mc.level.getBlockState(pos);
        if (s.isAir()) return false;
        if (s.getBlock() instanceof LiquidBlock) return false;
        if (isTargetBlock(s)) return false;
        return s.getDestroySpeed(mc.level, pos) >= 0f;   // bedrock and friends report -1
    }

    /** Distance from the eye to the nearest point of the block, which is what reach is measured on. */
    private double blockDist(Vec3 eye, BlockPos p) {
        double dx = Math.max(p.getX() - eye.x, Math.max(0, eye.x - (p.getX() + 1)));
        double dy = Math.max(p.getY() - eye.y, Math.max(0, eye.y - (p.getY() + 1)));
        double dz = Math.max(p.getZ() - eye.z, Math.max(0, eye.z - (p.getZ() + 1)));
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /** The face pointing most directly at us — the one a player standing here would actually click. */
    private Direction faceToward(BlockPos pos, Vec3 eye) {
        Vec3 away = eye.subtract(Vec3.atCenterOf(pos));
        Direction best = Direction.UP;
        double bestDot = -Double.MAX_VALUE;
        for (Direction d : Direction.values()) {
            double dot = away.x * d.getStepX() + away.y * d.getStepY() + away.z * d.getStepZ();
            if (dot > bestDot) { bestDot = dot; best = d; }
        }
        return best;
    }

    private Vec3 faceCentre(BlockPos pos, Direction face) {
        return Vec3.atCenterOf(pos).add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
    }

    /** Eased silent turn onto a point, claimed through RotationUtil so the move-fix comes along. */
    private void aimAt(Vec3 point) {
        Vec3 eye = mc.player.getEyePosition(1.0f);
        double dx = point.x - eye.x;
        double dy = point.y - eye.y;
        double dz = point.z - eye.z;
        double distXZ = Math.sqrt(dx * dx + dz * dz);

        float wantYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float wantPitch = (float) (-Math.toDegrees(Math.atan2(dy, distXZ)));

        float yawDiff = wrapDegrees(wantYaw - curYaw);
        float pitchDiff = wantPitch - curPitch;
        aimErr = (float) Math.sqrt(yawDiff * yawDiff + pitchDiff * pitchDiff);

        float rs = (float) rotationSpeed.getNum();
        float cap = 14f * rs;

        // Always STEP the wrapped error, never assign the target: curYaw accumulates the way a real
        // client's does, so assigning a wrapped angle onto it can leap ~360 on the wire and trip
        // AimModulo360.
        curYaw += clamp(yawDiff * 0.28f * rs, -cap, cap);
        curPitch += clamp(pitchDiff * 0.28f * rs, -cap, cap);
        curPitch = clamp(curPitch, -90f, 90f);

        curYaw = snapGcd(curYaw);
        curPitch = snapGcd(curPitch);

        RotationUtil.set(curYaw, curPitch);
    }

    /** Snap to the real per-mouse-count rotation step, so consecutive deltas stay GCD multiples. */
    private float snapGcd(float v) {
        double sens = mc.options.sensitivity().get();
        double f = sens * 0.6 + 0.2;
        double gcd = f * f * f * 1.2;
        if (gcd <= 0) return v;
        return (float) (Math.round(v / gcd) * gcd);
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    private static float wrapDegrees(float value) {
        value %= 360f;
        if (value >= 180f) value -= 360f;
        if (value < -180f) value += 360f;
        return value;
    }
}
