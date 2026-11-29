package trupp.ware.truppware.module.render;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.joml.Vector3f;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventRender;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.ColourUtil;
import trupp.ware.util.GhostPlayer;
import trupp.ware.util.Images;
import trupp.ware.util.Projection;
import trupp.ware.util.Theme;

import java.util.ArrayList;
import java.util.List;

/**
 * GlowEsp — players glow, through walls, in your colour.
 *
 * <p><b>Glow</b> uses the game's own glowing effect: the player renders as normal and the outline
 * shader draws a soft coloured edge around them through anything (EntityRendererMixin sets the
 * outline colour). <b>Halo</b> adds a bloom on top — a soft wash of the same colour around each
 * player on screen, so they read as lit up rather than just outlined.</p>
 *
 * <p><b>Silhouette</b> is the old look: the body itself replaced by the outline, so only the
 * glowing shape shows.</p>
 */
public class ESP extends Module {

    public static ESP instance;

    private final Minecraft mc = Minecraft.getInstance();

    public ModeSetting mode = new ModeSetting("Mode", List.of("Glow", "Silhouette"));
    public ModeSetting color = new ModeSetting("Color", List.of("Theme", "Rainbow", "Health", "Static"));
    public BooleanSetting halo = new BooleanSetting("Halo", true);
    public NumberSetting haloStrength = new NumberSetting("HaloStrength", 0.1, 1.0, 0.45, 0.05);
    public BooleanSetting self = new BooleanSetting("Self", false);
    public BooleanSetting mobs = new BooleanSetting("Mobs", false);

    /** Who is glowing this tick. Main thread. */
    public final ArrayList<LivingEntity> glowingEntities = new ArrayList<>();

    public ESP() {
        super("GlowEsp", Category.RENDER, "Makes players glow", -1);
        addSettings(mode, color, halo, haloStrength, self, mobs);
        instance = this;
    }

    public boolean silhouette() {
        return mode.getCurrentMode().equals("Silhouette");
    }

    /** The outline colour for {@code e} (opaque ARGB), or 0 for none. Called from entity rendering. */
    public static int outlineFor(Entity e) {
        ESP esp = instance;
        if (esp == null || !esp.toggled || !(e instanceof LivingEntity le)) return 0;
        if (!esp.wants(le)) return 0;
        return 0xFF000000 | esp.colorFor(le);
    }

    private boolean wants(LivingEntity e) {
        if (e.isRemoved() || e.getHealth() <= 0 || e instanceof GhostPlayer) return false;
        if (e == mc.player) return self.isEnabled();
        return e instanceof Player || mobs.isEnabled();
    }

    private int colorFor(LivingEntity e) {
        switch (color.getCurrentMode()) {
            case "Rainbow":
                return ColourUtil.getRainbow(e.getId() * 60, 3f) & 0xFFFFFF;
            case "Health": {
                float f = Mth.clamp(e.getHealth() / Math.max(1f, e.getMaxHealth()), 0f, 1f);
                return ((int) ((1f - f) * 255) << 16) | ((int) (f * 255) << 8) | 0x30;
            }
            case "Static":
                return 0x00E5FF;
            default:
                return Theme.ACCENT & 0xFFFFFF;
        }
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (e instanceof EventTick && time == Timing.PRE) {
            glowingEntities.clear();
            if (mc.level == null || mc.player == null) return;
            if (mobs.isEnabled()) {
                for (Entity en : mc.level.entitiesForRendering()) {
                    if (en instanceof LivingEntity le && wants(le)) glowingEntities.add(le);
                }
            } else {
                for (Player p : mc.level.players()) if (wants(p)) glowingEntities.add(p);
            }
            return;
        }
        if (e instanceof EventRender r && halo.isEnabled() && !silhouette()) drawHalos(r.getGuiGraphics());
    }

    /**
     * The bloom: a soft glow of each player's colour centred on them, sized to how tall they are on
     * screen, plus a tighter, brighter core. Drawn after the world, so it washes over the player like
     * light spilling off them.
     */
    private void drawHalos(GuiGraphics g) {
        if (mc.level == null || glowingEntities.isEmpty() || !Images.GLOW.isReady()) return;
        float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
        int sw = g.guiWidth(), sh = g.guiHeight();
        float strength = (float) haloStrength.getNum();
        for (LivingEntity t : new ArrayList<>(glowingEntities)) {
            if (t.isRemoved()) continue;
            double x = Mth.lerp(pt, t.xOld, t.getX());
            double y = Mth.lerp(pt, t.yOld, t.getY());
            double z = Mth.lerp(pt, t.zOld, t.getZ());
            Vector3f top = Projection.worldToScreen(x, y + t.getBbHeight(), z, sw, sh);
            Vector3f bottom = Projection.worldToScreen(x, y, z, sw, sh);
            if (top == null || bottom == null) continue;
            float h = Math.abs(bottom.y - top.y);
            if (h < 3) continue;
            float cx = (top.x + bottom.x) / 2f, cy = (top.y + bottom.y) / 2f;
            int c = colorFor(t);

            float ow = h * 1.35f, oh = h * 1.8f;
            Images.GLOW.draw(g, cx - ow / 2, cy - oh / 2, ow, oh, Theme.alpha(0xFF000000 | c, 0.55f * strength));
            float iw = h * 0.7f, ih = h * 1.1f;
            Images.GLOW.draw(g, cx - iw / 2, cy - ih / 2, iw, ih, Theme.alpha(0xFF000000 | c, 0.35f * strength));
        }
    }

    @Override
    public void OnDisable() {
        glowingEntities.clear();
    }
}
