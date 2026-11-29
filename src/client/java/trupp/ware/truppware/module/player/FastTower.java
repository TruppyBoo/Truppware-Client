package trupp.ware.truppware.module.player;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventFrame;
import trupp.ware.event.events.EventMovementInput;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.interfaces.IKeyMappingExt;
import trupp.ware.interfaces.IMultiPlayerGameModeExt;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.util.DirectionalInput;
import trupp.ware.util.PacketOrder;
import trupp.ware.util.RotationUtil;
import trupp.ware.util.aim.NeuralAim;

import java.util.List;

/**
 * FastTower — hold jump with blocks in your hotbar and it pillars you straight up.
 *
 * <p>Legit: the fastest a tower can climb on real jump physics. The block goes in on the very first
 * tick your feet clear the cell below (three ticks into the jump), and the next jump fires on the
 * very tick you land — jump is let go while airborne, so vanilla's 10-tick jump delay never holds it
 * back. About 2.2 blocks a second, and every tick is a real vanilla tick: Grim simulates your
 * movement (that check isn't experimental) and finds nothing to object to. Nothing climbs faster on
 * Grim without breaking that simulation.</p>
 *
 * <p>Motion: the moment the block is in, you're thrown up again at jump speed instead of waiting to
 * land — a block every 3 ticks, about 6.7 a second. That's movement Grim's simulation knows is
 * impossible: blatant, for servers without it.</p>
 *
 * <p>Placing goes through vanilla's own right click, aimed straight down at the block you're
 * standing on — the click and the rotation the server sees always agree. Scaffold steps aside while
 * it's towering.</p>
 */
public class FastTower extends Module {

    public static FastTower instance;

    private final Minecraft mc = Minecraft.getInstance();

    public ModeSetting mode = new ModeSetting("Mode", List.of("Legit", "Motion"));
    /** Let go of the movement keys while towering, so you go straight up instead of drifting off. */
    public BooleanSetting stopMove = new BooleanSetting("StopMove", true);

    private boolean towering = false;
    private int returnSlot = -1;
    /** The rotation we're holding while towering (yaw kept, pitch eased down to straight below). */
    private float yaw, pitch;

    public FastTower() {
        super("FastTower", Category.PLAYER, "Hold jump to pillar straight up as fast as possible", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(mode, stopMove);
        instance = this;
    }

    /** Scaffold reads this and stands aside. */
    public static boolean towering() {
        FastTower t = instance;
        return t != null && t.toggled && t.towering;
    }

    @Override
    public void onEvent(Event e, Timing time) {
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) {
            towering = false;
            return;
        }

        if (e instanceof EventMovementInput mi) {
            if (!towering) return;
            // Jump only while on the ground: let go in the air and vanilla's jump delay resets, so the
            // next jump fires the tick we land.
            mi.setJump(p.onGround());
            if (stopMove.isEnabled()) mi.setDirectionalInput(DirectionalInput.NONE);
            return;
        }

        if (e instanceof EventFrame) {
            if (!towering) return;
            ease();
            RotationUtil.set(yaw, pitch);
            return;
        }

        if (!(e instanceof EventTick) || time != Timing.PRE) return;

        boolean want = wantTower(p);
        if (want && !towering) {
            // Start from the rotation on the wire, not your look — no jump in what the server sees.
            yaw = RotationUtil.serverYaw;
            pitch = RotationUtil.serverPitch;
        }
        towering = want;
        if (!towering) {
            restoreSlot();
            return;
        }

        // Hold our rotation for this tick too: the crosshair pick that the click uses runs after this.
        RotationUtil.set(yaw, pitch);
        placeIfReady(p);
    }

    /** Jump held, blocks to hand, nothing that makes towering silly. */
    private boolean wantTower(LocalPlayer p) {
        if (mc.screen != null || !mc.options.keyJump.isDown()) return false;
        if (p.isPassenger() || p.isFallFlying() || p.getAbilities().flying || p.isInWater() || p.isInLava()) return false;
        if (!stopMove.isEnabled() && (mc.options.keyUp.isDown() || mc.options.keyDown.isDown()
                || mc.options.keyLeft.isDown() || mc.options.keyRight.isDown())) return false;
        return blockSlot(p) >= 0;
    }

    /** Pitch eases down to straight below, a mouse step at a time; yaw is left where it was. */
    private void ease() {
        float target = 90f;
        float d = target - pitch;
        if (Math.abs(d) < 0.01f) return;
        float step = Mth.clamp(d * 0.45f, -25f, 25f);
        if (Math.abs(step) < 0.6f) step = Math.copySign(Math.min(0.6f, Math.abs(d)), d);
        double gcd = NeuralAim.gcd();
        step = (float) (Math.round(step / gcd) * gcd);
        if (step == 0f) step = (float) Math.copySign(gcd, d);
        pitch = Mth.clamp(pitch + step, -90f, 90f);
    }

    private void placeIfReady(LocalPlayer p) {
        // The cell our feet just left, once we're wholly above it.
        BlockPos cell = new BlockPos(Mth.floor(p.getX()), Mth.floor(p.getY()) - 1, Mth.floor(p.getZ()));
        BlockPos support = cell.below();
        if (!isFree(cell) || !solid(support)) return;
        if (p.getBoundingBox().minY < cell.getY() + 1.0) return;
        if (RotationUtil.serverPitch < 80f) return;   // still turning down

        // The click will go wherever the server rotation points: make sure that's this block's top.
        Vec3 eye = p.getEyePosition();
        double yr = Math.toRadians(RotationUtil.serverYaw), pr = Math.toRadians(RotationUtil.serverPitch);
        Vec3 look = new Vec3(-Math.sin(yr) * Math.cos(pr), -Math.sin(pr), Math.cos(yr) * Math.cos(pr));
        BlockHitResult hit = mc.level.clip(new ClipContext(eye, eye.add(look.scale(p.blockInteractionRange())),
                ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
        if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(support) || hit.getDirection() != Direction.UP) return;

        int slot = blockSlot(p);
        if (slot < 0) return;
        if (slot != p.getInventory().getSelectedSlot()) {
            // A slot change has to lead its tick; if something's already gone out, next tick.
            if (!PacketOrder.canChangeSlot()) return;
            if (returnSlot < 0) returnSlot = p.getInventory().getSelectedSlot();
            p.getInventory().setSelectedSlot(slot);
            ((IMultiPlayerGameModeExt) mc.gameMode).truppware$ensureCarriedItem();
        }

        // Vanilla's right click, on vanilla's own pick of this rotation — handled later this tick.
        ((IKeyMappingExt) mc.options.keyUse).truppware$click();

        if (mode.getCurrentMode().equals("Motion")) {
            Vec3 v = p.getDeltaMovement();
            p.setDeltaMovement(v.x, 0.42, v.z);
        }
    }

    private boolean isFree(BlockPos pos) {
        var s = mc.level.getBlockState(pos);
        return s.isAir() || s.canBeReplaced();
    }

    private boolean solid(BlockPos pos) {
        var s = mc.level.getBlockState(pos);
        return !s.isAir() && !s.canBeReplaced() && !s.getCollisionShape(mc.level, pos).isEmpty();
    }

    /** The held block if it's a full one, else the first full block in the hotbar. -1 if none. */
    private int blockSlot(LocalPlayer p) {
        int held = p.getInventory().getSelectedSlot();
        if (towerBlock(p.getInventory().getItem(held))) return held;
        for (int i = 0; i < 9; i++) {
            if (towerBlock(p.getInventory().getItem(i))) return i;
        }
        return -1;
    }

    private boolean towerBlock(ItemStack s) {
        if (s.isEmpty() || !(s.getItem() instanceof BlockItem bi)) return false;
        var state = bi.getBlock().defaultBlockState();
        // Full cube you can stand on; nothing that falls out from under you.
        return state.isCollisionShapeFullBlock(mc.level, BlockPos.ZERO) && !(bi.getBlock() instanceof FallingBlock);
    }

    private void restoreSlot() {
        if (returnSlot < 0 || mc.player == null || mc.gameMode == null) return;
        if (!PacketOrder.canChangeSlot()) return;
        mc.player.getInventory().setSelectedSlot(returnSlot);
        ((IMultiPlayerGameModeExt) mc.gameMode).truppware$ensureCarriedItem();
        returnSlot = -1;
    }

    @Override
    public void OnDisable() {
        towering = false;
        restoreSlot();
        returnSlot = -1;
    }
}
