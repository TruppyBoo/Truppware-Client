package trupp.ware.truppware.module.render;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.multiplayer.ServerData;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventRender;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.util.Fonts;
import trupp.ware.util.Theme;

import java.util.ArrayList;
import java.util.List;

/**
 * The HUD: one segmented pill in the top corner, and the position readout in the bottom one.
 *
 * <p>The stats live in a single rounded bar divided by hairlines rather than in separate boxes. It
 * reads as one object instead of four, which is the difference between a HUD that frames the game
 * and a HUD that litters it. The client name takes the first segment in accent, so the eye lands
 * there and then runs along the rest.</p>
 *
 * <p>Coordinates go bottom-left, away from everything else, because they are the one thing you read
 * deliberately rather than glance at — and the numbers are accented while their labels stay dim, so
 * you can pick a value out mid-fight without parsing the line.</p>
 */
public class HUD extends Module {

    public BooleanSetting showServer = new BooleanSetting("Server", true);
    public BooleanSetting showFps    = new BooleanSetting("FPS", true);
    public BooleanSetting showPing   = new BooleanSetting("Ping", true);
    public BooleanSetting showCoords = new BooleanSetting("Coords", true);
    public BooleanSetting showBps    = new BooleanSetting("BPS", true);

    private static final float S_BAR   = 0.20f;
    private static final float S_COORD = 0.21f;
    private static final int   BAR_H   = 12;
    private static final float PAD     = 4.5f;   // inside each segment, both sides
    private static final float RADIUS  = 4f;

    private double lastX, lastZ;
    private double bps;

    public HUD() {
        super("HUD", Category.RENDER, "Client name, stats bar and coordinates", -1);
        toggled = true;
        addSettings(showServer, showFps, showPing, showCoords, showBps);
    }

    @Override
    public void onEvent(Event e, Timing times) {
        if (!(e instanceof EventRender event)) return;
        if (!Fonts.MEDIUM.isReady() || !Fonts.SEMIBOLD.isReady()) return;

        GuiGraphics g = event.getGuiGraphics();
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;

        drawBar(g, mc);
        drawCoords(g, mc, event);
    }

    /** The segmented stats pill, top-left. */
    private void drawBar(GuiGraphics g, Minecraft mc) {
        List<String> segs = new ArrayList<>();
        segs.add("TruppWare");                                    // always first, always accent
        if (showServer.isEnabled()) segs.add(serverName(mc));
        if (showFps.isEnabled())    segs.add(mc.getFps() + " fps");
        if (showPing.isEnabled())   segs.add(pingText(mc));

        float x = 5, y = 4;

        // Lay the segments out edge to edge: each one owns PAD + text + PAD, and a divider sits
        // exactly ON the boundary between two of them rather than floating in a space of its own.
        // Measuring with the same walk that draws is what removes the slivers — the old version
        // sized the bar from one formula and positioned the text from another, so rounding between
        // the two left a hairline of background showing at every seam.
        float[] w = new float[segs.size()];
        float total = 0;
        for (int i = 0; i < segs.size(); i++) {
            w[i] = Fonts.SEMIBOLD.getWidth(segs.get(i), S_BAR);
            total += PAD + w[i] + PAD;
            if (i < segs.size() - 1) total += 1;   // the divider column
        }

        Theme.round(g, x, y, x + total, y + BAR_H, RADIUS, Theme.BODY);
        Theme.gloss(g, x, y, x + total, RADIUS, Theme.GLASS);

        float cx = x;
        float ty = y + (BAR_H - Fonts.SEMIBOLD.getHeight(S_BAR)) / 2f;
        for (int i = 0; i < segs.size(); i++) {
            float segW = PAD + w[i] + PAD;

            if (i == 0) {
                // Accent plate for the client name, FULL height and flush to the bar's own edge, so
                // it reads as a filled first segment instead of a chip floating inside one.
                Theme.round(g, cx, y, cx + segW, y + BAR_H, RADIUS, 0x59E87CC8);
                Fonts.SEMIBOLD.drawString(g, segs.get(i), cx + PAD, ty, Theme.ACCENT, S_BAR);
            } else {
                Fonts.SEMIBOLD.drawString(g, segs.get(i), cx + PAD, ty, Theme.TEXT_DIM, S_BAR);
            }

            cx += segW;
            if (i < segs.size() - 1) {
                g.fill(Math.round(cx), Math.round(y + 2.5f), Math.round(cx) + 1, Math.round(y + BAR_H - 2.5f),
                        0x2EFFFFFF);
                cx += 1;
            }
        }
    }

    /** BPS and coordinates, bottom-left. */
    private void drawCoords(GuiGraphics g, Minecraft mc, EventRender event) {
        int screenH = mc.getWindow().getGuiScaledHeight();
        float lh = Fonts.SEMIBOLD.getHeight(S_COORD);
        float y = screenH - 5 - lh;

        if (showCoords.isEnabled()) {
            String xyz = (int) Math.floor(mc.player.getX()) + ", "
                       + (int) Math.floor(mc.player.getY()) + ", "
                       + (int) Math.floor(mc.player.getZ());
            float x = 5;
            Fonts.MEDIUM.drawString(g, "XYZ", x, y, Theme.TEXT_FAINT, S_COORD);
            x += Fonts.MEDIUM.getWidth("XYZ ", S_COORD);
            Fonts.SEMIBOLD.drawString(g, xyz, x, y, Theme.ACCENT, S_COORD);
            y -= lh + 1;
        }

        if (showBps.isEnabled()) {
            // Horizontal speed in blocks per second, from the distance actually covered this tick.
            double dx = mc.player.getX() - lastX;
            double dz = mc.player.getZ() - lastZ;
            lastX = mc.player.getX();
            lastZ = mc.player.getZ();
            double inst = Math.sqrt(dx * dx + dz * dz) * 20.0;
            bps += (inst - bps) * 0.2;   // smoothed, or it flickers unreadably

            float x = 5;
            Fonts.MEDIUM.drawString(g, "BPS", x, y, Theme.TEXT_FAINT, S_COORD);
            x += Fonts.MEDIUM.getWidth("BPS ", S_COORD);
            Fonts.SEMIBOLD.drawString(g, String.format("%.1f", bps), x, y, Theme.ACCENT, S_COORD);
        }
    }

    private String serverName(Minecraft mc) {
        if (mc.hasSingleplayerServer()) return "singleplayer";
        ServerData data = mc.getCurrentServer();
        return data == null ? "localhost" : data.ip;
    }

    private String pingText(Minecraft mc) {
        if (mc.getConnection() == null) return "-- ms";
        PlayerInfo info = mc.getConnection().getPlayerInfo(mc.player.getUUID());
        return info == null ? "-- ms" : info.getLatency() + " ms";
    }
}
