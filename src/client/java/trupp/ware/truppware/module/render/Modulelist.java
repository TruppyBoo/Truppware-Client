package trupp.ware.truppware.module.render;

import net.minecraft.client.gui.GuiGraphics;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventRender;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Manager;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.Setting;
import trupp.ware.util.Fonts;
import trupp.ware.util.Theme;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Right-aligned list of enabled modules, in the same rounded-card language as the rest of the client.
 *
 * <p>Rows stack flush against the screen edge, rounded on their inner end and square on the outer one
 * so the accent caps merge into a single unbroken stripe. Sorting by width then gives the inner edge
 * a clean taper instead of a ragged one, which is most of why a list like this reads as tidy or as
 * clutter.</p>
 *
 * <p>Three behaviours keep it from feeling mechanical: rows GLIDE to their slot when the list
 * reorders rather than snapping, a disabled module fades and slides out instead of vanishing on the
 * frame it was toggled, and each row carries its current mode in dim text after the name — so the
 * list is information rather than a name dump. All easing is on real frame time.</p>
 */
public class Modulelist extends Module {

    private static final float S_NAME = 0.205f;
    private static final float S_MODE = 0.175f;
    private static final int MARGIN = 3;       // gap from the screen edge
    private static final int PAD_X  = 5;
    private static final int CAP_W  = 2;       // accent cap on the outer edge

    /** Enter/exit progress per module, 0..1. Kept past disable so the row can fade OUT. */
    private final Map<String, Float> animations = new HashMap<>();
    /** Eased vertical position per module, so reorders glide instead of jumping. */
    private final Map<String, Float> yAnim = new HashMap<>();
    private long lastFrame = System.currentTimeMillis();

    private static final List<Notification> notifications = new ArrayList<>();

    public Modulelist() {
        super("ArrayList", Category.RENDER, "Shows all modules toggled", -1);
        toggled = true;
    }

    /** Static entry point — called from Module.toggle() */
    public static void pushNotification(String moduleName, boolean enabled) {
        notifications.add(new Notification(moduleName, enabled));
    }

    /** The first mode setting's current value, shown dimmed after the name. Null if none. */
    private static String modeSuffix(Module m) {
        for (Setting s : m.getSettings()) {
            if (s instanceof ModeSetting ms) return ms.getCurrentMode();
        }
        return null;
    }

    private static float labelWidth(Module m) {
        float w = Fonts.SEMIBOLD.getWidth(m.getName(), S_NAME);
        String s = modeSuffix(m);
        if (s != null) w += Fonts.MEDIUM.getWidth(" " + s, S_MODE);
        return w;
    }

    private static float ease(float cur, float target, float dt, float speed) {
        return cur + (target - cur) * (1f - (float) Math.exp(-dt * speed));
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventRender event)) return;
        if (!Fonts.SEMIBOLD.isReady() || !Fonts.MEDIUM.isReady()) return;

        GuiGraphics g = event.getGuiGraphics();

        long now = System.currentTimeMillis();
        float delta = Math.min((now - lastFrame) / 1000f, 0.1f);
        lastFrame = now;

        // Advance enter/exit. Enabled modules ease toward 1; anything still in the map but no longer
        // enabled eases toward 0 and is dropped once gone — that's the fade-out.
        for (Module m : Manager.trupp.modules) {
            String name = m.getName();
            if (m.getToggled()) {
                animations.put(name, Math.min(1f, animations.getOrDefault(name, 0f) + delta * 8f));
            } else if (animations.containsKey(name)) {
                float v = animations.get(name) - delta * 10f;
                if (v <= 0f) { animations.remove(name); yAnim.remove(name); }
                else animations.put(name, v);
            }
        }

        List<Module> drawList = Manager.trupp.modules.stream()
                .filter(m -> animations.containsKey(m.getName()))
                .sorted(Comparator.comparingDouble(m -> -labelWidth(m)))
                .collect(Collectors.toList());

        int screenW = g.guiWidth();
        int screenH = g.guiHeight();

        float lineH = Fonts.SEMIBOLD.getHeight(S_NAME);
        int rowH = (int) lineH + 3;
        float targetY = MARGIN;

        for (Module m : drawList) {
            String name = m.getName();
            String suffix = modeSuffix(m);

            float anim = animations.getOrDefault(name, 1f);
            float in = anim * anim * (3f - 2f * anim);

            float yCur = ease(yAnim.getOrDefault(name, targetY), targetY, delta, 14f);
            yAnim.put(name, yCur);

            float nameW = Fonts.SEMIBOLD.getWidth(name, S_NAME);
            float sufW = suffix != null ? Fonts.MEDIUM.getWidth(" " + suffix, S_MODE) : 0f;
            float rowW = nameW + sufW + PAD_X * 2 + CAP_W;

            float slide = (1f - in) * 24f;      // slides in from off the right edge
            float x2 = screenW - MARGIN + slide;
            float x1 = x2 - rowW;
            float y = Math.round(yCur);

            // Left-rounded, square on the right: rows stack flush with no notch at the seams, and
            // the accent caps merge into one continuous stripe down the edge. No per-row gloss —
            // a highlight at every row top reads as a divider once the rows are touching.
            Theme.roundLeft(g, x1, y, x2, y + rowH, 4, Theme.alpha(Theme.BODY, in));
            g.fill(Math.round(x2 - CAP_W), Math.round(y), Math.round(x2), Math.round(y) + rowH,
                    Theme.alpha(Theme.ACCENT, in));

            float tx = x1 + PAD_X;
            float ty = y + (rowH - lineH) / 2f + 0.5f;
            Fonts.SEMIBOLD.drawString(g, name, tx, ty, Theme.alpha(Theme.TEXT, in), S_NAME);
            if (suffix != null) {
                float sy = y + (rowH - Fonts.MEDIUM.getHeight(S_MODE)) / 2f + 0.5f;
                Fonts.MEDIUM.drawString(g, " " + suffix, tx + nameW, sy,
                        Theme.alpha(Theme.TEXT_FAINT, in), S_MODE);
            }

            // Flush: no spacer between rows. A fading row still collapses its slot as it goes, so
            // the rows below glide up to close over it.
            targetY += rowH * in;
        }

        // ── Notifications ───────────────────────────────────────────────────
        float notifY = screenH - 30f;
        Iterator<Notification> it = notifications.iterator();
        while (it.hasNext()) {
            Notification n = it.next();
            n.update(delta);
            if (n.isExpired()) { it.remove(); continue; }
            n.render(g, screenW, (int) notifY);
            notifY -= 24;
        }
    }

    private static class Notification {
        final String name;
        final boolean enabled;
        final long birthTime = System.currentTimeMillis();
        float anim = 0f;
        boolean fading = false;

        Notification(String name, boolean enabled) {
            this.name = name;
            this.enabled = enabled;
        }

        void update(float delta) {
            if (System.currentTimeMillis() - birthTime > 1800) fading = true;
            anim = fading ? Math.max(0f, anim - delta * 5f) : Math.min(1f, anim + delta * 8f);
        }

        boolean isExpired() {
            return fading && anim <= 0f;
        }

        void render(GuiGraphics g, int screenW, int y) {
            float in = anim * anim * (3f - 2f * anim);
            float scale = 0.235f;

            float textW = Fonts.SEMIBOLD.getWidth(name, scale);
            float rowW = textW + 24;
            int rowH = 19;

            float slide = (1f - in) * 50f;
            float x2 = screenW - MARGIN + slide;
            float x1 = x2 - rowW;
            int state = enabled ? Theme.GOOD : Theme.BAD;

            Theme.round(g, x1, y, x2, y + rowH, 4, Theme.alpha(Theme.BODY, in));
            Theme.gloss(g, x1, y, x2, 4, Theme.alpha(Theme.GLASS, in));
            Theme.round(g, x2 - 2, y, x2, y + rowH, 1, Theme.alpha(state, in));

            // Small state dot instead of a +/- glyph: the atlas is Latin-1 only, and a dot reads
            // faster than a sign at this size anyway.
            float dcx = x1 + 9, dcy = y + rowH / 2f;
            Theme.round(g, dcx - 2.5f, dcy - 2.5f, dcx + 2.5f, dcy + 2.5f, 2, Theme.alpha(state, in));

            float ty = y + (rowH - Fonts.SEMIBOLD.getHeight(scale)) / 2f + 0.5f;
            Fonts.SEMIBOLD.drawString(g, name, x1 + 16, ty, Theme.alpha(Theme.TEXT, in), scale);
        }
    }
}
