package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.DishwasherBlockEntity;
import cn.breezeth.ordertocook.block.entity.FoodPlateBlockEntity;
import cn.breezeth.ordertocook.block.entity.TakeoutBoxBlockEntity;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.block.entity.OrderClipBlockEntity;
import com.icewolf.maidrestaurant.business.config.PerformanceConfig;
import com.icewolf.maidrestaurant.business.util.Diag;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

/**
 * 中心化任务管理器
 * 负责管理所有自动化任务的状态、分配、超时检测和异常处理
 *
 * 任务状态流转：
 * PENDING（待处理）→ ASSIGNED（已分配）→ IN_PROGRESS（进行中）→ COMPLETED（已完成）
 *                          ↓
 *                      TIMEOUT（超时）→ 重试1次 → 仍失败则回到PENDING重新分配
 *                          ↓
 *                      FAILED（失败）→ 移除任务
 *
 * 注意：这里只管「侍者侧」的可取消任务（打包 / 配送 / 洗碗 / 收盘子 / 取单入台 / 补货 / 接待）。
 * 烹饪链在 0.3.0 起由独立派发层 + 本体 CookingRequestBus 承载，不再经过本表：
 * 烹饪一旦下锅不可取消，与这里的超时/重试/换女仆语义天然冲突。
 */
public class TaskManager {

    // 任务类型常量
    public static final String TYPE_PACKAGING = "packaging";
    public static final String TYPE_DELIVERY = "delivery";
    public static final String TYPE_DISHWASHING = "dishwashing";
    public static final String TYPE_COLLECT_PLATE = "collect_plate";
    public static final String TYPE_RESTOCK = "restock";
    public static final String TYPE_GREET = "greet";
    public static final String TYPE_FETCH_ORDER = "fetch_order";
    /** 玩家订单点单铃召唤：走到铃边等单 5s，再把订单落台/夹。 */
    public static final String TYPE_BELL_ORDER = "bell_order";

    // 任务状态
    public enum TaskStatus {
        PENDING,      // 待处理
        ASSIGNED,     // 已分配给女仆，女仆正在前往目标
        IN_PROGRESS,  // 女仆已到达目标，正在执行交互
        COMPLETED,    // 已完成
        TIMEOUT,      // 超时
        FAILED        // 失败
    }

    // 检测频率见 getCheckInterval()（safety.toml）
    // 任务超时时间（tick，20tick=1秒）。烹饪/备菜已不在本表，故无对应条目。
    private static final Map<String, Long> TIMEOUT_TICKS = new HashMap<>();
    static {
        TIMEOUT_TICKS.put(TYPE_PACKAGING, 600L);    // 30秒
        TIMEOUT_TICKS.put(TYPE_DELIVERY, 1200L);     // 60秒
        TIMEOUT_TICKS.put(TYPE_DISHWASHING, 1200L);   // 60秒
        TIMEOUT_TICKS.put(TYPE_COLLECT_PLATE, 300L);    // 15秒（收盘子很快）
        // 召唤走路 + 5s 等单 + 落单走路，给足 90s；低于此值会被误判卡住强制释放
        TIMEOUT_TICKS.put(TYPE_BELL_ORDER, 1800L);
    }

    /** 按任务类型取超时；优先读 safety.toml 的同名键，配置没有该类型时回落到上表的硬编码值。 */
    private static long getTaskTimeout(String taskType) {
        try {
            long configured = com.icewolf.maidrestaurant.business.config.TaskSafetyConfig.getTaskTimeout(taskType);
            if (configured > 0L) {
                return configured;
            }
        } catch (Throwable ignored) {
            // 配置未加载/读取失败时走硬编码表
        }
        return TIMEOUT_TICKS.getOrDefault(taskType, 1200L);
    }

    /** PENDING 任务无女仆领取的超时（safety.toml pendingTaskTimeout，默认30秒）。 */
    private static long getPendingTimeout() {
        try {
            return com.icewolf.maidrestaurant.business.config.TaskSafetyConfig.pendingTaskTimeout;
        } catch (Throwable t) {
            return 600L;
        }
    }

    /** 最大重试次数（safety.toml maxRetries，默认1）。 */
    private static int getMaxRetries() {
        try {
            return com.icewolf.maidrestaurant.business.config.TaskSafetyConfig.maxRetries;
        } catch (Throwable t) {
            return 1;
        }
    }

    /** 检测频率（safety.toml checkInterval，默认10tick=0.5秒）。 */
    private static long getCheckInterval() {
        try {
            return com.icewolf.maidrestaurant.business.config.TaskSafetyConfig.checkInterval;
        } catch (Throwable t) {
            return 10L;
        }
    }

    /** 激进卡住检测倍数（safety.toml stuckDetectionMultiplier，默认3.0）。 */
    private static double getStuckMultiplier() {
        try {
            return com.icewolf.maidrestaurant.business.config.TaskSafetyConfig.stuckDetectionMultiplier;
        } catch (Throwable t) {
            return 3.0D;
        }
    }

    // ASSIGNED状态超时时间（tick，20tick=1秒）
    // 如果任务处于ASSIGNED状态超过这个时间，说明女仆没有开始交互，自动失败重新分配
    // 从配置文件读取，默认600tick = 30秒
    private static long getAssignedTimeout() {
        try {
            return com.icewolf.maidrestaurant.business.config.TaskSafetyConfig.assignedTaskTimeout;
        } catch (Throwable t) {
            return 600L;
        }
    }

    // 最大重试次数见 getMaxRetries()（safety.toml）

    // ========== 性能调试计数器（仅 PerformanceConfig.debugPerformance=true 时累加，每100tick汇总后清零） ==========
    public static long perfStationScans = 0;      // 速递站找站扫描次数
    public static long perfStationChunks = 0;     // 找站扫描遍历的chunk数
    public static long perfStationBEs = 0;        // 找站扫描检查的BlockEntity数
    public static long perfStationScanNanos = 0;  // 找站扫描总耗时（纳秒）
    public static long perfSyncWould = 0;         // 旧逻辑（配送中每tick）本应发送的同步包数
    public static long perfSyncSent = 0;          // 降频后实际发送的同步包数
    public static long perfDishCacheHit = 0;      // 脏盘/盘子架走中心化缓存命中次数
    public static long perfDishFallback = 0;      // 脏盘/盘子架缓存未命中、回退立方扫描次数
    // tick 每个维度各调一次，而 static 计数器是全局合计；用该字段保证同一 gameTime 只汇总一次，避免三维度重复打印
    private static long lastPerfSummaryTick = -1L;

    // 任务信息
    public static class TaskInfo {
        public final String taskId;
        public final String taskType;
        public final BlockPos targetPos;
        public final BlockPos machinePos;
        int steps = -1; // Cache the shop training level for this task only.
        public final long createTime; // 任务创建时间
        public TaskStatus status;
        public UUID assignedMaid;
        public long assignTime;
        public long lastHeartbeat;
        public int retryCount;
        public Map<String, Object> data; // 额外数据（如订单信息、餐盘信息等）

        public TaskInfo(String taskId, String taskType, BlockPos targetPos, BlockPos machinePos, long createTime) {
            this.taskId = taskId;
            this.taskType = taskType;
            this.targetPos = targetPos;
            this.machinePos = machinePos;
            this.createTime = createTime;
            this.status = TaskStatus.PENDING;
            this.assignedMaid = null;
            this.assignTime = 0;
            this.lastHeartbeat = 0;
            this.retryCount = 0;
            this.data = new HashMap<>();
        }
    }

    // 单例
    private static TaskManager instance;

    // 所有任务（taskId -> TaskInfo）
    private final Map<String, TaskInfo> tasks = new HashMap<>();

    // 按目标位置索引的任务（用于快速查找某个位置是否有任务）
    private final Map<BlockPos, Set<String>> tasksByTarget = new HashMap<>();

    // 按女仆索引的任务（用于快速查找某个女仆正在执行的任务）
    private final Map<UUID, String> tasksByMaid = new HashMap<>();

    private long currentTick = 0;
    
    // BusinessManager引用，用于自动接单等功能
    private BusinessManager businessManager;

    // 各类检索缓存的重建间隔（tick）
    private static final long MAID_CACHE_INTERVAL = 10L;
    private static final long PLATE_CACHE_INTERVAL = 10L;
    /** 区域扫描间隔：一趟遍历同时重建脏盘/洗碗机/盘子架与挂单夹缓存（20 tick；多台机器按 10 tick 错峰）。 */
    private static final long SCAN_INTERVAL = 20L;
    /** 多台打单机错峰步长：新机器按 0 / 10 tick 两档分批到期，避免同一 tick 全店一起扫。 */
    private static final long SCAN_STAGGER_STEP = 10L;
    private static final int CLIP_Y_RANGE = 8; // 挂单夹归属的垂直搜索范围

    /**
     * 按维度隔离的一份检索缓存。
     *
     * <p><b>为什么必须按维度分</b>：这些缓存的更新口都接收 {@code ServerLevel}，但历史实现把它们
     * 存在单例的扁平字段里。主世界先扫描、下界后读取时，10 tick 内的节流会直接返回<b>另一个维度</b>
     * 的女仆/操作台/脏盘列表——表现为「在主世界开餐厅正常，下界餐厅的女仆被派去主世界的操作台」
     * 或干脆派不出人。改成每维度一份后，读写天然落在同一份数据上。
     *
     * <p>把 11 个散字段收进一个类，也让 {@link #clearAll()} / {@link #clearLevel} 只清一张表。
     */
    private static final class DimCache {
        long checkTick = 0L;
        List<com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid> maids = new ArrayList<>();
        long maidTick = 0L;
        List<BlockPos> countersWithPlates = new ArrayList<>();
        List<BlockPos> countersWithTakeoutBags = new ArrayList<>();
        long counterTick = 0L;
        Map<Long, List<BlockPos>> dirtyPlates = new HashMap<>();
        Map<Long, List<BlockPos>> dishwashers = new HashMap<>();
        Map<Long, List<BlockPos>> plateRacks = new HashMap<>();
        /** 上一轮激活打单机集合：用于判断是否需要重算挂单夹归属。 */
        Set<Long> knownActiveKeys = new HashSet<>();
        /** 每台机器下一次允许区域扫描的 tick（错峰调度）。 */
        Map<Long, Long> machineNextScanTick = new HashMap<>();
        /** 错峰分配计数：新机器交替分到 0 / 10 tick 两档。 */
        long scanStagger = 0L;
        /** 每台机器最近一次扫到的挂单夹候选（错峰扫描下按并集重算归属）。 */
        Map<Long, Set<BlockPos>> clipCandidatesByMachine = new HashMap<>();
        Map<Long, List<BlockPos>> emptyClips = new HashMap<>();
        Map<Long, List<BlockPos>> clipsWithOrder = new HashMap<>();
    }

    private final Map<String, DimCache> caches = new HashMap<>();

    private static String dimKey(ServerLevel level) {
        return level.dimension().location().toString();
    }

    private DimCache cache(ServerLevel level) {
        return caches.computeIfAbsent(dimKey(level), k -> new DimCache());
    }

    // ========== 任务失败退避（同一目标失败后 200tick 内不再重建同类任务，防止失败紧循环刷屏） ==========
    private final Map<String, Long> failureBackoffUntil = new HashMap<>();
    private static final long FAILURE_BACKOFF_TICKS = 200L; // 10秒

    private TaskManager() {}

    public static TaskManager getInstance() {
        if (instance == null) {
            instance = new TaskManager();
        }
        return instance;
    }

    /**
     * 服务器启动时丢弃单例：清除上一存档残留的任务、缓存与时间戳，
     * 下次 getInstance 时以全新状态重建（见 {@link RuntimeState}）。
     */
    public static void resetInstance() {
        instance = null;
    }

    /**
     * 设置BusinessManager引用，用于自动接单等功能
     */
    public void setBusinessManager(BusinessManager businessManager) {
        this.businessManager = businessManager;
    }

    // ========== 任务失败退避方法 ==========

    private static String backoffKey(String taskType, BlockPos targetPos) {
        return taskType + "@" + targetPos.asLong();
    }

    /** 登记一次失败退避：该目标在接下来 {@link #FAILURE_BACKOFF_TICKS} 内不再重建同类任务 */
    private void registerFailureBackoff(String taskType, BlockPos targetPos) {
        if (taskType == null || targetPos == null) return;
        failureBackoffUntil.put(backoffKey(taskType, targetPos), currentTick + FAILURE_BACKOFF_TICKS);
    }

    /** 判断该目标的同类任务是否仍处于失败退避冷却中 */
    private boolean isFailureBackoffActive(String taskType, BlockPos targetPos) {
        if (taskType == null || targetPos == null) return false;
        Long until = failureBackoffUntil.get(backoffKey(taskType, targetPos));
        return until != null && currentTick < until;
    }

    /**
     * 创建新任务
     * @return 任务ID，如果该位置已有同类型任务则返回null
     */
    public String createTask(String taskType, BlockPos targetPos, BlockPos machinePos) {
        // 检查该位置是否已有同类型的PENDING或ASSIGNED任务
        Set<String> existingTasks = tasksByTarget.get(targetPos);
        if (existingTasks != null) {
            for (String taskId : existingTasks) {
                TaskInfo task = tasks.get(taskId);
                if (task != null && task.taskType.equals(taskType) &&
                    (task.status == TaskStatus.PENDING || task.status == TaskStatus.ASSIGNED || task.status == TaskStatus.IN_PROGRESS)) {
                    // 已有同类型任务，不重复创建
                    return null;
                }
            }
        }

        // 失败退避：该目标刚失败过，冷却期内不再创建同类任务，避免失败紧循环刷屏
        if (isFailureBackoffActive(taskType, targetPos)) {
            return null;
        }

        String taskId = UUID.randomUUID().toString();
        TaskInfo task = new TaskInfo(taskId, taskType, targetPos, machinePos, currentTick);
        tasks.put(taskId, task);
        tasksByTarget.computeIfAbsent(targetPos, k -> new HashSet<>()).add(taskId);

        return taskId;
    }

    /**
     * 为女仆分配任务
     * @return 分配的任务，如果没有可用任务则返回null
     */
    public TaskInfo assignTask(UUID maidUUID, String taskType, ServerLevel level) {
        // 检查女仆是否已经有任务
        if (tasksByMaid.containsKey(maidUUID)) {
            return null;
        }

        // 查找该类型的PENDING任务
        TaskInfo bestTask = null;
        double bestDist = Double.MAX_VALUE;

        Entity maidEntity = level.getEntity(maidUUID);
        if (maidEntity == null) return null;

        for (TaskInfo task : tasks.values()) {
            if (!task.taskType.equals(taskType)) continue;
            if (task.status != TaskStatus.PENDING) continue;

            // 优先分配距离女仆最近的任务
            double dist = task.targetPos.distSqr(maidEntity.blockPosition());
            if (dist < bestDist) {
                bestDist = dist;
                bestTask = task;
            }
        }

        if (bestTask != null) {
            bestTask.status = TaskStatus.ASSIGNED;
            bestTask.assignedMaid = maidUUID;
            bestTask.assignTime = currentTick;
            bestTask.lastHeartbeat = currentTick;
            tasksByMaid.put(maidUUID, bestTask.taskId);
            String maidName = maidEntity != null ? maidEntity.getName().getString() : "unknown";
        }

        return bestTask;
    }

    /**
     * 把指定任务定向分配给指定女仆（烹饪任务按本订单选定的厨师分配，
     * 不使用全局“最近任务”，避免多个订单/厨具之间互相抢单）。
     * @return true 分配成功；false 表示女仆已有任务，或任务不存在/不是 PENDING（调用方应丢弃该任务）
     */
    public boolean assignSpecificTask(UUID maidUUID, String taskId) {
        if (maidUUID == null || taskId == null) return false;
        if (tasksByMaid.containsKey(maidUUID)) return false;
        TaskInfo task = tasks.get(taskId);
        if (task == null || task.status != TaskStatus.PENDING) return false;
        task.status = TaskStatus.ASSIGNED;
        task.assignedMaid = maidUUID;
        task.assignTime = currentTick;
        task.lastHeartbeat = currentTick;
        tasksByMaid.put(maidUUID, taskId);
        return true;
    }

    /**
     * 丢弃一个尚未交付执行的任务（如定向分配失败、放弃占位），清理索引。
     */
    public void discardTask(String taskId) {
        if (taskId == null) return;
        TaskInfo task = tasks.remove(taskId);
        if (task == null) return;
        Set<String> targetTasks = tasksByTarget.get(task.targetPos);
        if (targetTasks != null) {
            targetTasks.remove(taskId);
            if (targetTasks.isEmpty()) {
                tasksByTarget.remove(task.targetPos);
            }
        }
        task.status = TaskStatus.FAILED;
    }

    /**
     * 女仆开始执行交互（到达目标位置）
     */
    public void startInteraction(UUID maidUUID) {
        String taskId = tasksByMaid.get(maidUUID);
        if (taskId == null) return;
        TaskInfo task = tasks.get(taskId);
        if (task != null && task.status == TaskStatus.ASSIGNED) {
            task.status = TaskStatus.IN_PROGRESS;
            task.lastHeartbeat = currentTick;
        }
    }

    /**
     * 更新心跳（女仆在执行任务时定期调用）
     */
    public void heartbeat(UUID maidUUID, long currentTick) {
        String taskId = tasksByMaid.get(maidUUID);
        if (taskId == null) return;
        TaskInfo task = tasks.get(taskId);
        if (task != null) {
            task.lastHeartbeat = currentTick;
        }
    }

    /**
     * 完成任务
     */
    public void completeTask(UUID maidUUID) {
        String taskId = tasksByMaid.remove(maidUUID);
        if (taskId == null) return;
        TaskInfo task = tasks.remove(taskId);
        if (task != null) {
            Set<String> targetTasks = tasksByTarget.get(task.targetPos);
            if (targetTasks != null) {
                targetTasks.remove(taskId);
                if (targetTasks.isEmpty()) {
                    tasksByTarget.remove(task.targetPos);
                }
            }
            task.status = TaskStatus.COMPLETED;
        }
    }

    /**
     * 任务失败（如目标消失、验证失败等）
     */
    public void failTask(UUID maidUUID, String reason) {
        String taskId = tasksByMaid.get(maidUUID);
        if (taskId == null) return;
        tasksByMaid.remove(maidUUID);
        TaskInfo task = tasks.remove(taskId);
        if (task != null) {
            Set<String> targetTasks = tasksByTarget.get(task.targetPos);
            if (targetTasks != null) {
                targetTasks.remove(taskId);
                if (targetTasks.isEmpty()) {
                    tasksByTarget.remove(task.targetPos);
                }
            }
            task.status = TaskStatus.FAILED;
            // 登记失败退避：同一目标 200tick 内不再重建同类任务
            registerFailureBackoff(task.taskType, task.targetPos);
            long duration = currentTick - task.createTime;
            long sinceHeartbeat = currentTick - task.lastHeartbeat;
            Diag.flow("task.fail", "任务失败: id={} 类型={} 状态={} 女仆={} 目标={} 原因={} 已运行={}tick 最后心跳={}tick前", taskId, task.taskType, task.status, maidUUID, task.targetPos, reason, duration, sinceHeartbeat);
        }
    }

    TaskInfo currentTask(UUID maid) {
        TaskInfo task = tasks.get(tasksByMaid.get(maid));
        return task != null && (task.status == TaskStatus.ASSIGNED || task.status == TaskStatus.IN_PROGRESS) ? task : null;
    }

    /**
     * 检查某个位置是否有指定类型的任务在执行
     */
    public boolean hasTaskAt(BlockPos targetPos, String taskType) {
        Set<String> targetTasks = tasksByTarget.get(targetPos);
        if (targetTasks == null) return false;
        for (String taskId : targetTasks) {
            TaskInfo task = tasks.get(taskId);
            if (task != null && task.taskType.equals(taskType) &&
                (task.status == TaskStatus.PENDING || task.status == TaskStatus.ASSIGNED || task.status == TaskStatus.IN_PROGRESS)) {
                return true;
            }
        }
        return false;
    }

    public boolean hasMaidTask(UUID maidUUID) {
        // 先检查是否有卡住的任务，如果有就强制释放
        String taskId = tasksByMaid.get(maidUUID);
        if (taskId != null) {
            TaskInfo task = tasks.get(taskId);
            if (task != null && task.lastHeartbeat > 0 && currentTick > 0) {
                long timeout = getTaskTimeout(task.taskType);
                long stuckThreshold = (long)(timeout * 1.5); // 超过超时时间1.5倍视为卡住
                if (currentTick - task.lastHeartbeat > stuckThreshold) {
                    Diag.flow("task.stuck", "TaskManager: 女仆 {} 的任务 {} 卡住超过 {} tick（阈值{}），强制释放", maidUUID, taskId, currentTick - task.lastHeartbeat, stuckThreshold);
                    failTask(maidUUID, "任务卡住，强制释放");
                    return false;
                }
            }
        }
        return tasksByMaid.containsKey(maidUUID);
    }

    /**
     * 清理ASSIGNED状态超时的任务
     * 如果任务处于ASSIGNED状态超过ASSIGNED_TIMEOUT，说明女仆没有开始交互，自动失败重新分配
     */
    private void cleanupAssignedTimeoutTasks() {
        List<String> toFail = new ArrayList<>();
        for (TaskInfo task : tasks.values()) {
            if (task.status == TaskStatus.ASSIGNED && task.assignedMaid != null) {
                long assignedDuration = currentTick - task.assignTime;
                if (assignedDuration > getAssignedTimeout()) {
                    toFail.add(task.taskId);
                    Diag.flow("task.assigned_timeout", "[TaskManager] ASSIGNED任务超时: id={} 类型={} 女仆={} 分配时长={}tick（阈值{}），自动失败重新分配", task.taskId, task.taskType, task.assignedMaid, assignedDuration, getAssignedTimeout());
                }
            }
        }
        for (String taskId : toFail) {
            TaskInfo task = tasks.get(taskId);
            if (task != null && task.assignedMaid != null) {
                failTask(task.assignedMaid, "ASSIGNED状态超时，女仆未开始交互");
            }
        }
    }

    /**
     * 获取当前tick计数（供外部调用更新心跳）
     */
    public long getCurrentTick() {
        return currentTick;
    }

    /**
     * 超时检测和异常处理（每10tick调用一次）
     */
    public void tick(long currentTick, ServerLevel level) {
        this.currentTick = currentTick;

        // 性能调试：每1200tick（60秒）汇总一次扫描/同步/缓存统计（默认关闭，正常游玩零刷屏）。
        // tick 每个维度都会调用，static 计数器为全局合计，同一 gameTime 只汇总一次，避免三维度重复打印。
        if (PerformanceConfig.debugPerformance && currentTick > 0L && currentTick % 1200L == 0L
                && lastPerfSummaryTick != currentTick) {
            lastPerfSummaryTick = currentTick;
            Diag.debug("[性能调试] 近60秒: 速递站找站扫描{}次(遍历{}chunk/{}个BE/{}μs), 进度同步实际{}/理论{}包, 洗碗脏盘/架子缓存命中{}次/立方回退{}次",
                perfStationScans, perfStationChunks, perfStationBEs, perfStationScanNanos / 1000L,
                perfSyncSent, perfSyncWould, perfDishCacheHit, perfDishFallback);
            perfStationScans = 0; perfStationChunks = 0; perfStationBEs = 0; perfStationScanNanos = 0;
            perfSyncSent = 0; perfSyncWould = 0; perfDishCacheHit = 0; perfDishFallback = 0;
        }

        // 节流按维度独立：每个维度都要按自己的节奏跑一轮，不能互相顶掉
        DimCache dimCache = cache(level);
        if (currentTick - dimCache.checkTick < getCheckInterval()) return;
        dimCache.checkTick = currentTick;

        // 清理已过期的失败退避记录
        failureBackoffUntil.values().removeIf(until -> until <= currentTick);

        // 自动接单：集成到TaskManager中，每10tick检查一次，少一次监测
        if (businessManager != null) {
            try {
                OrderBridge.tickOrders(level, businessManager);
            } catch (Throwable t) {
                Diag.warnEvery("tick.auto_accept", 1200L, "TaskManager: 自动接单异常", t);
            }
        }

        // 区域扫描：一趟立方遍历同时重建脏盘/洗碗机/盘子架与挂单夹缓存，
        // 替代历史上两个方法各自把同一片区域再走一遍。
        try {
            scanMachineArea(level);
        } catch (Exception e) {
            Diag.warnEvery("tick.region_scan", 1200L, "TaskManager: 区域扫描异常", e);
        }

        // 清理ASSIGNED状态超时的任务（女仆未开始交互，自动失败重新分配）
        cleanupAssignedTimeoutTasks();

        List<String> toRemove = new ArrayList<>();
        List<TaskInfo> toReassign = new ArrayList<>();

        for (TaskInfo task : tasks.values()) {
            if (task.status == TaskStatus.COMPLETED || task.status == TaskStatus.FAILED) {
                toRemove.add(task.taskId);
                continue;
            }

            // PENDING任务超时检测：如果超过30秒没有女仆领取，自动移除
            if (task.status == TaskStatus.PENDING) {
                if (currentTick - task.createTime > getPendingTimeout()) {
                    Diag.flow("task.pending_timeout", "TaskManager: PENDING任务 {} 类型={} 超时（{}tick无女仆领取），自动移除", task.taskId, task.taskType, currentTick - task.createTime);
                    toRemove.add(task.taskId);
                }
                continue;
            }

            // 激进卡住检测：基于任务创建时间，即使心跳一直在更新，只要超过超时时间的3倍就强制释放
            // 这是为了处理心跳正常但任务实际卡住的情况（比如女仆一直在移动但永远到不了目标）
            long timeout = getTaskTimeout(task.taskType);
            long hardStuckThreshold = (long) (timeout * getStuckMultiplier());
            if (task.createTime > 0 && currentTick - task.createTime > hardStuckThreshold) {
                Diag.flow("task.hard_stuck", "TaskManager: 任务 {} 类型={} 激进卡住检测触发（创建后{}tick超过阈值{}），强制释放，分配女仆={}", task.taskId, task.taskType, currentTick - task.createTime, hardStuckThreshold, task.assignedMaid);
                // 强制释放
                if (task.assignedMaid != null) {
                    tasksByMaid.remove(task.assignedMaid);
                    // 重置卡住的女仆状态
                    Entity maidEntity = level.getEntity(task.assignedMaid);
                    if (maidEntity != null && maidEntity instanceof com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid) {
                        MaidUtils.resetMaidState(level, (com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid) maidEntity);
                    }
                }
                toRemove.add(task.taskId);
                continue;
            }

            // 检查超时（基于心跳）
            if (currentTick - task.lastHeartbeat > timeout) {
                Diag.flow("task.no_heartbeat", "TaskManager: 任务 {} 类型={} 超时（{}tick无心跳），重试次数={}", task.taskId, task.taskType, currentTick - task.lastHeartbeat, task.retryCount);

                if (task.retryCount < getMaxRetries()) {
                    // 重试：让原女仆重新执行
                    task.retryCount++;
                    task.status = TaskStatus.PENDING;
                    if (task.assignedMaid != null) {
                        tasksByMaid.remove(task.assignedMaid);
                    }
                    task.assignedMaid = null;
                    task.assignTime = 0;
                    task.lastHeartbeat = 0;
                    toReassign.add(task);
                } else {
                    // 重试次数用完，标记失败并重新分配（回到PENDING，让其他女仆尝试）
                    task.status = TaskStatus.PENDING;
                    task.retryCount = 0; // 重置重试次数，让新女仆有机会尝试
                    if (task.assignedMaid != null) {
                        tasksByMaid.remove(task.assignedMaid);
                        // 重置卡住的女仆状态
                        Entity maidEntity = level.getEntity(task.assignedMaid);
                        if (maidEntity != null && maidEntity instanceof com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid) {
                            MaidUtils.resetMaidState(level, (com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid) maidEntity);
                        }
                    }
                    task.assignedMaid = null;
                    task.assignTime = 0;
                    task.lastHeartbeat = 0;
                }
            }
        }

        // 清理已完成/失败的任务
        for (String taskId : toRemove) {
            TaskInfo task = tasks.remove(taskId);
            if (task != null) {
                Set<String> targetTasks = tasksByTarget.get(task.targetPos);
                if (targetTasks != null) {
                    targetTasks.remove(taskId);
                    if (targetTasks.isEmpty()) {
                        tasksByTarget.remove(task.targetPos);
                    }
                }
            }
        }

        // 重新分配的任务会在下一次assignTask调用时被分配
    }

    /**
     * 获取缓存的女仆列表（中心化检索，避免各个Bridge重复获取所有女仆）
     * 每10tick更新一次缓存
     */
    public List<com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid> getCachedMaids(ServerLevel level) {
        DimCache c = cache(level);
        if (currentTick - c.maidTick >= MAID_CACHE_INTERVAL || c.maids.isEmpty()) {
            // 以激活的打单机为中心搜索女仆，避免以(0,0,0)为中心导致远距离打单机的女仆被遗漏
            Set<BlockPos> activatedMachines = ActivationCache.getActivatedMachines(level);
            Set<UUID> maidUUIDs = new HashSet<>();
            List<com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid> result = new ArrayList<>();
            int range = PerformanceConfig.dishScanRange;
            int yRange = 32;
            
            if (activatedMachines.isEmpty()) {
                // 无激活打单机时不会派发任何任务，无需检索女仆；
                // 原先以世界出生点为中心 ±2000 的超大范围实体扫描扫到也不派发，纯耗性能，已移除。
                result = new ArrayList<>();
            } else {
                for (BlockPos machinePos : activatedMachines) {
                    if (machinePos == null) continue;
                    AABB aabb = new AABB(
                        machinePos.getX() - range, machinePos.getY() - yRange, machinePos.getZ() - range,
                        machinePos.getX() + range, machinePos.getY() + yRange, machinePos.getZ() + range
                    );
                    List<com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid> maids = 
                        level.getEntitiesOfClass(com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid.class, aabb);
                    for (com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid maid : maids) {
                        if (maid != null && maid.isAlive() && maidUUIDs.add(maid.getUUID())) {
                            result.add(maid);
                        }
                    }
                }
            }
            c.maids = result;
            c.maidTick = currentTick;
        }
        return c.maids;
    }
    
    /**
     * 获取指定打单机周围的缓存女仆列表（避免女仆跑到别的打单机去工作）
     */
    public List<com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid> getCachedMaidsForMachine(ServerLevel level, BlockPos machinePos) {
        List<com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid> allMaids = getCachedMaids(level);
        List<com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid> result = new ArrayList<>();
        int range = PerformanceConfig.dishScanRange;
        int rangeSqr = range * range;
        for (com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid maid : allMaids) {
            if (maid == null || !maid.isAlive()) continue;
            if (maid.blockPosition().distSqr(machinePos) <= rangeSqr) {
                result.add(maid);
            }
        }
        return result;
    }

    /**
     * 获取缓存的带餐盘的操作台列表（中心化检索，避免每个女仆重复遍历区块）
     * 每10tick更新一次。数据源为 BusinessManager 的"操作台->激活打单机"映射，
     * 只遍历本店已绑定的操作台、各查一次 above()，不做区块级方块实体扫描；
     * 待配送餐盘在 OTC 中固定生成于操作台正上方 above()。
     * DeliveryBridge 在缓存为空/未命中时仍保留原 chunk 扫描兜底，不会因缓存漏判而不配送。
     */
    public List<BlockPos> getCachedCountersWithPlates(ServerLevel level) {
        DimCache c = cache(level);
        ensureCounterCaches(level, c);
        return c.countersWithPlates;
    }

    /**
     * 获取缓存的带外卖袋的操作台列表（中心化检索，避免每个侍者重复遍历区块）。
     * 与餐盘缓存同源、同一轮扫描产出，见 {@link #ensureCounterCaches}。
     */
    public List<BlockPos> getCachedCountersWithTakeoutBags(ServerLevel level) {
        DimCache c = cache(level);
        ensureCounterCaches(level, c);
        return c.countersWithTakeoutBags;
    }

    /**
     * 重建「带餐盘 / 带外卖袋」两张操作台缓存（每维度 10 tick 一次）。
     *
     * <p>两者扫的是<b>同一批</b>操作台、只看 {@code above()} 那一个方块，历史实现分成两个方法各扫一遍，
     * 相当于同一批方块实体每 10 tick 被查两次；这里一次遍历同时判定，顺便少一次节流字段。
     * 餐盘在 OTC 中固定生成于操作台正上方；外卖袋判定复用 DeliveryBridge 已验证的反射读取。
     */
    private void ensureCounterCaches(ServerLevel level, DimCache c) {
        if (currentTick - c.counterTick < PLATE_CACHE_INTERVAL) return;
        c.counterTick = currentTick;
        List<BlockPos> plates = new ArrayList<>();
        List<BlockPos> bags = new ArrayList<>();
        try {
            if (businessManager != null) {
                // 只统计本维度激活打单机绑定的操作台（按打单机隔离，不跨维度/不扫未激活机器）
                Set<BlockPos> active = ActivationCache.getActivatedMachines(level);
                for (Map.Entry<BlockPos, BlockPos> entry : businessManager.getCounterToMachine(level).entrySet()) {
                    BlockPos counter = entry.getKey();
                    BlockPos machine = entry.getValue();
                    if (counter == null || machine == null || !active.contains(machine)) continue;
                    if (!(level.getBlockEntity(counter) instanceof TakeoutBoxBlockEntity)) continue;
                    BlockEntity aboveBe = level.getBlockEntity(counter.above());
                    if (aboveBe instanceof FoodPlateBlockEntity plate) {
                        if (!plate.getPlateStack().isEmpty()) plates.add(counter.immutable());
                    } else if (aboveBe != null) {
                        String className = aboveBe.getClass().getSimpleName();
                        if (className.contains("Takeout") || className.contains("Bag")) {
                            ItemStack bagStack = DeliveryBridge.getTakeoutBagStack(aboveBe);
                            if (!bagStack.isEmpty() && DeliveryBridge.isTakeoutBag(bagStack)) {
                                bags.add(counter.immutable());
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            Diag.warnEvery("tick.counter_cache", 1200L, "TaskManager: 操作台缓存更新异常", e);
        }
        c.countersWithPlates = plates;
        c.countersWithTakeoutBags = bags;
    }

    /**
     * 打单机周围区域扫描：<b>一趟</b>立方遍历同时重建脏盘 / 洗碗机 / 盘子架与挂单夹缓存。
     *
     * <p>历史实现是 {@code ensureDishCaches} 与 {@code ensureClipCaches} 各自
     * {@code BlockPos.betweenClosed} 一遍同一片水平区域（垂直范围 4 与 8），
     * 同一格要读两次 {@code BlockState}，且每格都伴随 {@code getClass().getName().contains(...)}。
     * 合并后空气直接跳过、普通方块不取 BlockEntity，方块分类与整数属性走 {@link WorldScan} 的
     * Block 级缓存。挂单夹仍按「先收集候选、再归给水平最近的机器」两步，保证一个夹只属于一台机器。
     */
    private void scanMachineArea(ServerLevel level) {
        DimCache c = cache(level);
        try {
            final int flatRange = PerformanceConfig.dishScanRange;
            final int plateY = 4;
            final int vRange = Math.max(plateY, CLIP_Y_RANGE);

            Set<BlockPos> active = ActivationCache.getActivatedMachines(level);
            Set<Long> activeKeys = new HashSet<>();
            for (BlockPos m : active) activeKeys.add(m.asLong());
            c.dirtyPlates.keySet().retainAll(activeKeys);
            c.dishwashers.keySet().retainAll(activeKeys);
            c.plateRacks.keySet().retainAll(activeKeys);
            c.clipCandidatesByMachine.keySet().retainAll(activeKeys);
            c.machineNextScanTick.keySet().retainAll(activeKeys);
            boolean topologyChanged = !c.knownActiveKeys.equals(activeKeys);
            if (topologyChanged) {
                c.knownActiveKeys = new HashSet<>(activeKeys);
            }

            boolean anyDue = false;
            for (BlockPos machinePos : active) {
                long key = machinePos.asLong();
                Long next = c.machineNextScanTick.get(key);
                if (next == null) {
                    // 首次见到：新机器按 0 / 10 tick 两档错开，之后每 20 tick 扫一次
                    long offset = (c.scanStagger++ & 1L) * SCAN_STAGGER_STEP;
                    next = currentTick + offset;
                    c.machineNextScanTick.put(key, next);
                }
                if (currentTick < next) continue;
                anyDue = true;
                c.machineNextScanTick.put(key, currentTick + SCAN_INTERVAL);

                List<BlockPos> dirty = new ArrayList<>();
                List<BlockPos> washers = new ArrayList<>();
                List<BlockPos> racks = new ArrayList<>();
                Set<BlockPos> clips = new HashSet<>();

                for (BlockPos pos : BlockPos.betweenClosed(
                        machinePos.offset(-flatRange, -vRange, -flatRange),
                        machinePos.offset(flatRange, vRange, flatRange))) {
                    // 先按偏移判定这格参与哪份缓存：垂直 5~8 层只对挂单夹有意义，
                    // 超出两份缓存范围的格连加载判断都不做。
                    int dx = Math.abs(pos.getX() - machinePos.getX());
                    int dy = Math.abs(pos.getY() - machinePos.getY());
                    int dz = Math.abs(pos.getZ() - machinePos.getZ());
                    boolean inDish = dx <= flatRange && dz <= flatRange && dy <= plateY;
                    boolean inClip = dx <= flatRange && dz <= flatRange && dy <= CLIP_Y_RANGE;
                    if (!inDish && !inClip) continue;
                    // 只扫描已加载区块：绝不因为区域扫描触发区块加载/生成
                    if (!level.isLoaded(pos)) continue;

                    BlockState state = level.getBlockState(pos);
                    // 空气占绝大多数格：直接跳过
                    if (state.isAir()) continue;

                    // 没有方块实体的方块不必走区块的 BE 查找
                    BlockEntity be = state.hasBlockEntity() ? level.getBlockEntity(pos) : null;

                    if (inDish) {
                        int kind = WorldScan.kind(state.getBlock());
                        if (kind == WorldScan.KIND_FOOD_PLATE) {
                            if (DishwashingBridge.isDirtyStage(state)) dirty.add(pos.immutable());
                        } else if (kind == WorldScan.KIND_PLATE_SHELF) {
                            if (isPlateRackAvailable(state)) racks.add(pos.immutable());
                        }
                        if (be instanceof DishwasherBlockEntity) washers.add(pos.immutable());
                    }
                    if (inClip && be instanceof OrderClipBlockEntity) {
                        clips.add(pos.immutable());
                    }
                }

                c.dirtyPlates.put(key, dirty);
                c.dishwashers.put(key, washers);
                c.plateRacks.put(key, racks);
                c.clipCandidatesByMachine.put(key, clips);
            }

            // 只有到点扫过机器或激活机器集合变化时才重算挂单夹归属（每 10t getter 调用不重复分配）
            if (!anyDue && !topologyChanged) return;

            // 每个夹归给合格范围内水平距离最近的机器（一个夹只归一台，不跨店重复挂单）。
            // 候选来自各机器最近一次扫描的并集，保证错峰时跨店归属不变。
            Set<BlockPos> allClips = new HashSet<>();
            for (Set<BlockPos> s : c.clipCandidatesByMachine.values()) {
                allClips.addAll(s);
            }
            Map<Long, List<BlockPos>> emptyMap = new HashMap<>();
            Map<Long, List<BlockPos>> filledMap = new HashMap<>();
            for (BlockPos m : active) {
                emptyMap.put(m.asLong(), new ArrayList<>());
                filledMap.put(m.asLong(), new ArrayList<>());
            }
            for (BlockPos clipPos : allClips) {
                if (!level.isLoaded(clipPos)) continue;
                if (!(level.getBlockEntity(clipPos) instanceof OrderClipBlockEntity clip)) continue;
                BlockPos nearest = null;
                double bestDist = Double.MAX_VALUE;
                for (BlockPos m : active) {
                    int dx = Math.abs(clipPos.getX() - m.getX());
                    int dy = Math.abs(clipPos.getY() - m.getY());
                    int dz = Math.abs(clipPos.getZ() - m.getZ());
                    if (dx > flatRange || dz > flatRange || dy > CLIP_Y_RANGE) continue;
                    double dist = (double) dx * dx + (double) dz * dz;
                    if (dist < bestDist) {
                        bestDist = dist;
                        nearest = m;
                    }
                }
                if (nearest == null) continue;
                if (clip.isEmpty()) {
                    emptyMap.get(nearest.asLong()).add(clipPos);
                } else {
                    filledMap.get(nearest.asLong()).add(clipPos);
                }
            }
            c.emptyClips.clear();
            c.emptyClips.putAll(emptyMap);
            c.clipsWithOrder.clear();
            c.clipsWithOrder.putAll(filledMap);
        } catch (Exception e) {
            Diag.warnEvery("tick.region_scan", 1200L, "TaskManager: 区域扫描异常", e);
        }
    }

    /** 女仆重找脏盘/盘子架时的垂直检索半高：留两层余量，避免女仆在夹层/二楼时找不到同店盘子。 */
    private static final int DISH_SEARCH_Y = 8;

    /** 获取指定打单机周围缓存的脏盘位置（中心化检索，20tick错峰更新） */
    public List<BlockPos> getCachedDirtyPlates(ServerLevel level, BlockPos machinePos) {
        scanMachineArea(level);
        List<BlockPos> r = cache(level).dirtyPlates.get(machinePos.asLong());
        return r != null ? r : java.util.Collections.emptyList();
    }

    /** 获取指定打单机周围缓存的洗碗机位置（中心化检索，20tick错峰更新） */
    public List<BlockPos> getCachedDishwashers(ServerLevel level, BlockPos machinePos) {
        scanMachineArea(level);
        List<BlockPos> r = cache(level).dishwashers.get(machinePos.asLong());
        return r != null ? r : java.util.Collections.emptyList();
    }

    /** 判断盘子架是否还能放干净盘子（plates 属性<18；无该属性视为可放），与原实时扫描判定一致 */
    private static boolean isPlateRackAvailable(BlockState state) {
        try {
            net.minecraft.world.level.block.state.properties.IntegerProperty plates = WorldScan.intProperty(state, "plates");
            if (plates != null) {
                return ((Integer) state.getValue(plates)).intValue() < 18;
            }
            return true;
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * 从中心化洗碗缓存求离女仆最近的脏盘，替代每个女仆各自立方扫描。
     * 检索窗口必须覆盖派单半径：{@code DISH_SEARCH_Y=8}，水平取 {@code dishScanRange}（默认24）。
     * 旧版写死水平 12，和 {@code scanAndStartCollectTasks} 的 24 格派单半径不一致：女仆在 12~24 格
     * 外接到收盘任务后自己重找目标必然返回 null，任务当场结束——表现就是「冒了收盘气泡却原地不动」。
     */
    public BlockPos getNearestCachedDirtyPlate(ServerLevel level, EntityMaid maid) {
        scanMachineArea(level);
        BlockPos center = maid.blockPosition();
        double mx = maid.getX(), my = maid.getY(), mz = maid.getZ();
        int h = PerformanceConfig.dishScanRange;
        int v = DISH_SEARCH_Y;
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;
        for (List<BlockPos> list : cache(level).dirtyPlates.values()) {
            for (BlockPos pos : list) {
                // 范围外目标车万女仆不会执行：不做这一步会派到走不到的盘子，原地站到超时
                if (!MaidUtils.isWithinMaidRange(maid, pos)) continue;
                if (pos.getX() < center.getX() - h || pos.getX() > center.getX() + h) continue;
                if (pos.getY() < center.getY() - v || pos.getY() > center.getY() + v) continue;
                if (pos.getZ() < center.getZ() - h || pos.getZ() > center.getZ() + h) continue;
                double dx = pos.getX() + 0.5 - mx;
                double dy = pos.getY() + 0.5 - my;
                double dz = pos.getZ() + 0.5 - mz;
                double d = dx * dx + dy * dy + dz * dz;
                if (d < minDist) { minDist = d; nearest = pos.immutable(); }
            }
        }
        return nearest;
    }

    /**
     * 从中心化缓存求离女仆最近、仍可放盘子的架子，替代每个女仆各自立方扫描。
     * 检索窗口与脏盘同源（水平 dishScanRange、垂直 DISH_SEARCH_Y），避免洗完盘后盘子架离女仆
     * 稍远就「找不到盘子架」把干净盘留在背包里。
     */
    public BlockPos getNearestCachedPlateRack(ServerLevel level, EntityMaid maid) {
        scanMachineArea(level);
        BlockPos center = maid.blockPosition();
        double mx = maid.getX(), my = maid.getY(), mz = maid.getZ();
        int h = PerformanceConfig.dishScanRange;
        int v = DISH_SEARCH_Y;
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;
        for (List<BlockPos> list : cache(level).plateRacks.values()) {
            for (BlockPos pos : list) {
                if (!MaidUtils.isWithinMaidRange(maid, pos)) continue;
                if (pos.getX() < center.getX() - h || pos.getX() > center.getX() + h) continue;
                if (pos.getY() < center.getY() - v || pos.getY() > center.getY() + v) continue;
                if (pos.getZ() < center.getZ() - h || pos.getZ() > center.getZ() + h) continue;
                double dx = pos.getX() + 0.5 - mx;
                double dy = pos.getY() + 0.5 - my;
                double dz = pos.getZ() + 0.5 - mz;
                double d = dx * dx + dy * dy + dz * dz;
                if (d < minDist) { minDist = d; nearest = pos.immutable(); }
            }
        }
        return nearest;
    }

    /** 获取指定打单机周围缓存的空挂单夹位置（可夹新订单，20tick错峰更新） */
    public List<BlockPos> getCachedEmptyClips(ServerLevel level, BlockPos machinePos) {
        scanMachineArea(level);
        List<BlockPos> r = cache(level).emptyClips.get(machinePos.asLong());
        return r != null ? r : java.util.Collections.emptyList();
    }

    /** 获取指定打单机周围缓存的、已夹订单待取走入台的挂单夹位置（20tick错峰更新） */
    public List<BlockPos> getCachedClipsWithOrder(ServerLevel level, BlockPos machinePos) {
        scanMachineArea(level);
        List<BlockPos> r = cache(level).clipsWithOrder.get(machinePos.asLong());
        return r != null ? r : java.util.Collections.emptyList();
    }


    /**
     * 清理所有任务与全部维度的检索缓存（服务端停止 / 切换存档时）。
     */
    public void clearAll() {
        tasks.clear();
        tasksByTarget.clear();
        tasksByMaid.clear();
        caches.clear();
        failureBackoffUntil.clear();
    }

    /**
     * 只清某个维度的检索缓存（维度卸载时）：任务表是全局的，不随单个维度卸载而丢弃，
     * 但女仆/操作台/脏盘这些按维度缓存必须一起走，否则维度重新加载后读到的还是旧方块位置。
     */
    public void clearLevel(ServerLevel level) {
        if (level != null) {
            caches.remove(dimKey(level));
        }
    }
}
