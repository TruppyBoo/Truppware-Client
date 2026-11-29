package trupp.ware.mixin.client;




import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientCommonPacketListener;
import net.minecraft.network.protocol.common.ClientboundResourcePackPushPacket;
import net.minecraft.network.protocol.common.ServerboundResourcePackPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import trupp.ware.truppware.module.exploit.AntiResourcePack;
import trupp.ware.TruppWareClient;
import trupp.ware.event.events.EventPacket;
import trupp.ware.event.events.PacketDih;
import trupp.ware.event.events.Timing;
import trupp.ware.util.PacketOrder;
import trupp.ware.util.RotationUtil;

@Mixin(ClientCommonPacketListenerImpl.class)
public abstract class ClientCommonNetworkHandlerMixin
        implements ClientCommonPacketListener
{
    @Shadow public abstract void send(Packet<?> packet);

    /**
     * Swallow the server's resource pack push and answer it ourselves.
     *
     * <p>Cancelling at HEAD is what keeps this simple: vanilla's handler opens with
     * ensureRunningOnSameThread, which is what normally bounces the packet off the netty thread and
     * re-runs it on the main one. Returning before that means the handler runs exactly once, so
     * there is no second pass to guard against and no chance of answering the same request twice.
     * Replying from the netty thread is fine — send() hands off to the connection's event loop.</p>
     */
    @Inject(method = "handleResourcePackPush", at = @At("HEAD"), cancellable = true)
    private void truppware$antiResourcePack(ClientboundResourcePackPushPacket packet, CallbackInfo ci) {
        if (!AntiResourcePack.active) return;
        ci.cancel();
        for (ServerboundResourcePackPacket.Action action : AntiResourcePack.responseActions()) {
            send(new ServerboundResourcePackPacket(packet.id(), action));
        }
    }

    @WrapOperation(at = @At(value = "INVOKE",
            target = "Lnet/minecraft/network/Connection;send(Lnet/minecraft/network/protocol/Packet;)V"),
            method = "send(Lnet/minecraft/network/protocol/Packet;)V")
    private void wrapSendPacket(Connection connection, Packet<?> packet,
                                Operation<Void> original)
    {
        // Keep the use-item packet's rotation in sync with the rotation the MOVEMENT packet carries.
        // Vanilla stamps this one from the real look, so any disagreement is Grim BadPacketsJ
        // ("rotation in use item packet did not match tick rotation") — it compares them with an
        // exact !=, so being merely equivalent is not enough.
        //
        // Deliberately NOT gated on RotationUtil.active any more. The movement packet always goes
        // through sendYaw, whose whole job is to keep an accumulated representation that can legally
        // sit a full turn away from getYRot(); reading raw getYRot() here meant that with no rotation
        // module running at all, the two packets described the same direction with different numbers.
        // Routing both through the same call is what makes them identical rather than equivalent.
        if (packet instanceof ServerboundUseItemPacket use) {
            LocalPlayer p = Minecraft.getInstance().player;
            if (p != null) {
                packet = new ServerboundUseItemPacket(use.getHand(), use.getSequence(),
                        RotationUtil.sendYaw(p.getYRot()), RotationUtil.sendPitch(p.getXRot()));
            }
        }

        EventPacket event = new EventPacket(packet, PacketDih.OUTGOING);
        TruppWareClient.trupp.onEvent(event, Timing.PRE);

        if(!event.isCanceled()) {
            original.call(connection, event.getPacket());

            // A glide start that actually left is what PacketOrderE calls GLIDING. Stamp it here, at
            // the one place every outgoing packet passes, so PacketOrder knows exactly which tick it
            // landed in — whoever sent it, vanilla's own jump-to-glide included.
            if (event.getPacket() instanceof ServerboundPlayerCommandPacket cmd
                    && cmd.getAction() == ServerboundPlayerCommandPacket.Action.START_FALL_FLYING) {
                LocalPlayer p = Minecraft.getInstance().player;
                if (p != null) PacketOrder.lastGlideStartTick = p.tickCount;
            }
        }
    }
}