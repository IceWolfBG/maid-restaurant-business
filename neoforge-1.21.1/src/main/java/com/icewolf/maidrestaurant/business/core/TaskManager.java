package com.icewolf.maidrestaurant.business.core;


import cn.breezeth.ordertocook.block.entity.FoodPlateBlockEntity;
import cn.breezeth.ordertocook.block.entity.TakeoutBoxBlockEntity;
import cn.breezeth.ordertocook.block.entity.DishwasherBlockEntity;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import com.icewolf.maidrestaurant.business.block.OrderClipBlock;
import com.icewolf.maidrestaurant.business.block.entity.OrderClipBlockEntity;
import com.icewolf.maidrestaurant.business.config.AutomationConfig;
import com.icewolf.maidrestaurant.business.config.GameplayConfig;
import com.icewolf.maidrestaurant.business.config.PerformanceConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;

import java.util.*;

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
    // 任务超时时间（tick，20tick=1秒）。
    // 烹饪/备菜已不在本表：烹饪链由女仆餐厅本体 0.5.x 的厨师行为接管（下锅后不可取消），
    // 与这张「可取消、可换女仆」的侍者任务表语义冲突，故不登记。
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

    // ===== 性能调试计数器（仅 PerformanceConfig.debugPerformance=true 时统计，每5秒汇总清零）=====
    public static long perfStationScans = 0;      // 速递站找站区块扫描次数
    public static long perfStationChunks = 0;     // 找站遍历的chunk数
    public static long perfStationBEs = 0;        // 找站检查的方块实体数
    public static long perfStationScanNanos = 0;  // 找站累计耗时（纳秒）
    public static long perfSyncWould = 0;         // 旧逻辑配送中本应每tick同步的次数
    public static long perfSyncSent = 0;          // 降频后实际同步次数
    public static long perfDishCacheHit = 0;      // 洗碗走中心化缓存命中次数
    public static long perfDishFallback = 0;      // 洗碗缓存未命中回退立方扫描次数
    // tick 每个维度各调一次，而 static 计数器是全局合计；用该字段保证同一 gameTime 只汇总一次，避免三维度重复打印
    private static long lastPerfSummaryTick = -1L;

    // 任务信息
    public static class TaskInfo {
        public final String taskId;
        public final String taskType;
        public final BlockPos targetPos;
        public final BlockPos machinePos;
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
    private static final long DELIVERY_CACHE_INTERVAL = 10L;
    private static final long DISH_CACHE_INTERVAL = 10L;
    private static final long CONTAINER_CACHE_INTERVAL = 10L;
    private static final long CLIP_CACHE_INTERVAL = 10L;
    private static final int CLIP_Y_RANGE = 8; // 挂单夹归属的垂直搜索范围

    /**
     * 按维度隔离的一份检索缓存。
     *
     * <p>这些缓存的更新口都接收 {@code ServerLevel}，但历史实现把它们存在单例的扁平字段里：
     * 主世界先扫描、下界后读取时，10 tick 内的节流会直接返回<b>另一个维度</b>的列表——
     * 表现为「下界餐厅的女仆被派去主世界的操作台」或干脆派不出人。改成每维度一份后读写同源。
     */
    private static final class DimCache {
        long checkTick = 0L;
        List<com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid> maids = new ArrayList<>();
        long maidTick = 0L;
        List<BlockPos> countersWithPlates = new ArrayList<>();
        List<BlockPos> countersWithTakeoutBags = new ArrayList<>();
        long deliveryTick = 0L;
        Map<Long, List<BlockPos>> dirtyPlates = new HashMap<>();
        Map<Long, List<BlockPos>> dishwashers = new HashMap<>();
        Map<Long, List<BlockPos>> plateRacks = new HashMap<>();
        long dishTick = 0L;
        Map<Long, List<BlockPos>> containers = new HashMap<>();
        Map<Long, List<BlockPos>> countersAndFridges = new HashMap<>();
        long containerTick = 0L;
        Map<Long, List<BlockPos>> emptyClips = new HashMap<>();
        Map<Long, List<BlockPos>> clipsWithOrder = new HashMap<>();
        long clipTick = 0L;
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
     * 丢弃一个尚未交付执行的任务（如定向分配失败、放弃占位），清理索引并释放其厨具占用。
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
            long duration = currentTick - task.createTime;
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
            MaidRestaurantBusiness.LOGGER.warn("任务失败: id={} 类型={} 状态={} 女仆={} 目标={} 原因={} 已运行={}tick 最后心跳={}tick前",
                taskId, task.taskType, task.status, maidUUID, task.targetPos, reason, duration, sinceHeartbeat);
        }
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

    /**
     * 获取女仆当前正在执行的任务
     */
    public TaskInfo getMaidTask(UUID maidUUID) {
        String taskId = tasksByMaid.get(maidUUID);
        if (taskId == null) return null;
        return tasks.get(taskId);
    }

    /**
     * 根据任务ID获取任务信息
     */
    public TaskInfo getTask(String taskId) {
        if (taskId == null) return null;
        return tasks.get(taskId);
    }

    /**
     * 检查女仆是否有任务在执行
     * 注意：会自动清理卡住超过超时时间1.5倍的任务，避免女仆永远无法分配新任务
     */
    public boolean hasMaidTask(UUID maidUUID) {
        // 先检查是否有卡住的任务，如果有就强制释放
        String taskId = tasksByMaid.get(maidUUID);
        if (taskId != null) {
            TaskInfo task = tasks.get(taskId);
            if (task != null && task.lastHeartbeat > 0 && currentTick > 0) {
                long timeout = getTaskTimeout(task.taskType);
                long stuckThreshold = (long)(timeout * 1.5); // 超过超时时间1.5倍视为卡住
                if (currentTick - task.lastHeartbeat > stuckThreshold) {
                    MaidRestaurantBusiness.LOGGER.warn("TaskManager: 女仆 {} 的任务 {} 卡住超过 {} tick（阈值{}），强制释放",
                        maidUUID, taskId, currentTick - task.lastHeartbeat, stuckThreshold);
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
                    MaidRestaurantBusiness.LOGGER.warn("[TaskManager] ASSIGNED任务超时: id={} 类型={} 女仆={} 分配时长={}tick（阈值{}），自动失败重新分配",
                        task.taskId, task.taskType, task.assignedMaid, assignedDuration, getAssignedTimeout());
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

        // 性能调试：每100tick（5秒）汇总一次（放在CHECK_INTERVAL节流之前，保证非扫描tick也能打印）。
        // tick 每个维度都会调用，static 计数器为全局合计，同一 gameTime 只汇总一次，避免三维度重复打印。
        if (PerformanceConfig.debugPerformance && currentTick > 0 && currentTick % 100L == 0L
                && lastPerfSummaryTick != currentTick) {
            lastPerfSummaryTick = currentTick;
            MaidRestaurantBusiness.LOGGER.info("[性能调试] 近5秒: 速递站找站扫描={}次(遍历chunk={},方块实体={},耗时={}ms), 同步应发={}/实发={}, 洗碗缓存命中={}/回退立方扫描={}",
                perfStationScans, perfStationChunks, perfStationBEs,
                String.format("%.3f", perfStationScanNanos / 1_000_000.0),
                perfSyncWould, perfSyncSent, perfDishCacheHit, perfDishFallback);
            perfStationScans = perfStationChunks = perfStationBEs = 0;
            perfStationScanNanos = 0;
            perfSyncWould = perfSyncSent = 0;
            perfDishCacheHit = perfDishFallback = 0;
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
                MaidRestaurantBusiness.LOGGER.error("TaskManager: 自动接单异常", t);
            }
        }

        // 更新洗碗相关缓存（脏盘子、洗碗机），统一扫描，避免DishwashingBridge重复扫描
        try {
            updateDishCaches(level);
        } catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.error("TaskManager: 更新洗碗缓存异常", t);
        }

        // 更新容器缓存（所有容器、操作台和冰箱），统一扫描，避免OrderBridge重复扫描
        try {
            updateContainerCaches(level);
        } catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.error("TaskManager: 更新容器缓存异常", t);
        }

        // 更新配送缓存（带餐盘的操作台、带外卖袋的操作台），统一扫描，避免DeliveryBridge重复扫描
        try {
            updateDeliveryCaches(level);
        } catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.error("TaskManager: 更新配送缓存异常", t);
        }

        // 更新挂单夹缓存（空夹 / 有单夹），按激活打单机隔离，统一扫描避免WalkIn/OrderFetch重复扫描
        try {
            ensureClipCaches(level);
        } catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.error("TaskManager: 更新挂单夹缓存异常", t);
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
                    MaidRestaurantBusiness.LOGGER.warn("TaskManager: PENDING任务 {} 类型={} 超时（{}tick无女仆领取），自动移除",
                        task.taskId, task.taskType, currentTick - task.createTime);
                    toRemove.add(task.taskId);
                }
                continue;
            }

            // 激进卡住检测：基于任务创建时间，即使心跳一直在更新，只要超过超时时间的3倍就强制释放
            // 这是为了处理心跳正常但任务实际卡住的情况（比如女仆一直在移动但永远到不了目标）
            long timeout = getTaskTimeout(task.taskType);
            long hardStuckThreshold = (long) (timeout * getStuckMultiplier());
            if (task.createTime > 0 && currentTick - task.createTime > hardStuckThreshold) {
                MaidRestaurantBusiness.LOGGER.warn("TaskManager: 任务 {} 类型={} 激进卡住检测触发（创建后{}tick超过阈值{}），强制释放，分配女仆={}",
                    task.taskId, task.taskType, currentTick - task.createTime, hardStuckThreshold, task.assignedMaid);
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
                MaidRestaurantBusiness.LOGGER.warn("TaskManager: 任务 {} 类型={} 超时（{}tick无心跳），重试次数={}",
                    task.taskId, task.taskType, currentTick - task.lastHeartbeat, task.retryCount);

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
     * 每10tick更新一次缓存
     */
    public List<BlockPos> getCachedCountersWithPlates(ServerLevel level) {
        return new ArrayList<>(cache(level).countersWithPlates);
    }

    /**
     * 获取缓存的带外卖袋的操作台列表（中心化检索，避免每个女仆重复遍历区块）
     * 每10tick更新一次缓存
     */
    public List<BlockPos> getCachedCountersWithTakeoutBags(ServerLevel level) {
        return new ArrayList<>(cache(level).countersWithTakeoutBags);
    }

    /**
     * Update delivery caches (counters with plates, counters with takeout bags).
     * Called every 10 ticks from tick().
     * Scans all loaded chunks for counters that have plates or takeout bags.
     */
    private void updateDeliveryCaches(ServerLevel level) {
        DimCache c = cache(level);
        if (currentTick - c.deliveryTick < DELIVERY_CACHE_INTERVAL) return;
        c.deliveryTick = currentTick;

        if (businessManager == null) return;

        List<BlockPos> newCountersWithPlates = new ArrayList<>();
        List<BlockPos> newCountersWithTakeoutBags = new ArrayList<>();

        try {
            // 复用updateContainerCaches已经缓存的操作台和冰箱位置，避免重复扫描
            Set<BlockPos> activeMachines = ActivationCache.getActivatedMachines(level);
            for (BlockPos machinePos : activeMachines) {
                List<BlockPos> cachedPositions = getCachedCountersAndFridges(level, machinePos);
                for (BlockPos pos : cachedPositions) {
                    try {
                        BlockEntity be = level.getBlockEntity(pos);
                        if (!(be instanceof cn.breezeth.ordertocook.block.entity.TakeoutBoxBlockEntity)) continue;

                        BlockPos counterPos = pos.immutable();
                        BlockPos abovePos = counterPos.above();
                        BlockEntity aboveBe = level.getBlockEntity(abovePos);

                        if (aboveBe == null) continue;
                        String className = aboveBe.getClass().getSimpleName();

                        // Check for food plate
                        if (className.contains("FoodPlate") || className.contains("Plate")) {
                            try {
                                java.lang.reflect.Method getPlateStack = aboveBe.getClass().getMethod("getPlateStack");
                                ItemStack plateStack = (ItemStack) getPlateStack.invoke(aboveBe);
                                if (plateStack != null && !plateStack.isEmpty()) {
                                    newCountersWithPlates.add(counterPos);
                                }
                            } catch (Exception e) {
                                // If reflection fails, just add it
                                newCountersWithPlates.add(counterPos);
                            }
                        }

                        // Check for takeout bag
                        if (className.contains("Takeout") || className.contains("Bag")) {
                            try {
                                java.lang.reflect.Method getBagStack = aboveBe.getClass().getMethod("getTakeoutBagStack");
                                ItemStack bagStack = (ItemStack) getBagStack.invoke(aboveBe);
                                if (bagStack != null && !bagStack.isEmpty()) {
                                    newCountersWithTakeoutBags.add(counterPos);
                                }
                            } catch (Exception e) {
                                // If reflection fails, try other method names
                                try {
                                    java.lang.reflect.Method getItem = aboveBe.getClass().getMethod("getItem");
                                    ItemStack itemStack = (ItemStack) getItem.invoke(aboveBe);
                                    if (itemStack != null && !itemStack.isEmpty()) {
                                        String itemName = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(itemStack.getItem()).toString();
                                        if (itemName.contains("takeout") || itemName.contains("bag")) {
                                            newCountersWithTakeoutBags.add(counterPos);
                                        }
                                    }
                                } catch (Exception e2) {
                                    // Just add it if we can't check
                                    newCountersWithTakeoutBags.add(counterPos);
                                }
                            }
                        }
                    } catch (Exception e) {}
                }
            }
        } catch (Exception e) {
            MaidRestaurantBusiness.LOGGER.error("TaskManager: 更新配送缓存异常", e);
        }

        c.countersWithPlates = newCountersWithPlates;
        c.countersWithTakeoutBags = newCountersWithTakeoutBags;
    }

    /**
     * Update dishwashing caches (dirty plates and dishwashers) for all activated machines.
     * Called every 10 ticks from tick().
     */
    private void updateDishCaches(ServerLevel level) {
        DimCache c = cache(level);
        if (currentTick - c.dishTick < DISH_CACHE_INTERVAL) return;
        c.dishTick = currentTick;

        if (businessManager == null) return;

        int scanRange = com.icewolf.maidrestaurant.business.config.PerformanceConfig.dishScanRange;
        Set<BlockPos> activeMachines = ActivationCache.getActivatedMachines(level);

        // Clean up inactive machines
        Set<Long> activeKeys = new HashSet<>();
        for (BlockPos pos : activeMachines) {
            activeKeys.add(pos.asLong());
        }
        for (Long key : new HashSet<>(c.dirtyPlates.keySet())) {
            if (!activeKeys.contains(key)) {
                c.dirtyPlates.remove(key);
                c.dishwashers.remove(key);
                c.plateRacks.remove(key);
            }
        }

        // Scan each activated machine
        for (BlockPos machinePos : activeMachines) {
            long key = machinePos.asLong();
            List<BlockPos> dirtyPlates = new ArrayList<>();
            List<BlockPos> dishwashers = new ArrayList<>();
            List<BlockPos> plateRacks = new ArrayList<>();

            for (BlockPos pos : BlockPos.betweenClosed(
                    machinePos.offset(-scanRange, -4, -scanRange),
                    machinePos.offset(scanRange, 4, scanRange))) {
                // 脏盘 / 盘子架：复用同一次 getBlockState，按类名分流（架子顺带收集，供女仆放回干净盘子时求最近）
                try {
                    net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
                    String blockClassName = state.getBlock().getClass().getName();
                    if (blockClassName.contains("FoodPlateBlock")) {
                        if (com.icewolf.maidrestaurant.business.core.DishwashingBridge.isDirtyStage(state)) {
                            dirtyPlates.add(pos.immutable());
                        }
                    } else if (blockClassName.contains("PlateShelf") && isPlateRackAvailable(state)) {
                        plateRacks.add(pos.immutable());
                    }
                } catch (Exception e) {}

                // Check for dishwasher
                try {
                    BlockEntity be = level.getBlockEntity(pos);
                    if (be instanceof DishwasherBlockEntity) {
                        dishwashers.add(pos.immutable());
                    }
                } catch (Exception e) {}
            }

            c.dirtyPlates.put(key, dirtyPlates);
            c.dishwashers.put(key, dishwashers);
            c.plateRacks.put(key, plateRacks);
        }


    }

    /**
     * Get cached dirty plates for a specific machine.
     */
    public List<BlockPos> getCachedDirtyPlates(ServerLevel level, BlockPos machinePos) {
        List<BlockPos> result = cache(level).dirtyPlates.get(machinePos.asLong());
        return result != null ? result : new ArrayList<>();
    }

    /**
     * Get cached dishwashers for a specific machine.
     */
    public List<BlockPos> getCachedDishwashers(ServerLevel level, BlockPos machinePos) {
        List<BlockPos> result = cache(level).dishwashers.get(machinePos.asLong());
        return result != null ? result : new ArrayList<>();
    }

    /** 获取指定打单机缓存的可放盘子架位置（10tick更新） */
    public List<BlockPos> getCachedPlateRacks(ServerLevel level, BlockPos machinePos) {
        List<BlockPos> result = cache(level).plateRacks.get(machinePos.asLong());
        return result != null ? result : new ArrayList<>();
    }

    /**
     * 判断盘子架是否还能放干净盘子（plates 属性 &lt;18；无该属性或读取异常视为可放）。
     */
    public static boolean isPlateRackAvailable(net.minecraft.world.level.block.state.BlockState state) {
        try {
            net.minecraft.world.level.block.state.properties.Property<?> prop =
                state.getProperties().stream().filter(p -> p.getName().equals("plates")).findFirst().orElse(null);
            if (prop instanceof net.minecraft.world.level.block.state.properties.IntegerProperty intProp) {
                int plates = (Integer) state.getValue(intProp);
                return plates < 18;
            }
        } catch (Throwable ignored) {}
        return true;
    }

    /**
     * 在所有激活打单机的脏盘缓存里，求离女仆最近、且落在女仆原始扫描半径（水平12、垂直4）内的脏盘。
     * 供 DishwashingBridge 替代每个女仆各自立方扫描；缓存未就绪时返回null由调用方回退。
     */
    public BlockPos getNearestCachedDirtyPlate(ServerLevel level, com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid maid) {
        updateDishCaches(level); // 内部自带10tick门控，到点才扫
        BlockPos center = maid.blockPosition();
        double mx = maid.getX(), my = maid.getY(), mz = maid.getZ();
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;
        for (List<BlockPos> list : cache(level).dirtyPlates.values()) {
            for (BlockPos pos : list) {
                if (pos.getX() < center.getX() - 12 || pos.getX() > center.getX() + 12) continue;
                if (pos.getY() < center.getY() - 4 || pos.getY() > center.getY() + 4) continue;
                if (pos.getZ() < center.getZ() - 12 || pos.getZ() > center.getZ() + 12) continue;
                double dx = pos.getX() + 0.5 - mx;
                double dy = pos.getY() + 0.5 - my;
                double dz = pos.getZ() + 0.5 - mz;
                double d = dx * dx + dy * dy + dz * dz;
                if (d < minDist) { minDist = d; nearest = pos.immutable(); }
            }
        }
        return nearest;
    }

    /** 同 getNearestCachedDirtyPlate，但求最近的可放盘子架。 */
    public BlockPos getNearestCachedPlateRack(ServerLevel level, com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid maid) {
        updateDishCaches(level);
        BlockPos center = maid.blockPosition();
        double mx = maid.getX(), my = maid.getY(), mz = maid.getZ();
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;
        for (List<BlockPos> list : cache(level).plateRacks.values()) {
            for (BlockPos pos : list) {
                if (pos.getX() < center.getX() - 12 || pos.getX() > center.getX() + 12) continue;
                if (pos.getY() < center.getY() - 4 || pos.getY() > center.getY() + 4) continue;
                if (pos.getZ() < center.getZ() - 12 || pos.getZ() > center.getZ() + 12) continue;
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
     * Update container caches (all containers, counters and fridges) for all activated machines.
     * Called every 10 ticks from tick().
     */
    private void updateContainerCaches(ServerLevel level) {
        DimCache c = cache(level);
        if (currentTick - c.containerTick < CONTAINER_CACHE_INTERVAL) return;
        c.containerTick = currentTick;

        if (businessManager == null) return;

        int scanRange = com.icewolf.maidrestaurant.business.config.PerformanceConfig.searchRange;
        Set<BlockPos> activeMachines = ActivationCache.getActivatedMachines(level);

        // Clean up inactive machines
        Set<Long> activeKeys = new HashSet<>();
        for (BlockPos pos : activeMachines) {
            activeKeys.add(pos.asLong());
        }
        for (Long key : new HashSet<>(c.containers.keySet())) {
            if (!activeKeys.contains(key)) {
                c.containers.remove(key);
                c.countersAndFridges.remove(key);
            }
        }

        // Scan each activated machine
        for (BlockPos machinePos : activeMachines) {
            long key = machinePos.asLong();
            List<BlockPos> allContainers = new ArrayList<>();
            List<BlockPos> countersAndFridges = new ArrayList<>();

            for (BlockPos pos : BlockPos.betweenClosed(
                    machinePos.offset(-scanRange, -scanRange, -scanRange),
                    machinePos.offset(scanRange, scanRange, scanRange))) {
                try {
                    BlockEntity be = level.getBlockEntity(pos);
                    if (be == null) continue;

                    // Check if it is a counter (TakeoutBoxBlockEntity) or fridge
                    boolean isCounterOrFridge = be instanceof cn.breezeth.ordertocook.block.entity.TakeoutBoxBlockEntity ||
                                                be.getClass().getSimpleName().equals("RefrigeratorBlockEntity");
                    if (isCounterOrFridge) {
                        countersAndFridges.add(pos.immutable());
                    }

                    // 0.5.x：容器识别统一走女仆餐厅的存储注册表（CommonStorage / AE2 / RS / 水果篮 等），
                    // 与厨师取料同源，避免营业中自己维护一套 IItemHandler 判定。
                    try {
                        if (com.mastermarisa.maid_restaurant.core.storage.StorageRegistry.tryGetAt(level, pos) != null) {
                            allContainers.add(pos.immutable());
                        }
                    } catch (Exception e) {}
                } catch (Exception e) {}
            }

            c.containers.put(key, allContainers);
            c.countersAndFridges.put(key, countersAndFridges);
        }
    }

    /**
     * Get cached all containers for a specific machine.
     */
    public List<BlockPos> getCachedContainers(ServerLevel level, BlockPos machinePos) {
        List<BlockPos> result = cache(level).containers.get(machinePos.asLong());
        return result != null ? result : new ArrayList<>();
    }

    /**
     * Get cached counters and fridges for a specific machine.
     */
    public List<BlockPos> getCachedCountersAndFridges(ServerLevel level, BlockPos machinePos) {
        List<BlockPos> result = cache(level).countersAndFridges.get(machinePos.asLong());
        return result != null ? result : new ArrayList<>();
    }

    /**
     * 重建挂单夹缓存（空夹 / 有单夹），每 10tick 一次、按本维度激活打单机隔离。
     * 先按各机器范围立方扫描收集候选夹（去重），再把每个夹归给水平距离最近、
     * 且确实落在水平 dishScanRange、垂直 CLIP_Y_RANGE 内的机器，保证一个夹只属于一台机器。
     */
    private void ensureClipCaches(ServerLevel level) {
        DimCache c = cache(level);
        if (currentTick - c.clipTick < CLIP_CACHE_INTERVAL) return;
        c.clipTick = currentTick;
        try {
            int range = PerformanceConfig.dishScanRange;
            Set<BlockPos> active = ActivationCache.getActivatedMachines(level);
            Set<Long> activeKeys = new HashSet<>();
            for (BlockPos m : active) activeKeys.add(m.asLong());
            c.emptyClips.keySet().retainAll(activeKeys);
            c.clipsWithOrder.keySet().retainAll(activeKeys);

            Map<Long, List<BlockPos>> emptyMap = new HashMap<>();
            Map<Long, List<BlockPos>> filledMap = new HashMap<>();
            for (BlockPos m : active) {
                emptyMap.put(m.asLong(), new ArrayList<>());
                filledMap.put(m.asLong(), new ArrayList<>());
            }

            // 趟1：收集所有激活机器范围内的挂单夹（去重）；先用方块类型过滤，避免逐方块取 BlockEntity
            Set<BlockPos> candidates = new HashSet<>();
            for (BlockPos machinePos : active) {
                for (BlockPos pos : BlockPos.betweenClosed(
                        machinePos.offset(-range, -CLIP_Y_RANGE, -range),
                        machinePos.offset(range, CLIP_Y_RANGE, range))) {
                    try {
                        if (level.getBlockState(pos).getBlock() instanceof OrderClipBlock
                                && level.getBlockEntity(pos) instanceof OrderClipBlockEntity) {
                            candidates.add(pos.immutable());
                        }
                    } catch (Exception ignore) {}
                }
            }

            // 趟2：每个夹归给合格范围内水平距离最近的机器
            for (BlockPos clipPos : candidates) {
                if (!(level.getBlockEntity(clipPos) instanceof OrderClipBlockEntity clip)) continue;
                BlockPos nearest = null;
                double bestDist = Double.MAX_VALUE;
                for (BlockPos m : active) {
                    int dx = Math.abs(clipPos.getX() - m.getX());
                    int dy = Math.abs(clipPos.getY() - m.getY());
                    int dz = Math.abs(clipPos.getZ() - m.getZ());
                    if (dx > range || dz > range || dy > CLIP_Y_RANGE) continue;
                    double dist = (double) dx * dx + (double) dz * dz;
                    if (dist < bestDist) {
                        bestDist = dist;
                        nearest = m;
                    }
                }
                if (nearest == null) continue;
                long key = nearest.asLong();
                if (clip.isEmpty()) {
                    emptyMap.get(key).add(clipPos.immutable());
                } else {
                    filledMap.get(key).add(clipPos.immutable());
                }
            }

            c.emptyClips.clear();
            c.emptyClips.putAll(emptyMap);
            c.clipsWithOrder.clear();
            c.clipsWithOrder.putAll(filledMap);
        } catch (Exception e) {
            MaidRestaurantBusiness.LOGGER.error("TaskManager: 挂单夹缓存更新异常", e);
        }
    }

    /** 获取指定打单机周围缓存的空挂单夹位置（可夹新订单，10tick更新） */
    public List<BlockPos> getCachedEmptyClips(ServerLevel level, BlockPos machinePos) {
        ensureClipCaches(level);
        List<BlockPos> r = cache(level).emptyClips.get(machinePos.asLong());
        return r != null ? r : java.util.Collections.emptyList();
    }

    /** 获取指定打单机周围缓存的、已夹订单待取走入台的挂单夹位置（10tick更新） */
    public List<BlockPos> getCachedClipsWithOrder(ServerLevel level, BlockPos machinePos) {
        ensureClipCaches(level);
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
