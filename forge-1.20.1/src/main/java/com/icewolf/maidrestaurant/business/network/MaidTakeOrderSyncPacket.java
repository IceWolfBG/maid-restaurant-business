package com.icewolf.maidrestaurant.business.network;

import com.icewolf.maidrestaurant.business.client.MaidTakeOrderClientState;
import java.util.function.Supplier;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkEvent;

/**
 * 服务端 -> 客户端：女仆接单动画阶段同步。
 *
 * <p>{@code phaseOrd} 为 {@code MaidTakeOrderState.Phase} 序号；{@code -1} 表示停止（收起道具与姿态）。
 * {@code elapsed} 为进入当前阶段后女仆实体已经过的 tick 数（服务端每 tick 发送，冻结时保持不变），
 * 客户端据此对齐本地平滑时钟并在连续相同值时定格。</p>
 */
public class MaidTakeOrderSyncPacket {
    private final int entityId;
    private final int phaseOrd;
    private final int elapsed;

    public MaidTakeOrderSyncPacket(int entityId, int phaseOrd, int elapsed) {
        this.entityId = entityId;
        this.phaseOrd = phaseOrd;
        this.elapsed = Math.max(0, elapsed);
    }

    public static void encode(MaidTakeOrderSyncPacket msg, FriendlyByteBuf buf) {
        buf.writeVarInt(msg.entityId);
        buf.writeVarInt(msg.phaseOrd + 1); // -1 -> 0，避免写负数
        buf.writeVarInt(msg.elapsed);
    }

    public static MaidTakeOrderSyncPacket decode(FriendlyByteBuf buf) {
        int id = buf.readVarInt();
        int phase = buf.readVarInt() - 1;
        int elapsed = buf.readVarInt();
        return new MaidTakeOrderSyncPacket(id, phase, elapsed);
    }

    public static void handle(MaidTakeOrderSyncPacket msg, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> MaidTakeOrderClientState.set(msg.entityId, msg.phaseOrd, msg.elapsed));
        ctx.get().setPacketHandled(true);
    }
}
