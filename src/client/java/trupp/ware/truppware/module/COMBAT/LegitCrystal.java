package trupp.ware.truppware.module.COMBAT;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventFrame;
import trupp.ware.event.events.EventRender;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.EventWorldRender;
import trupp.ware.event.events.Timing;
import trupp.ware.interfaces.IKeyMappingExt;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.CrystalUtil;
import trupp.ware.util.Fonts;
import trupp.ware.util.PacketOrder;
import trupp.ware.util.Render3DUtil;
import trupp.ware.util.RotationUtil;
import trupp.ware.util.Theme;

import java.util.List;
import java.util.Random;

/**
 * AutoCrystal (Legit) — the same placing and breaking, done the way a player's hands would, for Grim.
 *
 * <p>It picks what to do with the same damage maths as the blatant one ({@link CrystalUtil}), then
 * does nothing a player couldn't:</p>
 * <ul>
 *   <li><b>Aim</b> turns smoothly toward the crystal or block at RotSpeed, snapped to your mouse's
 *       sensitivity step, and only for things inside your FOV — no flicks behind you. It aims at a
 *       point that's actually clickable: a player standing in front of the middle of the block (the
 *       usual case — crystals go right by their feet) would catch the crosshair instead, so it picks
 *       a part of the block, or the crystal, they don't cover.</li>
 *   <li><b>Clicks</b> are real attack/use key presses. Vanilla builds every packet from its own
 *       crosshair pick, which GameRendererMixin runs along the silent aim — so it only ever clicks
 *       once the crosshair really is on the target, and the packet and the rotation can't disagree.
 *       The rotation sent is the exact one the click was aimed with (as Scaffold does).</li>
 *   <li><b>Reach</b> is vanilla's: 3 blocks to the crystal's hitbox, 4.5 to the block. Line of sight
 *       is required — nothing through walls.</li>
 *   <li><b>One action a tick</b>, never both, with a human gap between clicks; never in a tick
 *       something else already attacked in.</li>
 *   <li><b>Slot changes</b> (AutoSwitch, AntiWeakness) happen a tick before the click they're for,
 *       never in the same tick — that pairing is Grim's PacketOrder.</li>
 * </ul>
 *
 * <p>It sticks with what it's going for while that still works and is nearly as good as the best —
 * re-picking every tick as players move made the aim chase a moving best spot and never settle.
 * Debug shows, under the crosshair, what it's doing or why it isn't.</p>
 */
public class LegitCrystal extends Module {

    private final Minecraft mc = Minecraft.getInstance();
    private final Random random = new Random();

    public ModeSetting activate = new ModeSetting("Activate", List.of("Always", "HoldUse"));
    public NumberSetting breakRange = new NumberSetting("BreakRange", 2, 3, 3, 0.1);
    public NumberSetting placeRange = new NumberSetting("PlaceRange", 2, 4.5, 4.5, 0.1);
    public NumberSetting minDamage = new NumberSetting("MinDamage", 0, 20, 6, 0.5);
    public NumberSetting maxSelf = new NumberSetting("MaxSelfDamage", 0, 20, 8, 0.5);
    public BooleanSetting antiSuicide = new BooleanSetting("AntiSuicide", true);
    public NumberSetting faceplaceHealth = new NumberSetting("FaceplaceHealth", 0, 36, 6, 0.5);
    /** Ticks between places / breaks, with a tick of random give either way. */
    public NumberSetting placeDelay = new NumberSetting("PlaceDelay", 1, 10, 2, 1);
    public NumberSetting breakDelay = new NumberSetting("BreakDelay", 1, 10, 2, 1);
    /** How fast the aim turns, in degrees per tick's worth of frames. */
    public NumberSetting rotSpeed = new NumberSetting("RotSpeed", 5, 120, 35, 1);
    public NumberSetting fov = new NumberSetting("FOV", 30, 360, 120, 5);
    public BooleanSetting autoSwitch = new BooleanSetting("AutoSwap", true);
    public BooleanSetting antiWeakness = new BooleanSetting("AntiWeakness", true);
    public BooleanSetting render = new BooleanSetting("Render", true);
    /** Show what it's doing, or why it's idle, under the crosshair. */
    public BooleanSetting debug = new BooleanSetting("Debug", false);

    private enum Action { NONE, BREAK, PLACE }

    private Action action = Action.NONE;
    private EndCrystal crystal;
    private BlockPos base;
    private float chosenDmg;
    /** What the aim is heading for this frame. Main thread only. */
    private Vec3 aim;

    private int nextPlaceTick = 0, nextBreakTick = 0;
    private long lastFrameNs = 0L;
    private String status = "";

    /** Keep the current pick unless something new is at least this much better. */
    private static final float STICKY = 1.15f;

    public LegitCrystal() {
        super("AutoCrystal(Legit)", Category.COMBAT, "Places and breaks crystals with real clicks and smooth aim. Made for Grim.", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(activate, breakRange, placeRange, minDamage, maxSelf, antiSuicide, faceplaceHealth,
                placeDelay, breakDelay, rotSpeed, fov, autoSwitch, antiWeakness, render, debug);
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (e instanceof EventFrame) { aimFrame(); return; }
        if (e instanceof EventWorldRender wr) { drawBox(wr); return; }
        if (e instanceof EventRender r) { drawStatus(r.getGuiGraphics()); return; }
        if (!(e instanceof EventTick) || time != Timing.PRE) return;

        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || mc.gameMode == null) { clear("not in game"); return; }
        boolean holdUse = activate.getCurrentMode().equals("HoldUse");
        if (mc.screen != null) { clear("a screen is open"); return; }
        if (p.isUsingItem()) { clear("using an item"); return; }
        if (holdUse && !mc.mouseHandler.isRightPressed()) { clear("hold right click (HoldUse)"); return; }
        if (!hasCrystals(p)) {
            clear(findCrystals(p) == -1 ? "no crystals in hotbar or offhand" : "crystals not in hand (AutoSwap off)");
            return;
        }
        // HoldUse: we drive the clicks. Vanilla's own held-button repeat would right-click wherever
        // the silent aim happens to be every 4 ticks, on top of ours.
        if (holdUse) ((IKeyMappingExt) mc.options.keyUse).truppware$setPressed(false);

        choose(p);
        act(p);
    }

    // ========================
    //   CHOOSING
    // ========================

    private void choose(LocalPlayer p) {
        List<Player> targets = targets(p);
        if (targets.isEmpty()) { clear("no targets within 12 blocks"); return; }

        // Best of each, with the point we'd actually click.
        EndCrystal bestC = null; Vec3 bestCAt = null; float bestCDmg = -1;
        for (EndCrystal c : mc.level.getEntitiesOfClass(EndCrystal.class, p.getBoundingBox().inflate(breakRange.getNum() + 2))) {
            if (!c.isAlive() || !inFov(p, c.getBoundingBox().getCenter())) continue;
            Vec3 at = CrystalUtil.clickPoint(p, c, breakRange.getNum());
            if (at == null) continue;
            float d = worth(p, c.position(), targets);
            if (d > bestCDmg) { bestCDmg = d; bestC = c; bestCAt = at; }
        }

        BlockPos bestB = null; Vec3 bestBAt = null; float bestBDmg = -1;
        if (bestC == null) {
            for (BlockPos b : CrystalUtil.spots(p, placeRange.getNum() + 1, false, false)) {
                float d = worth(p, CrystalUtil.blastAt(b), targets);
                if (d <= bestBDmg) continue;   // cheap check first; the click point costs raycasts
                Vec3 at = CrystalUtil.clickPoint(p, b, placeRange.getNum());
                if (at == null || !inFov(p, at)) continue;
                bestBDmg = d; bestB = b; bestBAt = at;
            }
        }

        // Stick with the current pick while it still works and is close to the best.
        if (action == Action.BREAK && crystal != null && crystal.isAlive() && bestC != crystal) {
            Vec3 at = CrystalUtil.clickPoint(p, crystal, breakRange.getNum());
            float d = at == null ? -1 : worth(p, crystal.position(), targets);
            if (d >= 0 && d * STICKY >= bestCDmg) { bestC = crystal; bestCAt = at; bestCDmg = d; }
        }
        if (bestC == null && action == Action.PLACE && base != null && !base.equals(bestB)
                && CrystalUtil.canPlace(mc.level, base, false, false)) {
            Vec3 at = CrystalUtil.clickPoint(p, base, placeRange.getNum());
            float d = at == null ? -1 : worth(p, CrystalUtil.blastAt(base), targets);
            if (d >= 0 && d * STICKY >= bestBDmg) { bestB = base; bestBAt = at; bestBDmg = d; }
        }

        if (bestC != null && bestCDmg >= 0) {
            action = Action.BREAK; crystal = bestC; base = null; aim = bestCAt; chosenDmg = bestCDmg;
        } else if (bestB != null && bestBDmg >= 0) {
            action = Action.PLACE; base = bestB; crystal = null; aim = bestBAt; chosenDmg = bestBDmg;
        } else {
            clear("no spot or crystal worth it (MinDamage / MaxSelfDamage / range / FOV / covered)");
        }
    }

    private List<Player> targets(LocalPlayer p) {
        return mc.level.players().stream()
                .filter(t -> t != p && t.isAlive() && !t.isSpectator() && !t.isCreative())
                .filter(t -> !p.isAlliedTo(t) && t.distanceTo(p) < 12)
                .map(t -> (Player) t)
                .toList();
    }

    private double minimumFor(Player t) {
        return t.getHealth() < faceplaceHealth.getNum() ? 2 : minDamage.getNum();
    }

    private boolean safeForUs(LocalPlayer p, Vec3 blast) {
        float self = CrystalUtil.damage(blast, p);
        if (self > maxSelf.getNum()) return false;
        return !antiSuicide.isEnabled() || CrystalUtil.health(p) - self > 0.5f;
    }

    /** Most damage to anyone, or -1 if it isn't worth it (too little to them, too much to us). */
    private float worth(LocalPlayer p, Vec3 blast, List<Player> targets) {
        float best = -1;
        for (Player t : targets) {
            float d = CrystalUtil.damage(blast, t);
            if (d >= minimumFor(t) && d > best) best = d;
        }
        if (best < 0 || !safeForUs(p, blast)) return -1;
        return best;
    }

    /** Within FOV of where you are REALLY looking — the silent aim never wanders behind you. */
    private boolean inFov(LocalPlayer p, Vec3 point) {
        if (fov.getNum() >= 360) return true;
        Vec3 d = point.subtract(p.getEyePosition());
        float yaw = (float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90f;
        return Math.abs(Mth.wrapDegrees(yaw - p.getYRot())) <= fov.getNum() / 2;
    }

    // ========================
    //   ACTING
    // ========================

    private void act(LocalPlayer p) {
        if (action == Action.NONE) return;
        // Never in a tick something else (Aura, a click) already attacked in.
        if (PacketOrder.lastAttackTick == p.tickCount) { status = "waiting: something else attacked this tick"; return; }
        HitResult hit = mc.hitResult;

        if (action == Action.BREAK) {
            if (p.tickCount < nextBreakTick) { status = "break: waiting on BreakDelay"; return; }
            if (!(hit instanceof EntityHitResult ehr) || ehr.getEntity() != crystal) { status = "break: aiming"; return; }
            if (needsWeapon(p)) {
                int w = findWeapon(p);
                if (w != -1 && PacketOrder.canChangeSlot()) p.getInventory().setSelectedSlot(w);
                status = w == -1 ? "break: Weakness and no weapon in hotbar" : "break: switching to a weapon";
                return;   // the click waits a tick behind the slot change
            }
            click(mc.options.keyAttack);
            nextBreakTick = p.tickCount + jitter((int) breakDelay.getNum());
            status = "break: " + fmt(chosenDmg);
        } else {
            if (p.tickCount < nextPlaceTick) { status = "place: waiting on PlaceDelay"; return; }
            if (!(hit instanceof BlockHitResult bhr) || bhr.getType() != HitResult.Type.BLOCK
                    || !bhr.getBlockPos().equals(base)) { status = "place: aiming"; return; }
            if (!p.getMainHandItem().is(Items.END_CRYSTAL) && !p.getOffhandItem().is(Items.END_CRYSTAL)) {
                int s = findCrystals(p);
                if (autoSwitch.isEnabled() && s != -1 && PacketOrder.canChangeSlot()) p.getInventory().setSelectedSlot(s);
                status = "place: switching to crystals";
                return;
            }
            click(mc.options.keyUse);
            nextPlaceTick = p.tickCount + jitter((int) placeDelay.getNum());
            status = "place: " + fmt(chosenDmg);
        }
    }

    /**
     * Press the key the way a player does. The rotation sent is pinned to the one this tick's pick
     * used, so the click and its rotation are the same ray (see Scaffold). EventTick PRE runs before
     * vanilla's handleKeybinds, so the press is used this very tick.
     */
    private void click(net.minecraft.client.KeyMapping key) {
        RotationUtil.set(RotationUtil.pickYaw, RotationUtil.pickPitch);
        ((IKeyMappingExt) key).truppware$click();
    }

    private int jitter(int ticks) {
        return Math.max(1, ticks + random.nextInt(3) - 1);
    }

    private boolean needsWeapon(LocalPlayer p) {
        if (!antiWeakness.isEnabled() || !p.hasEffect(MobEffects.WEAKNESS)) return false;
        MobEffectInstance str = p.getEffect(MobEffects.STRENGTH);
        if (str != null && str.getAmplifier() >= 2) return false;
        ItemStack held = p.getMainHandItem();
        return !(held.is(ItemTags.SWORDS) || held.is(ItemTags.AXES) || held.is(ItemTags.PICKAXES));
    }

    private int findWeapon(LocalPlayer p) {
        for (int i = 0; i < 9; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (s.is(ItemTags.SWORDS) || s.is(ItemTags.AXES) || s.is(ItemTags.PICKAXES)) return i;
        }
        return -1;
    }

    private boolean hasCrystals(LocalPlayer p) {
        if (p.getMainHandItem().is(Items.END_CRYSTAL) || p.getOffhandItem().is(Items.END_CRYSTAL)) return true;
        return autoSwitch.isEnabled() && findCrystals(p) != -1;
    }

    private int findCrystals(LocalPlayer p) {
        for (int i = 0; i < 9; i++) if (p.getInventory().getItem(i).is(Items.END_CRYSTAL)) return i;
        return -1;
    }

    // ========================
    //   AIM
    // ========================

    /**
     * Each frame, turn toward the aim point: at most RotSpeed per tick's worth of frame time (with a
     * little give), and every step a whole number of mouse-sensitivity steps, like a real mouse.
     * Starts from wherever the sent rotation already is, so it never jumps.
     */
    private void aimFrame() {
        long now = System.nanoTime();
        float dtTicks = lastFrameNs == 0 ? 1f : Math.min(2f, (now - lastFrameNs) / 50_000_000f);
        lastFrameNs = now;
        LocalPlayer p = mc.player;
        if (p == null || aim == null || action == Action.NONE) return;

        Vec3 d = aim.subtract(p.getEyePosition());
        float wantYaw = (float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90f;
        float wantPitch = (float) -Math.toDegrees(Math.atan2(d.y, Math.sqrt(d.x * d.x + d.z * d.z)));

        float curYaw = RotationUtil.serverYaw, curPitch = RotationUtil.serverPitch;
        float dy = Mth.wrapDegrees(wantYaw - curYaw);
        float dp = wantPitch - curPitch;
        float max = (float) (rotSpeed.getNum() * dtTicks * (0.85 + random.nextDouble() * 0.3));
        float len = (float) Math.sqrt(dy * dy + dp * dp);
        if (len > max && len > 0) { dy *= max / len; dp *= max / len; }

        double sens = mc.options.sensitivity().get() * 0.6 + 0.2;
        double gcd = sens * sens * sens * 1.2;
        if (gcd > 0) {
            dy = (float) (Math.round(dy / gcd) * gcd);
            dp = (float) (Math.round(dp / gcd) * gcd);
        }
        RotationUtil.set(curYaw + dy, Mth.clamp(curPitch + dp, -90f, 90f));
    }

    private void drawBox(EventWorldRender e) {
        if (!render.isEnabled()) return;
        if (action == Action.PLACE && base != null) Render3DUtil.drawBox(e, new AABB(base), Theme.ACCENT, 2f);
        else if (action == Action.BREAK && crystal != null) Render3DUtil.drawBox(e, crystal.getBoundingBox(), Theme.ACCENT, 2f);
    }

    private void drawStatus(GuiGraphics g) {
        if (!debug.isEnabled() || status.isEmpty() || !Fonts.MAIN.isReady()) return;
        String text = "AutoCrystal: " + status;
        float s = 0.2f, w = Fonts.MAIN.getWidth(text, s);
        Fonts.MAIN.drawStringWithShadow(g, text, g.guiWidth() / 2f - w / 2f, g.guiHeight() / 2f + 12, Theme.TEXT, s);
    }

    private static String fmt(float d) {
        return String.format("%.1f dmg", d);
    }

    private void clear(String why) {
        action = Action.NONE;
        crystal = null;
        base = null;
        aim = null;
        status = why;
    }

    @Override
    public void OnDisable() {
        clear("");
        lastFrameNs = 0L;
    }
}
