package trupp.ware.truppware.module.render;

import net.minecraft.client.Minecraft;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventFrame;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;

import java.util.Set;

/**
 * XRay — hide the world and leave the ores standing in it.
 *
 * <p>Done at the one place that decides whether a block face is drawn at all
 * ({@code Block.shouldRenderFace}, hooked by {@code BlockXRayMixin}) rather than by drawing boxes
 * over the top of the terrain. That single decision covers both halves of the effect: say no for
 * ordinary blocks and they vanish entirely, say yes for ores and every one of their faces draws even
 * though they are fully buried and would normally be culled against their neighbours. It costs
 * nothing per frame either — the ores render as ordinary chunk geometry, so there is no per-block
 * scanning and no extra draw calls.</p>
 */
public class XRay extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    /** Read from the render thread by BlockXRayMixin on every face test. */
    public static volatile boolean active = false;
    private static XRay INSTANCE;

    /**
     * Buried ore sits in pitch darkness, and a face's light comes from the neighbour it faces — so
     * without this the ores render as black silhouettes and the module looks broken. On by default
     * because XRay is close to useless without it.
     */
    public BooleanSetting bright = new BooleanSetting("Fullbright", true);
    // Both off by default: this is an ore finder, and anything else left visible is just clutter you
    // have to look past. Turn them on if you want them.
    public BooleanSetting chests = new BooleanSetting("Chests", false);
    public BooleanSetting spawners = new BooleanSetting("Spawners", false);

    /** Ores, and only ores — every vanilla ore including both stone and deepslate variants. */
    private static final Set<Block> ORES = Set.of(
            Blocks.COAL_ORE,     Blocks.DEEPSLATE_COAL_ORE,
            Blocks.IRON_ORE,     Blocks.DEEPSLATE_IRON_ORE,
            Blocks.COPPER_ORE,   Blocks.DEEPSLATE_COPPER_ORE,
            Blocks.GOLD_ORE,     Blocks.DEEPSLATE_GOLD_ORE,
            Blocks.REDSTONE_ORE, Blocks.DEEPSLATE_REDSTONE_ORE,
            Blocks.LAPIS_ORE,    Blocks.DEEPSLATE_LAPIS_ORE,
            Blocks.EMERALD_ORE,  Blocks.DEEPSLATE_EMERALD_ORE,
            Blocks.DIAMOND_ORE,  Blocks.DEEPSLATE_DIAMOND_ORE,
            Blocks.NETHER_GOLD_ORE, Blocks.NETHER_QUARTZ_ORE,
            Blocks.ANCIENT_DEBRIS);

    private static final Set<Block> CONTAINERS = Set.of(
            Blocks.CHEST, Blocks.TRAPPED_CHEST, Blocks.ENDER_CHEST, Blocks.BARREL,
            Blocks.SHULKER_BOX, Blocks.HOPPER, Blocks.DISPENSER, Blocks.DROPPER,
            Blocks.FURNACE, Blocks.BLAST_FURNACE, Blocks.SMOKER, Blocks.BREWING_STAND);

    // Last applied toggle values, so a change can trigger the chunk rebuild it needs to take effect.
    private boolean lastChests, lastSpawners;
    private double previousGamma = 1.0;
    private boolean gammaRaised = false;

    public XRay() {
        super("XRay", Category.RENDER, "See ores through terrain", -1);
        addSettings(bright, chests, spawners);
        INSTANCE = this;
    }

    /** The whole effect: true = draw this face, false = the block isn't there as far as the renderer knows. */
    public static boolean isVisible(BlockState state) {
        Block b = state.getBlock();
        if (ORES.contains(b)) return true;
        if (INSTANCE == null) return false;
        if (INSTANCE.chests.isEnabled() && CONTAINERS.contains(b)) return true;
        if (INSTANCE.spawners.isEnabled() && (b == Blocks.SPAWNER || b == Blocks.TRIAL_SPAWNER)) return true;
        return false;
    }

    @Override
    public void onEnable() {
        active = true;
        lastChests = chests.isEnabled();
        lastSpawners = spawners.isEnabled();
        applyGamma(bright.isEnabled());
        rebuild();
    }

    @Override
    public void OnDisable() {
        active = false;
        applyGamma(false);
        rebuild();
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventFrame)) return;

        // Face visibility is baked into the chunk mesh, so changing WHICH blocks count only takes
        // effect after a rebuild. Watch the toggles rather than making the user re-toggle the module.
        if (chests.isEnabled() != lastChests || spawners.isEnabled() != lastSpawners) {
            lastChests = chests.isEnabled();
            lastSpawners = spawners.isEnabled();
            rebuild();
        }

        if (bright.isEnabled() != gammaRaised) applyGamma(bright.isEnabled());
    }

    /** Re-mesh every loaded chunk — nothing changes on screen until the meshes are rebuilt. */
    private void rebuild() {
        if (mc.levelRenderer != null && mc.level != null) mc.levelRenderer.allChanged();
    }

    private void applyGamma(boolean on) {
        if (on == gammaRaised) return;
        if (on) {
            previousGamma = getGamma();
            setGamma(1000.0);
        } else {
            setGamma(previousGamma);
        }
        gammaRaised = on;
    }

    // Same reflective route the Fullbright module uses: the brightness option clamps through its
    // normal setter, so the backing value has to be written directly.
    private void setGamma(double value) {
        try {
            java.lang.reflect.Field f = mc.options.gamma().getClass().getDeclaredField("value");
            f.setAccessible(true);
            f.set(mc.options.gamma(), value);
        } catch (Exception ignored) {
        }
    }

    private double getGamma() {
        try {
            java.lang.reflect.Field f = mc.options.gamma().getClass().getDeclaredField("value");
            f.setAccessible(true);
            return (double) f.get(mc.options.gamma());
        } catch (Exception ignored) {
        }
        return 1.0;
    }
}
