package com.icewolf.maidrestaurant.business.core;

import com.icewolf.maidrestaurant.business.block.entity.OrderClipBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;

import java.util.HashSet;
import java.util.Set;

/**
 * Server thread only. Snapshot physical destinations, not machine counts. The task tags
 * are the source of truth so reset, unload and completion require no separate unlock.
 */
final class OrderSlots {
    private final Set<Long> reserved = new HashSet<>();

    static OrderSlots snapshot(ServerLevel level, CompoundTag self) {
        OrderSlots slots = new OrderSlots();
        for (var maid : TaskManager.getInstance().getCachedMaids(level)) {
            if (!maid.isAlive() || maid.level() != level) continue;
            CompoundTag task = maid.getPersistentData();
            if (task != self) slots.include(task);
        }
        return slots;
    }

    void include(CompoundTag task) {
        // A clip used as the SOURCE of a cook transfer is not the destination.
        if (task.contains(OrderFetchBridge.F_MACHINE)) {
            reserve(task, task.getBoolean(OrderFetchBridge.F_TO_CLIP)
                    ? OrderFetchBridge.F_CLIP : OrderFetchBridge.F_COUNTER);
        }
        // A waiter walking to a full counter to hang the ticket only needs the clip.
        if (task.contains(WalkInGreetBridge.TAG_NPC)) {
            reserve(task, task.contains(WalkInGreetBridge.TAG_CLIP)
                    ? WalkInGreetBridge.TAG_CLIP : WalkInGreetBridge.TAG_COUNTER);
        }
        if (task.contains(PlayerOrderBellBridge.TAG_MACHINE)
                && (task.getInt(PlayerOrderBellBridge.TAG_STAGE) == PlayerOrderBellBridge.STAGE_PLACE
                    || task.getInt(PlayerOrderBellBridge.TAG_STAGE) == PlayerOrderBellBridge.STAGE_GIVE_ANIM)) {
            reserve(task, task.contains(PlayerOrderBellBridge.TAG_CLIP)
                    ? PlayerOrderBellBridge.TAG_CLIP : PlayerOrderBellBridge.TAG_TARGET);
        }
    }

    private void reserve(CompoundTag task, String key) {
        if (task.contains(key)) reserved.add(task.getLong(key));
    }

    boolean available(BlockPos pos) {
        return pos != null && !reserved.contains(pos.asLong());
    }

    boolean freeClip(ServerLevel level, BlockPos pos) {
        return available(pos) && level.getBlockEntity(pos) instanceof OrderClipBlockEntity clip && clip.isEmpty();
    }

    BlockPos nearestClip(ServerLevel level, BlockPos machine, BlockPos near) {
        return nearestClip(level, machine, near, null);
    }

    /**
     * 同 {@link #nearestClip(ServerLevel, BlockPos, BlockPos)}，但只取落在女仆工作半径内的空挂单夹。
     * 车万女仆不会执行工作范围之外的 WALK_TARGET，换夹目标出范围会原地不动。
     */
    BlockPos nearestClip(ServerLevel level, BlockPos machine, BlockPos near,
                         com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid maid) {
        BlockPos best = null;
        double distance = Double.MAX_VALUE;
        for (BlockPos pos : TaskManager.getInstance().getCachedEmptyClips(level, machine)) {
            if (maid != null && !MaidUtils.isWithinMaidRange(maid, pos)) continue;
            double d = pos.distSqr(near);
            if (d < distance && freeClip(level, pos)) {
                best = pos.immutable();
                distance = d;
            }
        }
        return best;
    }
}
