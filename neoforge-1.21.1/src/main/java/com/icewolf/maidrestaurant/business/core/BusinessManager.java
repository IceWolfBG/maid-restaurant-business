package com.icewolf.maidrestaurant.business.core;

import com.icewolf.maidrestaurant.business.config.AutomationConfig;
import com.icewolf.maidrestaurant.business.util.Diag;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

/**
 * 自动化总调度：按固定节奏驱动各个 Bridge。
 *
 * <p><b>调度口径</b>：所有「每 N tick 跑一次」的判定都在<b>维度循环之外</b>做一次，命中后
 * 再遍历所有维度。历史实现把 {@code lastXTick = tickCounter} 写在维度循环<b>内部</b>，
 * 于是第一个维度跑完就把时间戳推到当前 tick，后面维度永远判定「间隔不足」——
 * 表现为<b>主世界餐厅一切正常，下界/自定义维度里的餐厅完全不动，且没有任何日志</b>。
 *
 * <p>每 tick 必须推进的部分（任务超时、点单铃 WALK_TARGET 续约）在维度循环里逐个维度走，
 * 各 Bridge 内部按维度隔离自己的状态。
 */
public class BusinessManager {
    private final MinecraftServer server;
    private long tickCounter = 0L;
    /** 各类自动化的调度间隔（tick）。 */
    private static final long DELAY_COOKING = 10L;
    private static final long DELAY_PACKAGING = 10L;
    private static final long DELAY_DELIVERY = 10L;
    private static final long DELAY_DISHWASH = 10L;
    private static final long DELAY_GREET = 10L;
    private static final long DELAY_FETCH = 10L;
    /** 女仆卡住自愈间隔（5 秒）。 */
    private static final long DELAY_STUCK_CHECK = 100L;
    private static final int STUCK_TASK_TIMEOUT = 300;

    private long lastCookingTick = -DELAY_COOKING;
    private long lastPackagingTick = -DELAY_PACKAGING;
    private long lastDeliveryTick = -DELAY_DELIVERY;
    private long lastDishwashTick = -DELAY_DISHWASH;
    private long lastGreetTick = -DELAY_GREET;
    private long lastFetchTick = -DELAY_FETCH;
    private long lastStuckCheckTick = -DELAY_STUCK_CHECK;

    /**
     * 维度 → 「操作台 → 归属打单机」。由 OrderBridge 每 10 tick 整体重建。
     *
     * <p><b>必须按维度分开</b>：重建是 {@code clear() + putAll(本维度结果)}，共用一张表时
     * 每个维度都会把别的维度刚建好的归属擦掉，只有一个维度能留下。
     */
    private final Map<String, Map<BlockPos, BlockPos>> counterToMachineByDim =
            new HashMap<String, Map<BlockPos, BlockPos>>();

    public BusinessManager(MinecraftServer server) {
        this.server = server;
        TaskManager.getInstance().setBusinessManager(this);
    }

    /** 取某维度的「操作台 → 打单机」映射（不存在时创建空表，供重建方直接 clear+putAll）。 */
    public Map<BlockPos, BlockPos> getCounterToMachine(ServerLevel level) {
        return this.counterToMachineByDim.computeIfAbsent(
                level.dimension().location().toString(), k -> new HashMap<BlockPos, BlockPos>());
    }

    public void tick(MinecraftServer server) {
        ++this.tickCounter;
        final long t = this.tickCounter;
        // 日志节流的时间源（只给 Diag 用，不参与业务判定）
        com.icewolf.maidrestaurant.business.util.Diag.setTick(t);

        // 每 tick 必须推进：任务超时检测（含自动接单）+ 点单铃召唤（WALK_TARGET 需要每 tick 续约）
        forEachLevel(server, "每tick", level -> {
            TaskManager.getInstance().tick(t, level);
            PlayerOrderBellBridge.tickActive(level);
            MaidTakeOrderState.tick(level);
        });

        // 每 5 秒：女仆卡住自愈（检测到就清，返回值只用于统计，不再留空 if）
        if (t - this.lastStuckCheckTick >= DELAY_STUCK_CHECK) {
            this.lastStuckCheckTick = t;
            forEachLevel(server, "卡住自愈", level -> {
                MaidUtils.checkAndResetStuckMaids(level, t, STUCK_TASK_TIMEOUT, 1.0);
                MaidUtils.checkAndResetIdleStuckMaids(level);
            });
        }

        // 每 0.5 秒：各自动化阶段。判定一次、遍历全部维度。
        if (t - this.lastCookingTick >= DELAY_COOKING) {
            this.lastCookingTick = t;
            forEachLevel(server, "烹饪", level -> CookingBridge.tickCooking(level, this));
        }
        boolean packDue = AutomationConfig.autoPack && t - this.lastPackagingTick >= DELAY_PACKAGING;
        java.util.List<Runnable> afterDelivery = packDue ? new java.util.ArrayList<>() : java.util.List.of();
        if (packDue) {
            this.lastPackagingTick = t;
            forEachLevel(server, "打包", level -> PackagingBridge.tickPackaging(level, this, afterDelivery));
        }
        if (AutomationConfig.waiterDeliver && t - this.lastDeliveryTick >= DELAY_DELIVERY) {
            this.lastDeliveryTick = t;
            forEachLevel(server, "配送", level -> DeliveryBridge.tickDelivery(level, this));
        }
        // In mood/smart mode, a finished meal gets a free waiter before a new plating job.
        for (Runnable start : afterDelivery) start.run();
        // 自动接单（重铸沉浸版）：到店接待 + 厨师取单入台
        if (AutomationConfig.autoAccept && t - this.lastGreetTick >= DELAY_GREET) {
            this.lastGreetTick = t;
            forEachLevel(server, "到店接待", level -> WalkInGreetBridge.tickGreet(level, this));
        }
        if (AutomationConfig.autoAccept && t - this.lastFetchTick >= DELAY_FETCH) {
            this.lastFetchTick = t;
            forEachLevel(server, "取单入台", level -> OrderFetchBridge.tickFetch(level, this));
        }
        if (AutomationConfig.autoWash && t - this.lastDishwashTick >= DELAY_DISHWASH) {
            this.lastDishwashTick = t;
            forEachLevel(server, "洗碗/补货", level -> {
                DishwashingBridge.tickDishwashing(level, this);
                RestockBridge.tickRestock(level, this);
            });
        }

        // 玩家订单托管：全局唯一账本，只在主世界统一扫描超时、退款
        try {
            PlayerOrderEscrow.get(server).tick(server, server.overworld());
        } catch (Throwable t2) {
            Diag.warnEvery("tick.escrow", 1200L, "Escrow tick error", t2);
        }
    }

    /**
     * 遍历全部维度执行一段逻辑：单维度异常只影响该维度，不打断其它维度与本 tick 的后续阶段。
     */
    private void forEachLevel(MinecraftServer server, String phase, Consumer<ServerLevel> action) {
        for (ServerLevel level : server.getAllLevels()) {
            try {
                action.accept(level);
            } catch (Throwable t) {
                Diag.warnEvery("tick.dimension", 1200L, "Business tick error in dimension {} ({})",
                        level.dimension().location(), phase, t);
            }
        }
    }

    public MinecraftServer getServer() {
        return this.server;
    }

    public long getTickCounter() {
        return this.tickCounter;
    }
}
