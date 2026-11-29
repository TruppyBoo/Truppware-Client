package trupp.ware.truppware.module.blatant;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BowItem;
import org.lwjgl.glfw.GLFW;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;
import trupp.ware.util.MoveBudget;
import trupp.ware.util.RotationUtil;

import java.util.List;

/**
 * BowInstaKill (Blatant) — every arrow leaves as if you were moving at it at enormous speed.
 *
 * <p>When the server fires your arrow it adds your own movement to it, and it takes that movement
 * from the last movement packet you sent — how far that one packet moved you. Arrow damage is the
 * arrow's speed times its base damage of 2. So right before the bow is let go, this tells the server
 * you stepped back {@code h} blocks and straight back again, toward where you're aiming. You end up
 * where you started, but the last move it saw was {@code h} blocks forward, and the arrow carries
 * all of it.</p>
 *
 * <p><b>Hearts</b> is how deadly, like MaceOneShot: the damage you want, before armour. Speed is
 * worked out from that. On top comes the random bonus a full-draw shot always gets, and Power.</p>
 *
 * <p>How far the server lets one packet go is the same budget as MaceOneShot: <b>Vanilla</b> allows
 * 100 squared-blocks per move packet it has had from you that tick, five at most — about 22 blocks,
 * so 25 hearts or so. <b>Paper</b>/Spigot allow (10 × packets)². The step back has to be clear, so
 * it needs open space behind you and shortens to fit.</p>
 *
 * <p>The push is horizontal only. Up or down would mean stepping into the floor or earning fall
 * damage, so aim roughly level — at a player, not the sky.</p>
 *
 * <p>Blatant: any anticheat that checks movement sees you teleport back and forth.</p>
 */
public class BowInstaKill extends Module {

    public static BowInstaKill instance;

    public ModeSetting server = new ModeSetting("Server", List.of("Vanilla", "Paper"));
    /** How deadly: hearts of damage, before armour. */
    public NumberSetting hearts = new NumberSetting("Hearts", 1, 100, 20, 0.5);

    /** An arrow's own base damage (Power adds to it later). */
    private static final double BASE_DAMAGE = 2.0;
    /** Smaller than this isn't worth a teleport. */
    private static final double MIN_BOOST = 1.0;

    public BowInstaKill() {
        super("BowInstaKill(Blatant)", Category.BLATANT, "Arrows fire as if you moved really fast, for huge damage. Flags anticheats.", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(server, hearts);
        instance = this;
    }

    /** MultiPlayerGameModeMixin, right before the release packet goes out — however the bow is let go. */
    public static void beforeRelease(Player player) {
        BowInstaKill b = instance;
        if (b != null && b.toggled && player instanceof LocalPlayer p) b.boost(p);
    }

    private void boost(LocalPlayer p) {
        if (p.connection == null || !p.isUsingItem()) return;
        if (!(p.getUseItem().getItem() instanceof BowItem)) return;
        // Riding: the server uses the vehicle's movement instead of ours.
        if (p.isPassenger()) return;
        float power = BowItem.getPowerForTime(p.getTicksUsingItem());
        if (power < 0.1f) return;   // too little draw — the server fires nothing

        // Speed the arrow needs for the damage asked, minus what the bow gives it anyway.
        double want = hearts.getNum() * 2.0 / BASE_DAMAGE - power * 3.0;
        if (want < MIN_BOOST) return;

        // Packets the server will count this tick, the step back included — see MoveBudget.
        MoveBudget.Plan budget = MoveBudget.plan(want, server.getCurrentMode().equals("Paper"));
        int n = budget.packets();
        double h = Math.min(want, budget.reach());

        // Aim the push along the rotation the server will fire with — the one sent here.
        float yaw = RotationUtil.sendYaw(p.getYRot());
        float pitch = RotationUtil.sendPitch(p.getXRot());
        double rad = Math.toRadians(yaw);
        double dx = -Math.sin(rad), dz = Math.cos(rad);

        // The step back is swept like real movement — anything behind you stops it short, which is
        // "moved wrongly" and a setback. Shorten it until it fits.
        while (h >= MIN_BOOST && !p.level().noCollision(p, p.getBoundingBox().expandTowards(-dx * h, 0, -dz * h))) {
            h -= 1.0;
        }
        if (h < MIN_BOOST) return;

        double x = p.getX(), y = p.getY(), z = p.getZ();
        boolean ground = p.onGround(), hc = p.horizontalCollision;
        for (int k = 0; k < n - 1; k++) {
            p.connection.send(new ServerboundMovePlayerPacket.StatusOnly(ground, hc));
        }
        // Back, then forward to where we really are: no net movement, but the last move the server
        // saw is h blocks toward the target — and the release that follows hands it to the arrow.
        p.connection.send(new ServerboundMovePlayerPacket.PosRot(x - dx * h, y, z - dz * h, yaw, pitch, ground, hc));
        p.connection.send(new ServerboundMovePlayerPacket.PosRot(x, y, z, yaw, pitch, ground, hc));
    }
}
