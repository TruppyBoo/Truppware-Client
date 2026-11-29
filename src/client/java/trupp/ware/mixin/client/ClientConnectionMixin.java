package trupp.ware.mixin.client;

import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import trupp.ware.TruppWareClient;
import trupp.ware.event.events.EventPacket;
import trupp.ware.event.events.PacketDih;
import trupp.ware.event.events.Timing;
import trupp.ware.util.GrimUse;


@Mixin(Connection.class)
public abstract class ClientConnectionMixin
        extends SimpleChannelInboundHandler<Packet<?>> {


    @Inject(at = @At(value = "INVOKE",
            target = "Lnet/minecraft/network/Connection;genericsFtw(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;)V",
            ordinal = 0),
            method = "channelRead0(Lio/netty/channel/ChannelHandlerContext;Lnet/minecraft/network/protocol/Packet;)V",
            cancellable = true)
    private void onChannelRead0(ChannelHandlerContext context, Packet<?> packet,
                                CallbackInfo ci) {

        // Before anything can hold it back or drop it: Grim's view depends on arrival order.
        GrimUse.received(packet);

        EventPacket event = new EventPacket(packet, PacketDih.INCOMING);
        TruppWareClient.trupp.onEvent(event, Timing.PRE);


        if (event.isCanceled()) ci.cancel();
    }

    /**
     * Every packet that really goes out passes here — module packets, vanilla's, and the ones FakeLag
     * and Backtrack held back and send straight to the connection later.
     */
    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;Z)V", at = @At("HEAD"))
    private void truppware$sent(Packet<?> packet, @Nullable ChannelFutureListener listener, boolean flush, CallbackInfo ci) {
        GrimUse.sent(packet);
    }
}