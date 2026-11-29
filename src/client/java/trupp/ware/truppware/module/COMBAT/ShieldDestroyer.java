package trupp.ware.truppware.module.COMBAT;

import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.NumberSetting;

/**
 * How many times AutoMace clicks when it swings: {@link #clicks}, all in one tick, while this is
 * on; once while it's off.
 *
 * <p>What the clicks do to a shield: one it blocks loses 1 + the hit's damage in durability, but
 * only for 3 damage or more. Clicks after the first have no attack charge left, which cuts them to
 * a fifth, so they only count when they carry the mace's smash bonus (falling more than 1.5 blocks;
 * the charge doesn't scale it): a 5-block fall strips ~18 a click, and a full shield (336) goes in
 * about 20. During mace falls Aura and ShieldBreaker leave a blocking target to the burst (see
 * {@link AutoMace#ownsShield}).</p>
 */
public class ShieldDestroyer extends Module {

    public NumberSetting clicks = new NumberSetting("clicks", 1, 100, 3, 1);

    public static ShieldDestroyer INSTANCE;

    public ShieldDestroyer() {
        super("ShieldDestroyer", Category.COMBAT, "AutoMace clicks this many times per swing", -1);
        addSettings(clicks);
        INSTANCE = this;
    }

    /**
     * On or off, from the live {@code toggled} state rather than a flag set in onEnable(): config load
     * restores modules with setToggled() WITHOUT calling onEnable(), so an onEnable flag would stay
     * false until you re-toggled it every game.
     */
    public static boolean on() {
        return INSTANCE != null && INSTANCE.toggled;
    }

    /** Clicks AutoMace should fire per swing: the setting while this is on, otherwise 1. */
    public static int clickCount() {
        return on() ? (int) INSTANCE.clicks.getNum() : 1;
    }
}
