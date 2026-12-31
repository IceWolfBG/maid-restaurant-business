package com.icewolf.maidrestaurant.business.network;

import com.icewolf.maidrestaurant.business.client.MaidTakeOrderClientState;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * 服务端 -> 客户端：女仆接单动画阶段同步。
 *
 * <p>{@code phaseOrd} 为 {@code MaidTakeOrderState.Phase} 序号；{@code -1} 表示停止（收起道具与姿态）。
 * {@code elapsed} 为进入当前阶段后女仆实体已经过的 tick 数（服务端每 tick 发送，冻结时保持不变），
 * 客户端据此对齐本地平滑时钟并在连续相同值时定格。</p>
 */
public class MaidTakeOrderSyncPacket implements CustomPacketPayload {
    public static final Type<MaidTakeOrderSyncPacket> TYPE =
            new Type<>(ResourceLocation.tryParse("maid_restaurant_business:maid_take_order_sync"));

    public static final StreamCodec<RegistryFriendlyByteBuf, MaidTakeOrderSyncPacket> STREAM_CODEC =
            StreamCodec.of(MaidTakeOrderSyncPacket::write, MaidTakeOrderSyncPacket::read);

    private final int entityId;
    private final int phaseOrd;
    private final int elapsed;

    public MaidTakeOrderSyncPacket(int entityId, int phaseOrd, int elapsed) {
        this.entityId = entityId;
        this.phaseOrd = phaseOrd;
        this.elapsed = Math.max(0, elapsed);
    }

    public static void write(RegistryFriendlyByteBuf buf, MaidTakeOrderSyncPacket msg) {
        buf.writeVarInt(msg.entityId);
        buf.writeVarInt(msg.phaseOrd + 1); // -1 -> 0，避免写负数
        buf.writeVarInt(msg.elapsed);
    }

    public static MaidTakeOrderSyncPacket read(RegistryFriendlyByteBuf buf) {
        int id = buf.readVarInt();
        int phase = buf.readVarInt() - 1;
        int elapsed = buf.readVarInt();
        return new MaidTakeOrderSyncPacket(id, phase, elapsed);
    }

    public void handleClient() {
        MaidTakeOrderClientState.set(entityId, phaseOrd, elapsed);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
