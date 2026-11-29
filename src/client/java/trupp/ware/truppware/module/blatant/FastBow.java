package trupp.ware.truppware.module.blatant;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BowItem;
import org.lwjgl.glfw.GLFW;
import trupp.ware.event.Event;
import trupp.ware.event.events.EventTick;
import trupp.ware.event.events.Timing;
import trupp.ware.truppware.module.Category;
import trupp.ware.truppware.module.Module;
import trupp.ware.truppware.module.settings.ModeSetting;
import trupp.ware.truppware.module.settings.NumberSetting;

import java.util.List;

/**
 * FastBow (Blatant) — hold right click with a bow and it fires on its own, as fast as the server
 * can be made to allow.
 *
 * <p>A bow's power comes from how many ticks the SERVER has counted you drawing it — 20 for full
 * power. What decides the mode is how the server counts them:</p>
 *
 * <p><b>Packet</b> — 1.8 servers (Hypixel and the like, through ViaFabricPlus). A 1.8 server ticks
 * your player once for every movement packet it gets, draw included. So each tick this sends
 * Packets empty movement packets — a full 20-tick draw arriving all at once — lets go, and starts
 * drawing again. A full-power arrow every tick. On a 1.21 server this shoots nothing: there the
 * player is ticked once per server tick however many packets arrive, so the draw never builds.</p>
 *
 * <p><b>Auto</b> — 1.21 servers. Nothing can make a 1.21 server count draw faster, so a full-power
 * arrow once a second is the real limit. Auto lets go the moment the draw reaches Charge and redraws
 * with no delay. Charge 21 is full power with a tick spare for lag; lower shoots faster and weaker
 * (under 3 the server won't fire at all).</p>
 *
 * <p>Blatant: Packet mode is a flood of movement packets that any anticheat counts; Auto is a draw
 * and release with no gap between, which no player's hand produces.</p>
 */
public class FastBow extends Module {

    private final Minecraft mc = Minecraft.getInstance();

    public ModeSetting mode = new ModeSetting("Mode", List.of("Packet", "Auto"));
    /** Packet: how many ticks of draw to fake per arrow. 20 = full power. */
    public NumberSetting packets = new NumberSetting("Packets", 3, 40, 20, 1);
    /** Auto: ticks of real draw before letting go. */
    public NumberSetting charge = new NumberSetting("Charge", 3, 25, 21, 1);
    /** Ticks to wait between arrows. 0 = every tick. */
    public NumberSetting delay = new NumberSetting("Delay", 0, 20, 0, 1);

    private int cooldown = 0;

    public FastBow() {
        super("FastBow(Blatant)", Category.BLATANT, "Spams bow shots while you hold right click. Flags anticheats.", GLFW.GLFW_KEY_UNKNOWN);
        addSettings(mode, packets, charge, delay);
    }

    @Override
    public void onEvent(Event e, Timing time) {
        if (!(e instanceof EventTick) || time == Timing.POST) return;
        LocalPlayer p = mc.player;
        if (p == null || p.connection == null || mc.gameMode == null) return;

        if (cooldown > 0) cooldown--;

        // Only while you are actually drawing a bow with right click held. Vanilla starts the draw,
        // and only does so when you have arrows — so running out ends this by itself.
        if (!mc.options.keyUse.isDown() || !p.isUsingItem()) return;
        if (!(p.getUseItem().getItem() instanceof BowItem)) return;
        if (cooldown > 0) return;

        if (mode.getCurrentMode().equals("Packet")) {
            boolean ground = p.onGround();
            int n = (int) packets.getNum();
            for (int i = 0; i < n; i++) {
                p.connection.send(new ServerboundMovePlayerPacket.StatusOnly(ground, p.horizontalCollision));
            }
        } else if (p.getTicksUsingItem() < (int) charge.getNum()) {
            return;   // Auto: still drawing
        }

        fire(p);
        cooldown = (int) delay.getNum();
    }

    /**
     * Let go and immediately draw again, through vanilla's own calls — so the release and the next
     * draw carry the right hand, rotation and sequence number, and the bow on screen matches.
     */
    private void fire(LocalPlayer p) {
        InteractionHand hand = p.getUsedItemHand();
        mc.gameMode.releaseUsingItem(p);
        mc.gameMode.useItem(p, hand);
    }

    @Override
    public void OnDisable() {
        cooldown = 0;
    }
}
