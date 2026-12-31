package com.icewolf.maidrestaurant.business.network;

import com.icewolf.maidrestaurant.business.client.MaidCarryClientState;
import java.util.function.Supplier;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkEvent;

/** 服务端 -> 客户端：女仆是否正在端盘配送（用于渲染端盘/顶盘动画）。 */
public class MaidCarrySyncPacket {
    private final int entityId;
    private final boolean carrying;

    public MaidCarrySyncPacket(int entityId, boolean carrying) {
        this.entityId = entityId;
        this.carrying = carrying;
    }

    public static void encode(MaidCarrySyncPacket msg, FriendlyByteBuf buf) {
        buf.writeVarInt(msg.entityId);
        buf.writeBoolean(msg.carrying);
    }

    public static MaidCarrySyncPacket decode(FriendlyByteBuf buf) {
        return new MaidCarrySyncPacket(buf.readVarInt(), buf.readBoolean());
    }

    public static void handle(MaidCarrySyncPacket msg, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> MaidCarryClientState.set(msg.entityId, msg.carrying));
        ctx.get().setPacketHandled(true);
    }
}
