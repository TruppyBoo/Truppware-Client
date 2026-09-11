package trupp.ware.truppware.module.render;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3x2fStack;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventRender;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.Fonts;
import trupp.ware.util.Theme;

/**
 * Target card: face, name, distance and a health bar, in the same rounded language as the rest.
 *
 * <p>The bar runs accent pink while the target is healthy and shifts toward red as they drop, so it
 * carries the same information a plain colour-coded bar would while still belonging to the palette.
 * Health is interpolated rather than snapped — a bar that jumps is hard to read mid-fight, and the
 * lag is short enough that it never misleads.</p>
 *
 * <p>The card lingers briefly after a target is lost instead of vanishing, which keeps it from
 * strobing while you swing between two people.</p>
 */
public class TargetHud extends Module {

    public NumberSetting range = new NumberSetting("Range", 1, 20, 8, 0.5);
    public BooleanSetting showHealth = new BooleanSetting("HealthBar", true);
    public BooleanSetting showDist   = new BooleanSetting("Distance", true);
    public BooleanSetting showPing   = new BooleanSetting("Ping", true);

    private static final float S_NAME = 0.245f;
    private static final float S_INFO = 0.20f;
    private static final int CARD_W = 122;
    private static final int CARD_H = 40;
    private static final int HEAD   = 22;

    private float anim = 0f;
    private float displayedHealth = 0f;
    private long lastFrame = System.currentTimeMillis();
    private Player lastTarget = null;

    public TargetHud() {
        super("TargetHUD", Category.RENDER, "Shows current target info", -1);
        addSettings(range, showHealth, showDist, showPing);
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventRender event)) return;
        if (!Fonts.SEMIBOLD.isReady() || !Fonts.MEDIUM.isReady()) return;

        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return;
        GuiGraphics g = event.getGuiGraphics();

        long now = System.currentTimeMillis();
        float delta = Math.min((now - lastFrame) / 1000f, 0.1f);
        lastFrame = now;

        Player target = findTarget(mc);
        if (target != null) {
            anim = Math.min(1f, anim + delta * 6f);
            lastTarget = target;
        } else {
            anim = Math.max(0f, anim - delta * 4f);
        }
        if (anim <= 0.01f || lastTarget == null) return;

        Player draw = lastTarget;
        float maxHealth = Math.max(1f, draw.getMaxHealth() + draw.getAbsorptionAmount());
        float realHealth = draw.getHealth() + draw.getAbsorptionAmount();
        if (displayedHealth <= 0f) displayedHealth = realHealth;
        displayedHealth += (realHealth - displayedHealth) * Math.min(1f, delta * 8f);

        float in = anim * anim * (3f - 2f * anim);

        int screenW = g.guiWidth();
        int screenH = g.guiHeight();
        float x = screenW / 2f + 34 + (1f - in) * 14f;   // eases in from the right of the crosshair
        float y = screenH / 2f - CARD_H / 2f;

        Theme.round(g, x, y, x + CARD_W, y + CARD_H, 6, Theme.alpha(Theme.BODY, in));
        Theme.gloss(g, x, y, x + CARD_W, 6, Theme.alpha(Theme.GLASS, in));

        // Face, on its own slightly lighter plate so a bright skin doesn't float on the card.
        float hx = x + 9, hy = y + (CARD_H - HEAD) / 2f;
        Theme.round(g, hx - 2, hy - 2, hx + HEAD + 2, hy + HEAD + 2, 4, Theme.alpha(Theme.ROW_IN, in));
        drawFace(g, draw, hx, hy, HEAD, in);

        float tx = hx + HEAD + 8;
        float tw = CARD_W - (tx - x) - 9;

        String name = draw.getName().getString();
        Fonts.SEMIBOLD.drawString(g, name, tx, y + 7, Theme.alpha(Theme.TEXT, in), S_NAME);

        StringBuilder info = new StringBuilder();
        if (showDist.isEnabled()) info.append(String.format("%.1f blocks", mc.player.distanceTo(draw)));
        if (showPing.isEnabled()) {
            if (info.length() > 0) info.append("  ");
            info.append(getPing(draw)).append("ms");
        }
        if (info.length() > 0) {
            Fonts.MEDIUM.drawString(g, info.toString(), tx, y + 17,
                    Theme.alpha(Theme.TEXT_FAINT, in), S_INFO);
        }

        if (showHealth.isEnabled()) {
            float pct = Math.max(0f, Math.min(1f, displayedHealth / maxHealth));
            float by = y + CARD_H - 11;
            Theme.round(g, tx, by, tx + tw, by + 4, 2, Theme.alpha(0xFF2A2336, in));
            // Pink at full, red at empty: same reading as a colour-coded bar, still on-palette.
            int bar = Theme.lerp(Theme.BAD, Theme.ACCENT, Math.min(1f, pct * 1.6f));
            Theme.round(g, tx, by, tx + tw * pct, by + 4, 2, Theme.alpha(bar, in));

            String hp = String.format("%.0f", realHealth);
            Fonts.SEMIBOLD.drawString(g, hp, tx + tw - Fonts.SEMIBOLD.getWidth(hp, S_INFO), by - 9,
                    Theme.alpha(bar, in), S_INFO);
        }
    }

    /**
     * Blit the 8x8 face (plus the hat layer) out of the skin. Scaled through the pose stack rather
     * than a resized blit so it stays on the one blit overload the rest of the client already uses.
     */
    private void drawFace(GuiGraphics g, Player p, float x, float y, float size, float in) {
        Identifier skin;
        try {
            PlayerInfo info = Minecraft.getInstance().getConnection() == null ? null
                    : Minecraft.getInstance().getConnection().getPlayerInfo(p.getUUID());
            if (info == null) return;
            skin = info.getSkin().body().texturePath();
        } catch (Throwable ignored) {
            return;
        }
        if (skin == null) return;

        int tint = Theme.alpha(0xFFFFFFFF, in);
        Matrix3x2fStack pose = g.pose();
        pose.pushMatrix();
        pose.translate(x, y);
        pose.scale(size / 8f, size / 8f);
        g.blit(RenderPipelines.GUI_TEXTURED, skin, 0, 0, 8, 8, 8, 8, 64, 64, tint);
        g.blit(RenderPipelines.GUI_TEXTURED, skin, 0, 0, 40, 8, 8, 8, 64, 64, tint);
        pose.popMatrix();
    }

    private Player findTarget(Minecraft mc) {
        LocalPlayer self = mc.player;
        if (self == null || mc.level == null) return null;

        Vec3 eye = self.getEyePosition(1.0f);
        double bestDist = range.getNum() * range.getNum();
        Player best = null;

        for (Player p : mc.level.players()) {
            if (p == self) continue;
            if (p.isDeadOrDying() || p.isInvisible()) continue;
            if (p.getTeam() != null && p.getTeam() == self.getTeam()) continue;
            double d = p.getEyePosition(1.0f).distanceToSqr(eye);
            if (d < bestDist) {
                bestDist = d;
                best = p;
            }
        }
        return best;
    }

    private int getPing(Player p) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc.getConnection() != null) {
                PlayerInfo info = mc.getConnection().getPlayerInfo(p.getUUID());
                if (info != null) return info.getLatency();
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    @Override
    public void onEnable() {
        anim = 0f;
        displayedHealth = 0f;
        lastTarget = null;
    }
}
