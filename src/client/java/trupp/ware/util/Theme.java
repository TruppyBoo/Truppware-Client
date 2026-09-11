package trupp.ware.util;

import net.minecraft.client.gui.GuiGraphics;

/**
 * One palette and one set of drawing primitives, shared by the click GUI and the HUD so they read as
 * the same client rather than two that happen to ship together.
 *
 * <p>The surfaces are near-black with a violet cast rather than neutral grey — that is what lets a
 * single saturated pink sit on top without the whole thing looking like a warning. Everything that
 * is not the accent is deliberately low contrast, so the accent is the only thing that draws the
 * eye, and it only ever marks state: something is on, selected, or your own value.</p>
 */
public class Theme {

    // ── Surfaces ────────────────────────────────────────────────────────────
    public static final int BODY    = 0xEE15101C;    // panel body
    public static final int HEADER  = 0xF41C1626;    // panel header strip
    public static final int ROW     = 0xC01D1727;    // module pill
    public static final int ROW_IN  = 0xE0241D30;    // inset card (settings, chips)
    public static final int OUTLINE = 0x2AFFFFFF;    // hairline edge
    public static final int GLASS   = 0x18FFFFFF;    // top highlight on rounded surfaces

    // ── Ink ─────────────────────────────────────────────────────────────────
    public static final int TEXT      = 0xFFF3EEF7;
    public static final int TEXT_DIM  = 0xFF8A8397;
    public static final int TEXT_FAINT = 0xFF5F5A6E;

    // ── Accent ──────────────────────────────────────────────────────────────
    public static final int ACCENT      = 0xFFE87CC8;
    public static final int ACCENT_SOFT = 0x40E87CC8;
    public static final int GOOD        = 0xFF74DD92;
    public static final int BAD         = 0xFFE05C68;

    // ── Colour maths ────────────────────────────────────────────────────────

    /** Scale a colour's alpha by {@code mult} (0..1). */
    public static int alpha(int argb, float mult) {
        int a = (argb >>> 24) & 0xFF;
        a = Math.round(a * Math.max(0f, Math.min(1f, mult)));
        return (a << 24) | (argb & 0xFFFFFF);
    }

    public static int lerp(int a, int b, float t) {
        t = Math.max(0f, Math.min(1f, t));
        int aa = (a >>> 24) & 0xFF, ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
        int ba = (b >>> 24) & 0xFF, br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
        return (Math.round(aa + (ba - aa) * t) << 24)
             | (Math.round(ar + (br - ar) * t) << 16)
             | (Math.round(ag + (bg - ag) * t) << 8)
             |  Math.round(ab + (bb - ab) * t);
    }

    // ── Shapes ──────────────────────────────────────────────────────────────

    /**
     * Filled rounded rectangle.
     *
     * <p>Only the two corner bands need per-row work — the inset there follows a circle — and the
     * whole middle is a single fill. So a panel costs about {@code 2*radius + 1} draws no matter how
     * tall it is, which is what makes it affordable to round every surface in the UI.</p>
     */
    public static void round(GuiGraphics g, float fx1, float fy1, float fx2, float fy2, float radius, int color) {
        int x1 = Math.round(fx1), y1 = Math.round(fy1), x2 = Math.round(fx2), y2 = Math.round(fy2);
        if (x2 <= x1 || y2 <= y1) return;
        int r = (int) Math.min(radius, Math.min((x2 - x1) / 2f, (y2 - y1) / 2f));
        if (r <= 0) { g.fill(x1, y1, x2, y2, color); return; }

        g.fill(x1, y1 + r, x2, y2 - r, color);
        for (int i = 0; i < r; i++) {
            double dy = r - i - 0.5;
            int inset = (int) Math.round(r - Math.sqrt(Math.max(0, (double) r * r - dy * dy)));
            g.fill(x1 + inset, y1 + i, x2 - inset, y1 + i + 1, color);
            g.fill(x1 + inset, y2 - i - 1, x2 - inset, y2 - i, color);
        }
    }

    /**
     * Rounded on the LEFT two corners only; the right edge stays square.
     *
     * <p>For stacks that need to sit flush. Rounding all four corners means two touching rows leave a
     * notch of background at each seam — which reads as a gap even when the rows are exactly
     * adjacent. Squaring the edge they stack along removes it, and the rounded outer end still gives
     * the row its shape.</p>
     */
    public static void roundLeft(GuiGraphics g, float fx1, float fy1, float fx2, float fy2, float radius, int color) {
        int x1 = Math.round(fx1), y1 = Math.round(fy1), x2 = Math.round(fx2), y2 = Math.round(fy2);
        if (x2 <= x1 || y2 <= y1) return;
        int r = (int) Math.min(radius, Math.min((x2 - x1) / 2f, (y2 - y1) / 2f));
        if (r <= 0) { g.fill(x1, y1, x2, y2, color); return; }

        g.fill(x1, y1 + r, x2, y2 - r, color);
        for (int i = 0; i < r; i++) {
            double dy = r - i - 0.5;
            int inset = (int) Math.round(r - Math.sqrt(Math.max(0, (double) r * r - dy * dy)));
            g.fill(x1 + inset, y1 + i, x2, y1 + i + 1, color);
            g.fill(x1 + inset, y2 - i - 1, x2, y2 - i, color);
        }
    }

    /** Hairline along the top of a rounded surface — the light-from-above cue that reads as glass. */
    public static void gloss(GuiGraphics g, float x1, float y1, float x2, float radius, int color) {
        int ix1 = Math.round(x1), ix2 = Math.round(x2), iy = Math.round(y1);
        int r = (int) Math.max(1, radius);
        g.fill(ix1 + r, iy, ix2 - r, iy + 1, color);
    }

    /**
     * Soft outer glow, drawn as a few concentric rounded rings that fade out. Cheap stand-in for a
     * real blur, and at these sizes indistinguishable from one.
     */
    public static void glow(GuiGraphics g, float x1, float y1, float x2, float y2, float radius, int color, int rings) {
        for (int i = rings; i >= 1; i--) {
            float f = i;
            int a = (color >>> 24) & 0xFF;
            int ringAlpha = Math.round(a * (0.30f / rings) * (rings - i + 1) / (float) rings);
            round(g, x1 - f, y1 - f, x2 + f, y2 + f, radius + f,
                    (ringAlpha << 24) | (color & 0xFFFFFF));
        }
    }
}
