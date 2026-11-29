package trupp.ware.truppware.module.render;

import net.minecraft.client.Minecraft;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ItemParticleOption;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;

import java.util.List;
import java.util.Random;

/**
 * Poop — a steady brown stream out of the back of every player.
 *
 * <p>Client-side particles only: nobody else sees it, and nothing is sent to the server. Each tick,
 * every player in range gets a few bits spawned just behind their hips, pushed gently backwards so
 * they arc out and drop. Chunks are mud and cocoa-bean shards — they fall with gravity and bounce
 * on the ground; Dust is the slow, tumbling falling-dust kind, which trails behind as a smear.</p>
 */
public class Poop extends Module {

    private final Minecraft mc = Minecraft.getInstance();
    private final Random random = new Random();

    /** Mixed: chunks with a dusty trail. Chunks: just the solid bits. Dust: just the trail. */
    public ModeSetting style = new ModeSetting("Style", List.of("Mixed", "Chunks", "Dust"));
    /** Bits per player per tick. */
    public NumberSetting amount = new NumberSetting("Amount", 1, 10, 3, 1);
    /** Out to this many blocks. Vanilla doesn't draw particles past 32 anyway. */
    public NumberSetting range = new NumberSetting("Range", 4, 32, 24, 1);
    public BooleanSetting self = new BooleanSetting("Self", true);
    /** The odd squelch. */
    public BooleanSetting sounds = new BooleanSetting("Sounds", false);

    private final ParticleOptions mud = new BlockParticleOption(ParticleTypes.BLOCK, Blocks.MUD.defaultBlockState());
    private final ParticleOptions cocoa = new ItemParticleOption(ParticleTypes.ITEM, new ItemStack(Items.COCOA_BEANS));
    private final ParticleOptions dust = new BlockParticleOption(ParticleTypes.FALLING_DUST, Blocks.BROWN_CONCRETE_POWDER.defaultBlockState());

    public Poop() {
        super("Poop", Category.RENDER, "A brown stream out of every player's behind", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(style, amount, range, self, sounds);
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventTick) || time != Timing.POST) return;
        if (mc.player == null || mc.level == null || mc.isPaused()) return;

        double maxSq = range.getNum() * range.getNum();
        for (Player p : mc.level.players()) {
            if (p == mc.player && !self.isEnabled()) continue;
            if (p.isSpectator() || p.isInvisible() || !p.isAlive()) continue;
            if (p.distanceToSqr(mc.player) > maxSq) continue;
            stream(p);
        }
    }

    private void stream(Player p) {
        // Swimming / gliding / sleeping: lying flat, there's no "behind and below" to come out of.
        Pose pose = p.getPose();
        if (pose == Pose.SWIMMING || pose == Pose.FALL_FLYING || pose == Pose.SLEEPING || p.isPassenger()) return;

        // Behind the hips, by the way the BODY faces (the head turns on its own).
        double yaw = Math.toRadians(p.yBodyRot);
        double fx = -Math.sin(yaw), fz = Math.cos(yaw);
        double hip = p.isCrouching() ? 0.55 : 0.78;
        double bx = p.getX() - fx * 0.24;
        double by = p.getY() + hip;
        double bz = p.getZ() - fz * 0.24;

        String st = style.getCurrentMode();
        int n = (int) amount.getNum() * 9;
        for (int i = 0; i < n; i++) {
            double x = bx + (random.nextDouble() - 0.5) * 0.08;
            double y = by + (random.nextDouble() - 0.5) * 0.06;
            double z = bz + (random.nextDouble() - 0.5) * 0.08;
            // Out the back, a little sideways wobble, stardwting to drop.
            double push = 0.05 + random.nextDouble() * 0.06;
            double vx = -fx * push + (random.nextDouble() - 0.5) * 0.02;
            double vz = -fz * push + (random.nextDouble() - 0.5) * 0.02;
            double vy = -0.02 - random.nextDouble() * 0.04;

            ParticleOptions bit = switch (st) {
                case "Dust" -> dust;
                case "Chunks" -> random.nextBoolean() ? mud : cocoa;
                default -> random.nextFloat() < 0.3f ? dust : (random.nextBoolean() ? mud : cocoa);
            };
            mc.level.addParticle(bit, x, y, z, vx, vy, vz);
        }

        if (sounds.isEnabled() && random.nextFloat() < 0.04f) {
            mc.level.playLocalSound(bx, by, bz, SoundEvents.SLIME_SQUISH_SMALL, SoundSource.PLAYERS,
                    0.35f, 0.6f + random.nextFloat() * 0.3f, false);
        }
    }
}
