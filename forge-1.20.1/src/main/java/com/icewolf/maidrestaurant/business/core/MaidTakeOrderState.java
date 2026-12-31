package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.network.MaidTakeOrderSyncPacket;
import com.icewolf.maidrestaurant.business.network.ModMessages;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraftforge.network.PacketDistributor;

/**
 * 女仆接单动画状态的权威记录（服务端）与同步入口。
 *
 * <p>动画分四段：INTRO → LOOP（点单铃等单循环）/ WRITE → OUTRO，进度按<b>女仆自身的实体 tick</b>
 * 推进（{@code maid.tickCount}）：正常游戏每 tick +1；单人暂停与时间停止类模组（冻结生物 tick）时
 * maid.tickCount 不再增长，动画随之冻结、点菜板与羽毛笔保持显示。
 * 不直接用 {@code level.getGameTime()}：时间停止里世界时间仍会走，会导致动画照播。</p>
 *
 * <p>每服务端 tick 把「当前段 + 段内已过 tick」发给追踪该女仆的玩家（切段/停止也走同一个包，
 * 停止用 -1）；客户端据此对齐进度，并在连续收到相同 elapsed 时把动画定格（时停/冻结）。
 * 同一 game tick 内只发一次，避免刚启动时重复包被客户端误判为冻结。</p>
 *
 * <ul>
 *   <li>NPC 到店顾客（{@link #startGreet}）：INTRO → WRITE → OUTRO 自动播完，由 {@link #tick} 切段与收尾。</li>
 *   <li>玩家点单铃（{@link #startBellWait}）：INTRO → LOOP；玩家交单 {@link #beginWrite} → WRITE → OUTRO；
 *       等单超时 {@link #beginOutro} → OUTRO。</li>
 * </ul>
 * <p>每次切段或停止只发给追踪该女仆的玩家；新玩家开始追踪实体时由 {@link MaidCarryEvents}
 * 补发当前段与已过 tick。只在内存里维护，不写存档。</p>
 */
public final class MaidTakeOrderState {
    public enum Phase { INTRO, LOOP, WRITE, OUTRO }

    /** 掏出：0.50s */
    public static final int INTRO_TICKS = 10;
    /** 等单循环：2.50s（周期函数，可无限循环） */
    public static final int LOOP_TICKS = 50;
    /** 记单：1.40s */
    public static final int WRITE_TICKS = 28;
    /** 收尾：0.45s */
    public static final int OUTRO_TICKS = 9;
    /** NPC 到店一路播完：约 2.35s */
    public static final int GREET_TOTAL_TICKS = INTRO_TICKS + WRITE_TICKS + OUTRO_TICKS;

    private static final class Entry {
        Phase phase;
        /** 本段内已累计的实体 tick 数（只在该女仆真实 tick 时增长）。 */
        int elapsed;
        /** 上一次观察到的 maid.tickCount，用于求差值。 */
        int lastTickCount;
        /** 上一次发送同步包时的世界 gameTime，用于保证同一服务端 tick 内不重发。 */
        long lastSentGameTime;
        /** true: INTRO 之后自动进入 WRITE（NPC 接待）；false: INTRO 之后进入 LOOP（点单铃等单）。 */
        boolean greetFlow;
        ResourceKey<Level> dim;
    }

    private static final Map<UUID, Entry> STATES = new HashMap<>();

    private MaidTakeOrderState() {}

    /** 服务器启动/停服时清空（见 {@link RuntimeState}）。 */
    public static void clearRuntimeState() {
        STATES.clear();
    }

    public static boolean isActive(EntityMaid maid) {
        return maid != null && STATES.containsKey(maid.getUUID());
    }

    public static Phase getPhase(EntityMaid maid) {
        Entry e = maid == null ? null : STATES.get(maid.getUUID());
        return e == null ? null : e.phase;
    }

    /** NPC 到店接待：到达顾客身旁开始，INTRO → WRITE → OUTRO 自动播完。 */
    public static void startGreet(EntityMaid maid) {
        if (!(maid != null && maid.level() instanceof ServerLevel level)) return;
        Entry e = new Entry();
        e.phase = Phase.INTRO;
        e.elapsed = 0;
        e.lastTickCount = maid.tickCount;
        e.greetFlow = true;
        e.dim = level.dimension();
        STATES.put(maid.getUUID(), e);
        broadcastAndMark(maid, e, level);
    }

    /** 玩家点单铃：到达铃边等单，INTRO → LOOP 循环，直到交单/超时。 */
    public static void startBellWait(EntityMaid maid) {
        if (!(maid != null && maid.level() instanceof ServerLevel level)) return;
        Entry e = new Entry();
        e.phase = Phase.INTRO;
        e.elapsed = 0;
        e.lastTickCount = maid.tickCount;
        e.greetFlow = false;
        e.dim = level.dimension();
        STATES.put(maid.getUUID(), e);
        broadcastAndMark(maid, e, level);
    }

    /** 玩家交单：进入记单段（之后自动 WRITE → OUTRO → 结束）。 */
    public static void beginWrite(EntityMaid maid) {
        switchTo(maid, Phase.WRITE);
    }

    /** 等单超时/需要收尾：进入收尾段（之后自动结束）。 */
    public static void beginOutro(EntityMaid maid) {
        switchTo(maid, Phase.OUTRO);
    }

    private static void switchTo(EntityMaid maid, Phase phase) {
        if (!(maid != null && maid.level() instanceof ServerLevel level)) return;
        Entry e = STATES.get(maid.getUUID());
        if (e == null) {
            e = new Entry();
            e.greetFlow = true;
            e.dim = level.dimension();
            STATES.put(maid.getUUID(), e);
        }
        e.phase = phase;
        e.elapsed = 0;
        e.lastTickCount = maid.tickCount;
        broadcastAndMark(maid, e, level);
    }

    /** 接单动画结束 / 任务取消：立即停止动画（不播收尾）。 */
    public static void stop(EntityMaid maid) {
        if (maid == null) return;
        Entry removed = STATES.remove(maid.getUUID());
        if (removed == null) return;
        broadcastRaw(maid, -1, 0);
    }

    /** 新玩家开始追踪该女仆时，把当前段与已过 tick 补发给他。 */
    public static void syncTo(ServerPlayer player, EntityMaid maid) {
        if (player == null || maid == null) return;
        Entry e = STATES.get(maid.getUUID());
        if (e == null) return;
        ModMessages.INSTANCE.send(PacketDistributor.PLAYER.with(() -> player),
                new MaidTakeOrderSyncPacket(maid.getId(), e.phase.ordinal(), e.elapsed));
    }

    /**
     * 每服务端 tick 检查一次：只有女仆实体自己真实 tick 了（maid.tickCount 增长），本段进度才推进；
     * 时间停止等冻结实体的效果下 tickCount 不变，动画阶段也随之冻结。
     * 始终把当前段与已过 tick 发给客户端（同一 game tick 内只发一次）。
     */
    public static void tick(ServerLevel level) {
        if (STATES.isEmpty()) return;
        ResourceKey<Level> dim = level.dimension();
        long gameTime = level.getGameTime();
        Iterator<Map.Entry<UUID, Entry>> it = STATES.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Entry> map = it.next();
            Entry e = map.getValue();
            if (!dim.equals(e.dim)) continue;
            Entity entity = level.getEntity(map.getKey());
            if (!(entity instanceof EntityMaid)) {
                it.remove();
                continue;
            }
            EntityMaid maid = (EntityMaid) entity;
            if (!maid.isAlive()) {
                // 尸体不算接单中：通知客户端收起道具与姿态，避免残留在死亡动画上
                broadcastRaw(maid, -1, 0);
                it.remove();
                continue;
            }
            int tc = maid.tickCount;
            int delta = tc - e.lastTickCount;
            if (delta > 0) {
                // 正常 tick 差为 1；若实体重载等异常导致跳变，只按 1 tick 计，避免快进
                e.elapsed += Math.min(delta, 1);
                e.lastTickCount = tc;
            } else if (delta < 0) {
                e.lastTickCount = tc;
            }
            boolean transitioned = true;
            if (e.phase == Phase.INTRO && e.elapsed >= INTRO_TICKS) {
                e.phase = e.greetFlow ? Phase.WRITE : Phase.LOOP;
                e.elapsed = 0;
            } else if (e.phase == Phase.WRITE && e.elapsed >= WRITE_TICKS) {
                e.phase = Phase.OUTRO;
                e.elapsed = 0;
            } else if (e.phase == Phase.OUTRO && e.elapsed >= OUTRO_TICKS) {
                it.remove();
                broadcastRaw(maid, -1, 0);
                continue;
            } else {
                transitioned = false;
            }
            if (transitioned) {
                broadcastAndMark(maid, e, level);
            } else if (gameTime != e.lastSentGameTime) {
                // 每 tick 同步进度：冻结（时停/实体不 tick）时 elapsed 保持不变，
                // 客户端靠连续相同的 elapsed 判断定格；恢复后 elapsed 继续增长即恢复播放。
                broadcastAndMark(maid, e, level);
            }
        }
    }

    private static void broadcastAndMark(EntityMaid maid, Entry e, ServerLevel level) {
        e.lastSentGameTime = level.getGameTime();
        broadcast(maid, e.phase, e.elapsed);
    }

    private static void broadcast(EntityMaid maid, Phase phase, int elapsed) {
        broadcastRaw(maid, phase.ordinal(), elapsed);
    }

    private static void broadcastRaw(EntityMaid maid, int phaseOrd, int elapsed) {
        if (maid.level() == null || maid.level().isClientSide) return;
        ModMessages.INSTANCE.send(PacketDistributor.TRACKING_ENTITY.with(() -> maid),
                new MaidTakeOrderSyncPacket(maid.getId(), phaseOrd, elapsed));
    }
}
