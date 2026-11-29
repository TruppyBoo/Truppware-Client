package trupp.ware.util;

import com.mojang.authlib.GameProfile;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.player.PlayerSkin;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

import java.util.UUID;

/**
 * A client-only copy of a player, drawn by vanilla's own renderer.
 *
 * <p>Rendering a player model by hand in 1.21.11 means feeding the new extract-and-submit pipeline
 * from outside the pass that owns it. Adding a real entity to the client world sidesteps that: vanilla
 * renders it like anyone else, skin, armour, held item, walk animation and all.</p>
 *
 * <p>It is made inert so that being in the world costs nothing:</p>
 * <ul>
 *   <li>it has its own random UUID — the client refuses a second entity with an existing one — and
 *       borrows the source player's skin instead;</li>
 *   <li>the crosshair cannot pick it, so you can never send an attack at an entity the server has
 *       never heard of;</li>
 *   <li>nothing collides with or pushes it;</li>
 *   <li>{@code ClientLevelMixin} removes every ghost from {@code players()}, so every targeting
 *       module, ESP and HUD keeps working without having to know they exist.</li>
 * </ul>
 */
public class GhostPlayer extends RemotePlayer {

    /** Well clear of anything the server will ever hand out. One id per ghost, so both can exist at once. */
    public static final int SELF_ID = -1_337_420;     // FakeLag: you, where the server has you
    public static final int TARGET_ID = -1_337_421;   // Backtrack: the target, where they really are

    private final AbstractClientPlayer source;
    private boolean translucent;

    public GhostPlayer(ClientLevel level, AbstractClientPlayer source, int id) {
        super(level, new GameProfile(UUID.randomUUID(), source.getGameProfile().name()));
        this.source = source;
        setId(id);
    }

    public AbstractClientPlayer source() {
        return source;
    }

    /**
     * Draw the body see-through, the way you see a teammate under invisibility. Vanilla does this for
     * an entity that is invisible but not invisible to you, so that is exactly what this reports.
     * Armour and the held item still draw solid, as they do on a real invisible player.
     */
    public void setTranslucent(boolean translucent) {
        this.translucent = translucent;
    }

    @Override
    public boolean isInvisible() {
        return translucent || super.isInvisible();
    }

    @Override
    public boolean isInvisibleTo(Player player) {
        return false;
    }

    /** Take it back out of the world — unless that world is already gone, which took it with it. */
    public void despawn() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != null && level() == mc.level && mc.level.getEntity(getId()) == this) {
            mc.level.removeEntity(getId(), RemovalReason.DISCARDED);
        }
    }

    @Override
    public PlayerSkin getSkin() {
        return source.getSkin();
    }

    @Override
    public boolean isPickable() {
        return false;
    }

    @Override
    public boolean isPushable() {
        return false;
    }

    @Override
    public boolean canBeCollidedWith(Entity entity) {
        return false;
    }

    @Override
    public boolean isAttackable() {
        return false;
    }

    /**
     * Render-only: the ghost does NOT run a living entity's tick.
     *
     * <p>Being in the world means the world ticks it, and on the client a living entity's tick pushes
     * any player whose hitbox it overlaps. The ghost stands where the server has you — usually within
     * a block or two, so overlapping your hitbox much of the time — and every push moved you on your
     * screen and not on the server, which has no ghost. That is a Simulation flag on every overlap.
     * The isPushable override only stopped YOU pushing IT; the push the other way comes from here.</p>
     *
     * <p>All it keeps is the rotation history, so head and body still turn smoothly. The world records
     * the previous position itself before calling this, and the walk animation is driven from sync.</p>
     */
    @Override
    public void tick() {
        yBodyRotO = yBodyRot;
        yHeadRotO = yHeadRot;
    }

    /** Belt and braces: even if something ticks it anyway, it never shoves you. */
    @Override
    protected void pushEntities() {
    }

    /**
     * Put the ghost at {@code pos}, facing the way the server has us facing, wearing what the source
     * is wearing. Call after the world has ticked, so the previous position it just recorded becomes
     * the render interpolation's starting point and movement draws smoothly.
     */
    public void sync(Vec3 pos, float yaw, float pitch) {
        sync(pos, yaw, pitch, yaw, source.yBodyRot);
    }

    /** As above, with the head and body turned independently — for a ghost of someone else. */
    public void sync(Vec3 pos, float yaw, float pitch, float headYaw, float bodyYaw) {
        setPos(pos.x, pos.y, pos.z);
        // Legs swing from the distance moved since the world recorded the previous position — the
        // job the skipped tick would otherwise have done.
        calculateEntityAnimation(false);
        setYRot(yaw);
        setXRot(pitch);
        yHeadRot = headYaw;
        yBodyRot = bodyYaw;
        setPose(source.getPose());
        setShiftKeyDown(source.isShiftKeyDown());

        for (EquipmentSlot slot : EquipmentSlot.values()) {
            if (slot.getType() != EquipmentSlot.Type.HAND
                    && slot.getType() != EquipmentSlot.Type.HUMANOID_ARMOR) continue;
            ItemStack want = source.getItemBySlot(slot);
            if (!ItemStack.matches(getItemBySlot(slot), want)) setItemSlot(slot, want.copy());
        }
    }
}
