package trupp.ware.truppware.module.render;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.EnderChestBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.DispenserBlockEntity;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Vector3fc;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventWorldRender;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.Render3DUtil;

import java.util.ArrayList;
import java.util.Map;

/**
 * Box + tracer ESP for anything that holds items.
 *
 * <p>Rather than maintaining a hand-written block list that inevitably misses something, this keys
 * off {@link Container} — the interface Minecraft itself uses to mean "this holds an inventory". So
 * chests, trapped chests, barrels, shulker boxes, furnaces/blast furnaces/smokers, hoppers,
 * dispensers, droppers, brewing stands, crafters, chiseled bookshelves and decorated pots are all
 * picked up automatically, including any modded or future block that implements it. Ender chests
 * are the one special case: their inventory is per-player, so the block entity deliberately isn't a
 * Container and is matched by block type instead.</p>
 */
public class StorageESP extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    public NumberSetting range   = new NumberSetting("Range", 16, 256, 64, 8);
    public BooleanSetting box    = new BooleanSetting("Box", true);
    public BooleanSetting tracers = new BooleanSetting("Tracers", true);
    public NumberSetting width   = new NumberSetting("Line Width", 0.5, 4.0, 1.4, 0.1);
    public NumberSetting alpha   = new NumberSetting("Opacity", 20, 255, 200, 5);

    // Per-type colours, so a room reads at a glance.
    private static final int C_CHEST   = 0xFFC98A2B;   // amber
    private static final int C_ENDER   = 0xFF9B5CFF;   // violet
    private static final int C_SHULKER = 0xFFD25FD2;   // magenta
    private static final int C_FURNACE = 0xFFE0653A;   // ember
    private static final int C_BARREL  = 0xFFA9762F;   // wood
    private static final int C_HOPPER  = 0xFF8A8F9B;   // steel
    private static final int C_BREW    = 0xFF3FC7B4;   // teal
    private static final int C_OTHER   = 0xFF6FA8FF;   // blue

    public StorageESP() {
        super("StorageESP", Category.RENDER, "Highlights containers through walls", -1);
        addSettings(range, box, tracers, width, alpha);
    }

    /** Anything that holds an inventory. Ender chests are matched by block, see the class note. */
    private static boolean isStorage(BlockEntity be, BlockState state) {
        return be instanceof Container || state.getBlock() instanceof EnderChestBlock;
    }

    private static int colorFor(BlockEntity be) {
        if (be instanceof EnderChestBlockEntity)      return C_ENDER;
        if (be instanceof ShulkerBoxBlockEntity)      return C_SHULKER;
        if (be instanceof ChestBlockEntity)           return C_CHEST;   // covers trapped chests
        if (be instanceof BarrelBlockEntity)          return C_BARREL;
        if (be instanceof AbstractFurnaceBlockEntity) return C_FURNACE; // furnace/blast/smoker
        if (be instanceof BrewingStandBlockEntity)    return C_BREW;
        if (be instanceof HopperBlockEntity
                || be instanceof DispenserBlockEntity) return C_HOPPER; // dropper extends dispenser
        return C_OTHER;
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventWorldRender event)) return;
        if (mc.level == null || mc.player == null) return;

        double maxDist = range.getNum();
        float lw = (float) width.getNum();
        int a = (int) alpha.getNum();
        Vec3 eye = mc.player.getEyePosition(event.getPartialTick());

        // Only walk the chunks that can actually contain something in range.
        int cr = Math.max(1, (int) Math.ceil(maxDist / 16.0));
        ChunkPos pc = mc.player.chunkPosition();

        Vec3 cam = event.getCameraPos();
        Vector3fc fwd = mc.gameRenderer.getMainCamera().forwardVector();
        double sx = cam.x + fwd.x(), sy = cam.y + fwd.y(), sz = cam.z + fwd.z();

        for (int dx = -cr; dx <= cr; dx++) {
            for (int dz = -cr; dz <= cr; dz++) {
                LevelChunk chunk = mc.level.getChunk(pc.x + dx, pc.z + dz);
                if (chunk == null) continue;

                // Snapshot — the block-entity map can mutate as chunks/blocks update mid-frame.
                for (Map.Entry<BlockPos, BlockEntity> en :
                        new ArrayList<>(chunk.getBlockEntities().entrySet())) {

                    BlockPos pos = en.getKey();
                    BlockEntity be = en.getValue();
                    if (be == null) continue;

                    BlockState state = mc.level.getBlockState(pos);
                    if (!isStorage(be, state)) continue;

                    Vec3 center = Vec3.atCenterOf(pos);
                    if (center.distanceTo(eye) > maxDist) continue;

                    int rgb = colorFor(be) & 0xFFFFFF;
                    int col = (a << 24) | rgb;

                    // Use the block's real shape so a chest/hopper boxes tightly instead of a full cube.
                    AABB bb;
                    VoxelShape shape = state.getShape(mc.level, pos);
                    if (shape.isEmpty()) {
                        bb = new AABB(pos.getX(), pos.getY(), pos.getZ(),
                                pos.getX() + 1.0, pos.getY() + 1.0, pos.getZ() + 1.0);
                    } else {
                        bb = shape.bounds().move(pos.getX(), pos.getY(), pos.getZ());
                    }

                    if (box.isEnabled()) Render3DUtil.drawBox(event, bb, col, lw);
                    if (tracers.isEnabled()) {
                        Vec3 c = bb.getCenter();
                        Render3DUtil.drawLine(event, sx, sy, sz, c.x, c.y, c.z, col, lw);
                    }
                }
            }
        }
    }
}
