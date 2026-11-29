package trupp.ware.mixin.client;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.AbstractClientPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import trupp.ware.util.GhostPlayer;

import java.util.ArrayList;
import java.util.List;

/**
 * Keeps the ghosts (FakeLag's copy of you, Backtrack's copy of the target) out of {@code players()}.
 *
 * <p>A ghost is a real entity in the client world so that vanilla will render it, which also puts it
 * in the world's player list — where Aura, AimAssist, Backtrack, the ESPs and the target HUD all go
 * looking for targets. Filtering it out here, in one place, means none of them ever see it and none of
 * them had to change. Rendering does not read this list, so the ghost is still drawn.</p>
 *
 * <p>Only copies the list when a ghost is actually in it; otherwise it is one pass over a short list.</p>
 */
@Mixin(ClientLevel.class)
public class ClientLevelMixin {

    @Inject(method = "players", at = @At("RETURN"), cancellable = true)
    private void truppware$hideGhost(CallbackInfoReturnable<List<AbstractClientPlayer>> cir) {
        List<AbstractClientPlayer> list = cir.getReturnValue();
        if (list == null) return;
        boolean any = false;
        for (AbstractClientPlayer p : list) {
            if (p instanceof GhostPlayer) { any = true; break; }
        }
        if (!any) return;
        List<AbstractClientPlayer> filtered = new ArrayList<>(list.size());
        for (AbstractClientPlayer p : list) {
            if (!(p instanceof GhostPlayer)) filtered.add(p);
        }
        cir.setReturnValue(filtered);
    }
}
