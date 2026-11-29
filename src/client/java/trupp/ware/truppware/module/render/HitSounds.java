package trupp.ware.truppware.module.render;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.protocol.game.ClientboundDamageEventPacket;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.entity.LivingEntity;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventAttack;
import trupp.ware.event.events.EventPacket;
import trupp.ware.event.events.PacketDih;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;

import java.util.List;
import java.util.Random;

/**
 * HitSounds — plays a sound when you hit something.
 *
 * <p><b>Confirmed</b> (default) waits for the server to report the damage: the damage packet names
 * who caused it, so it fires only for hits that actually landed and were yours — including arrows.
 * It is a round trip late. <b>Attack</b> fires the instant you swing, so it is immediate but cannot
 * know whether the hit counted.</p>
 *
 * <p>Crits can play higher. Whether a hit will crit is decided by your state at the moment you swing,
 * so that is recorded on the swing and matched against the damage report when it comes back.</p>
 */
public class HitSounds extends Module {

    private final Minecraft mc = Minecraft.getInstance();
    private final Random random = new Random();

    public ModeSetting sound = new ModeSetting("Sound", List.of(
            "Ding", "XP", "Bell", "Pling", "Chime", "Bass", "Click", "Crit", "Amethyst", "Glass", "Anvil"));
    public ModeSetting trigger = new ModeSetting("Trigger", List.of("Confirmed", "Attack"));
    public NumberSetting volume = new NumberSetting("Volume", 0.1, 2.0, 1.0, 0.05);
    public NumberSetting pitch = new NumberSetting("Pitch", 0.5, 2.0, 1.0, 0.05);
    /** A little random pitch per hit so a combo doesn't sound like a metronome. */
    public NumberSetting pitchJitter = new NumberSetting("PitchJitter", 0, 0.5, 0.06, 0.01);
    /** Crits play noticeably higher. */
    public BooleanSetting critPitch = new BooleanSetting("CritPitch", true);

    /** Crit prediction from the last swing, matched against the target's damage report. */
    private int critTargetId = -1;
    private boolean critPredicted = false;
    private long critAt = 0L;

    /** A sweep or multi-hit damages several things in one go — one sound, not a chord of them. */
    private long lastPlayAt = 0L;
    private static final long MIN_GAP_MS = 45L;

    public HitSounds() {
        super("HitSounds", Category.RENDER, "Plays a sound when you hit something", -1);
        addSettings(sound, trigger, volume, pitch, pitchJitter, critPitch);
    }

    @Override
    public void onEvent(Event e, Timing time) {

        // The swing. Main thread — EventAttack fires from the attack call itself.
        if (e instanceof EventAttack attack) {
            LocalPlayer p = mc.player;
            if (p == null || !(attack.getEntity() instanceof LivingEntity target) || target == p) return;

            boolean crit = predictCrit(p);
            critTargetId = target.getId();
            critPredicted = crit;
            critAt = System.currentTimeMillis();

            if (trigger.getCurrentMode().equals("Attack")) play(crit);
            return;
        }

        // The confirmation. This arrives on the NETWORK thread, and the sound engine is not
        // thread-safe, so everything after the id check is handed to the main thread.
        if (e instanceof EventPacket pe && pe.getPacketDih() == PacketDih.INCOMING
                && pe.getPacket() instanceof ClientboundDamageEventPacket dmg) {
            if (!trigger.getCurrentMode().equals("Confirmed")) return;
            LocalPlayer p = mc.player;
            if (p == null) return;
            int self = p.getId();
            if (dmg.sourceCauseId() != self || dmg.entityId() == self) return;   // not our hit
            int victim = dmg.entityId();
            mc.execute(() -> {
                boolean crit = victim == critTargetId && critPredicted
                        && System.currentTimeMillis() - critAt < 1000L;
                play(crit);
            });
        }
    }

    /** The vanilla crit conditions, as they stand at the moment of the swing. */
    private static boolean predictCrit(LocalPlayer p) {
        return p.fallDistance > 0 && !p.onGround() && !p.onClimbable() && !p.isInWater()
                && !p.isPassenger() && !p.isSprinting() && p.getAttackStrengthScale(0.5f) > 0.9f;
    }

    private void play(boolean crit) {
        if (mc.player == null) return;
        long now = System.currentTimeMillis();
        if (now - lastPlayAt < MIN_GAP_MS) return;
        lastPlayAt = now;

        float pt = (float) pitch.getNum();
        if (crit && critPitch.isEnabled()) pt *= 1.35f;
        double j = pitchJitter.getNum();
        if (j > 0) pt += (float) ((random.nextDouble() * 2.0 - 1.0) * j);
        pt = Math.max(0.5f, Math.min(2.0f, pt));

        // forUI: not positioned in the world, so it is always heard at full volume, wherever the
        // target is.
        mc.getSoundManager().play(SimpleSoundInstance.forUI(resolve(), pt, (float) volume.getNum()));
    }

    /** The note-block and button sounds are registry holders, so those are unwrapped to the event. */
    private SoundEvent resolve() {
        return switch (sound.getCurrentMode()) {
            case "XP" -> SoundEvents.EXPERIENCE_ORB_PICKUP;
            case "Bell" -> SoundEvents.NOTE_BLOCK_BELL.value();
            case "Pling" -> SoundEvents.NOTE_BLOCK_PLING.value();
            case "Chime" -> SoundEvents.NOTE_BLOCK_CHIME.value();
            case "Bass" -> SoundEvents.NOTE_BLOCK_BASS.value();
            case "Click" -> SoundEvents.UI_BUTTON_CLICK.value();
            case "Crit" -> SoundEvents.PLAYER_ATTACK_CRIT;
            case "Amethyst" -> SoundEvents.AMETHYST_BLOCK_CHIME;
            case "Glass" -> SoundEvents.GLASS_BREAK;
            case "Anvil" -> SoundEvents.ANVIL_LAND;
            default -> SoundEvents.ARROW_HIT_PLAYER;   // "Ding" — the bow-hit ding
        };
    }
}
