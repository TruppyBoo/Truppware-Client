package trupp.ware.event.events;

import trupp.ware.event.Event;

/**
 * Fired once per rendered frame, unconditionally.
 *
 * <p>This exists because {@link EventRender} is dispatched out of the HUD (Gui#renderTabList), and
 * vanilla skips the entire HUD render while the HUD is hidden — so on F1 it simply stops firing.
 * That is correct for anything that DRAWS, which should hide with the HUD, and wrong for anything
 * that THINKS: a rotation module driven off the render event freezes mid-aim the moment you hide
 * the HUD.</p>
 *
 * <p>So the two are split. Per-frame logic (aiming, the rotation release smooth-out) listens here;
 * per-frame drawing stays on EventRender, where it still has a GuiGraphics and still respects F1.
 * This one is fired at the head of the frame, ahead of the crosshair pick, so a rotation set here is
 * the rotation that pick — and therefore mc.hitResult — is built from.</p>
 */
public class EventFrame extends Event {

    public EventFrame() {
        super("EventFrame");
    }
}
