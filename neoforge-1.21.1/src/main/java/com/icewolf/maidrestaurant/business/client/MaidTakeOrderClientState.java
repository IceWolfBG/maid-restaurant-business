package com.icewolf.maidrestaurant.business.client;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.core.MaidTakeOrderState;
import com.icewolf.maidrestaurant.business.core.MaidTakeOrderState.Phase;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;

/**
 * 客户端接单动画状态缓存（由 {@code MaidTakeOrderSyncPacket} 写入）。
 *
 * <p><b>平滑</b>：画面进度用客户端本地 tick 时钟（{@code clientTicks + partialTick}）从锚点连续推进，
 * 服务端每 tick 发来的 {@code elapsed} 只做基准对齐（偏差过大才校正一次）与冻结判断；
 * 不能把每个包的 {@code elapsed} 直接当进度再加 {@code partialTick}，那样服务端包到达时刻与
 * 客户端 tick 边界错位时每 tick 会跳约 1 tick，动画看起来一顿一顿。</p>
 *
 * <p><b>冻结</b>：</p>
 * <ul>
 *   <li>连续收到相同 {@code elapsed}（女仆实体被时停冻结，服务端仍在每 tick 发心跳包）→ 定格当前帧；</li>
 *   <li>超过若干客户端 tick 没有收到新包（单机暂停 / 服务器停 tick / 网络停顿）→ 同样定格；</li>
 *   <li>恢复播放时服务端 {@code elapsed} 增长，重新锚定本地时钟继续播。</li>
 * </ul>
 */
public final class MaidTakeOrderClientState {
    /** 体型档位：普通 / 小酒狐等偏小体型 / 迷你酒狐等超小体型。 */
    public static final int TIER_NORMAL = 0;
    public static final int TIER_LITTLE = 1;
    public static final int TIER_MINI = 2;

    private static final class Entry {
        final Phase phase;
        /** 服务端最近一次发来的本段已过 tick 数（用于基准对齐与冻结判断）。 */
        volatile int serverElapsed;
        /** 最近一次收到包时的 clientTicks。 */
        volatile long packetClientTick;
        /** 本地时钟锚点：渲染首帧/解冻/校正时记录，raw = anchorElapsed + (本地时钟 - 锚点本地时钟)。 */
        volatile boolean needsAnchor = true;
        volatile float anchorElapsed;
        volatile long anchorClientTicks;
        volatile float anchorPartial;
        volatile boolean frozen;
        /** 已判定服务端冻结，下一帧渲染时定格到当前画面（lastRaw）。 */
        volatile boolean freezeRequested;
        /** 冻结时定格的原始进度（tick 单位，未按阶段取模/截断）。 */
        volatile float holdRaw;
        /** 最近一帧绘制的原始进度。 */
        volatile float lastRaw;

        Entry(Phase phase, int elapsed, long clientTickNow) {
            this.phase = phase;
            this.serverElapsed = elapsed;
            this.packetClientTick = clientTickNow;
        }
    }

    private static final Map<Integer, Entry> STATES = new ConcurrentHashMap<>();
    private static final Map<String, Integer> MODEL_TIER = new ConcurrentHashMap<>();
    /** 客户端 tick 计数（由 MaidCarryClientEvents 每客户端 tick 递增）。 */
    private static volatile long clientTicks = 0L;

    private MaidTakeOrderClientState() {}

    /** 每客户端 tick 调用一次。 */
    public static void tickClient() {
        clientTicks = clientTicks + 1L;
    }

    public static void cacheTier(String modelId, int tier) {
        if (modelId != null && !modelId.isEmpty()) {
            MODEL_TIER.put(modelId, tier);
        }
    }

    /** 该模型是否已量过体型档位（渲染层在渲染女仆时预热，姿态层据此取对应基准姿势）。 */
    public static boolean hasTier(String modelId) {
        return modelId != null && MODEL_TIER.containsKey(modelId);
    }

    /** 取模型对应的体型档位；渲染层尚未量到时按普通体型处理。 */
    public static int getTier(String modelId) {
        Integer t = modelId == null ? null : MODEL_TIER.get(modelId);
        return t == null ? TIER_NORMAL : t;
    }

    /** 收到阶段同步包：phaseOrd < 0 表示停止（收起道具与姿态）。 */
    public static void set(int entityId, int phaseOrd, int elapsedTicks) {
        Phase[] values = Phase.values();
        if (phaseOrd < 0 || phaseOrd >= values.length) {
            STATES.remove(entityId);
            return;
        }
        Phase phase = values[phaseOrd];
        int elapsed = Math.max(0, elapsedTicks);
        long now = clientTicks;
        Entry e = STATES.get(entityId);
        if (e == null || e.phase != phase) {
            STATES.put(entityId, new Entry(phase, elapsed, now));
            return;
        }
        if (elapsed == e.serverElapsed) {
            // 服务端仍在发包但进度没变：女仆实体被冻结（时停），下一帧定格当前画面
            e.freezeRequested = true;
            e.packetClientTick = now;
            return;
        }
        boolean resuming = e.frozen || e.freezeRequested;
        boolean restarted = elapsed < e.serverElapsed; // 同一段进度倒退：服务端重开了这一段
        e.serverElapsed = elapsed;
        e.packetClientTick = now;
        e.freezeRequested = false;
        if (resuming || restarted) {
            // 解冻或重新开始：以服务端当前进度重新锚定本地时钟
            e.frozen = false;
            e.needsAnchor = true;
        }
    }

    /** 是否处于任一接单动画阶段（含姿态与道具显隐）。 */
    public static boolean isOrdering(Entity entity) {
        return entity != null && STATES.containsKey(entity.getId());
    }

    public static Phase phase(Entity entity) {
        if (entity == null) return null;
        Entry e = STATES.get(entity.getId());
        return e == null ? null : e.phase;
    }

    /** 当前阶段进度 0..1；LOOP 阶段按周期取模，可无限循环。 */
    public static float phaseProgress(Entity entity, float partialTick) {
        if (entity == null) return 0F;
        Entry e = STATES.get(entity.getId());
        if (e == null) return 0F;
        float partial = Math.max(0F, Math.min(0.999F, partialTick));
        if (e.freezeRequested) {
            e.freezeRequested = false;
            e.frozen = true;
            e.holdRaw = e.lastRaw;
        }
        if (!e.frozen && clientTicks - e.packetClientTick > 4L) {
            // 无新包超时：单机暂停（客户端 tick 也停时不会触发）/ 服务器停 tick / 网络停顿
            e.frozen = true;
            e.holdRaw = e.lastRaw;
        }
        float raw;
        if (e.frozen) {
            raw = e.holdRaw;
        } else {
            if (e.needsAnchor) {
                e.needsAnchor = false;
                e.anchorElapsed = e.serverElapsed;
                e.anchorClientTicks = clientTicks;
                e.anchorPartial = partial;
            }
            raw = e.anchorElapsed
                    + (float) (clientTicks - e.anchorClientTicks)
                    + (partial - e.anchorPartial);
            float server = e.serverElapsed;
            if (raw > server + 2.5F || raw < server - 2.5F) {
                // 本地时钟与服务端进度偏差过大（服务器卡顿/时钟漂移/长时间停顿后恢复）：对齐一次
                e.anchorElapsed = e.serverElapsed;
                e.anchorClientTicks = clientTicks;
                e.anchorPartial = partial;
                raw = e.anchorElapsed;
            }
        }
        if (raw < 0F) raw = 0F;
        e.lastRaw = raw;
        int len = lengthTicks(e.phase);
        if (e.phase == Phase.LOOP) {
            return (raw % len) / (float) len;
        }
        return Math.min(1F, raw / (float) len);
    }

    private static int lengthTicks(Phase phase) {
        return switch (phase) {
            case INTRO -> MaidTakeOrderState.INTRO_TICKS;
            case LOOP -> MaidTakeOrderState.LOOP_TICKS;
            case WRITE -> MaidTakeOrderState.WRITE_TICKS;
            case OUTRO -> MaidTakeOrderState.OUTRO_TICKS;
        };
    }

    public static void clearAll() {
        STATES.clear();
        MODEL_TIER.clear();
    }

    public static void prune(Level level) {
        if (level == null) {
            clearAll();
            return;
        }
        STATES.keySet().removeIf(id -> !(level.getEntity(id) instanceof EntityMaid));
    }
}
