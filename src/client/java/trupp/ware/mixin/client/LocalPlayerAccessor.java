package trupp.ware.mixin.client;

import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LocalPlayer.class)
public interface LocalPlayerAccessor {

    /** The sprint state the server was last told — not the local one, which can be a tick ahead of it. */
    @Accessor("wasSprinting")
    boolean truppware$wasSprinting();
}
