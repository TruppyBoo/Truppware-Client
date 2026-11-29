package trupp.ware.mixin.client;

import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import trupp.ware.TruppWareClient;
import trupp.ware.event.events.EventAttack;
import trupp.ware.event.events.Timing;
import trupp.ware.interfaces.IMultiPlayerGameModeExt;
import trupp.ware.truppware.module.blatant.BlatantCrits;
import trupp.ware.truppware.module.blatant.BowInstaKill;
import trupp.ware.truppware.module.COMBAT.SpearReach;
import trupp.ware.util.PacketOrder;

@Mixin(MultiPlayerGameMode.class)
public abstract class MultiPlayerGameModeMixin implements IMultiPlayerGameModeExt {

    /** Flush a pending held-slot change as its own packet (see {@link IMultiPlayerGameModeExt}). */
    @Invoker("ensureHasSentCarriedItem")
    public abstract void truppware$ensureCarriedItem();

    @Inject(method = "attack", at = @At("HEAD"), cancellable = true)
    private void onAttack(Player player, Entity entity, CallbackInfo ci) {

        EventAttack event = new EventAttack(player, entity);
        TruppWareClient.trupp.onEvent(event, Timing.PRE);


        if (event.isCanceled()) {
            BlatantCrits.afterAttack();   // no attack after all — still hand back any sprint it took
            ci.cancel();
            return;
        }

        // Every attack that actually leaves passes through here — Aura, AutoMace, ShieldBreaker's
        // burst, and plain clicks — so this is the one place that can tell PacketOrder an ATTACK is
        // now sitting in the current packet group, whoever sent it.
        PacketOrder.lastAttackTick = player.tickCount;
    }

    /**
     * Right before the bow-release packet — every way a bow gets let go (letting go of right click,
     * FastBow) comes through here. BowInstaKill gets its packets in ahead of it.
     */
    @Inject(method = "releaseUsingItem", at = @At("HEAD"))
    private void beforeRelease(Player player, CallbackInfo ci) {
        BowInstaKill.beforeRelease(player);
    }

    /** The attack packet is out. Crits(Blatant) turned a server-side sprint off for it; turn it back on. */
    @Inject(method = "attack", at = @At("TAIL"))
    private void afterAttack(Player player, Entity entity, CallbackInfo ci) {
        BlatantCrits.afterAttack();
        SpearReach.afterAttack();   // back to the sword within the same tick
    }
}
