package trupp.ware.truppware.module.render;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SpawnerBlockEntity;
import net.minecraft.world.level.block.entity.TrialSpawnerBlockEntity;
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
 * Box + tracer ESP for mob spawners, matching StorageESP's look and controls.
 *
 * <p>Covers both the classic monster spawner and 1.21's trial spawner, coloured apart so they're
 * distinguishable at a glance.</p>
 */
public class SpawnerESP extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    public NumberSetting range   = new NumberSetting("Range", 16, 256, 64, 8);
    public BooleanSetting box    = new BooleanSetting("Box", true);
    public BooleanSetting tracers = new BooleanSetting("Tracers", true);
    public NumberSetting width   = new NumberSetting("Line Width", 0.5, 4.0, 1.4, 0.1);
    public NumberSetting alpha   = new NumberSetting("Opacity", 20, 255, 200, 5);

    private static final int C_SPAWNER = 0xFFFF4D4D;   // red
    private static final int C_TRIAL   = 0xFFFFC24D;   // amber

    public SpawnerESP() {
        super("SpawnerESP", Category.RENDER, "Highlights mob spawners through walls", -1);
        addSettings(range, box, tracers, width, alpha);
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventWorldRender event)) return;
        if (mc.level == null || mc.player == null) return;

        double maxDist = range.getNum();
        float lw = (float) width.getNum();
        int a = (int) alpha.getNum();
        Vec3 eye = mc.player.getEyePosition(event.getPartialTick());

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

                    int rgb;
                    if (be instanceof SpawnerBlockEntity) rgb = C_SPAWNER & 0xFFFFFF;
                    else if (be instanceof TrialSpawnerBlockEntity) rgb = C_TRIAL & 0xFFFFFF;
                    else continue;

                    Vec3 center = Vec3.atCenterOf(pos);
                    if (center.distanceTo(eye) > maxDist) continue;

                    int col = (a << 24) | rgb;

                    BlockState state = mc.level.getBlockState(pos);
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
