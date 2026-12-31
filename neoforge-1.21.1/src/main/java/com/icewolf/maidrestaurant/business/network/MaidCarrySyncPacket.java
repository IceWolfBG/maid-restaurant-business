package com.icewolf.maidrestaurant.business.network;

import com.icewolf.maidrestaurant.business.client.MaidCarryClientState;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** 服务端 -> 客户端：女仆是否正在端盘配送（用于渲染端盘/顶盘动画）。 */
public class MaidCarrySyncPacket implements CustomPacketPayload {
    public static final Type<MaidCarrySyncPacket> TYPE =
            new Type<>(ResourceLocation.tryParse("maid_restaurant_business:maid_carry_sync"));

    public static final StreamCodec<RegistryFriendlyByteBuf, MaidCarrySyncPacket> STREAM_CODEC =
            StreamCodec.of(MaidCarrySyncPacket::write, MaidCarrySyncPacket::read);

    private final int entityId;
    private final boolean carrying;

    public MaidCarrySyncPacket(int entityId, boolean carrying) {
        this.entityId = entityId;
        this.carrying = carrying;
    }

    public static void write(RegistryFriendlyByteBuf buf, MaidCarrySyncPacket msg) {
        buf.writeVarInt(msg.entityId);
        buf.writeBoolean(msg.carrying);
    }

    public static MaidCarrySyncPacket read(RegistryFriendlyByteBuf buf) {
        return new MaidCarrySyncPacket(buf.readVarInt(), buf.readBoolean());
    }

    public void handleClient() {
        MaidCarryClientState.set(entityId, carrying);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
