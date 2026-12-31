package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.network.MaidCarrySyncPacket;
import com.icewolf.maidrestaurant.business.network.ModMessages;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.PacketDistributor;

/**
 * 女仆端盘配送状态的权威记录（服务端）与同步入口。
 *
 * <p>配送取到餐盘后标记、交付/失败/任务取消时清除；状态变化只发给追踪该女仆的玩家，
 * 新玩家开始追踪实体时由 {@link MaidCarryEvents} 补发一次。只在内存里维护，不写存档。</p>
 */
public final class MaidCarryState {
    private static final Set<UUID> CARRYING = new HashSet<>();

    private MaidCarryState() {}

    /** 服务器启动/停服时清空（见 {@link RuntimeState}）。 */
    public static void clearRuntimeState() {
        CARRYING.clear();
    }

    public static boolean isCarrying(EntityMaid maid) {
        return maid != null && CARRYING.contains(maid.getUUID());
    }

    /** 女仆取到餐盘，开始端盘配送。 */
    public static void setCarryingPlate(EntityMaid maid) {
        if (maid == null) return;
        if (!CARRYING.add(maid.getUUID())) return;
        broadcast(maid, true);
    }

    /** 餐盘已交付/掉落/任务取消：停止端盘。 */
    public static void clear(EntityMaid maid) {
        if (maid == null) return;
        if (!CARRYING.remove(maid.getUUID())) return;
        broadcast(maid, false);
    }

    /** 新玩家开始追踪该女仆时，把当前状态补发给他。 */
    public static void syncTo(ServerPlayer player, EntityMaid maid) {
        if (player == null || maid == null) return;
        if (!CARRYING.contains(maid.getUUID())) return;
        ModMessages.INSTANCE.send(PacketDistributor.PLAYER.with(() -> player),
                new MaidCarrySyncPacket(maid.getId(), true));
    }

    private static void broadcast(EntityMaid maid, boolean carrying) {
        if (maid.level() == null || maid.level().isClientSide) return;
        ModMessages.INSTANCE.send(PacketDistributor.TRACKING_ENTITY.with(() -> maid),
                new MaidCarrySyncPacket(maid.getId(), carrying));
    }
}
