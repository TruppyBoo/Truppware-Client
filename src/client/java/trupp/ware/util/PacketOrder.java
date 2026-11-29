package trupp.ware.util;

import net.minecraft.client.Minecraft;
import trupp.ware.truppware.module.COMBAT.Aura;

/**
 * One question, asked in one place: is it safe to change the held slot right now?
 *
 * <p>PacketOrderE flags a held-item change whenever the group it lands in already contains an
 * attack, a right-click, a release, a sneak or sprint toggle, or a glide start. A group runs from
 * one flying packet to the next, so the only reliable way to change slots is to be the FIRST packet
 * in a group — which means nothing else may have gone out since the last movement packet.</p>
 *
 * <p>The subtle part is attacks. Aura swings on RENDER frames, which fall between ticks, so a swing
 * lands in the group that the next tick's slot change would also land in. Comparing against the tick
 * counter catches that: at the head of a tick the counter has not been incremented yet, so a swing
 * from any frame since the last movement packet still reads as "this group".</p>
 *
 * <p>Deferring costs a tick. A flagged swap costs more.</p>
 */
public class PacketOrder {

    private PacketOrder() {}

    /**
     * The tick the last ATTACK packet went out on, from any source. Stamped by the attack mixin,
     * so it covers AutoMace and ShieldBreaker as well as Aura — the Aura-only stamp this used to
     * rely on missed every attack that didn't come from Aura.
     */
    public static int lastAttackTick = -1;

    /** The tick the last START_FALL_FLYING went out on. Stamped where every outgoing packet passes. */
    public static int lastGlideStartTick = -1;

    /**
     * True when a held-item change sent right now would lead its packet group.
     *
     * <p>Only covers what we can see from here: our own attacks, and item use. Sneak and sprint
     * toggles are sent later in the tick, inside sendPosition, so a slot change made at the head of
     * a tick is already ahead of them and does not need testing for.</p>
     */
    public static boolean canChangeSlot() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return false;

        // An attack already in this group — the ATTACKING bit. The universal stamp catches every
        // real attack; Aura's own stamp additionally covers its deliberately whiffed swings, which
        // cost nothing to also wait out.
        int tc = mc.player.tickCount;
        if (lastAttackTick == tc || Aura.lastAttackTick == tc) return false;

        // Mid-use, so the server has us right-clicking — the RIGHT_CLICKING bit.
        if (mc.player.isUsingItem()) return false;

        // Starting a glide sends its own command packet — the GLIDING bit. Being already in flight
        // is fine; only the transition lands in a group. This used to be guessed from "gliding and
        // moving upward", which is true for the WHOLE of a firework climb — every slot change was
        // blocked for seconds after a boost. Now it is the actual packet, stamped as it left.
        if (lastGlideStartTick == tc) return false;

        return true;
    }
}
