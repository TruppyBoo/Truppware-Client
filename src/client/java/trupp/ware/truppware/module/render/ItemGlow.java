package trupp.ware.truppware.module.render;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventRender;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.ColourUtil;
import trupp.ware.util.Images;
import trupp.ware.util.Projection;
import trupp.ware.util.Theme;

import java.util.List;

/**
 * ItemGlow — the items in your hands, and items lying on the ground, glow.
 *
 * <p><b>Held</b>: your first-person items get the enchantment shimmer whether they're enchanted or
 * not (Shimmer), and a soft bloom of colour around them (HeldHalo). The bloom is placed by taking
 * the hand renderer's own transform for the item and projecting it the way the game does, so it
 * follows the item through swings, bobbing and animations.</p>
 *
 * <p><b>Dropped</b>: item entities get the game's own glowing outline in your colour, through walls
 * (EntityRendererMixin), and a bloom around them (DroppedHalo). Rarity colours them like their names:
 * white, yellow, aqua, purple.</p>
 */
public class ItemGlow extends Module {

    public static ItemGlow instance;

    private static final Minecraft mc = Minecraft.getInstance();

    public ModeSetting color = new ModeSetting("Color", List.of("Theme", "Rarity", "Rainbow", "Static"));
    public BooleanSetting held = new BooleanSetting("Held", true);
    public BooleanSetting shimmer = new BooleanSetting("Shimmer", true);
    public BooleanSetting heldHalo = new BooleanSetting("HeldHalo", true);
    public BooleanSetting dropped = new BooleanSetting("Dropped", true);
    public BooleanSetting droppedHalo = new BooleanSetting("DroppedHalo", true);
    public NumberSetting strength = new NumberSetting("Strength", 0.1, 1.0, 0.5, 0.05);
    public NumberSetting range = new NumberSetting("Range", 8, 128, 48, 4);

    /** Set by the hand renderer around building a first-person item — that's when Shimmer applies. */
    public static boolean renderingHeld = false;

    // Where each hand's item is on screen this frame: [0] right, [1] left. Render thread only.
    private static final float[] heldX = new float[2], heldY = new float[2], heldR = new float[2];
    private static final int[] heldColor = new int[2];
    private static final long[] heldAt = new long[2];

    public ItemGlow() {
        super("ItemGlow", Category.RENDER, "Your held items and dropped items glow", -1);
        addSettings(color, held, shimmer, heldHalo, dropped, droppedHalo, strength, range);
        instance = this;
    }

    private static boolean on() {
        return instance != null && instance.toggled;
    }

    /** ItemStackMixin: give this stack the enchantment shimmer? Only while building a held item. */
    public static boolean forceFoil() {
        return renderingHeld && on() && instance.held.isEnabled() && instance.shimmer.isEnabled();
    }

    /** EntityRendererMixin: the outline colour for a dropped item (opaque ARGB), or 0. */
    public static int outlineFor(Entity e) {
        if (!on() || !instance.dropped.isEnabled() || !(e instanceof ItemEntity item)) return 0;
        if (mc.player == null || item.distanceTo(mc.player) > instance.range.getNum()) return 0;
        return 0xFF000000 | instance.colorFor(item.getItem(), item.getId());
    }

    private int colorFor(ItemStack stack, int seed) {
        switch (color.getCurrentMode()) {
            case "Rarity": {
                ChatFormatting f = stack.getRarity().color();
                Integer c = f.getColor();
                return c == null ? 0xFFFFFF : c;
            }
            case "Rainbow":
                return ColourUtil.getRainbow(seed * 60, 3f) & 0xFFFFFF;
            case "Static":
                return 0x00E5FF;
            default:
                return Theme.ACCENT & 0xFFFFFF;
        }
    }

    /**
     * The hand renderer is about to draw {@code stack} with {@code pose} — work out where on screen
     * that is and how big. Vertices end up at projection × model-view × pose, and the hand is always
     * drawn with a 70° field of view whatever your FOV setting, so this is exactly where it lands.
     */
    public static void captureHeld(ItemDisplayContext ctx, Matrix4f pose, ItemStack stack) {
        if (!on() || !instance.held.isEnabled() || !instance.heldHalo.isEnabled() || stack.isEmpty()) return;
        int hand = ctx == ItemDisplayContext.FIRST_PERSON_LEFT_HAND ? 1 : 0;
        var win = mc.getWindow();
        if (win.getWidth() <= 0 || win.getHeight() <= 0) return;

        Matrix4f mv = new Matrix4f(RenderSystem.getModelViewStack()).mul(pose);
        Matrix4f proj = new Matrix4f().perspective((float) Math.toRadians(70), win.getWidth() / (float) win.getHeight(), 0.05f, 100f);
        Vector4f c = proj.transform(mv.transform(new Vector4f(0, 0, 0, 1)));
        Vector4f edge = proj.transform(mv.transform(new Vector4f(0.5f, 0, 0, 1)));
        if (c.w <= 0 || edge.w <= 0) return;

        float gw = win.getGuiScaledWidth(), gh = win.getGuiScaledHeight();
        float x = (c.x / c.w * 0.5f + 0.5f) * gw, y = (1 - (c.y / c.w * 0.5f + 0.5f)) * gh;
        float ex = (edge.x / edge.w * 0.5f + 0.5f) * gw, ey = (1 - (edge.y / edge.w * 0.5f + 0.5f)) * gh;
        heldX[hand] = x;
        heldY[hand] = y;
        heldR[hand] = Math.max(8f, (float) Math.hypot(ex - x, ey - y));
        heldColor[hand] = instance.colorFor(stack, stack.getItem().hashCode());
        heldAt[hand] = System.currentTimeMillis();
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventRender r)) return;
        if (mc.level == null || mc.player == null || !Images.GLOW.isReady()) return;
        GuiGraphics g = r.getGuiGraphics();
        float s = (float) strength.getNum();

        if (dropped.isEnabled() && droppedHalo.isEnabled()) drawDropped(g, s);

        if (held.isEnabled() && heldHalo.isEnabled() && mc.options.getCameraType().isFirstPerson()) {
            long now = System.currentTimeMillis();
            for (int h = 0; h < 2; h++) {
                if (now - heldAt[h] > 100) continue;   // nothing in that hand this frame
                float d = heldR[h] * 3.2f;
                Images.GLOW.draw(g, heldX[h] - d / 2, heldY[h] - d / 2, d, d, Theme.alpha(0xFF000000 | heldColor[h], 0.55f * s));
                float d2 = heldR[h] * 1.6f;
                Images.GLOW.draw(g, heldX[h] - d2 / 2, heldY[h] - d2 / 2, d2, d2, Theme.alpha(0xFF000000 | heldColor[h], 0.35f * s));
            }
        }
    }

    /** A soft bloom around each dropped item in range, sized to how big it is on screen. */
    private void drawDropped(GuiGraphics g, float s) {
        float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
        int sw = g.guiWidth(), sh = g.guiHeight();
        double r = range.getNum();
        for (Entity en : mc.level.entitiesForRendering()) {
            if (!(en instanceof ItemEntity item) || item.distanceTo(mc.player) > r) continue;
            double x = Mth.lerp(pt, item.xOld, item.getX());
            double y = Mth.lerp(pt, item.yOld, item.getY()) + 0.25;
            double z = Mth.lerp(pt, item.zOld, item.getZ());
            Vector3f c = Projection.worldToScreen(x, y, z, sw, sh);
            Vector3f up = Projection.worldToScreen(x, y + 0.4, z, sw, sh);
            if (c == null || up == null) continue;
            float size = Math.max(10f, Math.abs(up.y - c.y) * 4.5f);
            int col = 0xFF000000 | colorFor(item.getItem(), item.getId());
            Images.GLOW.draw(g, c.x - size / 2, c.y - size / 2, size, size, Theme.alpha(col, 0.5f * s));
        }
    }
}
