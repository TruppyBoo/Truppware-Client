package trupp.ware.truppware.module.blatant;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventPacket;
import trupp.ware.event.events.EventRender;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.EventWorldRender;
import trupp.ware.event.events.PacketDih;
import trupp.ware.event.events.Timing;
import trupp.ware.interfaces.IMultiPlayerGameModeExt;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.CrystalUtil;
import trupp.ware.util.Fonts;
import trupp.ware.util.PacketOrder;
import trupp.ware.util.Projection;
import trupp.ware.util.Render3DUtil;
import trupp.ware.util.RotationUtil;
import trupp.ware.util.Theme;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * AutoCrystal (Blatant) — Wurst+2's Auto Crystal, ported to 1.21.11.
 *
 * <p>Every tick: place a crystal on the obsidian/bedrock that hurts the best target the most, and
 * break the crystal that does — as long as it does at least the minimum to them and no more than
 * the maximum to you. Damage is the server's own sum ({@link CrystalUtil}), armour and Blast
 * Protection included. It drops its minimum to 2 to faceplace a target under FaceplaceHealth, or
 * one whose armour is missing or nearly broken (ArmorDestroy).</p>
 *
 * <p><b>Strict</b> (on by default) keeps it inside what anticheats accept, which is most of what
 * decides whether it works on a given server: vanilla reach measured to the hitbox (3 to a crystal,
 * 4.5 to a block), nothing through walls, one hit and one action a tick, and the aim sent a tick
 * before acting so the rotation lines up whichever way the anticheat checks it. Off, it's the
 * original's full speed and range, for servers with no anticheat.</p>
 *
 * <p><b>PlaceRules</b>: servers on 1.12 or older (joined through ViaVersion) want two empty blocks
 * above the obsidian, not one. Auto watches whether the crystals it places actually appear; if the
 * one-air spots keep getting refused, it switches to the two-air rule for that server.</p>
 *
 * <p>Not ported: AutoEz, chain mode (commented out in the original), the Surround/HoleFill/Trap
 * pauses (no such modules here), friends (teammates are skipped instead) and the colour sliders
 * (it uses the client accent).</p>
 */
public class AutoCrystal extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    public BooleanSetting strict = new BooleanSetting("Strict", true);
    public ModeSetting placeRules = new ModeSetting("PlaceRules", List.of("Auto", "1.13+", "1.12"));
    public BooleanSetting place = new BooleanSetting("Place", true);
    public BooleanSetting breakIt = new BooleanSetting("Break", true);
    public NumberSetting breakAttempts = new NumberSetting("BreakAttempts", 1, 6, 2, 1);
    public BooleanSetting antiWeakness = new BooleanSetting("AntiWeakness", true);

    public NumberSetting hitRange = new NumberSetting("HitRange", 1, 6, 5.2, 0.1);
    public NumberSetting placeRange = new NumberSetting("PlaceRange", 1, 6, 5.2, 0.1);
    public NumberSetting wallRange = new NumberSetting("WallRange", 1, 6, 4, 0.1);

    public NumberSetting placeDelay = new NumberSetting("PlaceDelay", 0, 10, 0, 1);
    public NumberSetting breakDelay = new NumberSetting("BreakDelay", 0, 10, 2, 1);

    public NumberSetting minPlace = new NumberSetting("MinEnemyPlace", 0, 20, 8, 0.5);
    public NumberSetting minBreak = new NumberSetting("MinEnemyBreak", 0, 20, 6, 0.5);
    public NumberSetting maxSelf = new NumberSetting("MaxSelfDamage", 0, 20, 6, 0.5);

    public ModeSetting rotate = new ModeSetting("Rotate", List.of("Silent", "Off"));
    public BooleanSetting raytrace = new BooleanSetting("Raytrace", false);

    public BooleanSetting autoSwitch = new BooleanSetting("AutoSwitch", true);
    public BooleanSetting antiSuicide = new BooleanSetting("AntiSuicide", true);

    /** Place even while there is a crystal worth breaking. */
    public BooleanSetting fastMode = new BooleanSetting("FastMode", true);
    /** Remove a crystal on our side the moment we hit it, instead of waiting for the server. */
    public BooleanSetting clientSide = new BooleanSetting("ClientSide", false);
    /** Break the farthest crystal in range, whatever it does. */
    public BooleanSetting jumpyMode = new BooleanSetting("JumpyMode", false);
    /** Give up on a crystal that has taken more than five hits and is still there. */
    public BooleanSetting antiStuck = new BooleanSetting("AntiStuck", false);

    public BooleanSetting faceplace = new BooleanSetting("Faceplace", true);
    public NumberSetting faceplaceHealth = new NumberSetting("FaceplaceHealth", 0, 36, 8, 0.5);
    public BooleanSetting armorDestroy = new BooleanSetting("ArmorDestroy", true);
    public NumberSetting armorPercent = new NumberSetting("ArmorPercent", 0, 100, 25, 1);

    public BooleanSetting stopWhileMining = new BooleanSetting("StopWhileMining", false);
    /** No faceplacing while holding a sword. */
    public BooleanSetting noSwordFp = new BooleanSetting("NoSwordFP", false);

    public ModeSetting swing = new ModeSetting("Swing", List.of("Mainhand", "Offhand", "Both", "None"));
    public ModeSetting render = new ModeSetting("Render", List.of("Box", "None"));
    public BooleanSetting renderDamage = new BooleanSetting("RenderDamage", true);
    /** Show what it's doing, or why it's idle, under the crosshair. */
    public BooleanSetting debug = new BooleanSetting("Debug", false);

    /** Ignore anyone farther than this from us — keeps the work down, as in the original. */
    private static final double TARGET_RANGE = 11.0;

    /** Hits per crystal, for AntiStuck. Cleared every second. */
    private final Map<Integer, Integer> attacked = new HashMap<>();
    private long attackedClearedAt = 0L;

    private int placeCounter = 0, breakCounter = 0;
    /** After a tick that found a crystal to break with FastMode off, skip the next place too. */
    private boolean placeTimeout = false;

    /** The crystal hit this tick — FastMode places straight into its spot, behind the hit. */
    private EndCrystal brokeThisTick = null;
    private String status = "";

    // ── Strict: aim one tick, act the next ──
    private Object aimKey = null;
    private int aimTick = 0;

    // ── PlaceRules Auto: is this a two-air server? ──
    private boolean learnedOld = false;
    private int oneAirFails = 0;
    private Object learnedFor = null;
    /** One-air placements waiting to see if a crystal shows up: base → tick placed. Main thread. */
    private final Map<BlockPos, Integer> pendingPlace = new HashMap<>();
    /** Bases a crystal just spawned on, from the netty thread: base → time. */
    private final Map<BlockPos, Long> spawned = new java.util.concurrent.ConcurrentHashMap<>();

    private BlockPos renderPos = null;
    private float renderDmg = 0f;
    private long renderAt = 0L;

    public AutoCrystal() {
        super("AutoCrystal(Blatant)", Category.BLATANT, "Wurst+2 Auto Crystal: places and breaks crystals for you. Flags anticheats.", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(strict, placeRules, place, breakIt, breakAttempts, antiWeakness, hitRange, placeRange, wallRange,
                placeDelay, breakDelay, minPlace, minBreak, maxSelf, rotate, raytrace, autoSwitch,
                antiSuicide, fastMode, clientSide, jumpyMode, antiStuck, faceplace,
                faceplaceHealth, armorDestroy, armorPercent, stopWhileMining, noSwordFp, swing, render,
                renderDamage, debug);
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (e instanceof EventPacket pe) { onPacket(pe); return; }
        if (e instanceof EventWorldRender wr) { drawBox(wr); return; }
        if (e instanceof EventRender r) { drawDamage(r.getGuiGraphics()); drawStatus(r.getGuiGraphics()); return; }
        if (!(e instanceof EventTick) || time != Timing.PRE) return;

        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || mc.gameMode == null || p.connection == null) return;

        long now = System.currentTimeMillis();
        if (now - attackedClearedAt > 1000) { attackedClearedAt = now; attacked.clear(); }
        if (now - renderAt > 1000) renderPos = null;

        brokeThisTick = null;
        learnRules(p);
        if (paused(p)) {
            status = findCrystals(p) == -1 && !p.getOffhandItem().is(Items.END_CRYSTAL)
                    ? "no crystals in hotbar or offhand" : "paused (StopWhileMining)";
        } else if (targets(p).isEmpty()) {
            status = "no targets within 11 blocks";
        } else {
            status = "nothing worth it (MinEnemy / MaxSelfDamage / range)";
            // Break first: the server handles packets in order, so a place right behind the hit lands
            // in the spot it just cleared, even before our side has seen the crystal go.
            boolean breaking = breakIt.isEnabled() && breakCounter > (int) breakDelay.getNum() && doBreak(p);
            // Strict: a tick spent on a crystal — hitting it or still lining up the aim — is that
            // tick's one action. Placing too would also turn the aim away from the crystal.
            if (place.isEnabled() && placeCounter > (int) placeDelay.getNum()
                    && !(strict.isEnabled() && breaking)) doPlace(p);
        }
        placeCounter++;
        breakCounter++;
    }

    private boolean oldRules() {
        String r = placeRules.getCurrentMode();
        return r.equals("1.12") || (r.equals("Auto") && learnedOld);
    }

    /**
     * PlaceRules Auto. Every place onto a spot with only one empty block above is a test: if no
     * crystal turns up there within 12 ticks, the server refused it. Three refusals in a row and this
     * server gets the two-air rule. A crystal turning up resets the count. Forgotten when the world
     * changes — the next server gets a fresh look.
     */
    private void learnRules(LocalPlayer p) {
        if (learnedFor != mc.level) {
            learnedFor = mc.level;
            learnedOld = false;
            oneAirFails = 0;
            pendingPlace.clear();
            spawned.clear();
        }
        long now = System.currentTimeMillis();
        spawned.values().removeIf(t -> now - t > 3000);
        var it = pendingPlace.entrySet().iterator();
        while (it.hasNext()) {
            var en = it.next();
            if (spawned.containsKey(en.getKey())) { oneAirFails = 0; it.remove(); continue; }
            if (p.tickCount - en.getValue() < 12) continue;
            it.remove();
            if (++oneAirFails >= 3 && placeRules.getCurrentMode().equals("Auto") && !learnedOld) {
                learnedOld = true;
                pendingPlace.clear();
            }
        }
    }

    /**
     * Strict: has the aim for {@code key} already gone out in a movement packet? The first tick we go
     * for something we only aim; the click follows the next tick, when both the rotation before it
     * and the one after it point at the target — whichever one the anticheat compares against.
     */
    private boolean aimedAndReady(LocalPlayer p, Object key, Vec3 point) {
        aimAt(p, point);
        if (!strict.isEnabled()) return true;
        if (!key.equals(aimKey)) {
            aimKey = key;
            aimTick = p.tickCount;
            return false;
        }
        return p.tickCount > aimTick;
    }

    private boolean paused(LocalPlayer p) {
        if (findCrystals(p) == -1 && !p.getOffhandItem().is(Items.END_CRYSTAL)) return true;
        return stopWhileMining.isEnabled() && mc.options.keyAttack.isDown()
                && p.getMainHandItem().is(ItemTags.PICKAXES);
    }

    // ========================
    //   TARGETS
    // ========================

    private List<Player> targets(LocalPlayer p) {
        return mc.level.players().stream()
                .filter(t -> t != p && t.isAlive() && t.getHealth() > 0 && !t.isSpectator() && !t.isCreative())
                .filter(t -> !p.isAlliedTo(t) && t.distanceTo(p) < TARGET_RANGE)
                .map(t -> (Player) t)
                .toList();
    }

    /** The least a crystal has to do to this target to be worth it. */
    private double minimumFor(LocalPlayer p, Player t, double normal) {
        boolean noFp = noSwordFp.isEnabled() && p.getMainHandItem().is(ItemTags.SWORDS);
        if (noFp) return normal;
        if (faceplace.isEnabled() && t.getHealth() < faceplaceHealth.getNum()) return 2;
        if (armorDestroy.isEnabled() && CrystalUtil.armorLow(t, armorPercent.getNum())) return 2;
        return normal;
    }

    /** Fine for us: under MaxSelfDamage, and (AntiSuicide) leaves us more than half a heart. */
    private boolean safeForUs(LocalPlayer p, Vec3 blast) {
        float self = CrystalUtil.damage(blast, p);
        if (self > maxSelf.getNum()) return false;
        return !antiSuicide.isEnabled() || CrystalUtil.health(p) - self > 0.5f;
    }

    // ========================
    //   BREAK
    // ========================

    private EndCrystal bestCrystal(LocalPlayer p) {
        List<Player> targets = targets(p);
        EndCrystal best = null;
        double bestDmg = 0, bestDist = 0;
        double range = Math.max(hitRange.getNum(), wallRange.getNum());
        for (EndCrystal c : mc.level.getEntitiesOfClass(EndCrystal.class, p.getBoundingBox().inflate(range + 1))) {
            if (!c.isAlive()) continue;
            boolean seen = p.hasLineOfSight(c);
            if (strict.isEnabled()) {
                // Vanilla's reach, eyes to hitbox, and nothing through walls.
                Vec3 eye = p.getEyePosition();
                if (!seen || eye.distanceTo(CrystalUtil.closest(c.getBoundingBox(), eye)) > Math.min(hitRange.getNum(), 3.0)) continue;
            } else {
                if (p.distanceTo(c) > (seen ? hitRange.getNum() : wallRange.getNum())) continue;
                if (!seen && raytrace.isEnabled()) continue;
            }
            if (antiStuck.isEnabled() && attacked.getOrDefault(c.getId(), 0) > 5) continue;

            if (jumpyMode.isEnabled()) {
                double d = p.distanceToSqr(c);
                if (d > bestDist) { bestDist = d; best = c; }
                continue;
            }
            Vec3 blast = c.position();
            for (Player t : targets) {
                float dmg = CrystalUtil.damage(blast, t);
                if (dmg < minimumFor(p, t, minBreak.getNum())) continue;
                if (dmg <= bestDmg) continue;
                if (!safeForUs(p, blast)) continue;
                bestDmg = dmg;
                best = c;
            }
        }
        return best;
    }

    /** True if there was a crystal to go for this tick (hit, or still aiming at it). */
    private boolean doBreak(LocalPlayer p) {
        EndCrystal c = bestCrystal(p);
        if (c == null) return false;

        // Weakness: a bare hand does no damage and the crystal just shrugs it off. Hold something
        // sharp — unless Strength III outweighs it, as in the original.
        if (antiWeakness.isEnabled() && p.hasEffect(MobEffects.WEAKNESS)) {
            MobEffectInstance str = p.getEffect(MobEffects.STRENGTH);
            if (str == null || str.getAmplifier() < 2) {
                int weapon = findWeapon(p);
                if (weapon != -1) select(p, weapon);
            }
        }

        if (strict.isEnabled()) {
            if (!aimedAndReady(p, c.getId(), c.getBoundingBox().getCenter())) { status = "break: aiming"; return true; }
        } else if (rotate.getCurrentMode().equals("Silent")) {
            aimAt(p, c.getBoundingBox().getCenter());
        }

        ((IMultiPlayerGameModeExt) mc.gameMode).truppware$ensureCarriedItem();
        int n = strict.isEnabled() ? 1 : (int) breakAttempts.getNum();
        for (int i = 0; i < n; i++) {
            p.connection.send(ServerboundInteractPacket.createAttackPacket(c, p.isShiftKeyDown()));
        }
        if (strict.isEnabled() && swing.getCurrentMode().equals("None")) p.swing(InteractionHand.MAIN_HAND);
        else doSwing(p);
        PacketOrder.lastAttackTick = p.tickCount;
        attacked.merge(c.getId(), 1, Integer::sum);
        brokeThisTick = c;
        status = "break";
        if (clientSide.isEnabled()) mc.level.removeEntity(c.getId(), Entity.RemovalReason.KILLED);
        breakCounter = 0;
        return true;
    }

    // ========================
    //   PLACE
    // ========================

    private BlockPos bestSpot(LocalPlayer p) {
        if (!fastMode.isEnabled() && bestCrystal(p) != null) {
            placeTimeout = true;
            return null;
        }
        if (placeTimeout) {
            placeTimeout = false;
            return null;
        }

        List<Player> targets = targets(p);
        if (targets.isEmpty()) return null;
        BlockPos best = null;
        double bestDmg = 0;
        List<BlockPos> candidates = new java.util.ArrayList<>(CrystalUtil.spots(p, placeRange.getNum(), oldRules(), false));
        if (fastMode.isEnabled() && brokeThisTick != null) {
            BlockPos under = brokeThisTick.blockPosition().below();
            if (!candidates.contains(under) && p.getEyePosition().distanceTo(Vec3.atCenterOf(under)) <= placeRange.getNum()
                    && CrystalUtil.canPlaceIgnoring(mc.level, under, oldRules(), brokeThisTick)) {
                candidates.add(under);
            }
        }
        for (BlockPos base : candidates) {
            Vec3 top = new Vec3(base.getX() + 0.5, base.getY() + 1.0, base.getZ() + 0.5);
            boolean seen = CrystalUtil.visibleBlock(p, base, top.subtract(0, 0.05, 0));
            if (strict.isEnabled()) {
                Vec3 eye = p.getEyePosition();
                if (!seen || eye.distanceTo(CrystalUtil.closest(new AABB(base), eye)) > Math.min(placeRange.getNum(), 4.5)) continue;
            } else {
                if (!seen && raytrace.isEnabled()) continue;
                if (!seen && p.getEyePosition().distanceTo(top) > wallRange.getNum()) continue;
            }

            Vec3 blast = CrystalUtil.blastAt(base);
            for (Player t : targets) {
                float dmg = CrystalUtil.damage(blast, t);
                if (dmg < minimumFor(p, t, minPlace.getNum())) continue;
                if (dmg <= bestDmg) continue;
                if (!safeForUs(p, blast)) continue;
                bestDmg = dmg;
                best = base;
            }
        }
        if (best != null) {
            renderPos = best;
            renderDmg = (float) bestDmg;
            renderAt = System.currentTimeMillis();
        }
        return best;
    }

    private void doPlace(LocalPlayer p) {
        BlockPos base = bestSpot(p);
        if (base == null) return;
        placeCounter = 0;

        InteractionHand hand;
        if (p.getOffhandItem().is(Items.END_CRYSTAL)) {
            hand = InteractionHand.OFF_HAND;
        } else if (p.getMainHandItem().is(Items.END_CRYSTAL)) {
            hand = InteractionHand.MAIN_HAND;
        } else {
            if (!autoSwitch.isEnabled()) return;
            int slot = findCrystals(p);
            if (slot == -1) return;
            select(p, slot);
            hand = InteractionHand.MAIN_HAND;
        }

        Vec3 top = new Vec3(base.getX() + 0.5, base.getY() + 1.0, base.getZ() + 0.5);
        if (strict.isEnabled()) {
            if (!aimedAndReady(p, base, top)) { status = "place: aiming"; return; }
        } else if (rotate.getCurrentMode().equals("Silent")) {
            aimAt(p, top);
        }
        // A one-air spot is a test of this server's rules — see learnRules.
        if (placeRules.getCurrentMode().equals("Auto") && !learnedOld && !mc.level.isEmptyBlock(base.above(2))) {
            pendingPlace.putIfAbsent(base, p.tickCount);
        }
        mc.gameMode.useItemOn(p, hand, new BlockHitResult(top, Direction.UP, base, false));
        if (strict.isEnabled() && swing.getCurrentMode().equals("None")) p.swing(hand);
        else doSwing(p);
        status = (brokeThisTick != null ? "break + place" : "place") + (learnedOld ? " (1.12 rules)" : "");
    }

    // ========================
    //   HELPERS
    // ========================

    private void aimAt(LocalPlayer p, Vec3 point) {
        Vec3 d = point.subtract(p.getEyePosition());
        float yaw = (float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90f;
        float pitch = (float) -Math.toDegrees(Math.atan2(d.y, Math.sqrt(d.x * d.x + d.z * d.z)));
        // Step from the current sent yaw by the wrapped difference — never a whole-turn jump.
        float base = RotationUtil.sendYaw(p.getYRot());
        RotationUtil.set(base + net.minecraft.util.Mth.wrapDegrees(yaw - base), pitch);
    }

    private void doSwing(LocalPlayer p) {
        switch (swing.getCurrentMode()) {
            case "Mainhand" -> p.swing(InteractionHand.MAIN_HAND);
            case "Offhand" -> p.swing(InteractionHand.OFF_HAND);
            case "Both" -> { p.swing(InteractionHand.MAIN_HAND); p.swing(InteractionHand.OFF_HAND); }
            default -> { }
        }
    }

    private void select(LocalPlayer p, int slot) {
        if (p.getInventory().getSelectedSlot() == slot) return;
        p.getInventory().setSelectedSlot(slot);
        ((IMultiPlayerGameModeExt) mc.gameMode).truppware$ensureCarriedItem();
    }

    private int findCrystals(LocalPlayer p) {
        for (int i = 0; i < 9; i++) if (p.getInventory().getItem(i).is(Items.END_CRYSTAL)) return i;
        return -1;
    }

    private int findWeapon(LocalPlayer p) {
        for (int i = 0; i < 9; i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (s.is(ItemTags.SWORDS) || s.is(ItemTags.AXES) || s.is(ItemTags.PICKAXES)
                    || s.is(ItemTags.SHOVELS) || s.is(ItemTags.HOES)) return i;
        }
        return -1;
    }

    /**
     * Netty thread. An explosion sound from the blocks category means crystals near it are gone —
     * drop them now rather than wait for the removal packet, so the next place isn't blocked by a
     * crystal that no longer exists.
     */
    private void onPacket(EventPacket pe) {
        if (pe.getPacketDih() != PacketDih.INCOMING) return;
        Packet<?> packet = pe.getPacket();
        if (packet instanceof ClientboundAddEntityPacket add && add.getType() == EntityType.END_CRYSTAL) {
            spawned.put(BlockPos.containing(add.getX(), add.getY() - 0.5, add.getZ()), System.currentTimeMillis());
            return;
        }
        if (!(packet instanceof ClientboundSoundPacket s)) return;
        if (s.getSource() != SoundSource.BLOCKS) return;
        if (!s.getSound().is(SoundEvents.GENERIC_EXPLODE.unwrapKey().orElseThrow())) return;
        Vec3 at = new Vec3(s.getX(), s.getY(), s.getZ());
        mc.execute(() -> {
            if (mc.level == null) return;
            for (EndCrystal c : mc.level.getEntitiesOfClass(EndCrystal.class, new AABB(at, at).inflate(6))) {
                if (c.position().distanceTo(at) <= 6.0) mc.level.removeEntity(c.getId(), Entity.RemovalReason.KILLED);
            }
        });
    }

    // ========================
    //   RENDER
    // ========================

    private void drawBox(EventWorldRender e) {
        if (renderPos == null || render.getCurrentMode().equals("None")) return;
        Render3DUtil.drawBox(e, new AABB(renderPos), Theme.ACCENT, 2f);
    }

    private void drawStatus(GuiGraphics g) {
        if (!debug.isEnabled() || status.isEmpty() || !Fonts.MAIN.isReady()) return;
        String text = "AutoCrystal: " + status;
        float s = 0.2f, w = Fonts.MAIN.getWidth(text, s);
        Fonts.MAIN.drawStringWithShadow(g, text, g.guiWidth() / 2f - w / 2f, g.guiHeight() / 2f + 12, Theme.TEXT, s);
    }

    private void drawDamage(GuiGraphics g) {
        if (renderPos == null || !renderDamage.isEnabled() || !Fonts.MAIN.isReady()) return;
        Vector3f s = Projection.worldToScreen(renderPos.getX() + 0.5, renderPos.getY() + 0.5, renderPos.getZ() + 0.5,
                g.guiWidth(), g.guiHeight());
        if (s == null) return;
        String text = renderDmg == Math.floor(renderDmg) ? String.valueOf((int) renderDmg) : String.format("%.1f", renderDmg);
        float scale = 0.5f;
        float w = Fonts.MAIN.getWidth(text, scale), h = Fonts.MAIN.getHeight(scale);
        Fonts.MAIN.drawStringWithShadow(g, text, s.x - w / 2f, s.y - h / 2f, Theme.TEXT, scale);
    }

    @Override
    public void OnDisable() {
        renderPos = null;
        attacked.clear();
        placeTimeout = false;
        placeCounter = 0;
        breakCounter = 0;
    }
}
