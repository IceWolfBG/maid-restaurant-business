package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.DishwasherBlockEntity;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.config.GameplayConfig;
import com.icewolf.maidrestaurant.business.config.PerformanceConfig;
import com.icewolf.maidrestaurant.business.core.BusinessManager;
import com.icewolf.maidrestaurant.business.core.MaidUtils;
import com.icewolf.maidrestaurant.business.core.ProgressionManager;
import com.icewolf.maidrestaurant.business.util.Diag;
import com.icewolf.maidrestaurant.business.util.MaidChatBubbleHelper;
import com.mojang.authlib.GameProfile;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;

public class DishwashingBridge {
    // 键 = 维度@目标坐标：任务表是全局的，多维度同坐标不能互相顶掉；tick 时只处理本维度的键。
    private static final Map<String, DishTask> dishTasks = new HashMap<String, DishTask>();
    private static final Map<String, CollectPlateTask> collectTasks = new HashMap<String, CollectPlateTask>();

    private static String taskKey(ServerLevel level, BlockPos pos) {
        return level.dimension().location() + "@" + pos.asLong();
    }

    /** 本服务端会话里已经做过「读档全量兜底扫描」的维度。 */
    private static final java.util.Set<net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>> SWEPT =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 服务器启动时清空洗碗/收盘流程任务（见 {@link RuntimeState}）。 */
    public static void clearRuntimeState() {
        dishTasks.clear();
        collectTasks.clear();
        SWEPT.clear();
    }

    /** 洗碗任务持久化键（写在女仆 PersistentData 上，随实体存盘）。 */
    private static final String PD_DISH_TASK = "MRB_DishTask";

    /** 把洗碗任务当前阶段写入女仆 PersistentData，退出重进后可恢复。 */
    private static void persistDishTask(EntityMaid maid, DishTask task) {
        if (maid == null || task == null || task.dishwasherPos == null) return;
        try {
            CompoundTag tag = new CompoundTag();
            tag.putInt("state", task.state);
            tag.putLong("dw", task.dishwasherPos.asLong());
            if (task.machinePos != null) tag.putLong("machine", task.machinePos.asLong());
            maid.getPersistentData().put(PD_DISH_TASK, tag);
        } catch (Throwable ignored) {
        }
    }

    private static void clearPersistedDishTask(EntityMaid maid) {
        if (maid == null) return;
        try {
            maid.getPersistentData().remove(PD_DISH_TASK);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 读档/重进后从女仆 PersistentData 恢复被中断的洗碗流程。
     *
     * <p>退出重进时 {@link #clearRuntimeState()} 会清空内存里的 {@code dishTasks}，但此时女仆
     * 背包的脏盘已经放进洗碗机（背包为空），洗碗机里的盘子还会继续洗完——没有恢复逻辑的话
     * 既不会再派“取干净盘→放回架子”的任务，女仆就停在原地不再拿盘子。这里按 PD 上的阶段
     * <p>触发时机：女仆进入世界（读档/区块加载）时按单只女仆恢复（{@link #restoreOnJoin}）；
     * 每个维度在本服务端会话里第一次 tick 时再做一次全量兜底扫描（{@link #restoreDishTasks}）。
     * 不能在每轮 tick 里全量扫实体：{@code tickDishwashing} 每 10 tick 跑一次，那样等于每 10 tick
     * 遍历一遍维度所有实体。
     */
    private static void restoreDishTasks(ServerLevel level) {
        try {
            for (Entity e : level.getAllEntities()) {
                if (e instanceof EntityMaid maid && maid.isAlive()) {
                    restoreDishTask(level, maid);
                }
            }
        } catch (Throwable t) {
            Diag.warnEvery("dish.restore", 1200L, "恢复洗碗任务失败", t);
        }
    }

    /** 女仆进入世界（含读档、区块重新加载）时，尝试恢复她身上被中断的洗碗任务。 */
    public static void restoreOnJoin(EntityMaid maid) {
        if (maid == null || !(maid.level() instanceof ServerLevel level)) {
            return;
        }
        try {
            restoreDishTask(level, maid);
        } catch (Throwable t) {
            Diag.warnEvery("dish.restore.join", 1200L, "恢复洗碗任务失败", t);
        }
    }

    private static void restoreDishTask(ServerLevel level, EntityMaid maid) {
        CompoundTag pd = maid.getPersistentData();
        if (!pd.contains(PD_DISH_TASK)) {
            return;
        }
        CompoundTag tag = pd.getCompound(PD_DISH_TASK);
        BlockPos dw = BlockPos.of(tag.getLong("dw"));
        if (!(level.getBlockEntity(dw) instanceof DishwasherBlockEntity)) {
            // 洗碗机没了：标记作废，让女仆回到空闲
            clearPersistedDishTask(maid);
            return;
        }
        String key = taskKey(level, dw);
        DishTask existing = dishTasks.get(key);
        if (existing != null) {
            EntityMaid owner = (EntityMaid) existing.maidRef.get();
            if (owner == null || !owner.getUUID().equals(maid.getUUID())) {
                // 这台洗碗机已有别的女仆/任务在用（或旧任务残留）：这只女仆身上的标记作废
                clearPersistedDishTask(maid);
            }
            return;
        }
        int state = tag.getInt("state");
        if (state < 0 || state > 7) {
            state = 0;
        }
        // 还在「带脏盘去洗碗机/放脏盘」阶段但背包里已没有脏盘：任务早就不成立，别再复活
        if ((state == 2 || state == 3) && countDirtyPlatesInMaid(maid) <= 0) {
            clearPersistedDishTask(maid);
            return;
        }
        BlockPos machine = tag.contains("machine") ? BlockPos.of(tag.getLong("machine")) : null;
        DishTask task = new DishTask(dw, maid, machine, state);
        dishTasks.put(key, task);
        MaidUtils.setOccupied(maid, true);
        TaskManager tm = TaskManager.getInstance();
        if (tm.createTask(TaskManager.TYPE_DISHWASHING, dw, machine) != null) {
            tm.assignTask(maid.getUUID(), TaskManager.TYPE_DISHWASHING, level);
            tm.startInteraction(maid.getUUID());
        }
        Diag.warnEvery("dish.restore." + shortUuid(maid), 600L,
                "[洗碗] 已恢复中断的洗碗任务: 女仆={} state={} 洗碗机={}",
                maid.getName().getString(), state, dw);
    }

    private static String shortUuid(EntityMaid maid) {
        String s = maid.getUUID().toString();
        return s.length() > 8 ? s.substring(0, 8) : s;
    }
    private static Method isDirtyStageMethod = null;
    private static boolean reflectionInit = false;

    /**
     * 实际生效的洗碗阈值 = min(全局 minPlatesToWash, 排班表设定值)。
     * 全局值相当于所有店的阈值上限：排班表可以把阈值调高（洗得更省），但压不过全局值；
     * 想全店洗得更勤快就调小全局值。排班表没绑定时退回全局值（自动化本身依赖排班表，正常走不到）。
     */
    private static int getMinPlatesToWash(ServerLevel level, BlockPos machinePos) {
        int configVal = GameplayConfig.minPlatesToWash;
        if (machinePos == null) {
            return configVal;
        }
        int scheduleVal = MaidUtils.getScheduleBoardMinPlates(level, machinePos);
        if (scheduleVal <= 0) {
            return configVal;
        }
        return Math.min(configVal, scheduleVal);
    }

    private static void initReflection() {
        if (reflectionInit) {
            return;
        }
        try {
            Class<?> foodPlateClass = Class.forName("cn.breezeth.ordertocook.block.FoodPlateBlock");
            for (Method m : foodPlateClass.getDeclaredMethods()) {
                if (!m.getName().equals("isDirtyStage") || m.getParameterCount() != 1) continue;
                m.setAccessible(true);
                isDirtyStageMethod = m;
                break;
            }
        }
        catch (Throwable t) {
            Diag.warn("dish.wash.reflect", "Dishwashing: isDirtyStage not found: {}", t.toString());
        }
        reflectionInit = true;
    }

    public static boolean isDirtyStage(BlockState state) {
        DishwashingBridge.initReflection();
        if (isDirtyStageMethod == null) {
            return false;
        }
        try {
            IntegerProperty intProp = WorldScan.intProperty(state, "stage");
            if (intProp != null) {
                int stage = (Integer) state.getValue(intProp);
                return (Boolean) isDirtyStageMethod.invoke(null, stage);
            }
        }
        catch (Throwable t) {
            Diag.warnEvery("dish.dirty_stage", 1200L, "Dishwashing: isDirtyStage check failed", t);
        }
        return false;
    }

    public static void tickDishwashing(ServerLevel level, BusinessManager manager) {
        // 本服务端会话里该维度第一次 tick 时做一次全量兜底恢复（实体进入世界时已由 restoreOnJoin 处理过）；
        // 之后不再每 10 tick 遍历所有实体。
        if (SWEPT.add(level.dimension())) {
            DishwashingBridge.restoreDishTasks(level);
        }
        // 处理进行中的任务（收盘子和洗碗）
        DishwashingBridge.tickCollectTasks(level);
        DishwashingBridge.tickDishTasks(level);
        
        boolean collectUnlocked = false;
        boolean washUnlocked = false;
        for (BlockPos machinePos : ActivationCache.getActivatedMachines(level)) {
            if (!ProgressionManager.isDishwashingUnlocked(level, machinePos)) continue;
            // 排班表配置检查
            if (MaidUtils.isScheduleBoardEnabled(level, machinePos, MaidUtils.SCHED_AUTO_COLLECT)) {
                collectUnlocked = true;
            }
            if (MaidUtils.isScheduleBoardEnabled(level, machinePos, MaidUtils.SCHED_AUTO_WASH)) {
                washUnlocked = true;
            }
            if (collectUnlocked && washUnlocked) break;
        }
        
        try {
            if (collectUnlocked) {
                DishwashingBridge.scanAndStartCollectTasks(level, manager);
            }
            if (washUnlocked) {
                DishwashingBridge.scanMaidBackpacksAndStartWashing(level, manager);
            }
        }
        catch (Throwable t) {
            Diag.warnEvery("tick.dishwashing", 1200L, "Error in dishwashing scan", t);
        }
    }

    /** 该女仆当前是否有一个进行中的收盘子任务（以内存任务表为准，不写持久化标记，退出重进不会留脏状态）。 */
    static boolean isCollecting(EntityMaid maid) {
        if (maid == null) {
            return false;
        }
        UUID id = maid.getUUID();
        for (CollectPlateTask task : collectTasks.values()) {
            EntityMaid owner = task.maidRef.get();
            if (owner != null && id.equals(owner.getUUID())) {
                return true;
            }
        }
        return false;
    }

    private static void tickCollectTasks(ServerLevel level) {
        String prefix = level.dimension().location() + "@";
        Iterator<Map.Entry<String, CollectPlateTask>> it = collectTasks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, CollectPlateTask> entry = it.next();
            if (!entry.getKey().startsWith(prefix)) continue;
            CollectPlateTask task = entry.getValue();
            EntityMaid maid = (EntityMaid)task.maidRef.get();
            if (maid == null) {
                TaskManager.getInstance().failTask(null, "collect plate maid missing");
                task.cleanup();
                it.remove();
                continue;
            }
            TaskManager.getInstance().heartbeat(maid.getUUID(), TaskManager.getInstance().getCurrentTick());
            long now = level.getGameTime();
            
            // 总超时保护：300tick（15秒）
            long taskDuration = now - task.startTime;
            if (taskDuration > 300L) {
                Diag.flow("dish.collect_timeout", "收盘子: 任务总超时（{}tick），强制结束 女仆={}", taskDuration, maid.getName().getString());
                TaskManager.getInstance().failTask(maid.getUUID(), "collect plate timeout");
                task.cleanup();
                it.remove();
                continue;
            }
            
            switch (task.state) {
                case 0: { // 前往脏盘子
                    // 只有目标缺失 / 已被收走 / 已不是脏盘才换目标。原逻辑每 5 秒无条件把目标清空重找，
                    // 而重找窗口是女仆周围 ±12 格，小于派单允许的 24 格：女仆在 12 格外的餐厅角落接到
                    // 收盘任务后，重找直接返回 null → 任务当场结束、气泡已弹出、女仆原地不动。
                    if (task.currentPlatePos == null || !DishwashingBridge.isDirtyPlateAt(level, task.currentPlatePos)) {
                        task.currentPlatePos = DishwashingBridge.findNearestDirtyPlate(level, maid);
                        task.lastChange = now;
                        if (task.currentPlatePos == null) {
                            Diag.flow("dish.collect_no_plate", "收盘子: 女仆 {} 附近找不到脏盘，任务结束", maid.getName().getString());
                            TaskManager.getInstance().completeTask(maid.getUUID());
                            task.cleanup();
                            it.remove();
                            break;
                        }
                    }
                    if (MaidUtils.isNear(maid, task.currentPlatePos, 3.0)) {
                        SpaceUtil.setLookTarget(maid, task.currentPlatePos);
                        task.state = 1;
                        break;
                    }
                    // 100 tick 没接近只刷新计时、不丢目标；真走不到由 300 tick 总超时兜底（失败后退避 200t）
                    if (now - task.lastChange > 100L) {
                        task.lastChange = now;
                    }
                    // 目标多为餐桌上的餐盘（方块本身不可站）：到达距离给 2，由本方 isNear(3.0) 判定到位，
                    // 与打包/送餐的走位口径一致，避免目标方块不可达时导航原地不动
                    SpaceUtil.setWalkTarget(maid, task.currentPlatePos, 0.3f, 2);
                    break;
                }
                case 1: { // 收取脏盘子
                    if (DishwashingBridge.collectDirtyPlate(level, maid, task.currentPlatePos)) {
                        TaskManager.getInstance().completeTask(maid.getUUID());
                        task.cleanup();
                        it.remove();
                    } else {
                        task.currentPlatePos = null;
                        task.state = 0;
                    }
                    break;
                }
            }
        }
    }

    private static void tickDishTasks(ServerLevel level) {
        String prefix = level.dimension().location() + "@";
        Iterator<Map.Entry<String, DishTask>> it = dishTasks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, DishTask> entry = it.next();
            if (!entry.getKey().startsWith(prefix)) continue;
            DishTask task = entry.getValue();
            EntityMaid maid = (EntityMaid)task.maidRef.get();
            if (maid == null) {
                // TaskManager：任务失败（女仆消失）
                TaskManager.getInstance().failTask(null, "dishwashing maid missing");
                task.cleanup();
                it.remove();
                continue;
            }
            // TaskManager心跳更新
            TaskManager.getInstance().heartbeat(maid.getUUID(), TaskManager.getInstance().getCurrentTick());
            long now = level.getGameTime();
            
            // 目标消失检测：洗碗机是否还存在（每10tick检测一次）
            if (task.dishwasherPos != null && now % 10L == 0L) {
                BlockEntity be = level.getBlockEntity(task.dishwasherPos);
                if (!(be instanceof DishwasherBlockEntity)) {
                    Diag.flow("dish.machine_gone", "洗碗: 洗碗机 {} 已消失，立即结束任务 女仆={} 当前状态={}", task.dishwasherPos, maid.getName().getString(), task.state);
                    TaskManager.getInstance().failTask(maid.getUUID(), "dishwasher disappeared");
                    task.cleanup();
                    it.remove();
                    continue;
                }
            }
            
            // 总超时保护：如果任务持续超过1200tick（60秒），强制结束，避免女仆永远卡住
            long taskDuration = now - task.startTime;
            if (taskDuration > 1200L) {
                Diag.flow("dish.timeout", "洗碗: 任务总超时（{}tick，阈值1200tick），强制结束 女仆={} 当前状态={} 洗碗机={} 当前盘子={}", taskDuration, maid.getName().getString(), task.state, task.dishwasherPos, task.currentPlatePos);
                TaskManager.getInstance().failTask(maid.getUUID(), "dishwashing task total timeout");
                task.cleanup();
                it.remove();
                continue;
            }
            
            // 每100tick输出一次任务状态debug日志，方便排查卡住问题
            if (now % 100L == 0L) {
            }
            
            switch (task.state) {
                case 0: { // 检查女仆背包脏盘子，达到阈值就去洗碗机
                    int dirtyCount = DishwashingBridge.countDirtyPlatesInMaid(maid);
                    if (dirtyCount <= 0) {
                        TaskManager.getInstance().completeTask(maid.getUUID());
                        task.cleanup();
                        it.remove();
                        break;
                    }
                    if (task.dishwasherPos == null) {
                        Diag.flow("dish.no_machine_pos", "洗碗: 无洗碗机位置，任务结束 女仆={}", maid.getName().getString());
                        TaskManager.getInstance().failTask(maid.getUUID(), "no dishwasher position");
                        task.cleanup();
                        it.remove();
                        break;
                    }
                    task.state = 2;
                    task.lastChange = now;
                    DishwashingBridge.persistDishTask(maid, task);
                    break;
                }
                case 2: {
                    if (task.dishwasherPos == null) {
                        TaskManager.getInstance().failTask(maid.getUUID(), "dishwasher pos null in state 2");
                        task.cleanup();
                        it.remove();
                        break;
                    }
                    if (now - task.lastChange > 200L) {
                        BlockEntity be = level.getBlockEntity(task.dishwasherPos);
                        if (!(be instanceof DishwasherBlockEntity)) {
                            Diag.flow("dish.machine_missing", "洗碗：洗碗机不存在，任务结束");
                            TaskManager.getInstance().failTask(maid.getUUID(), "dishwasher not exist in state 2");
                            task.cleanup();
                            it.remove();
                            break;
                        }
                        // 不在这里刷新 lastChange：上一条 if 存在就重置计时会让下面 200t 移动超时永远不触发，
                        // 走不到洗碗机时只能干等到 1200t 总超时才结束
                    }
                    if (MaidUtils.isNear(maid, task.dishwasherPos, 2.5)) {
                        // 到达即停：state4 要在机器旁等 10 秒，残留的
                        // WALK_TARGET(closeDistance=0) 会把女仆一路拉上洗碗机顶部。
                        SpaceUtil.setLookTarget(maid, task.dishwasherPos);
                        MaidUtils.stopNavigation(maid);
                        task.state = 3;
                        task.lastChange = now;
                        DishwashingBridge.persistDishTask(maid, task);
                        break;
                    }
                    // 移动超时保护：如果在state 2停留超过200tick还没到，结束任务
                    if (now - task.lastChange > 200L && task.state == 2) {
                        Diag.flow("dish.move_timeout", "洗碗: 去洗碗机移动超时，结束任务 女仆={} 洗碗机={}", maid.getName().getString(), task.dishwasherPos);
                        TaskManager.getInstance().failTask(maid.getUUID(), "move to dishwasher timeout");
                        task.cleanup();
                        it.remove();
                        break;
                    }
                    MaidUtils.moveToSide(maid, task.dishwasherPos, 0.3);
                    break;
                }
                case 3: {
                    if (DishwashingBridge.insertDirtyPlatesToDishwasher(level, maid, task.dishwasherPos)) {
                        // 双保险：进 10 秒等待前再擦一次，中途若有逻辑重写目标也不会爬上机器。
                        MaidUtils.stopNavigation(maid);
                        task.state = 4;
                        task.lastChange = now;
                        DishwashingBridge.persistDishTask(maid, task);
                        break;
                    }
                    Diag.flow("dish.insert_fail", "洗碗：放入脏盘子失败，结束任务 女仆={}", maid.getName().getString());
                    TaskManager.getInstance().failTask(maid.getUUID(), "insert dirty plates failed");
                    task.cleanup();
                    it.remove();
                    break;
                }
                case 4: {
                    if (DishwashingBridge.canTakeCleanPlates(level, task.dishwasherPos)) {
                        task.state = 5;
                        DishwashingBridge.persistDishTask(maid, task);
                        break;
                    }
                    if (now - task.lastChange <= 200L) break;
                    Diag.flow("dish.wait_timeout", "洗碗：等待超时，结束任务 女仆={}", maid.getName().getString());
                    TaskManager.getInstance().failTask(maid.getUUID(), "wait for clean plates timeout");
                    task.cleanup();
                    it.remove();
                    break;
                }
                case 5: {
                    DishwashingBridge.takeCleanPlatesFromDishwasher(level, maid, task.dishwasherPos);
                    task.state = 6;
                    task.lastChange = now;
                    DishwashingBridge.persistDishTask(maid, task);
                    break;
                }
                case 6: {
                    if (task.lastChange == 0) task.lastChange = now;
                    BlockPos rackPos = DishwashingBridge.findNearestPlateRack(level, maid);
                    if (rackPos == null) {
                        Diag.flow("dish.no_rack", "洗碗：未找到盘子架，任务结束");
                        MaidChatBubbleHelper.waiterPlateRackNotFound(maid);
                        TaskManager.getInstance().completeTask(maid.getUUID());
                        task.cleanup();
                        it.remove();
                        break;
                    }
                    if (MaidUtils.isNear(maid, rackPos, 3.0)) {
                        SpaceUtil.setLookTarget(maid, rackPos);
                        task.state = 7;
                        task.lastChange = now;
                        DishwashingBridge.persistDishTask(maid, task);
                        break;
                    }
                    // 移动超时保护：如果在state 6停留超过200tick还没到，结束任务
                    if (now - task.lastChange > 200L) {
                        Diag.flow("dish.rack_move_timeout", "洗碗: 去盘子架移动超时，结束任务 女仆={} 盘子架={}", maid.getName().getString(), rackPos);
                        TaskManager.getInstance().failTask(maid.getUUID(), "move to plate rack timeout");
                        task.cleanup();
                        it.remove();
                        break;
                    }
                    MaidUtils.moveToSide(maid, rackPos, 0.3);
                    break;
                }
                case 7: {
                    BlockPos rackPos = DishwashingBridge.findNearestPlateRack(level, maid);
                    if (rackPos != null) {
                        DishwashingBridge.putCleanPlatesToRack(level, maid, rackPos);
                        // 手臂摇摆动画：女仆将干净盘子放入盘子架
                        try {
                            maid.swing(net.minecraft.world.InteractionHand.OFF_HAND);
                        } catch (Throwable t) {}
                    }
                    // TaskManager：任务完成
                    TaskManager.getInstance().completeTask(maid.getUUID());
                    task.cleanup();
                    it.remove();
                }
            }
        }
    }

    private static BlockPos findNearestDirtyPlate(ServerLevel level, EntityMaid maid) {
        // 优先走 TaskManager 中心化缓存（20tick错峰更新、按激活打单机隔离），避免每个女仆各自±12/y±4立方扫描
        try {
            BlockPos cached = TaskManager.getInstance().getNearestCachedDirtyPlate(level, maid);
            if (cached != null) {
                if (PerformanceConfig.debugPerformance) TaskManager.perfDishCacheHit++;
                return cached;
            }
        } catch (Throwable t) {
            Diag.warnEvery("dish.cache.dirty", 1200L, "[洗碗] 脏盘缓存查询异常，回退立方扫描", t);
        }
        if (PerformanceConfig.debugPerformance) TaskManager.perfDishFallback++;
        return scanNearestDirtyPlate(level, maid);
    }

    /** 该位置是否还是脏盘子（盘还在、且处于脏盘阶段）。 */
    private static boolean isDirtyPlateAt(ServerLevel level, BlockPos pos) {
        if (pos == null) return false;
        BlockState state = level.getBlockState(pos);
        return WorldScan.kind(state.getBlock()) == WorldScan.KIND_FOOD_PLATE && DishwashingBridge.isDirtyStage(state);
    }

    private static BlockPos scanNearestDirtyPlate(ServerLevel level, EntityMaid maid) {
        // 船上的脏盘是 plot 坐标：以女仆的逻辑坐标为中心扫，距离也换算到同一空间
        BlockPos center = SpaceUtil.logicPos(maid);
        // 搜索窗口与派单半径同源（水平 dishScanRange、垂直 8），别再写死 ±12 小于派单半径
        int h = PerformanceConfig.dishScanRange;
        int v = 8;
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.betweenClosed(center.offset(-h, -v, -h), center.offset(h, v, h))) {
            // 只取落在女仆工作半径内的：范围外目标车万女仆不会执行 → 原地站到超时
            if (!MaidUtils.isWithinMaidRange(maid, pos)) continue;
            BlockState state = level.getBlockState(pos);
            if (!state.getBlock().getClass().getName().contains("FoodPlateBlock")
                    || !DishwashingBridge.isDirtyStage(state)) continue;
            double d = SpaceUtil.distSqr(maid, pos);
            if (d < minDist) {
                minDist = d;
                nearest = pos.immutable();
            }
        }
        return nearest;
    }

    private static BlockPos findNearestPlateRack(ServerLevel level, EntityMaid maid) {
        // 优先走 TaskManager 中心化缓存，避免每个女仆各自±12/y±4立方扫描
        try {
            BlockPos cached = TaskManager.getInstance().getNearestCachedPlateRack(level, maid);
            if (cached != null) {
                if (PerformanceConfig.debugPerformance) TaskManager.perfDishCacheHit++;
                return cached;
            }
        } catch (Throwable t) {
            Diag.warnEvery("dish.cache.rack", 1200L, "[洗碗] 盘子架缓存查询异常，回退立方扫描", t);
        }
        if (PerformanceConfig.debugPerformance) TaskManager.perfDishFallback++;
        return scanNearestPlateRack(level, maid);
    }

    private static BlockPos scanNearestPlateRack(ServerLevel level, EntityMaid maid) {
        double mx = MaidUtils.getX((Entity)maid);
        double my = MaidUtils.getY((Entity)maid);
        double mz = MaidUtils.getZ((Entity)maid);
        BlockPos center = BlockPos.containing((double)mx, (double)my, (double)mz);
        // 与脏盘/派单同源窗口（水平 dishScanRange、垂直 8）
        int h = PerformanceConfig.dishScanRange;
        int v = 8;
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.betweenClosed((BlockPos)center.offset(-h, -v, -h), (BlockPos)center.offset(h, v, h))) {
            // 只取落在女仆工作半径内的：范围外目标车万女仆不会执行 → 原地站到超时
            if (!MaidUtils.isWithinMaidRange(maid, pos)) continue;
            double dz;
            double dy;
            double dx;
            double d;
            BlockState state = level.getBlockState(pos);
            if (!state.getBlock().getClass().getName().contains("PlateShelf")) continue;
            try {
                IntegerProperty intProp;
                int plates;
                Property platesProp = state.getProperties().stream().filter(p -> p.getName().equals("plates")).findFirst().orElse(null);
                if (platesProp instanceof IntegerProperty && (plates = ((Integer)state.getValue((Property)(intProp = (IntegerProperty)platesProp))).intValue()) >= 18) {
                    continue;
                }
            }
            catch (Throwable platesProp) {
                // empty catch block
            }
            if (!((d = (dx = (double)pos.getX() + 0.5 - mx) * dx + (dy = (double)pos.getY() + 0.5 - my) * dy + (dz = (double)pos.getZ() + 0.5 - mz) * dz) < minDist)) continue;
            minDist = d;
            nearest = pos.immutable();
        }
        return nearest;
    }

    // 按音效 id 自行构造来跨 mod 播放 OTC 已注册的盘子架放置音效，不直接引用 OTC 的 DeferredHolder
    private static final SoundEvent SOUND_PLATE_PLACE = SoundEvent.createVariableRangeEvent(ResourceLocation.fromNamespaceAndPath("ordertocook", "plate_place"));

    private static void putCleanPlatesToRack(ServerLevel level, EntityMaid maid, BlockPos rackPos) {
        IItemHandler maidInv = MaidUtils.getInventory(maid);
        if (maidInv == null) {
            return;
        }
        BlockState state = level.getBlockState(rackPos);
        Property platesProp = state.getProperties().stream().filter(p -> p.getName().equals("plates")).findFirst().orElse(null);
        if (!(platesProp instanceof IntegerProperty)) {
            return;
        }
        IntegerProperty intProp = (IntegerProperty)platesProp;
        int plates = (Integer)state.getValue(intProp);
        int putCount = 0;
        for (int slot = 0; slot < maidInv.getSlots() && plates < 18; ++slot) {
            int toPut;
            String itemId;
            ResourceLocation rl;
            ItemStack stack = maidInv.getStackInSlot(slot);
            if (stack.isEmpty() || (rl = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem())) == null || !(itemId = rl.toString()).equals("ordertocook:clean_plate") && !itemId.contains("clean_plate") || (toPut = Math.min(stack.getCount(), 18 - plates)) <= 0) continue;
            // 先取后记账：extractItem 的返回值才是真正到手的数量。
            // 反过来的话，抽取意外失败（槽位被别处清空）也会把 BlockState 计数加上去，
            // 等于凭空多出干净盘子——盘子架数字涨了，背包里的盘子还在。
            ItemStack taken = maidInv.extractItem(slot, toPut, false);
            if (taken.isEmpty()) continue;
            int moved = taken.getCount();
            plates += moved;
            putCount += moved;
        }
        if (putCount > 0) {
            level.setBlock(rackPos, (BlockState)state.setValue(intProp, Integer.valueOf(plates)), 3);
            // OTC 盘子架放干净盘子音效 plate_place，与玩家手动放盘听感一致；播放失败不影响放回
            try {
                level.playSound(null, rackPos, SOUND_PLATE_PLACE, SoundSource.BLOCKS, 0.75f, 0.95f + level.random.nextFloat() * 0.1f);
            } catch (Throwable t) {}
        }
    }

    private static int countDirtyPlatesInMaid(EntityMaid maid) {
        IItemHandler inv = MaidUtils.getInventory(maid);
        if (inv == null) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < inv.getSlots(); ++i) {
            ResourceLocation rl;
            ItemStack stack = inv.getStackInSlot(i);
            if (stack.isEmpty() || (rl = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem())) == null || !rl.toString().equals("ordertocook:dirty_plate")) continue;
            count += stack.getCount();
        }
        return count;
    }

    private static boolean collectDirtyPlate(ServerLevel level, EntityMaid maid, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (!state.getBlock().getClass().getName().contains("FoodPlateBlock")) {
            return false;
        }
        IItemHandler maidInv = MaidUtils.getInventory(maid);
        if (maidInv == null) {
            return false;
        }
        // 不要求餐盘上方为空气：OTC 本体 FoodPlateBlock#useWithoutItem 恒可收取、不检查上方，
        // 真实玩家右键也能收掉贴墙/位于吊柜下方的餐盘。旧逻辑在此处直接 return false 且不兜底，
        // 会导致贴墙脏盘永远收不掉、任务反复超时。
        try {
            // 使用FakePlayer右键交互餐盘方块，触发FoodPlateBlock.use()收取盘子
            // 这样不会有破坏粒子，也不会生成掉落物
            FakePlayer fakePlayer = FakePlayerFactory.get((ServerLevel)level, (GameProfile)new GameProfile(UUID.randomUUID(), "MaidDishwasher"));
            if (fakePlayer != null) {
                fakePlayer.setPos((double)pos.getX() + 0.5, (double)pos.getY(), (double)pos.getZ() + 0.5);
                // 清空FakePlayer背包，避免之前的物品干扰
                fakePlayer.getInventory().clearContent();
                // 构造BlockHitResult，从女仆方向指向餐盘
                Direction face = Direction.UP;
                BlockHitResult hit = new BlockHitResult(
                    new Vec3((double)pos.getX() + 0.5, (double)pos.getY() + 0.5, (double)pos.getZ() + 0.5),
                    face, pos, false
                );
                // 调用use交互，FoodPlateBlock.use()会把物品给FakePlayer并移除方块
                InteractionResult result = invokeUseWithoutItem(state, level, pos, fakePlayer, hit);
                if (result == InteractionResult.SUCCESS || result == InteractionResult.CONSUME) {
                    // 将FakePlayer背包中的物品转移到女仆背包
                    for (int i = 0; i < fakePlayer.getInventory().getContainerSize(); ++i) {
                        ItemStack stack = fakePlayer.getInventory().getItem(i);
                        if (!stack.isEmpty()) {
                            ItemStack leftover = ItemHandlerHelper.insertItemStacked((IItemHandler)maidInv, (ItemStack)stack.copy(), (boolean)false);
                            if (!leftover.isEmpty()) {
                                // 女仆背包满了，掉落到地上
                                level.addFreshEntity(new ItemEntity(level, (double)pos.getX() + 0.5, (double)pos.getY() + 0.5, (double)pos.getZ() + 0.5, leftover));
                            }
                            fakePlayer.getInventory().setItem(i, ItemStack.EMPTY);
                        }
                    }
                    return true;
                }
            }
        }
        catch (Throwable t) {
            Diag.warnEvery("dish.collect_use", 600L, "Error collecting dirty plate via use", t);
        }
        // 备用方案：直接移除方块（不产生掉落物），然后给女仆一个脏盘子
        level.removeBlock(pos, false);
        ItemStack dirtyPlate = new ItemStack(net.minecraft.core.registries.BuiltInRegistries.ITEM.get(ResourceLocation.tryParse("ordertocook:dirty_plate")));
        if (maidInv != null) {
            ItemStack leftover = net.neoforged.neoforge.items.ItemHandlerHelper.insertItemStacked(maidInv, dirtyPlate, false);
            if (!leftover.isEmpty()) {
                level.addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(level, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, leftover));
            }
        }
        return true;
    }

    private static boolean insertDirtyPlatesToDishwasher(ServerLevel level, EntityMaid maid, BlockPos dwPos) {
        BlockEntity be = level.getBlockEntity(dwPos);
        if (!(be instanceof DishwasherBlockEntity)) {
            return false;
        }
        DishwasherBlockEntity dishwasher = (DishwasherBlockEntity)be;
        if (!dishwasher.canInsertDirtyPlates()) {
            return false;
        }
        IItemHandler maidInv = MaidUtils.getInventory(maid);
        if (maidInv == null) {
            return false;
        }
        int dirtyCount = DishwashingBridge.countDirtyPlatesInMaid(maid);
        if (dirtyCount <= 0) {
            return false;
        }
        int toWash = Math.min(dirtyCount, 16);
        try {
            FakePlayer fakePlayer = FakePlayerFactory.get((ServerLevel)level, (GameProfile)new GameProfile(UUID.randomUUID(), "MaidDishwasher"));
            if (fakePlayer == null) {
                return false;
            }
            fakePlayer.setPos((double)dwPos.getX() + 0.5, (double)dwPos.getY(), (double)dwPos.getZ() + 0.5);
            int remaining = toWash;
            for (int i = 0; i < maidInv.getSlots() && remaining > 0; ++i) {
                int take;
                ItemStack extracted;
                ResourceLocation rl;
                ItemStack stack = maidInv.getStackInSlot(i);
                if (stack.isEmpty() || (rl = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem())) == null || !rl.toString().equals("ordertocook:dirty_plate") || (extracted = maidInv.extractItem(i, take = Math.min(remaining, stack.getCount()), false)).isEmpty()) continue;
                fakePlayer.getInventory().add(extracted);
                remaining -= take;
            }
            int actualWashed = toWash - remaining;
            if (actualWashed <= 0) {
                return false;
            }
            dishwasher.insertDirtyPlates((Player)fakePlayer);
            return true;
        }
        catch (Throwable t) {
            Diag.warnEvery("dish.insert", 600L, "Error inserting dirty plates", t);
            return false;
        }
    }

    private static boolean canTakeCleanPlates(ServerLevel level, BlockPos dwPos) {
        BlockEntity be = level.getBlockEntity(dwPos);
        if (!(be instanceof DishwasherBlockEntity)) {
            return false;
        }
        DishwasherBlockEntity dishwasher = (DishwasherBlockEntity)be;
        return dishwasher.canTakeCleanPlates();
    }

    private static void takeCleanPlatesFromDishwasher(ServerLevel level, EntityMaid maid, BlockPos dwPos) {
        BlockEntity be = level.getBlockEntity(dwPos);
        if (!(be instanceof DishwasherBlockEntity)) {
            return;
        }
        DishwasherBlockEntity dishwasher = (DishwasherBlockEntity)be;
        if (!dishwasher.canTakeCleanPlates()) {
            return;
        }
        IItemHandler maidInv = MaidUtils.getInventory(maid);
        if (maidInv == null) {
            return;
        }
        try {
            FakePlayer fakePlayer = FakePlayerFactory.get((ServerLevel)level, (GameProfile)new GameProfile(UUID.randomUUID(), "MaidDishwasher"));
            if (fakePlayer == null) {
                return;
            }
            fakePlayer.setPos((double)dwPos.getX() + 0.5, (double)dwPos.getY(), (double)dwPos.getZ() + 0.5);
            dishwasher.takeCleanPlates((Player)fakePlayer);
            for (int i = 0; i < fakePlayer.getInventory().getContainerSize(); ++i) {
                ResourceLocation rl;
                ItemStack stack = fakePlayer.getInventory().getItem(i);
                if (stack.isEmpty() || (rl = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem())) == null || !rl.toString().equals("ordertocook:clean_plate")) continue;
                ItemStack remainder = ItemHandlerHelper.insertItemStacked((IItemHandler)maidInv, (ItemStack)stack.copy(), (boolean)false);
                stack.setCount(remainder.getCount());
            }
        }
        catch (Throwable t) {
            Diag.warnEvery("dish.take", 600L, "Error taking clean plates", t);
        }
    }

    /**
     * 扫描脏盘子并创建收盘子任务（独立任务，只负责收盘子）
     * 以打单机为中心扫描，不依赖玩家位置
     */
    private static void scanAndStartCollectTasks(ServerLevel level, BusinessManager manager) {
        int scanRange = PerformanceConfig.dishScanRange;
        ArrayList<BlockPos> dirtyPlates = new ArrayList<BlockPos>();
        
        // 以所有已激活打单机为中心扫描
        for (BlockPos machinePos : ActivationCache.getActivatedMachines(level)) {
            if (!ProgressionManager.isDishwashingUnlocked(level, machinePos)) continue;
            if (!MaidUtils.isScheduleBoardEnabled(level, machinePos, MaidUtils.SCHED_AUTO_COLLECT)) continue;
            
            // 从TaskManager缓存获取脏盘子列表
            List<BlockPos> cachedPlates = TaskManager.getInstance().getCachedDirtyPlates(level, machinePos);
            for (BlockPos pos : cachedPlates) {
                if (!dirtyPlates.contains(pos)) {
                    dirtyPlates.add(pos);
                }
            }
        }
        
        if (dirtyPlates.isEmpty()) {
            // 没有找到脏盘子，跳过收盘子任务
            return;
        }
        
        
        // 为每个脏盘子创建收盘子任务
        for (BlockPos platePos : dirtyPlates) {
            if (collectTasks.containsKey(taskKey(level, platePos))) continue;
            
            BlockPos nearestMachine = findNearestActivatedMachine(level, platePos, manager);
            
            EntityMaid maid = MaidUtils.findWaiterMaidSmart(level, platePos, scanRange, nearestMachine);
            if (maid == null) {
                continue;
            }
            
            // 任务冲突检查
            if (TaskManager.getInstance().hasMaidTask(maid.getUUID())) {
                continue;
            }
            if (MaidUtils.isOccupied(maid)) {
                continue;
            }
            
            
            // TaskManager集成
            String taskId = TaskManager.getInstance().createTask(TaskManager.TYPE_COLLECT_PLATE, platePos, nearestMachine);
            if (taskId != null) {
                collectTasks.put(taskKey(level, platePos), new CollectPlateTask(platePos, maid, nearestMachine));
                TaskManager.getInstance().assignTask(maid.getUUID(), TaskManager.TYPE_COLLECT_PLATE, level);
                // 标记已开始执行：否则任务停在 ASSIGNED，600t 后会被 cleanupAssignedTimeoutTasks 判超时
                TaskManager.getInstance().startInteraction(maid.getUUID());
                Diag.flow("dish.collect_start", "收盘子: 女仆 {} 前往脏盘 {}", maid.getName().getString(), platePos);
            }
            break; // 每次只分配一个收盘子任务，避免多个女仆抢
        }
    }
    
    /**
     * 扫描女仆背包，超过阈值且有洗碗机时创建洗碗任务（独立任务，基于背包检测）
     * 以打单机为中心扫描，不依赖玩家位置
     */
    private static void scanMaidBackpacksAndStartWashing(ServerLevel level, BusinessManager manager) {
        int scanRange = PerformanceConfig.dishScanRange;
        
        // 遍历所有已激活打单机
        for (BlockPos machinePos : ActivationCache.getActivatedMachines(level)) {
            if (!ProgressionManager.isDishwashingUnlocked(level, machinePos)) continue;
            if (!MaidUtils.isScheduleBoardEnabled(level, machinePos, MaidUtils.SCHED_AUTO_WASH)) continue;
            
            // 使用TaskManager的中心化缓存（每20tick错峰更新一次），避免重复扫描
            List<BlockPos> dishwashers = TaskManager.getInstance().getCachedDishwashers(level, machinePos);
            if (dishwashers.isEmpty()) {
                continue; // 这台打单机附近没有洗碗机，跳过
            }
            
            // 查找附近的侍者女仆（scanRange格范围内）
            List<EntityMaid> nearbyMaids = new ArrayList<>();
            for (ServerLevel lvl : level.getServer().getAllLevels()) {
                nearbyMaids.addAll(lvl.getEntitiesOfClass(EntityMaid.class, 
                    SpaceUtil.worldBox(lvl, machinePos, scanRange)));
            }
            
            for (EntityMaid maid : nearbyMaids) {
                if (maid == null || !maid.isAlive()) continue;
                
                // 只处理侍者职业的女仆
                if (!MaidUtils.TASK_WAITER.equals(MaidUtils.getTaskUid(maid))) continue;
                
                // 店名闸门：不同餐厅的侍者不洗本店的盘子
                if (!RestaurantOwner.canServe(level, maid, machinePos)) continue;
                
                // 任务冲突检查
                if (TaskManager.getInstance().hasMaidTask(maid.getUUID())) continue;
                if (MaidUtils.isOccupied(maid)) continue;
                
                // 检查背包脏盘子数量
                int dirtyCount = DishwashingBridge.countDirtyPlatesInMaid(maid);
                int minPlates = DishwashingBridge.getMinPlatesToWash(level, machinePos);
                
                if (dirtyCount >= minPlates) {
                    // 找到最近的洗碗机（必须落在该女仆工作半径内，否则车万女仆不会执行目标）
                    BlockPos nearestDw = null;
                    double minDist = Double.MAX_VALUE;
                    for (BlockPos dwPos : dishwashers) {
                        if (!MaidUtils.isWithinMaidRange(maid, dwPos)) continue;
                        double dist = SpaceUtil.distSqr(maid, dwPos);
                        if (dist < minDist) {
                            minDist = dist;
                            nearestDw = dwPos;
                        }
                    }
                    
                    if (nearestDw != null && !dishTasks.containsKey(taskKey(level, nearestDw))) {
                        
                        // TaskManager集成
                        String taskId = TaskManager.getInstance().createTask(TaskManager.TYPE_DISHWASHING, nearestDw, machinePos);
                        if (taskId != null) {
                            dishTasks.put(taskKey(level, nearestDw), new DishTask(nearestDw, maid, machinePos));
                            TaskManager.getInstance().assignTask(maid.getUUID(), TaskManager.TYPE_DISHWASHING, level);
                            // 新任务也要立刻标 IN_PROGRESS，否则洗碗流程超过 600t 会被 ASSIGNED 超时误作废
                            TaskManager.getInstance().startInteraction(maid.getUUID());
                        }
                    }
                }
            }
        }
    }
    
    /**
     * 找到指定位置附近最近的已激活打单机
     */
    private static BlockPos findNearestActivatedMachine(ServerLevel level, BlockPos center, BusinessManager manager) {
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;
        for (BlockPos machinePos : ActivationCache.getActivatedMachines(level)) {
            double dist = machinePos.distSqr(center);
            if (dist < minDist) {
                minDist = dist;
                nearest = machinePos;
            }
        }
        return nearest;
    }

    /**
     * 收盘子任务（独立任务，只负责收一个脏盘子）
     */
    private static class CollectPlateTask {
        final BlockPos machinePos;
        int state; // 0=前往盘子, 1=收取
        long lastChange;
        final long startTime;
        final WeakReference<EntityMaid> maidRef;
        BlockPos currentPlatePos;

        CollectPlateTask(BlockPos platePos, EntityMaid maid, BlockPos machinePos) {
            this.machinePos = machinePos;
            this.state = 0;
            this.startTime = maid.level().getGameTime();
            // 从创建时刻起算移动计时：旧版写 0，任务创建后的第一轮就满足「now-lastChange>100」把目标清空
            this.lastChange = this.startTime;
            this.maidRef = new WeakReference<EntityMaid>(maid);
            this.currentPlatePos = platePos;
            MaidUtils.setOccupied(maid, true);
            // 显示侍者收盘子气泡
            try {
                com.icewolf.maidrestaurant.business.util.MaidChatBubbleHelper.waiterCollectPlate(maid);
            } catch (Exception e) {}
        }

        void cleanup() {
            EntityMaid maid = (EntityMaid)this.maidRef.get();
            if (maid != null) {
                try {
                    // 调用 MaidUtils.resetMaidState 彻底重置女仆状态
                    MaidUtils.resetMaidState(maid);
                } catch (Throwable t) {
                    Diag.warn("dish.reset_fail_collect", "收盘子任务清理时MaidUtils.resetMaidState 失败", t);
                    // 回退：手动清理
                    try {
                        maid.getNavigation().stop();
                        maid.getBrain().eraseMemory(net.minecraft.world.entity.ai.memory.MemoryModuleType.WALK_TARGET);
                        maid.getBrain().eraseMemory(net.minecraft.world.entity.ai.memory.MemoryModuleType.PATH);
                    } catch (Throwable t2) {}
                    MaidUtils.setOccupied(maid, false);
                }
            }
        }
    }

    private static class DishTask {
        final BlockPos dishwasherPos;
        final BlockPos machinePos;
        int state;
        long lastChange;
        final long startTime; // 任务开始时间，用于总超时检测
        final WeakReference<EntityMaid> maidRef;
        BlockPos currentPlatePos;

        DishTask(BlockPos dishwasherPos, EntityMaid maid, BlockPos machinePos) {
            this(dishwasherPos, maid, machinePos, 0);
        }

        /** @param initialState 从 PersistentData 恢复时的阶段（新任务传 0） */
        DishTask(BlockPos dishwasherPos, EntityMaid maid, BlockPos machinePos, int initialState) {
            this.dishwasherPos = dishwasherPos;
            this.machinePos = machinePos;
            this.state = initialState;
            long now = maid.level().getGameTime();
            this.startTime = now; // 恢复的任务从当前时间重新计时，避免一进存档就超时
            this.lastChange = initialState > 0 ? now : 0L;
            this.maidRef = new WeakReference<EntityMaid>(maid);
            this.currentPlatePos = null;
            MaidUtils.setOccupied(maid, true);
            DishwashingBridge.persistDishTask(maid, this);
            // 显示侍者洗碗气泡（恢复的任务不再重复弹）
            if (initialState == 0) {
                try {
                    com.icewolf.maidrestaurant.business.util.MaidChatBubbleHelper.waiterWashing(maid);
                } catch (Exception e) {}
            }
        }

        void cleanup() {
            EntityMaid maid = (EntityMaid)this.maidRef.get();
            if (maid != null) {
                DishwashingBridge.clearPersistedDishTask(maid);
                try {
                    // 调用 MaidUtils.resetMaidState 彻底重置女仆状态
                    MaidUtils.resetMaidState(maid);
                } catch (Throwable t) {
                    Diag.warn("dish.reset_fail_wash", "洗碗任务清理时MaidUtils.resetMaidState 失败", t);
                    // 回退：手动清理
                    try {
                        maid.getNavigation().stop();
                        maid.getBrain().eraseMemory(net.minecraft.world.entity.ai.memory.MemoryModuleType.WALK_TARGET);
                        maid.getBrain().eraseMemory(net.minecraft.world.entity.ai.memory.MemoryModuleType.PATH);
                    } catch (Throwable t2) {}
                    MaidUtils.setOccupied(maid, false);
                }
            }
        }
    }

    /**
     * 通过反射调用Block.useWithoutItem方法（protected方法）
     * 用于收盘子时触发FoodPlateBlock的右键交互，避免破坏粒子和掉落物
     */
    private static InteractionResult invokeUseWithoutItem(net.minecraft.world.level.block.state.BlockState state, 
            net.minecraft.world.level.Level level, net.minecraft.core.BlockPos pos, 
            net.minecraft.world.entity.player.Player player, net.minecraft.world.phys.BlockHitResult hit) {
        try {
            java.lang.reflect.Method useMethod = state.getBlock().getClass().getMethod("useWithoutItem",
                net.minecraft.world.level.block.state.BlockState.class,
                net.minecraft.world.level.Level.class,
                net.minecraft.core.BlockPos.class,
                net.minecraft.world.entity.player.Player.class,
                net.minecraft.world.phys.BlockHitResult.class);
            useMethod.setAccessible(true);
            return (InteractionResult) useMethod.invoke(state.getBlock(), state, level, pos, player, hit);
        } catch (Exception e) {
            Diag.warnEvery("dish.use_item", 600L, "反射调用useWithoutItem失败", e);
            return InteractionResult.FAIL;
        }
    }
}
