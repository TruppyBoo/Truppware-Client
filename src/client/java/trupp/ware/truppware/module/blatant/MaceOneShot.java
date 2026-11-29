package trupp.ware.truppware.module.blatant;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.entity.Entity;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MaceItem;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventAttack;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.BooleanSetting;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.MoveBudget;

import it.unimi.dsi.fastutil.objects.Object2IntMap;

import java.util.List;

/**
 * MaceOneShot (Blatant) — every mace hit lands as if you dropped onto them from high up.
 *
 * <p>A mace's smash bonus comes from the fall distance the server has for you, and the server only
 * knows what your packets say. Right before the attack packet this says you went straight up and came
 * straight back down, both in the air. Going up costs no fall distance; coming back down earns all of
 * it. The smash itself then wipes the fall distance, so you take no fall damage for it.</p>
 *
 * <p><b>Hearts</b> is how deadly: the extra damage you want on top of the mace's own, before their
 * armour. The height it fakes is worked out from that, using the server's smash curve — 4 per block
 * for the first 3, 2 per block for the next 5, then 1 per block — plus Density's half a point per
 * level per block if your mace has it. If the server can't be talked into that height, or there is a
 * ceiling in the way, it hits as hard as it can get.</p>
 *
 * <p>How high the server lets one packet go: every move packet is measured from where you were when
 * its tick started. <b>Vanilla</b> allows 100 squared-blocks times the number of move packets it has
 * had from you that tick (reset to one after five), so some empty "still here" packets go first to
 * raise the allowance — at most about 22 blocks. The packet back down returns to where you started,
 * distance zero, so it always passes. <b>Paper</b>/Spigot allow (10 × packets)², so each extra packet
 * buys ten more blocks.</p>
 *
 * <p>Blatant: any anticheat that checks movement sees you teleport into the sky and back.</p>
 *
 * <p>The one danger: if the hit does not land, nothing wipes that fall distance and the next time
 * you touch the ground you take the whole fall. So it only fires when the hit should land — they are
 * out of their hurt cooldown, not shielding, and you are not gliding (a glide never smashes).</p>
 */
public class MaceOneShot extends Module {

    public static MaceOneShot instance;

    private final Minecraft mc = Minecraft.getInstance();

    public ModeSetting server = new ModeSetting("Server", List.of("Vanilla", "Paper"));
    /**
     * How deadly: extra hearts of smash damage, before armour. Without Density, Vanilla tops out near
     * 18 (about 22 blocks); Paper goes much higher. Density multiplies what each block is worth.
     */
    public NumberSetting hearts = new NumberSetting("Hearts", 1, 100, 17, 0.5);
    /** Only when their hurt cooldown is over — a hit inside it that isn't bigger than the last one doesn't land. */
    public BooleanSetting waitHurtTime = new BooleanSetting("WaitHurtTime", true);

    /** Below this the smash doesn't trigger at all (the server wants more than 1.5). */
    private static final double MIN_HEIGHT = 2.0;

    public MaceOneShot() {
        super("MaceOneShot(Blatant)", Category.BLATANT, "Mace hits as if you fell from high up, using packets. Flags anticheats.", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(server, hearts, waitHurtTime);
        instance = this;
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventAttack attack)) return;
        LocalPlayer p = mc.player;
        if (p == null || p.connection == null) return;

        Plan plan = plan(p, attack.getEntity());
        if (plan == null) return;

        double x = p.getX(), y = p.getY(), z = p.getZ();
        boolean hc = p.horizontalCollision;
        for (int k = 0; k < plan.padding; k++) {
            p.connection.send(new ServerboundMovePlayerPacket.StatusOnly(false, hc));
        }
        p.connection.send(new ServerboundMovePlayerPacket.Pos(x, y + plan.height, z, false, hc));
        p.connection.send(new ServerboundMovePlayerPacket.Pos(x, y, z, false, hc));
    }

    /** Whether this attack is about to get the drop — so Crits(Blatant) can stay out of its way. */
    public static boolean willSpoof(LocalPlayer p, Entity target) {
        MaceOneShot m = instance;
        return m != null && m.toggled && m.plan(p, target) != null;
    }

    /** How high, and how many empty packets go first to make that height allowed. */
    private record Plan(double height, int padding) {}

    private Plan plan(LocalPlayer p, Entity target) {
        if (!(p.getMainHandItem().getItem() instanceof MaceItem)) return null;
        if (!(target instanceof LivingEntity living) || !living.isAlive()) return null;
        // Every case where the hit might not land — and leave you holding the whole fall.
        if (living.isBlocking()) return null;
        if (waitHurtTime.isEnabled() && living.hurtTime > 0) return null;
        // Gliding never smashes; water stops fall distance building; riding moves the vehicle instead.
        if (p.isFallFlying() || p.isInWater() || p.isPassenger() || p.onClimbable()) return null;

        // Packets the server will count this tick, the climb included — see MoveBudget.
        double want = Math.max(MIN_HEIGHT, heightFor(hearts.getNum() * 2.0, densityLevel(p.getMainHandItem())));
        MoveBudget.Plan budget = MoveBudget.plan(want, server.getCurrentMode().equals("Paper"));
        int n = budget.packets();
        double h = Math.min(want, budget.reach());

        // The climb is swept like real movement, so the whole column must be open. Anything in the way
        // stops it short — "moved wrongly", set back, no smash. Drop the height until it fits.
        while (h >= MIN_HEIGHT && !p.level().noCollision(p, p.getBoundingBox().expandTowards(0, h, 0))) {
            h -= 1.0;
        }
        if (h < MIN_HEIGHT) return null;
        return new Plan(h, n - 1);
    }

    /**
     * The fall it takes to add {@code bonus} damage — the server's smash curve run backwards. Each
     * stretch is a straight line: 4 per block up to 3, 2 per block up to 8, then 1 per block, every
     * block worth {@code 0.5 * density} more on top.
     */
    private static double heightFor(double bonus, int density) {
        double d = 0.5 * density;
        double s1 = 4 + d, s2 = 2 + d, s3 = 1 + d;
        double atThree = 3 * s1;            // bonus from the first 3 blocks
        double atEight = atThree + 5 * s2;  // ... and the 5 after them
        if (bonus <= atThree) return bonus / s1;
        if (bonus <= atEight) return 3 + (bonus - atThree) / s2;
        return 8 + (bonus - atEight) / s3;
    }

    private static int densityLevel(ItemStack mace) {
        for (Object2IntMap.Entry<Holder<Enchantment>> e : mace.getEnchantments().entrySet()) {
            if (e.getKey().is(Enchantments.DENSITY)) return e.getIntValue();
        }
        return 0;
    }
}
