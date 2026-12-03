package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.DishwasherBlockEntity;
import com.icewolf.maidrestaurant.business.util.Diag;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import com.icewolf.maidrestaurant.business.util.MaidChatBubbleHelper;
import com.icewolf.maidrestaurant.business.config.GameplayConfig;
import com.icewolf.maidrestaurant.business.config.PerformanceConfig;
import com.icewolf.maidrestaurant.business.core.BusinessManager;
import com.icewolf.maidrestaurant.business.core.MaidUtils;
import com.icewolf.maidrestaurant.business.core.ProgressionManager;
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
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;

public class DishwashingBridge {
    private static final int STATE_GO_TO_PLATE = 0;
    private static final int STATE_COLLECT = 1;
    private static final int STATE_GO_TO_DISHWASHER = 2;
    private static final int STATE_INSERT = 3;
    private static final int STATE_WAIT_WASH = 4;
    private static final int STATE_TAKE_CLEAN = 5;
    private static final int STATE_GO_TO_RACK = 6;
    private static final int STATE_PUT_TO_RACK = 7;
    private static final int MAX_PLATES_PER_WASH = 16;
    // 键 = 维度@目标坐标：任务表是全局的，多维度同坐标不能互相顶掉；tick 时只处理本维度的键。
    private static final Map<String, DishTask> dishTasks = new HashMap<String, DishTask>();
    private static final Map<String, CollectPlateTask> collectTasks = new HashMap<String, CollectPlateTask>();

    private static String taskKey(ServerLevel level, BlockPos pos) {
        return level.dimension().location() + "@" + pos.asLong();
    }

    /** 服务器启动时清空洗碗/收盘流程任务（见 {@link RuntimeState}）。 */
    public static void clearRuntimeState() {
        dishTasks.clear();
        collectTasks.clear();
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
            MaidRestaurantBusiness.LOGGER.error("Dishwashing: isDirtyStage check failed", t);
        }
        return false;
    }

    public static void tickDishwashing(ServerLevel level, BusinessManager manager) {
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
            MaidRestaurantBusiness.LOGGER.error("Error in dishwashing scan", t);
        }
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
                Diag.flow("dishwashingbridge:171", "收盘子: 任务总超时（{}tick），强制结束 女仆={}", taskDuration, maid.getName().getString());
                TaskManager.getInstance().failTask(maid.getUUID(), "collect plate timeout");
                task.cleanup();
                it.remove();
                continue;
            }
            
            switch (task.state) {
                case 0: { // 前往脏盘子
                    if (task.currentPlatePos == null) {
                        task.currentPlatePos = DishwashingBridge.findNearestDirtyPlate(level, maid);
                        task.lastChange = now;
                        if (task.currentPlatePos == null) {
                            TaskManager.getInstance().completeTask(maid.getUUID());
                            task.cleanup();
                            it.remove();
                            break;
                        }
                    }
                    // 移动超时保护
                    if (now - task.lastChange > 100L && !MaidUtils.isNear(maid, task.currentPlatePos, 3.0)) {
                        task.currentPlatePos = null;
                        break;
                    }
                    if (MaidUtils.isNear(maid, task.currentPlatePos, 3.0)) {
                        task.state = 1;
                        break;
                    }
                    MaidUtils.moveToSide(maid, task.currentPlatePos, 0.3);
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

    /**
     * 只停止移动：擦掉 WALK_TARGET 并停导航，不动占用标记 / TaskManager / PersistentData。
     *
     * <p>洗碗任务 state4 要在机器旁等洗碗机出盘子（最多 200tick）。若保留指向洗碗机的
     * WALK_TARGET（closeDistance=0），车万 WalkToTarget 每 tick 续约导航，会把女仆一路
     * 推到洗碗机方块顶上（该方块占满一格，顶部是最近可达站立点）。</p>
     *
     * <p>不能调 resetMaidState：那会清掉正在跑的洗碗流程标记。</p>
     */
    private static void stopNavigation(EntityMaid maid) {
        try {
            maid.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
        } catch (Throwable t) {}
        try {
            maid.getNavigation().stop();
        } catch (Throwable t) {}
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
                    Diag.flow("dishwashingbridge:240", "洗碗: 洗碗机 {} 已消失，立即结束任务 女仆={} 当前状态={}", task.dishwasherPos, maid.getName().getString(), task.state);
                    TaskManager.getInstance().failTask(maid.getUUID(), "dishwasher disappeared");
                    task.cleanup();
                    it.remove();
                    continue;
                }
            }
            
            // 总超时保护：如果任务持续超过1200tick（60秒），强制结束，避免女仆永远卡住
            long taskDuration = now - task.startTime;
            if (taskDuration > 1200L) {
                Diag.flow("dishwashingbridge:252", "洗碗: 任务总超时（{}tick，阈值1200tick），强制结束 女仆={} 当前状态={} 洗碗机={} 当前盘子={}", taskDuration, maid.getName().getString(), task.state, task.dishwasherPos, task.currentPlatePos);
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
                        Diag.flow("dishwashingbridge:274", "洗碗: 无洗碗机位置，任务结束 女仆={}", maid.getName().getString());
                        TaskManager.getInstance().failTask(maid.getUUID(), "no dishwasher position");
                        task.cleanup();
                        it.remove();
                        break;
                    }
                    task.state = 2;
                    task.lastChange = now;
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
                            Diag.flow("dishwashingbridge:294", "洗碗：洗碗机不存在，任务结束");
                            TaskManager.getInstance().failTask(maid.getUUID(), "dishwasher not exist in state 2");
                            task.cleanup();
                            it.remove();
                            break;
                        }
                        task.lastChange = now;
                    }
                    if (MaidUtils.isNear(maid, task.dishwasherPos, 2.5)) {
                        // 到达即停：state4 要在机器旁等 10 秒，残留的
                        // WALK_TARGET(closeDistance=0) 会把女仆一路拉上洗碗机顶部。
                        stopNavigation(maid);
                        task.state = 3;
                        task.lastChange = now;
                        break;
                    }
                    // 移动超时保护：如果在state 2停留超过200tick还没到，结束任务
                    if (now - task.lastChange > 200L && task.state == 2) {
                        Diag.flow("dishwashingbridge:309", "洗碗: 去洗碗机移动超时，结束任务 女仆={} 洗碗机={}", maid.getName().getString(), task.dishwasherPos);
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
                        stopNavigation(maid);
                        task.state = 4;
                        task.lastChange = now;
                        break;
                    }
                    Diag.flow("dishwashingbridge:324", "洗碗：放入脏盘子失败，结束任务 女仆={}", maid.getName().getString());
                    TaskManager.getInstance().failTask(maid.getUUID(), "insert dirty plates failed");
                    task.cleanup();
                    it.remove();
                    break;
                }
                case 4: {
                    if (DishwashingBridge.canTakeCleanPlates(level, task.dishwasherPos)) {
                        task.state = 5;
                        break;
                    }
                    if (now - task.lastChange <= 200L) break;
                    Diag.flow("dishwashingbridge:336", "洗碗：等待超时，结束任务 女仆={}", maid.getName().getString());
                    TaskManager.getInstance().failTask(maid.getUUID(), "wait for clean plates timeout");
                    task.cleanup();
                    it.remove();
                    break;
                }
                case 5: {
                    DishwashingBridge.takeCleanPlatesFromDishwasher(level, maid, task.dishwasherPos);
                    task.state = 6;
                    task.lastChange = now;
                    break;
                }
                case 6: {
                    if (task.lastChange == 0) task.lastChange = now;
                    BlockPos rackPos = DishwashingBridge.findNearestPlateRack(level, maid);
                    if (rackPos == null) {
                        Diag.flow("dishwashingbridge:352", "洗碗：未找到盘子架，任务结束");
                        MaidChatBubbleHelper.waiterPlateRackNotFound(maid);
                        TaskManager.getInstance().completeTask(maid.getUUID());
                        task.cleanup();
                        it.remove();
                        break;
                    }
                    if (MaidUtils.isNear(maid, rackPos, 3.0)) {
                        task.state = 7;
                        task.lastChange = now;
                        break;
                    }
                    // 移动超时保护：如果在state 6停留超过200tick还没到，结束任务
                    if (now - task.lastChange > 200L) {
                        Diag.flow("dishwashingbridge:366", "洗碗: 去盘子架移动超时，结束任务 女仆={} 盘子架={}", maid.getName().getString(), rackPos);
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
        // 优先走 TaskManager 中心化缓存（10tick更新、按激活打单机隔离），避免每个女仆各自±12/y±4立方扫描
        try {
            BlockPos cached = TaskManager.getInstance().getNearestCachedDirtyPlate(level, maid);
            if (cached != null) {
                if (PerformanceConfig.debugPerformance) TaskManager.perfDishCacheHit++;
                return cached;
            }
        } catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.error("[洗碗] 脏盘缓存查询异常，回退立方扫描", t);
        }
        if (PerformanceConfig.debugPerformance) TaskManager.perfDishFallback++;
        return scanNearestDirtyPlate(level, maid);
    }

    private static BlockPos scanNearestDirtyPlate(ServerLevel level, EntityMaid maid) {
        double mx = MaidUtils.getX((Entity)maid);
        double my = MaidUtils.getY((Entity)maid);
        double mz = MaidUtils.getZ((Entity)maid);
        BlockPos center = BlockPos.containing((double)mx, (double)my, (double)mz);
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.betweenClosed((BlockPos)center.offset(-12, -4, -12), (BlockPos)center.offset(12, 4, 12))) {
            double dz;
            double dy;
            double dx;
            double d;
            BlockState state = level.getBlockState(pos);
            if (!state.getBlock().getClass().getName().contains("FoodPlateBlock") || !DishwashingBridge.isDirtyStage(state) || !((d = (dx = (double)pos.getX() + 0.5 - mx) * dx + (dy = (double)pos.getY() + 0.5 - my) * dy + (dz = (double)pos.getZ() + 0.5 - mz) * dz) < minDist)) continue;
            minDist = d;
            nearest = pos.immutable();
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
            MaidRestaurantBusiness.LOGGER.error("[洗碗] 盘子架缓存查询异常，回退立方扫描", t);
        }
        if (PerformanceConfig.debugPerformance) TaskManager.perfDishFallback++;
        return scanNearestPlateRack(level, maid);
    }

    private static BlockPos scanNearestPlateRack(ServerLevel level, EntityMaid maid) {
        double mx = MaidUtils.getX((Entity)maid);
        double my = MaidUtils.getY((Entity)maid);
        double mz = MaidUtils.getZ((Entity)maid);
        BlockPos center = BlockPos.containing((double)mx, (double)my, (double)mz);
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.betweenClosed((BlockPos)center.offset(-12, -4, -12), (BlockPos)center.offset(12, 4, 12))) {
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
            MaidRestaurantBusiness.LOGGER.error("Error collecting dirty plate via use", t);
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
            MaidRestaurantBusiness.LOGGER.error("Error inserting dirty plates", t);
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
            MaidRestaurantBusiness.LOGGER.error("Error taking clean plates", t);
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
            
            // 使用TaskManager的中心化缓存（每10tick更新一次），避免重复扫描
            List<BlockPos> dishwashers = TaskManager.getInstance().getCachedDishwashers(level, machinePos);
            if (dishwashers.isEmpty()) {
                continue; // 这台打单机附近没有洗碗机，跳过
            }
            
            // 查找附近的侍者女仆（scanRange格范围内）
            List<EntityMaid> nearbyMaids = new ArrayList<>();
            for (ServerLevel lvl : level.getServer().getAllLevels()) {
                nearbyMaids.addAll(lvl.getEntitiesOfClass(EntityMaid.class, 
                    new AABB(machinePos).inflate(scanRange)));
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
                    // 找到最近的洗碗机
                    BlockPos nearestDw = null;
                    double minDist = Double.MAX_VALUE;
                    for (BlockPos dwPos : dishwashers) {
                        double dist = dwPos.distSqr(maid.blockPosition());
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
            this.lastChange = 0L;
            this.startTime = maid.level().getGameTime();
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
                    Diag.warn("dishwashingbridge:848", "收盘子任务清理时MaidUtils.resetMaidState 失败", t);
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
            this.dishwasherPos = dishwasherPos;
            this.machinePos = machinePos;
            this.state = 0;
            this.lastChange = 0L;
            this.startTime = maid.level().getGameTime();
            this.maidRef = new WeakReference<EntityMaid>(maid);
            this.currentPlatePos = null;
            MaidUtils.setOccupied(maid, true);
            // 显示侍者洗碗气泡
            try {
                com.icewolf.maidrestaurant.business.util.MaidChatBubbleHelper.waiterWashing(maid);
            } catch (Exception e) {}
        }

        void cleanup() {
            EntityMaid maid = (EntityMaid)this.maidRef.get();
            if (maid != null) {
                try {
                    // 调用 MaidUtils.resetMaidState 彻底重置女仆状态
                    MaidUtils.resetMaidState(maid);
                } catch (Throwable t) {
                    Diag.warn("dishwashingbridge:892", "洗碗任务清理时MaidUtils.resetMaidState 失败", t);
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
            MaidRestaurantBusiness.LOGGER.error("反射调用useWithoutItem失败", e);
            return InteractionResult.FAIL;
        }
    }
}
