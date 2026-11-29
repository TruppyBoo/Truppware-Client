package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.Minecraft;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.MaceItem;
import net.minecraft.world.phys.EntityHitResult;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventAttack;
import trupp.ware.event.events.EventMovementInput;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.interfaces.IMultiPlayerGameModeExt;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.PacketOrder;

/**
 * AutoChestplate — trades the elytra for a chestplate on the way down to a mace hit, and
 * (optionally) trades it straight back once the hit has gone out.
 *
 * <p>Each swap is spread over three ticks, one packet group each: the slot change out goes alone,
 * then the equip alone, then the slot change back alone. Doing all three in one tick is what flagged
 * — a held-item change on either side of an action is exactly the shape PacketOrderE looks for.
 * Three ticks is 150ms, which a dive has in abundance.</p>
 *
 * <p>While a swap runs it tells AutoMace to stand off, and on each equip tick it stamps the
 * don't-attack-this-tick signal Aura and AutoMace honour — an attack sharing a group with a use is
 * PacketOrderI.</p>
 *
 * <p>Chestplates are identified by where the game itself would equip them, not by a list of items,
 * so anything that goes in the chest slot counts and the elytra is excluded by name.</p>
 */
public class AutoChestplate extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    /** True while a swap is mid-sequence — AutoMace reads this and leaves the slot alone. */
    public static boolean swapping = false;
    /**
     * The tick an equip goes out on. Anything that attacks checks this and sits that tick out, since
     * an attack sharing a group with a use is PacketOrderI.
     *
     * <p>Deliberately a tick STAMP rather than a countdown. The countdown version borrowed
     * ShieldBreaker's counter, which is only decremented inside ShieldBreaker's own tick handler —
     * so with ShieldBreaker switched off it was set to 1 and never came back down, and Aura and
     * AutoMace stayed suppressed forever. A stamp cannot leak: it is either this tick or it is not.</p>
     */
    public static int noAttackTick = -1;

    /**
     * How far you have to have fallen before it is worth burning the elytra. Low by default: the
     * sequence needs a few ticks to play out, so it has to start early in the dive rather than at
     * the moment the mace is already in range.
     */
    public NumberSetting minFall = new NumberSetting("MinFall", 0.5, 20, 1, 0.5);
    /** How close the target has to be for this to count as "about to hit them". */
    public NumberSetting range = new NumberSetting("Range", 1, 12, 7, 0.5);
    /** Put the elytra back on as soon as the mace hit has gone out. */
    public BooleanSetting reEquip = new BooleanSetting("ReEquipElytra", true);
    /**
     * After the elytra is back on, press jump to open it and fire a rocket to get airborne again.
     * Only runs with a firework in the hotbar, so it never burns one you don't have.
     */
    public BooleanSetting autoFirework = new BooleanSetting("AutoFirework", true);
    /** Milliseconds after the mace hit before the elytra goes back on. Delays the whole chain after. */
    public NumberSetting reEquipDelay = new NumberSetting("ReEquipDelay", 0, 2000, 0, 25);
    /** Milliseconds after the elytra opens before the rocket is fired. */
    public NumberSetting fireworkDelay = new NumberSetting("FireworkDelay", 0, 2000, 0, 25);

    /**
     * OUT = elytra off, chestplate on. BACK = chestplate off, elytra on. LAUNCH = pressing jump until
     * the elytra opens. FW = slot to the rocket, fire it, slot back.
     */
    private enum Phase { IDLE, OUT_SLOT, OUT_EQUIPPED, BACK_SLOT, BACK_EQUIPPED, LAUNCH, FW_SLOT, FW_USE, FW_BACK }

    private Phase phase = Phase.IDLE;
    private int prevSlot = -1;

    /** Wall-clock time before which we will not try again, after a swap that did not take. */
    private long backoffUntil = 0L;

    /** We put the chestplate on for this dive and are watching for the mace hit. */
    private boolean awaitingHit = false;
    /** When the chestplate went on — the hit has to come within HIT_WINDOW_MS of this to count. */
    private long armedAt = 0L;
    /** The mace hit went out; the elytra goes back on as soon as the slot change can lead a group. */
    private boolean hitLanded = false;
    private int hitTick = -1;
    /** Wall-clock time of the hit, for ReEquipDelay. */
    private long hitAt = 0L;
    /** Wall-clock time the elytra opened during the launch, for FireworkDelay. */
    private long glideAt = 0L;
    /**
     * This dive is finished — the elytra is back on, so don't start another chestplate swap until a
     * new one begins. Without it we would be straight back in: the client's fall distance is not
     * reset by the hit (the server does that on its own side), so "still falling, target in reach"
     * stays true and the two swaps would chase each other for the rest of the fall.
     */
    private boolean diveSpent = false;

    /**
     * How long after the chestplate goes on a mace hit still counts as "the" hit. Ties the re-equip
     * to the dive it belongs to: whiff and land, and a mace hit ten seconds later in a ground fight
     * is not going to strip your armour.
     */
    private static final long HIT_WINDOW_MS = 3000L;

    /** Ticks spent trying to get the elytra open; past MAX_LAUNCH_TICKS we give up. */
    private int launchTicks = 0;
    /** What we fed the jump input last tick, so the next press is a genuine rising edge. */
    private boolean launchJumpLast = false;
    /** A wall to the face or a ceiling can stop the elytra opening; don't sit pressing jump forever. */
    private static final int MAX_LAUNCH_TICKS = 20;

    public AutoChestplate() {
        super("AutoChestplate", Category.COMBAT, "Swaps elytra for a chestplate before a mace hit", -1);
        addSettings(minFall, range, reEquip, autoFirework, reEquipDelay, fireworkDelay);
    }

    @Override
    public void OnDisable() {
        if (mc.player != null && phase != Phase.IDLE && prevSlot >= 0 && prevSlot < 9) {
            mc.player.getInventory().setSelectedSlot(prevSlot);
        }
        finish();
        awaitingHit = false;
        hitLanded = false;
        diveSpent = false;
    }

    @Override
    public void onEvent(Event e, Timing time) {

        // The hit. Only note it here — swapping inside the attack call would put a held-item change
        // directly behind an ATTACK in the same group, which is PacketOrderE. The tick picks it up.
        if (e instanceof EventAttack) {
            if (mc.player == null || !awaitingHit) return;
            if (!(mc.player.getMainHandItem().getItem() instanceof MaceItem)) return;  // the axe burst etc.
            hitLanded = true;
            hitTick = mc.player.tickCount;
            hitAt = System.currentTimeMillis();
            return;
        }

        // The launch press. Vanilla only opens an elytra on a FRESH press of jump in mid-air — it
        // compares against last tick's input — so holding jump down does nothing once you are
        // airborne. Alternating gives a clean rising edge every other tick: off the ground it is a
        // jump, in the air it is the glide start. Going through vanilla's own input means vanilla
        // runs its own checks and sends its own packet, rather than us forging one.
        if (e instanceof EventMovementInput mi) {
            if (phase != Phase.LAUNCH || mc.player == null || mc.player.isFallFlying()) return;
            boolean press = mc.player.onGround() || !launchJumpLast;
            mi.setJump(press);
            launchJumpLast = press;
            return;
        }

        if (!(e instanceof EventTick) || time == Timing.POST) return;
        if (mc.player == null || mc.gameMode == null) { finish(); return; }

        switch (phase) {
            case OUT_SLOT, BACK_SLOT -> {
                // The slot change went out alone last tick. Equip now, with nothing else in the
                // group — and hold everyone else off attacking, since a use plus an attack is
                // PacketOrderI.
                noAttackTick = mc.player.tickCount;
                mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND);
                phase = (phase == Phase.OUT_SLOT) ? Phase.OUT_EQUIPPED : Phase.BACK_EQUIPPED;
                return;
            }
            case OUT_EQUIPPED -> {
                // The use went out alone last tick. Now the slot change back, also alone. Sitting
                // on the chestplate an extra tick is harmless; a flagged slot change is not.
                if (!PacketOrder.canChangeSlot()) return;
                // Straight to the mace if AutoMace is about to want it — restoring a slot that gets
                // swapped away again next tick costs a tick of the fall for nothing.
                int handoff = AutoMace.wantsMaceSlot();
                switchSlot(handoff >= 0 ? handoff : prevSlot);
                if (wearingElytra()) {
                    // The equip did not take — back off instead of starting over next tick. A
                    // failed swap retried every tick is a slot change and a use per tick forever.
                    backoffUntil = System.currentTimeMillis() + 1500L;
                } else if (reEquip.isEnabled()) {
                    awaitingHit = true;
                    armedAt = System.currentTimeMillis();
                }
                finish();
                return;
            }
            case BACK_EQUIPPED -> {
                if (!PacketOrder.canChangeSlot()) return;
                switchSlot(prevSlot);          // back to whatever we were swinging — usually the mace
                diveSpent = true;
                if (!wearingElytra()) {
                    backoffUntil = System.currentTimeMillis() + 1500L;
                    finish();
                    return;
                }
                if (autoFirework.isEnabled() && findFirework() >= 0) {
                    // Keep 'swapping' up: we still own the hotbar until the rocket is fired and the
                    // slot is back, and AutoMace swapping in the middle would tangle both.
                    prevSlot = -1;
                    launchTicks = 0;
                    launchJumpLast = false;
                    phase = Phase.LAUNCH;
                    return;
                }
                finish();
                return;
            }
            case LAUNCH -> {
                // The movement-input handler is doing the pressing; this just watches for the elytra
                // to open. Move on next tick rather than this one, so the slot change to the rocket
                // never shares a packet group with the glide start (PacketOrderE's GLIDING bit).
                if (mc.player.isFallFlying()) {
                    glideAt = System.currentTimeMillis();
                    phase = Phase.FW_SLOT;
                    return;
                }
                if (++launchTicks > MAX_LAUNCH_TICKS) finish();
                return;
            }
            case FW_SLOT -> {
                // Land during the wait and there is nothing to fire into — bail rather than hold the
                // hotbar until the delay runs out.
                if (!mc.player.isFallFlying()) { finish(); return; }
                if (System.currentTimeMillis() - glideAt < fireworkDelay.getNum()) return;
                if (!PacketOrder.canChangeSlot()) return;
                int fw = findFirework();
                // A rocket outside a glide just gets placed or wasted — only fire it while flying.
                if (fw < 0 || !mc.player.isFallFlying()) { finish(); return; }
                prevSlot = mc.player.getInventory().getSelectedSlot();
                switchSlot(fw);                // alone this tick; the use follows next
                phase = Phase.FW_USE;
                return;
            }
            case FW_USE -> {
                noAttackTick = mc.player.tickCount;   // a use plus an attack is PacketOrderI
                mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND);
                phase = Phase.FW_BACK;
                return;
            }
            case FW_BACK -> {
                if (!PacketOrder.canChangeSlot()) return;
                switchSlot(prevSlot);
                finish();
                return;
            }
            default -> { /* IDLE — fall through and decide */ }
        }

        // A new dive starts once we're back on the ground or gliding again.
        if (diveSpent && (mc.player.onGround() || mc.player.isFallFlying())) diveSpent = false;

        // The window for this dive's hit has closed — stop waiting on it.
        // Only while still WAITING for the hit. Once it has landed, ReEquipDelay can legitimately
        // carry us past the window, and expiring then would silently drop the re-equip.
        if (awaitingHit && !hitLanded && System.currentTimeMillis() - armedAt > HIT_WINDOW_MS) {
            awaitingHit = false;
            hitLanded = false;
        }

        if (System.currentTimeMillis() < backoffUntil) return;
        if (mc.player.isUsingItem()) return;

        // Don't start on top of another module's slot work, and don't put a held-item change into a
        // tick where the server thinks we are right-clicking — a slot change during another action
        // is exactly PacketOrderE.
        if (Aura.enabled && Aura.watchdogBlocking) return;
        if (mc.player.isBlocking()) return;

        // ── Elytra back on, after the hit ──────────────────────────────────────
        if (hitLanded) {
            if (System.currentTimeMillis() - hitAt < reEquipDelay.getNum()) return;
            // Wait for the hit's own packet group to close. An attack from a render frame reads as
            // this tick's group, so the tick counter has to have moved past it — and PacketOrder
            // covers anything else that landed since.
            if (mc.player.tickCount == hitTick || !PacketOrder.canChangeSlot()) return;

            awaitingHit = false;
            hitLanded = false;
            if (wearingElytra()) return;           // something else already put it back

            int elytraSlot = findElytra();
            if (elytraSlot < 0) return;            // not in the hotbar — nothing to equip

            prevSlot = mc.player.getInventory().getSelectedSlot();
            swapping = true;
            switchSlot(elytraSlot);                // alone this tick; the equip follows next
            phase = Phase.BACK_SLOT;
            return;
        }

        // ── Chestplate on, before the hit ──────────────────────────────────────
        if (diveSpent || !wearingElytra()) return;
        if (!aboutToMace()) return;
        if (!PacketOrder.canChangeSlot()) return;

        int chestSlot = findChestplate();
        if (chestSlot < 0) return;

        prevSlot = mc.player.getInventory().getSelectedSlot();
        swapping = true;
        switchSlot(chestSlot);                     // alone this tick; the equip follows next
        phase = Phase.OUT_SLOT;
    }

    private void finish() {
        swapping = false;
        prevSlot = -1;
        launchTicks = 0;
        launchJumpLast = false;
        phase = Phase.IDLE;
    }

    private boolean wearingElytra() {
        return mc.player.getItemBySlot(EquipmentSlot.CHEST).is(Items.ELYTRA);
    }

    /** Falling hard enough, with a mace to hand and somebody in reach of it. */
    private boolean aboutToMace() {
        if (mc.player.fallDistance < minFall.getNum()) return false;
        if (findMace() < 0) return false;
        return getCombatTarget() != null;
    }

    /**
     * Resolves the entity we're aiming at. Uses Aura's silent-aim target when Aura is on, since the
     * real crosshair never turns to them; otherwise the normal crosshair result.
     */
    private LivingEntity getCombatTarget() {
        if (Aura.enabled && Aura.currentTarget != null && !Aura.currentTarget.isDeadOrDying()
                && mc.player.distanceTo(Aura.currentTarget) <= range.getNum()) {
            return Aura.currentTarget;
        }
        if (mc.hitResult instanceof EntityHitResult ehr
                && ehr.getEntity() instanceof LivingEntity le
                && !le.isDeadOrDying()
                && mc.player.distanceTo(le) <= range.getNum()) {
            return le;
        }
        return null;
    }

    /** Anything the game would put in the chest slot, except the elytra. */
    private int findChestplate() {
        for (int i = 0; i < 9; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (stack.isEmpty() || stack.is(Items.ELYTRA)) continue;
            if (mc.player.getEquipmentSlotForItem(stack) == EquipmentSlot.CHEST) return i;
        }
        return -1;
    }

    /** The elytra lands in whichever hotbar slot the chestplate came from, so look for it fresh. */
    private int findElytra() {
        for (int i = 0; i < 9; i++) {
            if (mc.player.getInventory().getItem(i).is(Items.ELYTRA)) return i;
        }
        return -1;
    }

    private int findFirework() {
        for (int i = 0; i < 9; i++) {
            if (mc.player.getInventory().getItem(i).is(Items.FIREWORK_ROCKET)) return i;
        }
        return -1;
    }

    private int findMace() {
        for (int i = 0; i < 9; i++) {
            if (mc.player.getInventory().getItem(i).getItem() instanceof MaceItem) return i;
        }
        return -1;
    }

    private void switchSlot(int slot) {
        if (slot < 0 || slot > 8) return;
        mc.player.getInventory().setSelectedSlot(slot);
        // Flush the held-item change now, as its own packet, instead of letting it ride along with
        // whatever action happens to flush it later.
        if (mc.gameMode instanceof IMultiPlayerGameModeExt ext) ext.truppware$ensureCarriedItem();
    }
}
