package trupp.ware.truppware.module.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.HumanoidArm;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventAttackStrength;
import trupp.ware.event.events.EventItemRender;
import trupp.ware.event.events.EventSwingSpeed;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.truppware.module.COMBAT.Aura;

import java.util.List;

/**
 * First-person item animations: how the sword sits while blocking ({@code BlockAnim}) and how it
 * moves when you swing it ({@code HitAnim}).
 *
 * <p>The two never stack. Vanilla routes a block through its use-animation branch, which does not
 * swing at all — so every block mode supplies its own swing — while an ordinary hit goes through
 * {@code swingArm}, which only runs when you are not using an item. HitAnim replaces that one call.</p>
 *
 * <p>Every pose is a function of swing progress p (0..1) built from two curves vanilla itself uses:
 * f = sin(p²π), which peaks late, and g = sin(√p π), which peaks early. Mixing them is what gives a
 * swing its snap-then-settle feel instead of a uniform wobble.</p>
 */
public class Animation extends Module {

    public static Animation instance;

    private static final float PI = (float) Math.PI;

    /**
     * Fake the sword block at all. Off = never block-animate, so every hit plays HitAnim instead.
     * Separate from BlockAnim so switching it off and back on keeps whichever style you had picked.
     */
    public BooleanSetting blockHit = new BooleanSetting("BlockHit", true);

    /**
     * 1.8 hit: no dip after a swing. Since 1.9 the held item sinks and rises back with the attack
     * cooldown after every hit; 1.8 had no cooldown, so it stayed put. This only changes what the
     * hand renderer reads — the real cooldown (and everything that checks it) is untouched. Switching
     * items still lowers and raises the hand, as it did in 1.8.
     */
    public BooleanSetting oldHit = new BooleanSetting("1.8Hit", false);

    /** Appended, never reordered — saved configs store the index, so old entries must not move. */
    public ModeSetting blockMode = new ModeSetting("BlockAnim", List.of(
            "1.7",        // classic 1.7 slide down
            "Smooth",     // slower raise into block
            "Snap",       // instant snap with slight overshoot feel
            "Low",        // block held low like a guard
            "Off",        // no block animation
            "Exhibition", // raised guard that dips forward into each hit
            "Spin",       // the guarded sword twirls on every swing
            "Push",       // shoves the guard straight at the target
            "Slide",      // guard sweeps across the screen
            "Tap",        // short, light downward tap
            "Swank",      // wide sweeping arc
            "Jello"       // springy wobble that settles
    ));

    /** The swing when you hit something and are NOT blocking. */
    public ModeSetting swingAnim = new ModeSetting("HitAnim", List.of(
            "Vanilla",  // untouched
            "Slash",    // wider diagonal slash
            "Chop",     // big overhead chop
            "Stab",     // straight thrust forward
            "Uppercut", // swings up instead of down
            "Spin",     // vanilla swing with a full twirl
            "Smooth",   // eased, softer vanilla
            "Punch",    // short sharp jab
            "Whirl"     // cartwheels the blade
    ));
    /** Scales every HitAnim — below 1 is subtler, above 1 is more dramatic. */
    public NumberSetting hitIntensity = new NumberSetting("HitIntensity", 0.2, 2.0, 1.0, 0.05);

    public NumberSetting swingSpeed = new NumberSetting("SwingSpeed", 1, 20, 6, 1);
    public NumberSetting scaleMain     = new NumberSetting("Scale",         0.1, 3.0,    1.0, 0.05);
    public NumberSetting translateX    = new NumberSetting("TranslateX",    -2.0, 2.0,   0.0, 0.01);
    public NumberSetting translateY    = new NumberSetting("TranslateY",    -2.0, 2.0,   0.0, 0.01);
    public NumberSetting translateZ    = new NumberSetting("TranslateZ",    -2.0, 2.0,   0.0, 0.01);
    public NumberSetting rotateX       = new NumberSetting("RotateX",       -180.0, 180.0, 0.0, 1.0);
    public NumberSetting rotateY       = new NumberSetting("RotateY",       -180.0, 180.0, 0.0, 1.0);
    public NumberSetting rotateZ       = new NumberSetting("RotateZ",       -180.0, 180.0, 0.0, 1.0);
    public NumberSetting swingDuration = new NumberSetting("SwingDuration", 1, 20,        6,   1);
    public NumberSetting oneSevenY     = new NumberSetting("1.7Y",          0.05, 0.3,   0.1, 0.01);
    public NumberSetting swingScale    = new NumberSetting("SwingScale",    0.1, 1.0,    0.9, 0.05);

    public Animation() {
        super("Animations", Category.RENDER, "Custom item animations", -1);
        instance = this;
        addSettings(blockHit, oldHit, blockMode, swingAnim, hitIntensity, scaleMain, translateX, translateY, translateZ,
                rotateX, rotateY, rotateZ, swingDuration,
                oneSevenY, swingScale, swingSpeed);
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (e instanceof EventSwingSpeed swingEvent) {
            swingEvent.setDuration((int) swingSpeed.getNum());
            swingEvent.canceled = true;
            return;
        }
        if (e instanceof EventAttackStrength strengthEvent) {
                //strengthEvent.setStrength(1.0f);
               // strengthEvent.canceled = true;
        }
        if (!(e instanceof EventItemRender event)) return;
        if (event.getHand() != InteractionHand.MAIN_HAND) return;

        if(Minecraft.getInstance().player == null) return;
        boolean clicking2 = Minecraft.getInstance().mouseHandler.isLeftPressed() && Minecraft.getInstance().mouseHandler.isRightPressed() || Aura.targetInRange;
        boolean isSword  = event.getItem().is(net.minecraft.tags.ItemTags.SWORDS);

        // Apply block animation mode. While this is faking a block, the swing goes down the block
        // branch and HitAnim never plays — and with Aura on a target that is every swing — so
        // BlockHit off is what lets the hit animations through.
        if (isSword && clicking2 && blockHit.isEnabled() && !blockMode.getCurrentMode().equals("Off")) {
            event.fakeSwordBlock(true);
        }

        // Apply transforms
        if (translateX.getNum() != 0 || translateY.getNum() != 0 || translateZ.getNum() != 0) {
            event.translate(
                    (float) translateX.getNum(),
                    (float) translateY.getNum(),
                    (float) translateZ.getNum()
            );
        }
        if (rotateX.getNum() != 0 || rotateY.getNum() != 0 || rotateZ.getNum() != 0) {
            event.rotate(
                    (float) rotateX.getNum(),
                    (float) rotateY.getNum(),
                    (float) rotateZ.getNum()
            );
        }
        if (scaleMain.getNum() != 1.0) {
            event.scale((float) scaleMain.getNum());
        }
    }

    // ── Block animations ─────────────────────────────────────────────────────

    // Called by AnimationMixin after applyItemArmTransform in the block branch
    public void applyBlockAnimation(PoseStack matrices, HumanoidArm arm, float equipProgress, float swingProgress) {
        int side = arm == HumanoidArm.RIGHT ? 1 : -1;
        float p = swingProgress;
        float k = (float) swingScale.getNum();
        float f = Mth.sin(p * p * PI);           // late peak
        float g = Mth.sin(Mth.sqrt(p) * PI);     // early peak

        switch (blockMode.getCurrentMode()) {
            case "1.7" -> applyOneSeven(matrices, arm, swingProgress);
            case "Smooth" -> applySmooth(matrices, arm, equipProgress, swingProgress);
            case "Snap" -> applySnap(matrices, arm, equipProgress, swingProgress);
            case "Low" -> applyLow(matrices, arm, equipProgress, swingProgress);
            case "Exhibition" -> {
                // Guard held high, dipping forward into each hit and recovering.
                matrices.translate(side * -0.05f, 0.06f - g * 0.08f * k, 0f);
                matrices.mulPose(Axis.XP.rotationDegrees(-g * 35f * k));
                matrices.mulPose(Axis.ZP.rotationDegrees(side * g * 8f * k));
            }
            case "Spin" -> {
                // A full twirl per swing, around the hand.
                matrices.translate(side * -0.05f, 0.05f, 0f);
                matrices.mulPose(Axis.YP.rotationDegrees(side * p * 360f));
            }
            case "Push" -> {
                matrices.translate(0f, 0.02f, -g * 0.35f * k);
                matrices.mulPose(Axis.XP.rotationDegrees(-g * 12f * k));
            }
            case "Slide" -> {
                matrices.translate(side * -g * 0.3f * k, -g * 0.05f * k, 0f);
                matrices.mulPose(Axis.ZP.rotationDegrees(side * -g * 18f * k));
            }
            case "Tap" -> {
                float t = Mth.sin(p * PI);
                matrices.translate(0f, -t * 0.12f * k, 0f);
                matrices.mulPose(Axis.XP.rotationDegrees(-t * 22f * k));
            }
            case "Swank" -> {
                matrices.mulPose(Axis.YP.rotationDegrees(side * f * -55f * k));
                matrices.mulPose(Axis.ZP.rotationDegrees(side * g * -28f * k));
                matrices.mulPose(Axis.XP.rotationDegrees(g * -38f * k));
            }
            case "Jello" -> {
                // Several frequencies at once, damped by (1 - p) so the wobble dies out instead of
                // ending mid-shake when the swing does.
                float d = (1f - p) * k;
                matrices.mulPose(Axis.XP.rotationDegrees(Mth.sin(p * 2f * PI) * 16f * d));
                matrices.mulPose(Axis.YP.rotationDegrees(side * Mth.sin(p * 3f * PI) * 14f * d));
                matrices.mulPose(Axis.ZP.rotationDegrees(Mth.sin(p * 4f * PI) * 10f * d));
            }
            default -> { }
        }
    }

    // ── 1.7 — classic slide down with swing offset ───────────────────────────
    public void applyOneSeven(PoseStack matrices, HumanoidArm arm, float swingProgress) {
        float ty = (float) oneSevenY.getNum();
        float ss = (float) swingScale.getNum();

        matrices.translate(
                (arm == HumanoidArm.RIGHT ? -0.1f : 0.1f) + (float) translateX.getNum(),
                ty + (float) translateY.getNum(),
                (float) translateZ.getNum()
        );
        applySwingOffset(matrices, arm, swingProgress * ss);
    }

    // ── Smooth — item eases up into guard position, gentle arc ───────────────
    private void applySmooth(PoseStack matrices, HumanoidArm arm, float equipProgress, float swingProgress) {
        int side = arm == HumanoidArm.RIGHT ? 1 : -1;
        float ease = Mth.clamp(equipProgress, 0f, 1f);

        matrices.translate(
                side * -0.05f,
                0.05f + ease * 0.05f,
                0.0f
        );
        matrices.mulPose(Axis.ZP.rotationDegrees(side * ease * -5f));
        applySwingOffset(matrices, arm, swingProgress * (float) swingScale.getNum());
    }

    // ── Snap — fast raise with slight tilt, feels snappy and reactive ────────
    private void applySnap(PoseStack matrices, HumanoidArm arm, float equipProgress, float swingProgress) {
        int side = arm == HumanoidArm.RIGHT ? 1 : -1;
        float snap = Mth.clamp(equipProgress * 1.4f, 0f, 1f);

        matrices.translate(
                side * -0.08f,
                0.12f * snap,
                -0.05f * snap
        );
        matrices.mulPose(Axis.XP.rotationDegrees(-8f * snap));
        matrices.mulPose(Axis.ZP.rotationDegrees(side * -4f * snap));
        applySwingOffset(matrices, arm, swingProgress * (float) swingScale.getNum());
    }

    // ── Low — item held low like a guard stance, closer to the hip ──────────
    private void applyLow(PoseStack matrices, HumanoidArm arm, float equipProgress, float swingProgress) {
        int side = arm == HumanoidArm.RIGHT ? 1 : -1;

        matrices.translate(
                side * -0.05f,
                -0.05f,
                0.05f
        );
        matrices.mulPose(Axis.XP.rotationDegrees(12f));
        matrices.mulPose(Axis.ZP.rotationDegrees(side * -6f));
        applySwingOffset(matrices, arm, swingProgress * (float) swingScale.getNum());
    }

    /** Vanilla's swing rotation (applyItemArmAttackTransform), reused by the block modes. */
    public static void applySwingOffset(PoseStack matrices, HumanoidArm arm, float swingProgress) {
        int armSide = arm == HumanoidArm.RIGHT ? 1 : -1;
        float f = Mth.sin(swingProgress * swingProgress * (float) Math.PI);
        matrices.mulPose(Axis.YP.rotationDegrees(armSide * (45.0f + f * -20.0f)));
        float g = Mth.sin(Mth.sqrt(swingProgress) * (float) Math.PI);
        matrices.mulPose(Axis.ZP.rotationDegrees(armSide * g * -20.0f));
        matrices.mulPose(Axis.XP.rotationDegrees(g * -80.0f));
        matrices.mulPose(Axis.YP.rotationDegrees(armSide * -45.0f));
    }

    // ── Hit animations ───────────────────────────────────────────────────────

    /**
     * Replace vanilla's swingArm (the hit swing). Returns false to let vanilla's run — that is
     * "Vanilla", and nothing else.
     *
     * <p>Side comes from the arm rather than swingArm's own int, so the direction is right however
     * that parameter happens to be encoded.</p>
     */
    public boolean applySwing(PoseStack m, HumanoidArm arm, float p) {
        String mode = swingAnim.getCurrentMode();
        if (mode.equals("Vanilla")) return false;

        int side = arm == HumanoidArm.RIGHT ? 1 : -1;
        float k = (float) hitIntensity.getNum();
        float f = Mth.sin(p * p * PI);
        float g = Mth.sin(Mth.sqrt(p) * PI);

        switch (mode) {
            case "Slash" -> {
                vanillaBob(m, side, p, 1f);
                m.mulPose(Axis.YP.rotationDegrees(side * (45f + f * -35f * k)));
                m.mulPose(Axis.ZP.rotationDegrees(side * g * -45f * k));
                m.mulPose(Axis.XP.rotationDegrees(g * -60f * k));
                m.mulPose(Axis.YP.rotationDegrees(side * -45f));
            }
            case "Chop" -> {
                m.translate(0f, g * 0.04f * k, -g * 0.12f * k);
                m.mulPose(Axis.YP.rotationDegrees(side * 45f));
                m.mulPose(Axis.XP.rotationDegrees(g * -120f * k));
                m.mulPose(Axis.YP.rotationDegrees(side * -45f));
            }
            case "Stab" -> {
                m.translate(side * -0.06f * g * k, -0.02f * g * k, -g * 0.5f * k);
                m.mulPose(Axis.XP.rotationDegrees(-g * 14f * k));
            }
            case "Uppercut" -> {
                m.translate(0f, g * 0.14f * k, -g * 0.08f * k);
                m.mulPose(Axis.YP.rotationDegrees(side * 45f));
                m.mulPose(Axis.XP.rotationDegrees(g * 55f * k));
                m.mulPose(Axis.ZP.rotationDegrees(side * g * 18f * k));
                m.mulPose(Axis.YP.rotationDegrees(side * -45f));
            }
            case "Spin" -> {
                vanillaBob(m, side, p, 1f);
                applySwingOffset(m, arm, p);
                m.mulPose(Axis.YP.rotationDegrees(side * p * 360f));
            }
            case "Smooth" -> {
                // Smoothstep the progress first, then run vanilla's curves on it at reduced
                // amplitude — the same motion, minus the hard snap at the start.
                float s = p * p * (3f - 2f * p);
                float sf = Mth.sin(s * s * PI);
                float sg = Mth.sin(Mth.sqrt(s) * PI);
                float a = 0.65f * k;
                vanillaBob(m, side, s, a);
                m.mulPose(Axis.YP.rotationDegrees(side * (45f + sf * -20f * a)));
                m.mulPose(Axis.ZP.rotationDegrees(side * sg * -20f * a));
                m.mulPose(Axis.XP.rotationDegrees(sg * -80f * a));
                m.mulPose(Axis.YP.rotationDegrees(side * -45f));
            }
            case "Punch" -> {
                m.translate(side * -0.12f * g * k, -0.04f * g * k, -g * 0.32f * k);
                m.mulPose(Axis.XP.rotationDegrees(-g * 22f * k));
            }
            case "Whirl" -> {
                m.mulPose(Axis.YP.rotationDegrees(side * 45f));
                m.mulPose(Axis.ZP.rotationDegrees(side * p * 360f));
                m.mulPose(Axis.YP.rotationDegrees(side * -45f));
            }
            default -> { return false; }
        }
        return true;
    }

    /** Vanilla's swing bob — the small translate swingArm applies before rotating. */
    private static void vanillaBob(PoseStack m, int side, float p, float scale) {
        float x = -0.4f * Mth.sin(Mth.sqrt(p) * PI);
        float y = 0.2f * Mth.sin(Mth.sqrt(p) * PI * 2f);
        float z = -0.2f * Mth.sin(p * PI);
        m.translate(side * x * scale, y * scale, z * scale);
    }
}
