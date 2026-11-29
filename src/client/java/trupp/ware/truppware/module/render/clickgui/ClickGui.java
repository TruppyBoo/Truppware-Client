package trupp.ware.truppware.module.render.clickgui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Manager;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.truppware.module.settings.Setting;
import trupp.ware.util.CustomFontRenderer;
import trupp.ware.util.Fonts;
import trupp.ware.util.Theme;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The click GUI: compact rounded cards, one per category, on a dimmed world.
 *
 * <p>Module names sit centred in their own pill with a state dot on the right. That is the whole
 * read of the panel — centred pink means on, centred grey means off — so a category can be scanned
 * without reading any of it.</p>
 *
 * <p>Each panel scrolls independently and never grows past the bottom of the screen, so a category
 * with thirty modules is as usable as one with three. Scrolling is per-panel rather than global
 * because the panels are side by side: a single shared offset would drag categories you weren't
 * looking at. The offset eases rather than jumping, and is clamped to the content, so a panel that
 * fits entirely can't be scrolled at all.</p>
 *
 * <p>Everything animates on real frame time — open fade, hover glow, on/off cross-fade, settings
 * revealing under a scissor clip, the slider knob and the scroll — so it looks the same at any
 * frame rate. The motion is the polish; the palette stays quiet and lets the accent carry meaning.</p>
 */
public class ClickGui extends Screen {

    private static final int PANEL_W   = 112;
    private static final int HEADER_H  = 20;
    private static final int ROW_H     = 15;
    private static final int SETTING_H = 13;
    private static final int MODE_H    = 22;
    private static final int PAD       = 5;
    private static final int RADIUS    = 6;
    private static final int MARGIN_Y  = 12;
    private static final int GAP       = 8;

    private static final float S_HEADER = 0.245f;
    private static final float S_ROW    = 0.205f;
    private static final float S_SET    = 0.180f;
    private static final float S_CHIP   = 0.165f;

    private static final float SPD_OPEN    = 9f;
    private static final float SPD_HOVER   = 16f;
    private static final float SPD_TOGGLE  = 12f;
    private static final float SPD_EXPAND  = 13f;
    private static final float SPD_SLIDER  = 20f;
    private static final float SPD_TOOLTIP = 14f;
    private static final float SPD_SCROLL  = 17f;

    private static final Map<String, float[]> panelPos = new HashMap<>();
    private static final Set<String> expanded = new HashSet<>();
    /** Per-category scroll: [0] = where we're heading, [1] = where we're drawn. */
    private static final Map<String, float[]> scroll = new HashMap<>();

    private Category dragPanel;
    private float dragOffX, dragOffY;
    private NumberSetting dragSlider;
    private float sliderTrackX, sliderTrackW;

    private Module hoveredModule = null;
    private long hoverStartMs = 0L;
    private static final long HOVER_DELAY_MS = 380;

    private long lastFrameMs = 0L;
    private float openAnim = 0f;
    private float tooltipAnim = 0f;
    private final Map<String, Float> hoverAnim = new HashMap<>();
    private final Map<String, Float> toggleAnim = new HashMap<>();
    private final Map<String, Float> expandAnim = new HashMap<>();
    private final Map<String, Float> sliderAnim = new HashMap<>();

    public ClickGui() {
        super(Component.literal("TruppWare"));
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private float[] pos(Category c, int index) {
        return panelPos.computeIfAbsent(c.name(),
                k -> new float[]{ 12 + index * (PANEL_W + GAP), MARGIN_Y });
    }

    private float[] scrollOf(Category c) {
        return scroll.computeIfAbsent(c.name(), k -> new float[]{ 0f, 0f });
    }

    private static boolean in(double mx, double my, float x, float y, float w, float h) {
        return mx >= x && mx <= x + w && my >= y && my <= y + h;
    }

    // ── Easing ───────────────────────────────────────────────────────────────

    private static float ease(float cur, float target, float dt, float speed) {
        return cur + (target - cur) * (1f - (float) Math.exp(-dt * speed));
    }

    private float animF(Map<String, Float> m, String key, float target, float dt, float speed, float initial) {
        float v = ease(m.getOrDefault(key, initial), target, dt, speed);
        if (Math.abs(v - target) < 0.002f) v = target;
        m.put(key, v);
        return v;
    }

    private float anim(Map<String, Float> m, String key, boolean on, float dt, float speed, float initial) {
        return animF(m, key, on ? 1f : 0f, dt, speed, initial);
    }

    private float expandProgress(Module m) {
        return expandAnim.getOrDefault(m.name, expanded.contains(m.name) ? 1f : 0f);
    }

    private float settingsHeight(Module m) {
        float h = 0;
        for (Setting s : m.getSettings()) h += settingHeight(s);
        return h * expandProgress(m);
    }

    // ── Mode chips ───────────────────────────────────────────────────────────
    //
    // A mode setting's options are chips that WRAP onto as many rows as they need. They used to sit
    // on one row and simply stop at the panel edge — every option past the first few was never
    // drawn, so a setting with many modes looked like it only had three.

    private static final float SET_W = PANEL_W - PAD * 2 - 6;
    private static final float CHIP_H = 9, CHIP_GAP = 2;

    private float chipW(String mode) {
        return tw(Fonts.MEDIUM, mode, S_CHIP) + 6;
    }

    private int chipRows(ModeSetting m) {
        int rows = 1;
        float cx = 0;
        for (String mode : m.getModes()) {
            float cw = chipW(mode);
            if (cx > 0 && cx + cw > SET_W) { rows++; cx = 0; }
            cx += cw + CHIP_GAP;
        }
        return rows;
    }

    /** Label, then a row of chips per {@link #chipRows} — one row is the old MODE_H exactly. */
    private float settingHeight(Setting s) {
        if (s instanceof ModeSetting m) return MODE_H + (chipRows(m) - 1) * (CHIP_H + CHIP_GAP);
        return SETTING_H;
    }

    /** Total height every row of this category wants, settings included. */
    private float contentHeight(List<Module> modules) {
        float h = PAD;
        for (Module m : modules) h += ROW_H + 2 + settingsHeight(m);
        return h;
    }

    /** How much body we can actually show below {@code panelTop} without running off the screen. */
    private float bodyHeight(List<Module> modules, float panelTop) {
        float avail = this.height - panelTop - HEADER_H - MARGIN_Y;
        return Math.max(ROW_H, Math.min(contentHeight(modules), avail));
    }

    // ── Draw helpers ─────────────────────────────────────────────────────────

    private void round(GuiGraphics g, float x1, float y1, float x2, float y2, float r, int c) {
        Theme.round(g, x1, y1, x2, y2, r, Theme.alpha(c, openAnim));
    }

    private void txt(GuiGraphics g, CustomFontRenderer f, String s, float x, float y, int color, float scale) {
        int c = Theme.alpha(color, openAnim);
        if (f.isReady()) f.drawString(g, s, x, y, c, scale);
        else g.drawString(Minecraft.getInstance().font, s, (int) x, (int) y, c, false);
    }

    private float tw(CustomFontRenderer f, String s, float scale) {
        if (f.isReady()) return f.getWidth(s, scale);
        return Minecraft.getInstance().font.width(s);
    }

    private void txtCentre(GuiGraphics g, CustomFontRenderer f, String s, float x, float w, float y, int c, float scale) {
        txt(g, f, s, x + (w - tw(f, s, scale)) / 2f, y, c, scale);
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTicks) {
        long now = System.currentTimeMillis();
        float dt = (lastFrameMs == 0L) ? 0.016f : Math.min(0.05f, (now - lastFrameMs) / 1000f);
        lastFrameMs = now;

        openAnim = ease(openAnim, 1f, dt, SPD_OPEN);
        if (openAnim > 0.995f) openAnim = 1f;

        g.fill(0, 0, this.width, this.height, Theme.alpha(0x8C07050B, openAnim));

        long win = Minecraft.getInstance().getWindow().handle();
        boolean lmb = GLFW.glfwGetMouseButton(win, GLFW.GLFW_MOUSE_BUTTON_LEFT) == GLFW.GLFW_PRESS;
        if (!lmb) {
            dragPanel = null;
            dragSlider = null;
        } else {
            if (dragPanel != null) {
                float[] p = panelPos.get(dragPanel.name());
                if (p != null) { p[0] = mouseX - dragOffX; p[1] = mouseY - dragOffY; }
            }
            if (dragSlider != null) setSlider(dragSlider, mouseX);
        }

        Category[] cats = Category.values();
        Module frameHovered = null;

        for (int ci = 0; ci < cats.length; ci++) {
            Category cat = cats[ci];
            float[] p = pos(cat, ci);
            float x = p[0], y = p[1];
            List<Module> modules = Manager.trupp.getModuleByCat(cat);

            // Advance the expand animations FIRST — the panel is sized from the animated heights, so
            // the card grows and shrinks with the settings instead of snapping a frame ahead.
            for (Module m : modules) {
                anim(expandAnim, m.name, expanded.contains(m.name), dt, SPD_EXPAND,
                        expanded.contains(m.name) ? 1f : 0f);
            }

            float content = contentHeight(modules);
            float bodyH = bodyHeight(modules, y);
            float maxScroll = Math.max(0f, content - bodyH);

            float[] sc = scrollOf(cat);
            sc[0] = Math.max(0f, Math.min(maxScroll, sc[0]));   // clamp: content may have shrunk
            sc[1] = ease(sc[1], sc[0], dt, SPD_SCROLL);
            if (Math.abs(sc[1] - sc[0]) < 0.05f) sc[1] = sc[0];
            float off = sc[1];

            float bodyTop = y + HEADER_H;
            float panelBot = bodyTop + bodyH;

            round(g, x, y, x + PANEL_W, panelBot, RADIUS, Theme.BODY);
            Theme.gloss(g, x, y, x + PANEL_W, RADIUS, Theme.alpha(Theme.GLASS, openAnim));
            round(g, x, y, x + PANEL_W, y + HEADER_H, RADIUS, Theme.HEADER);
            round(g, x + PAD, y + HEADER_H / 2f - 2, x + PAD + 4, y + HEADER_H / 2f + 2, 2, Theme.ACCENT);
            txtCentre(g, Fonts.SEMIBOLD, cat.name().charAt(0) + cat.name().substring(1).toLowerCase(),
                    x, PANEL_W, y + 6, Theme.TEXT, S_HEADER);

            // Everything below the header is clipped to the panel and shifted by the scroll.
            g.enableScissor((int) x, (int) bodyTop, (int) (x + PANEL_W), (int) panelBot);
            float ry = bodyTop - off;

            for (Module m : modules) {
                float rowTop = ry, rowBot = ry + ROW_H;
                boolean visible = rowBot > bodyTop && rowTop < panelBot;

                if (visible) {
                    boolean on = m.toggled;
                    boolean hov = in(mouseX, mouseY, x + PAD, rowTop, PANEL_W - PAD * 2, ROW_H)
                            && mouseY >= bodyTop && mouseY <= panelBot;
                    if (hov) frameHovered = m;

                    float hv = anim(hoverAnim, m.name, hov, dt, SPD_HOVER, 0f);
                    float tg = anim(toggleAnim, m.name, on, dt, SPD_TOGGLE, on ? 1f : 0f);

                    float rx1 = x + PAD, rx2 = x + PANEL_W - PAD;
                    if (tg > 0.01f) {
                        Theme.glow(g, rx1, rowTop, rx2, rowBot, 4,
                                Theme.alpha(Theme.ACCENT_SOFT, tg * openAnim), 3);
                    }
                    round(g, rx1, rowTop, rx2, rowBot, 4, Theme.lerp(Theme.ROW, Theme.ROW_IN, hv));
                    if (hv > 0.005f) round(g, rx1, rowTop, rx2, rowBot, 4, Theme.alpha(0x14FFFFFF, hv));

                    txtCentre(g, on ? Fonts.SEMIBOLD : Fonts.MEDIUM, m.name, rx1, rx2 - rx1, rowTop + 4,
                            Theme.lerp(Theme.TEXT_DIM, Theme.ACCENT, tg), S_ROW);

                    float dcx = rx2 - 6, dcy = rowTop + ROW_H / 2f;
                    round(g, dcx - 2, dcy - 2, dcx + 2, dcy + 2, 2, Theme.lerp(Theme.BAD, Theme.GOOD, tg));
                } else {
                    // Off-screen rows still need their animations advanced, or they'd pop when
                    // scrolled back into view mid-transition.
                    anim(hoverAnim, m.name, false, dt, SPD_HOVER, 0f);
                    anim(toggleAnim, m.name, m.toggled, dt, SPD_TOGGLE, m.toggled ? 1f : 0f);
                }

                ry += ROW_H + 2;

                float sh = settingsHeight(m);
                if (sh > 0.5f) {
                    float ex = expandProgress(m);
                    float sy = ry;
                    for (Setting s : m.getSettings()) {
                        float h = settingHeight(s);
                        if (sy + h > bodyTop && sy < panelBot) {
                            renderSetting(g, s, x + PAD + 3, PANEL_W - PAD * 2 - 6, sy, dt, ex);
                        }
                        sy += h;
                    }
                    ry += sh;
                }
            }
            g.disableScissor();

            // Scrollbar, only when there is something to scroll.
            if (maxScroll > 0.5f) {
                float trackX = x + PANEL_W - 2.5f;
                float frac = bodyH / content;
                float thumbH = Math.max(10f, bodyH * frac);
                float t = off / maxScroll;
                float thumbY = bodyTop + (bodyH - thumbH) * t;
                round(g, trackX, bodyTop + 2, trackX + 1.5f, panelBot - 2, 1, 0x33FFFFFF);
                round(g, trackX, thumbY, trackX + 1.5f, thumbY + thumbH, 1, Theme.ACCENT);
            }
        }

        if (frameHovered != hoveredModule) {
            hoveredModule = frameHovered;
            hoverStartMs = now;
        }
        boolean showTip = hoveredModule != null && now - hoverStartMs >= HOVER_DELAY_MS
                && hoveredModule.description != null && !hoveredModule.description.isEmpty();
        tooltipAnim = ease(tooltipAnim, showTip ? 1f : 0f, dt, SPD_TOOLTIP);
        if (tooltipAnim > 0.01f && hoveredModule != null
                && hoveredModule.description != null && !hoveredModule.description.isEmpty()) {
            String desc = hoveredModule.description;
            float ts = 0.185f;
            float w = tw(Fonts.MEDIUM, desc, ts);
            float tx = mouseX + 10, ty = mouseY + 2;
            if (tx + w + 9 > this.width) tx = Math.max(3, this.width - w - 9);
            float ta = tooltipAnim * openAnim;
            Theme.round(g, tx - 4, ty - 3, tx + w + 4, ty + 9, 3, Theme.alpha(0xF41A1424, ta));
            Theme.round(g, tx - 4, ty - 3, tx - 2.5f, ty + 9, 1, Theme.alpha(Theme.ACCENT, ta));
            if (Fonts.MEDIUM.isReady())
                Fonts.MEDIUM.drawString(g, desc, tx, ty, Theme.alpha(Theme.TEXT, ta), ts);
        }
    }

    private void renderSetting(GuiGraphics g, Setting s, float x, float w, float y, float dt, float reveal) {
        if (s instanceof BooleanSetting b) {
            // A drawn box rather than a tick glyph: the atlas only covers Latin-1, so a real
            // checkmark character would render as '?'.
            float bx = x, by = y + 3;
            round(g, bx, by, bx + 6, by + 6, 2,
                    Theme.alpha(b.isEnabled() ? Theme.ACCENT : 0xFF37303F, reveal));
            if (b.isEnabled()) round(g, bx + 2, by + 2, bx + 4, by + 4, 1, Theme.alpha(0xFF1A1220, reveal));
            txt(g, Fonts.MEDIUM, s.name, bx + 9, y + 3,
                    Theme.alpha(b.isEnabled() ? Theme.TEXT : Theme.TEXT_DIM, reveal), S_SET);

        } else if (s instanceof ModeSetting m) {
            txt(g, Fonts.MEDIUM, s.name, x, y + 1, Theme.alpha(Theme.TEXT_DIM, reveal), S_SET);
            float cx = x, cy = y + 9;
            for (String mode : m.getModes()) {
                float cw = chipW(mode);
                if (cx > x && cx + cw > x + w) { cx = x; cy += CHIP_H + CHIP_GAP; }   // wrap
                boolean sel = mode.equals(m.getCurrentMode());
                round(g, cx, cy, cx + cw, cy + CHIP_H, 3,
                        Theme.alpha(sel ? 0x59E87CC8 : 0x40241D30, reveal));
                txt(g, sel ? Fonts.SEMIBOLD : Fonts.MEDIUM, mode, cx + 3, cy + 2,
                        Theme.alpha(sel ? Theme.ACCENT : Theme.TEXT_FAINT, reveal), S_CHIP);
                cx += cw + CHIP_GAP;
            }

        } else if (s instanceof NumberSetting n) {
            txt(g, Fonts.MEDIUM, s.name, x, y, Theme.alpha(Theme.TEXT_DIM, reveal), S_SET);
            String v = fmt(n.getNum());
            txt(g, Fonts.SEMIBOLD, v, x + w - tw(Fonts.SEMIBOLD, v, S_SET), y,
                    Theme.alpha(Theme.ACCENT, reveal), S_SET);

            double frac = (n.getNum() - n.getMin()) / Math.max(1e-9, (n.getMax() - n.getMin()));
            frac = Math.max(0, Math.min(1, frac));
            float drawFrac = animF(sliderAnim, s.name, (float) frac, dt, SPD_SLIDER, (float) frac);

            float by = y + 8;
            round(g, x, by, x + w, by + 2.5f, 1, Theme.alpha(0xFF2A2336, reveal));
            round(g, x, by, x + w * drawFrac, by + 2.5f, 1, Theme.alpha(Theme.ACCENT, reveal));
            float kx = x + w * drawFrac;
            round(g, kx - 2, by - 1.5f, kx + 2, by + 4, 2, Theme.alpha(0xFFFFFFFF, reveal));
        }
    }

    private static String fmt(double val) {
        double r = Math.round(val * 100.0) / 100.0;
        if (r == (long) r) return String.valueOf((long) r);
        return String.format("%.2f", r);
    }

    // ── Mouse ────────────────────────────────────────────────────────────────

    @Override
    public boolean mouseScrolled(double mx, double my, double sx, double sy) {
        Category[] cats = Category.values();
        for (int ci = 0; ci < cats.length; ci++) {
            Category cat = cats[ci];
            float[] p = pos(cat, ci);
            List<Module> modules = Manager.trupp.getModuleByCat(cat);
            float bodyH = bodyHeight(modules, p[1]);
            if (!in(mx, my, p[0], p[1], PANEL_W, HEADER_H + bodyH)) continue;

            float maxScroll = Math.max(0f, contentHeight(modules) - bodyH);
            if (maxScroll <= 0f) return true;           // nothing to scroll; still swallow it
            float[] sc = scrollOf(cat);
            sc[0] = Math.max(0f, Math.min(maxScroll, sc[0] - (float) sy * 22f));
            return true;
        }
        return super.mouseScrolled(mx, my, sx, sy);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent e, boolean dbl) {
        double mx = e.x(), my = e.y();
        int btn = e.button();
        Category[] cats = Category.values();

        for (int ci = 0; ci < cats.length; ci++) {
            Category cat = cats[ci];
            float[] p = pos(cat, ci);
            float x = p[0], y = p[1];

            if (in(mx, my, x, y, PANEL_W, HEADER_H)) {
                if (btn == 0) { dragPanel = cat; dragOffX = (float) (mx - x); dragOffY = (float) (my - y); }
                return true;
            }

            List<Module> modules = Manager.trupp.getModuleByCat(cat);
            float bodyH = bodyHeight(modules, y);
            float bodyTop = y + HEADER_H, panelBot = bodyTop + bodyH;
            if (!in(mx, my, x, bodyTop, PANEL_W, bodyH)) continue;

            // Walk the same layout the renderer does, offset by the DRAWN scroll, so clicks land on
            // what is actually under the cursor even mid-scroll.
            float ry = bodyTop - scrollOf(cat)[1];
            for (Module m : modules) {
                if (in(mx, my, x + PAD, ry, PANEL_W - PAD * 2, ROW_H)) {
                    if (btn == 1) {
                        if (!m.getSettings().isEmpty() && !expanded.remove(m.name)) expanded.add(m.name);
                    } else if (btn == 0) {
                        m.toggle();
                    }
                    return true;
                }
                ry += ROW_H + 2;

                float revealed = settingsHeight(m);
                if (revealed > 0.5f) {
                    float sy = ry;
                    for (Setting s : m.getSettings()) {
                        float h = settingHeight(s);
                        if (sy - ry >= revealed) break;
                        if (in(mx, my, x + PAD, sy, PANEL_W - PAD * 2, h)) {
                            handleSettingClick(s, mx, my, x + PAD + 3, PANEL_W - PAD * 2 - 6, sy);
                            return true;
                        }
                        sy += h;
                    }
                    ry += revealed;
                }
                if (ry > panelBot) break;   // past the clip; nothing below is clickable
            }
            return true;
        }
        return super.mouseClicked(e, dbl);
    }

    private void handleSettingClick(Setting s, double mx, double my, float x, float w, float y) {
        if (s instanceof BooleanSetting b) {
            b.setEnabled(!b.isEnabled());
        } else if (s instanceof ModeSetting m) {
            // The same wrapping walk the renderer does, so a click lands on the chip drawn there.
            float cx = x, cy = y + 9;
            for (String mode : m.getModes()) {
                float cw = chipW(mode);
                if (cx > x && cx + cw > x + w) { cx = x; cy += CHIP_H + CHIP_GAP; }
                if (in(mx, my, cx, cy, cw, CHIP_H)) { m.setMode(mode); return; }
                cx += cw + CHIP_GAP;
            }
            // Between chips, or on the label: next mode, as before.
            m.cycle();
        } else if (s instanceof NumberSetting n) {
            sliderTrackX = x;
            sliderTrackW = w;
            dragSlider = n;
            setSlider(n, mx);
        }
    }

    private void setSlider(NumberSetting n, double mx) {
        double frac = (mx - sliderTrackX) / sliderTrackW;
        frac = Math.max(0, Math.min(1, frac));
        double raw = n.getMin() + frac * (n.getMax() - n.getMin());
        double inc = n.getInc() <= 0 ? 1 : n.getInc();
        double snapped = Math.round(raw / inc) * inc;
        snapped = Math.max(n.getMin(), Math.min(n.getMax(), snapped));
        n.setValue(snapped);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent e, double dragX, double dragY) {
        double mx = e.x(), my = e.y();
        if (dragPanel != null) {
            float[] p = panelPos.get(dragPanel.name());
            if (p != null) { p[0] = (float) (mx - dragOffX); p[1] = (float) (my - dragOffY); }
            return true;
        }
        if (dragSlider != null) {
            setSlider(dragSlider, mx);
            return true;
        }
        return super.mouseDragged(e, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent e) {
        dragPanel = null;
        dragSlider = null;
        return super.mouseReleased(e);
    }

    @Override
    public boolean keyPressed(KeyEvent keyEvent) {
        if (keyEvent.key() == 256) {
            Minecraft.getInstance().setScreen(null);
            return true;
        }
        return super.keyPressed(keyEvent);
    }
}
