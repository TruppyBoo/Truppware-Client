package trupp.ware.mixin.client;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.prediction.BlockStatePredictionHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ClientLevel.class)
public interface ClientLevelAccessor {

    /** Private in 1.21.11 — the source of the sequence number every use packet carries. */
    @Accessor("blockStatePredictionHandler")
    BlockStatePredictionHandler truppware$getPredictionHandler();
}
