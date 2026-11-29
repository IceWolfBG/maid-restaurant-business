package com.icewolf.maidrestaurant.business.core;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * 挂单夹（{@code OrderClipBlockEntity}）位置索引。
 *
 * <p>挂单夹不绑定打单机、也没有 tick，派发器要“看见”它只能靠索引。方块实体在
 * {@code onLoad}/{@code setRemoved} 里登记，避免像操作台那样每 20 tick 做一次方圆几十格的
 * 方块实体遍历。
 */
public final class ClipIndex {

    private static final ConcurrentHashMap<ServerLevel, Set<BlockPos>> CLIPS =
            new ConcurrentHashMap<ServerLevel, Set<BlockPos>>();

    private ClipIndex() {
    }

    public static void register(ServerLevel level, BlockPos pos) {
        if (level == null || pos == null) {
            return;
        }
        CLIPS.computeIfAbsent(level, k -> ConcurrentHashMap.newKeySet()).add(pos.immutable());
    }

    public static void unregister(ServerLevel level, BlockPos pos) {
        if (level == null || pos == null) {
            return;
        }
        Set<BlockPos> set = CLIPS.get(level);
        if (set != null) {
            set.remove(pos.immutable());
        }
    }

    /** 只读视图（可能为空集，不会返回 null）。遍历时可能并发变化，调用方需容忍。 */
    public static Set<BlockPos> get(ServerLevel level) {
        Set<BlockPos> set = level == null ? null : CLIPS.get(level);
        return set == null ? Collections.<BlockPos>emptySet() : set;
    }

    public static void clearLevel(ServerLevel level) {
        if (level != null) {
            CLIPS.remove(level);
        }
    }

    /** 兜底：把索引里已经不存在实体的位置清掉（方块被指令/结构替换时不走 setRemoved）。 */
    public static void prune(ServerLevel level) {
        Set<BlockPos> set = CLIPS.get(level);
        if (set == null || set.isEmpty()) {
            return;
        }
        set.removeIf(pos -> {
            if (!level.isLoaded(pos)) {
                return false;
            }
            BlockEntity be = level.getBlockEntity(pos);
            return !(be instanceof com.icewolf.maidrestaurant.business.block.entity.OrderClipBlockEntity);
        });
    }
}
