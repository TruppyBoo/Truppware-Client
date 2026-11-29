package trupp.ware.gui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.PlainTextButton;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.util.Util;
import trupp.ware.util.Fonts;
import trupp.ware.util.ImageRenderer;
import trupp.ware.util.Theme;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * The TruppWare title screen — a restyle of vanilla's, not a replacement.
 *
 * <p>Vanilla's TitleScreen still builds every button and still handles every click. This only
 * changes how things look: the panorama becomes an animated night sky, the logo becomes the
 * TruppWare title, and each button is laid out in a grid and drawn as an icon tile (see
 * AbstractButtonMixin). Because the buttons are vanilla's own objects, they keep working exactly as
 * before — and because the grid is built from whatever buttons are on the screen when it is first
 * drawn, buttons other mods add (an alt manager, Mod Menu) get a tile of their own instead of
 * being covered up or pushed off-screen.</p>
 */
public final class TitleMenu {

    private TitleMenu() {}

    private static final Minecraft mc = Minecraft.getInstance();
    private static final String DIR = "/assets/truppware/menu/";
    private static final ImageRenderer GLOW = trupp.ware.util.Images.GLOW;
    private static final Map<String, ImageRenderer> ICONS = new HashMap<>();

    /** The buttons drawn as tiles, with their icon, label and place in the entrance stagger. */
    private record Tile(String icon, String label, int index) {}
    private static final Map<AbstractWidget, Tile> tiles = new IdentityHashMap<>();
    private static final Map<AbstractWidget, Float> hover = new IdentityHashMap<>();

    private static Screen current;
    private static List<GuiEventListener> laidOut = List.of();
    private static int laidW = -1, laidH = -1;
    private static long openedAt = 0L;
    private static long lastFrame = 0L;
    private static float dt = 0f;

    private static final int TILE = 50, LABEL_H = 13, GAP_X = 14, GAP_Y = 10, RADIUS = 10;

    // ── Stars: fixed per session, so the sky doesn't reshuffle every time you come back ──
    private static final int STARS = 140;
    private static final float[] sx = new float[STARS], sy = new float[STARS], sd = new float[STARS], sp = new float[STARS];
    static {
        Random r = new Random(0x7255);
        for (int i = 0; i < STARS; i++) {
            sx[i] = r.nextFloat();
            sy[i] = r.nextFloat();
            sd[i] = 0.25f + r.nextFloat() * 0.75f;   // depth: near stars are bigger, brighter, move more
            sp[i] = r.nextFloat() * 6.28f;            // twinkle phase
        }
    }

    // ========================
    //   LIFECYCLE / LAYOUT
    // ========================

    /** The title screen was just shown (not merely resized) — replay the entrance. */
    public static void opened() {
        openedAt = Util.getMillis();
        hover.clear();
    }

    public static boolean owns(AbstractWidget w) {
        return current != null && mc.screen == current && tiles.containsKey(w);
    }

    /**
     * Lay the buttons out as a grid of tiles. Runs every frame but only does work when the set of
     * widgets or the window size changed — so anything another mod adds after vanilla's init (Fabric's
     * after-init event, a mixin at init's tail) is picked up on the first frame it exists.
     */
    public static void layout(Screen s) {
        List<GuiEventListener> now = new ArrayList<>(s.children());
        if (s == current && s.width == laidW && s.height == laidH && sameIdentities(now, laidOut)) return;
        current = s;
        laidOut = now;
        laidW = s.width;
        laidH = s.height;
        tiles.clear();

        List<AbstractButton> buttons = new ArrayList<>();
        for (GuiEventListener c : now) {
            // The copyright line stays the plain text it is.
            if (c instanceof AbstractButton b && !(c instanceof PlainTextButton) && b.visible) buttons.add(b);
        }
        buttons.sort((a, b) -> Integer.compare(rank(a), rank(b)));
        int n = buttons.size();
        if (n == 0) return;

        int perRow = n <= 4 ? n : (n <= 8 ? 4 : 5);
        int tile = TILE;
        while (perRow > 1 && perRow * tile + (perRow - 1) * GAP_X > s.width - 24) {
            if (tile > 36) tile -= 2; else perRow--;
        }
        int rows = (n + perRow - 1) / perRow;
        int cell = tile + LABEL_H;
        int gridH = rows * cell + (rows - 1) * GAP_Y;
        int top = Math.max(titleBottom(s) + 16, (int) (s.height * 0.40f));
        top = Math.min(top, s.height - 30 - gridH);   // never under the footer

        for (int i = 0; i < n; i++) {
            AbstractButton b = buttons.get(i);
            int row = i / perRow, col = i % perRow;
            int inRow = Math.min(perRow, n - row * perRow);
            int rowW = inRow * tile + (inRow - 1) * GAP_X;
            int x = (s.width - rowW) / 2 + col * (tile + GAP_X);
            int y = top + row * (cell + GAP_Y);
            b.setX(x);
            b.setY(y);
            b.setSize(tile, cell);
            tiles.put(b, new Tile(iconFor(b), labelFor(b), i));
        }
    }

    private static boolean sameIdentities(List<GuiEventListener> a, List<GuiEventListener> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (a.get(i) != b.get(i)) return false;
        return true;
    }

    private static String key(AbstractButton b) {
        return b.getMessage().getContents() instanceof TranslatableContents t ? t.getKey() : "";
    }

    /** Vanilla's order, mods' buttons before Options, Quit always last. */
    private static int rank(AbstractButton b) {
        return switch (key(b)) {
            case "menu.singleplayer", "menu.playdemo" -> 0;
            case "menu.multiplayer", "menu.resetdemo" -> 1;
            case "menu.online" -> 2;
            case "menu.options" -> 5;
            case "options.language" -> 6;
            case "options.accessibility" -> 7;
            case "menu.quit" -> 9;
            default -> 3;
        };
    }

    private static String iconFor(AbstractButton b) {
        switch (key(b)) {
            case "menu.singleplayer": return "singleplayer";
            case "menu.multiplayer": return "multiplayer";
            case "menu.online": return "realms";
            case "menu.options": return "options";
            case "options.language": return "language";
            case "options.accessibility": return "accessibility";
            case "menu.quit": return "quit";
            case "menu.playdemo": case "menu.resetdemo": return "play";
            default: break;
        }
        String l = b.getMessage().getString().toLowerCase();
        if (l.contains("alt") || l.contains("account") || l.contains("login") || l.contains("session")) return "accounts";
        if (l.contains("mod")) return "mods";
        return "generic";
    }

    private static String labelFor(AbstractButton b) {
        switch (key(b)) {
            case "menu.singleplayer": return "Singleplayer";
            case "menu.multiplayer": return "Multiplayer";
            case "menu.online": return "Realms";
            case "menu.options": return "Options";
            case "options.language": return "Language";
            case "options.accessibility": return "Accessibility";
            case "menu.quit": return "Quit";
            default: break;
        }
        String s = b.getMessage().getString().trim();
        while (s.endsWith(".") || s.endsWith("…")) s = s.substring(0, s.length() - 1).trim();
        return s;
    }

    private static ImageRenderer icon(String name) {
        return ICONS.computeIfAbsent(name, n -> new ImageRenderer(DIR + n + ".png"));
    }

    // ========================
    //   BACKGROUND
    // ========================

    /** In place of the panorama: a slowly drifting night sky in the client's colours. */
    public static void renderBackground(Screen s, GuiGraphics g) {
        long nowMs = Util.getMillis();
        dt = lastFrame == 0 ? 0f : Math.min(0.1f, (nowMs - lastFrame) / 1000f);
        lastFrame = nowMs;
        float t = nowMs / 1000f;
        int w = s.width, h = s.height;

        g.fillGradient(0, 0, w, h, 0xFF0C0912, 0xFF191125);

        // Nebula — big soft blobs of the accent and a violet, drifting on slow sines.
        float big = Math.max(w, h);
        blob(g, w * 0.22f + (float) Math.sin(t * 0.07) * w * 0.08f, h * 0.30f + (float) Math.cos(t * 0.05) * h * 0.06f,
                big * 0.85f, Theme.alpha(Theme.ACCENT, 0.22f));
        blob(g, w * 0.80f + (float) Math.cos(t * 0.06) * w * 0.07f, h * 0.70f + (float) Math.sin(t * 0.08) * h * 0.07f,
                big * 0.75f, 0x387C5CE8);
        blob(g, w * 0.55f + (float) Math.sin(t * 0.045 + 1.3) * w * 0.10f, h * 0.15f + (float) Math.cos(t * 0.04) * h * 0.05f,
                big * 0.45f, 0x204A8CE8);

        // Stars, with a touch of parallax from the mouse.
        double mx = mc.mouseHandler.xpos() / Math.max(1, mc.getWindow().getScreenWidth()) - 0.5;
        double my = mc.mouseHandler.ypos() / Math.max(1, mc.getWindow().getScreenHeight()) - 0.5;
        for (int i = 0; i < STARS; i++) {
            float d = sd[i];
            float x = (float) (((sx[i] + t * 0.004f * d) % 1f) * w - mx * 14 * d);
            float y = (float) (sy[i] * h - my * 10 * d);
            float tw = 0.55f + 0.45f * (float) Math.sin(t * (0.8 + d * 1.6) + sp[i]);
            int a = (int) (255 * tw * (0.35f + 0.65f * d));
            int c = (a << 24) | (i % 7 == 0 ? (Theme.ACCENT & 0xFFFFFF) : 0xF3EEF7);
            int size = d > 0.8f ? 2 : 1;
            g.fill(Math.round(x), Math.round(y), Math.round(x) + size, Math.round(y) + size, c);
        }

        shootingStar(g, w, h, nowMs);

        // Vignette, so the edges fall away and the middle reads.
        g.fillGradient(0, 0, w, h / 4, 0x70000000, 0x00000000);
        g.fillGradient(0, h - h / 3, w, h, 0x00000000, 0x90000000);
    }

    private static void blob(GuiGraphics g, float cx, float cy, float size, int color) {
        if (!GLOW.isReady()) return;
        GLOW.draw(g, cx - size / 2, cy - size / 2, size, size, color);
    }

    /** Every few seconds, a streak across the top half. */
    private static void shootingStar(GuiGraphics g, int w, int h, long now) {
        long period = 7000, life = 900;
        long cycle = now / period, at = now % period;
        if (at > life) return;
        Random r = new Random(cycle * 31 + 7);
        float x0 = w * (0.15f + r.nextFloat() * 0.7f), y0 = h * (0.05f + r.nextFloat() * 0.3f);
        float p = at / (float) life;
        float len = 70, dx = 0.85f, dy = 0.5f;
        float hx = x0 + p * w * 0.35f * dx, hy = y0 + p * w * 0.35f * dy;
        int segs = 18;
        for (int i = 0; i < segs; i++) {
            float f = i / (float) segs;
            float x = hx - dx * len * f, y = hy - dy * len * f;
            int a = (int) (220 * (1 - f) * (1 - p));
            g.fill(Math.round(x), Math.round(y), Math.round(x) + 1, Math.round(y) + 1, (a << 24) | 0xFFFFFF);
        }
    }

    // ========================
    //   TITLE + FOOTER
    // ========================

    private static float titleScale() {
        float h = Fonts.SEMIBOLD.getHeight(1f);
        return h <= 0 ? 0.8f : 40f / h;
    }

    private static int titleBottom(Screen s) {
        return (int) (s.height * 0.20f) + 30;
    }

    /** In place of the Minecraft logo. */
    public static void renderTitle(Screen s, GuiGraphics g, float alpha) {
        if (!Fonts.SEMIBOLD.isReady()) return;
        float in = ease(clamp01((Util.getMillis() - openedAt) / 700f));
        float a = alpha * in;
        if (a <= 0.01f) return;

        float t = Util.getMillis() / 1000f;
        String title = "TruppWare";
        float scale = titleScale();
        float tw = Fonts.SEMIBOLD.getWidth(title, scale), th = Fonts.SEMIBOLD.getHeight(scale);
        float cx = s.width / 2f;
        float cy = s.height * 0.20f + (float) Math.sin(t * 1.4) * 1.5f + (1 - in) * 8;

        // Halo: a wide soft glow of the accent behind the word, breathing slowly.
        float breathe = 0.75f + 0.25f * (float) Math.sin(t * 1.8);
        if (GLOW.isReady()) {
            float gw = tw * 1.9f, gh = th * 2.6f;
            GLOW.draw(g, cx - gw / 2, cy - gh / 2, gw, gh, Theme.alpha(Theme.ACCENT, 0.45f * a * breathe));
        }
        Fonts.SEMIBOLD.drawStringWithShadow(g, title, cx - tw / 2, cy - th / 2, Theme.alpha(Theme.TEXT, a), scale);

        // Accent rule under it, sweeping open on entrance.
        float lineW = tw * 0.55f * in;
        float ly = cy + th / 2 + 2;
        Theme.round(g, cx - lineW / 2, ly, cx + lineW / 2, ly + 2, 1, Theme.alpha(Theme.ACCENT, a));

        String sub = "for Minecraft 1.21.11";
        float ss = 0.22f;
        float sw = Fonts.MAIN.getWidth(sub, ss);
        Fonts.MAIN.drawString(g, sub, cx - sw / 2, ly + 6, Theme.alpha(Theme.TEXT_DIM, a), ss);
    }

    /** In place of vanilla's version line: a greeting, then vanilla's own text underneath. */
    public static void renderFooter(Screen s, GuiGraphics g, String vanillaLine) {
        if (!Fonts.MAIN.isReady()) return;
        float a = clamp01((Util.getMillis() - openedAt) / 900f);
        float scale = 0.24f;
        float lh = Fonts.MAIN.getHeight(scale);
        float y2 = s.height - lh - 4, y1 = y2 - lh - 1;
        String hello = "Hello, ";
        String name = mc.getUser().getName();
        float x = Fonts.MAIN.drawStringWithShadow(g, hello, 5, y1, Theme.alpha(Theme.TEXT, a), scale) + 5;
        x += Fonts.MAIN.drawStringWithShadow(g, name, x, y1, Theme.alpha(Theme.ACCENT, a), scale);
        Fonts.MAIN.drawStringWithShadow(g, "!", x, y1, Theme.alpha(Theme.TEXT, a), scale);
        Fonts.MAIN.drawStringWithShadow(g, vanillaLine, 5, y2, Theme.alpha(Theme.TEXT_DIM, a), scale);
    }

    // ========================
    //   TILES
    // ========================

    /** Draw one button as a tile. Called from AbstractButtonMixin in place of vanilla's drawing. */
    public static void drawTile(GuiGraphics g, AbstractButton b, float widgetAlpha) {
        Tile tile = tiles.get(b);
        if (tile == null) return;

        // Entrance: each tile fades and rises in, a beat after the one before.
        float in = ease(clamp01((Util.getMillis() - openedAt - 250 - tile.index * 55L) / 450f));
        float a = widgetAlpha * in;
        if (a <= 0.01f) return;

        float target = b.isHovered() && b.active ? 1f : 0f;
        float hv = hover.getOrDefault(b, 0f);
        hv += (target - hv) * (1f - (float) Math.exp(-dt * 14f));
        hover.put(b, hv);

        int size = b.getWidth();
        float x = b.getX();
        float y = b.getY() + (1 - in) * 12 - hv * 2f;

        if (hv > 0.02f) Theme.glow(g, x, y, x + size, y + size, RADIUS, Theme.alpha(Theme.ACCENT, hv * a), 7);
        int border = Theme.lerp(0x40FFFFFF, Theme.ACCENT, hv);
        Theme.round(g, x - 1, y - 1, x + size + 1, y + size + 1, RADIUS + 1, Theme.alpha(border, a));
        int body = Theme.lerp(0xD0161020, 0xE8251A33, hv);
        Theme.round(g, x, y, x + size, y + size, RADIUS, Theme.alpha(body, a));
        Theme.gloss(g, x, y + 1, x + size, RADIUS, Theme.alpha(0x30FFFFFF, a));

        int tint = !b.active ? Theme.TEXT_FAINT : Theme.lerp(Theme.TEXT, Theme.ACCENT, hv);
        ImageRenderer img = icon(tile.icon);
        float is = size * (0.54f + 0.04f * hv);
        if (img.isReady()) img.draw(g, x + (size - is) / 2, y + (size - is) / 2, is, is, Theme.alpha(tint, a));

        if (!tile.label.isEmpty() && Fonts.MAIN.isReady()) {
            float ls = 0.21f;
            String label = fit(tile.label, size + GAP_X - 2, ls);
            float lw = Fonts.MAIN.getWidth(label, ls);
            int lc = !b.active ? Theme.TEXT_FAINT : Theme.lerp(Theme.TEXT_DIM, Theme.TEXT, hv);
            Fonts.MAIN.drawStringWithShadow(g, label, x + (size - lw) / 2, y + size + 3, Theme.alpha(lc, a), ls);
        }
    }

    private static String fit(String s, float maxW, float scale) {
        if (Fonts.MAIN.getWidth(s, scale) <= maxW) return s;
        while (s.length() > 1 && Fonts.MAIN.getWidth(s + "..", scale) > maxW) s = s.substring(0, s.length() - 1);
        return s + "..";
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    private static float ease(float t) {
        float u = 1 - t;
        return 1 - u * u * u;
    }

    /** For tests and resets. */
    public static void forget() {
        current = null;
        laidOut = Collections.emptyList();
        tiles.clear();
        hover.clear();
    }
}
