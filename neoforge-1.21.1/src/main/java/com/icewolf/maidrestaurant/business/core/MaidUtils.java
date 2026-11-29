package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;

public class MaidUtils {
    private static Method GET_X;
    private static Method GET_Y;
    private static Method GET_Z;
    private static Method NAV_GET;
    private static Method NAV_MOVE_TO;
    private static Method GET_AVAILABLE_INV;
    private static Method GET_TASK;
    private static boolean init;
    /** 本体 0.5.x 的厨师职业 UID 是 {@code maid_restaurant:chef}（职业名"主厨"）。 */
    public static final String TASK_COOK = "maid_restaurant:chef";
    public static final String TASK_WAITER = "maid_restaurant:waiter";
    private static final Set<EntityMaid> occupiedMaids;
    
    // 女仆任务跟踪（用于卡住自愈和员工人数统计）
    private static final Map<UUID, MaidTaskInfo> taskTracker = new HashMap<>();

    // 自愈去抖：女仆首次疑似"空闲卡住/幽灵忙碌"的 gameTime，必须连续无在制信号达到宽限才重置
    // 10 秒宽限用于过滤烹饪在"两份请求之间 / 站定交互 / 坐凳前后"的合法瞬时空档，避免误打断做菜
    private static final long SELF_HEAL_GRACE_TICKS = 200L;
    private static final Map<UUID, Long> idleSuspectSince = new HashMap<>();
    private static final Map<UUID, Long> ghostSuspectSince = new HashMap<>();

    /**
     * 服务器启动时清空女仆占用、任务跟踪与自愈嫌疑状态（见 {@link RuntimeState}）。
     * 女仆归属不再有运行期绑定表：一律按执照店名现算（见 RestaurantOwner）。
     */
    public static void clearRuntimeState() {
        occupiedMaids.clear();
        taskTracker.clear();
        idleSuspectSince.clear();
        ghostSuspectSince.clear();
    }

    /**
     * 女仆离开世界（跨维度传送 / 卸载 / 死亡）时只清<b>瞬态</b>引用，保留物品、健康证、
     * 绑定来源与持久化数据；重载时从实际实体名单重新发现，不依赖实体加入事件。
     */
    public static void onMaidLeaveLevel(EntityMaid maid) {
        if (maid == null) {
            return;
        }
        occupiedMaids.remove(maid);
        taskTracker.remove(maid.getUUID());
        idleSuspectSince.remove(maid.getUUID());
        ghostSuspectSince.remove(maid.getUUID());
    }

    /**
     * 当前维度<b>全部已加载女仆</b>的快照（不做空间范围查询、不加载新区块）。
     *
     * <p>不能用 {@code TaskManager.getCachedMaids(level)}：那是「激活打单机周围」的派单缓存，
     * 没有激活打单机时为空，机器扫描范围外的已加载女仆也不会进名单 → 自愈扫描漏执行。
     * 本方法也能发现「服务端装本 Mod 前就存好」的女仆。
     */
    static List<EntityMaid> getLoadedMaids(ServerLevel level) {
        List<EntityMaid> maids = new ArrayList<EntityMaid>();
        for (Entity entity : level.getAllEntities()) {
            if (entity instanceof EntityMaid maid && maid.level() == level
                    && maid.isAlive() && !maid.isRemoved()) {
                maids.add(maid);
            }
        }
        return maids;
    }

    
    public static class MaidTaskInfo {
        public long startTime;
        public double startX, startY, startZ;
        public BlockPos machinePos; // 所属打单机
        public String taskType; // "delivery", "cooking", "packaging", "dishwashing"
        
        public MaidTaskInfo(long startTime, double x, double y, double z, BlockPos machinePos, String taskType) {
            this.startTime = startTime;
            this.startX = x;
            this.startY = y;
            this.startZ = z;
            this.machinePos = machinePos;
            this.taskType = taskType;
        }
    }

    private static void init() {
        if (init) {
            return;
        }
        try {
            GET_X = Entity.class.getDeclaredMethod("getX", new Class[0]);
            GET_X.setAccessible(true);
            GET_Y = Entity.class.getDeclaredMethod("getY", new Class[0]);
            GET_Y.setAccessible(true);
            GET_Z = Entity.class.getDeclaredMethod("getZ", new Class[0]);
            GET_Z.setAccessible(true);
        }
        catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.warn("MaidUtils: position methods failed: {}", t.toString());
        }
        try {
            NAV_GET = Mob.class.getDeclaredMethod("getNavigation", new Class[0]);
            NAV_GET.setAccessible(true);
            NAV_MOVE_TO = PathNavigation.class.getDeclaredMethod("moveTo", Double.TYPE, Double.TYPE, Double.TYPE, Double.TYPE);
            NAV_MOVE_TO.setAccessible(true);
        }
        catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.warn("MaidUtils: navigation failed: {}", t.toString());
        }
        try {
            for (Method m : EntityMaid.class.getMethods()) {
                if (!m.getName().equals("getAvailableInv")) continue;
                GET_AVAILABLE_INV = m;
                break;
            }
            for (Method m : EntityMaid.class.getMethods()) {
                if (!m.getName().equals("getTask") || m.getParameterCount() != 0) continue;
                GET_TASK = m;
                break;
            }
        }
        catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.warn("MaidUtils: maid methods failed: {}", t.toString());
        }
        init = true;
    }

    public static double getX(Entity e) {
        MaidUtils.init();
        try {
            return (Double)GET_X.invoke(e, new Object[0]);
        }
        catch (Throwable t) {
            return e.getX();
        }
    }

    public static double getY(Entity e) {
        MaidUtils.init();
        try {
            return (Double)GET_Y.invoke(e, new Object[0]);
        }
        catch (Throwable t) {
            return e.getY();
        }
    }

    public static double getZ(Entity e) {
        MaidUtils.init();
        try {
            return (Double)GET_Z.invoke(e, new Object[0]);
        }
        catch (Throwable t) {
            return e.getZ();
        }
    }

    public static String getTaskUid(EntityMaid maid) {
        MaidUtils.init();
        try {
            Object task = GET_TASK.invoke(maid, new Object[0]);
            if (task == null) {
                return null;
            }
            Method getUid = task.getClass().getMethod("getUid", new Class[0]);
            Object uid = getUid.invoke(task, new Object[0]);
            return uid != null ? uid.toString() : null;
        }
        catch (Throwable t) {
            return null;
        }
    }

    public static boolean isCookMaid(EntityMaid maid) {
        return taskMatches(TASK_COOK, MaidUtils.getTaskUid(maid));
    }

    /** 职业 UID 匹配；{@code want == null} 表示不限职业。 */
    public static boolean taskMatches(String want, String actual) {
        return want == null || want.equals(actual);
    }

    public static boolean isWaiterMaid(EntityMaid maid) {
        return TASK_WAITER.equals(MaidUtils.getTaskUid(maid));
    }

    public static IItemHandler getInventory(EntityMaid maid) {
        MaidUtils.init();
        try {
            Object inv = GET_AVAILABLE_INV.invoke(maid, true);
            if (inv instanceof IItemHandler) {
                IItemHandler handler = (IItemHandler)inv;
                return handler;
            }
        }
        catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.error("MaidUtils: getInventory failed", t);
        }
        return null;
    }

    public static boolean isNear(EntityMaid maid, BlockPos target, double range) {
        double dz;
        double dy;
        double dx = MaidUtils.getX((Entity)maid) - ((double)target.getX() + 0.5);
        return dx * dx + (dy = MaidUtils.getY((Entity)maid) - (double)target.getY()) * dy + (dz = MaidUtils.getZ((Entity)maid) - ((double)target.getZ() + 0.5)) * dz < range * range;
    }

    public static boolean moveTo(EntityMaid maid, BlockPos target, double speed) {
        try {
            // 使用 Brain Memory 系统，与女仆餐厅保持一致
            // WalkTarget 的到达距离为 1 格，确保女仆能精确到达目标位置
            maid.getBrain().setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(target, (float)speed, 1));
            return true;
        }
        catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.warn("MaidUtils: moveTo (Brain) failed to {}", target, t);
            // 回退到原版寻路
            try {
                return maid.getNavigation().moveTo((double)target.getX() + 0.5, target.getY(), (double)target.getZ() + 0.5, speed);
            } catch (Throwable t2) {
                return false;
            }
        }
    }

    public static boolean moveToSide(EntityMaid maid, BlockPos target, double speed) {
        try {
            var level = maid.level();
            // 枚举目标四周水平相邻格，挑"放得下女仆、脚下有支撑"且离女仆最近的一格；
            // 每拍重新枚举，原选侧途中被占会自动换到别的可站侧
            BlockPos bestSide = null;
            double bestDistSqr = Double.MAX_VALUE;
            for (Direction dir : Direction.Plane.HORIZONTAL) {
                BlockPos side = target.relative(dir);
                AABB boxAt = maid.getDimensions(maid.getPose())
                        .makeBoundingBox(Vec3.atBottomCenterOf(side));
                if (!level.noCollision(maid, boxAt)) {
                    continue; // 该格被方块/生物占据，放不下女仆
                }
                boolean supported = !level.getBlockState(side.below())
                        .getCollisionShape(level, side.below()).isEmpty();
                if (!supported) {
                    continue; // 脚下悬空，避免走过去掉落或寻路不可达
                }
                double distSqr = maid.distanceToSqr(side.getX() + 0.5, side.getY(), side.getZ() + 0.5);
                if (distSqr < bestDistSqr) {
                    bestDistSqr = distSqr;
                    bestSide = side;
                }
            }
            if (bestSide != null) {
                maid.getBrain().setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(bestSide, (float)speed, 1));
                return true;
            }
            // 四周都不可站（被顾客围住）：不设无效目标，返回 false，调用方下拍再试（等待顾客走开）
            return false;
        }
        catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.warn("MaidUtils: moveToSide (Brain) failed to {}", target, t);
            // 回退到原版寻路
            try {
                return maid.getNavigation().moveTo((double)target.getX() + 0.5, target.getY(), (double)target.getZ() + 0.5, speed);
            } catch (Throwable t2) {
                return false;
            }
        }
    }

    /**
     * 把女仆从「女仆餐厅 / 营业中」的任何中间态彻底拉回空闲。
     *
     * <p>0.5.x 版实现：旧版的 RequestManager / BehaviorUtils / BlockUsageManager /
     * CheckRateManager 已全部删除，这里改用本体的公开 API（见 {@link MaidRestaurantCompat}）。
     * 顺序不能乱：<b>先释放请求与占块，再清移动记忆</b>——否则 waiter/chef 行为会在同一 tick
     * 从残留请求里重新写回 WALK_TARGET，把刚刚清掉的目标顶回来。
     */
    public static void resetMaidState(ServerLevel level, EntityMaid maid) {
        if (maid == null) return;
        try {
            // 1. 下坐骑 / 从厨凳起身
            try {
                maid.stopRiding();
            } catch (Throwable t) {}
            // 2. 释放请求总线上该女仆认领的全部请求（送餐 + 烹饪）。
            //    这是「任务结束后被残留请求拉走」的根治点，必须排在清记忆之前。
            MaidRestaurantCompat.releaseRequests(level, maid);
            // 3. 释放方块占用（0.5.x: BlockUsageUtil）
            MaidRestaurantCompat.releaseBlockUsage(maid);
            // 4. 清除本体目标相位（TARGET_POS / TARGET_TYPE）
            MaidRestaurantCompat.eraseTarget(maid);
            // 5. 停止导航并清除原版移动记忆
            try {
                maid.getNavigation().stop();
            } catch (Throwable t) {}
            try {
                Brain<?> brain = maid.getBrain();
                brain.eraseMemory(MemoryModuleType.WALK_TARGET);
                brain.eraseMemory(MemoryModuleType.PATH);
                brain.eraseMemory(MemoryModuleType.LOOK_TARGET);
            } catch (Throwable t) {
                MaidRestaurantBusiness.LOGGER.warn("resetMaidState: erase brain memories failed", t);
            }
            // 6. 兜底：清空全部大脑记忆（removeAllMemories 不存在时退回逐个擦除）
            try {
                java.lang.reflect.Method removeAllMemories = maid.getBrain().getClass().getMethod("removeAllMemories");
                removeAllMemories.invoke(maid.getBrain());
            } catch (Throwable t) {
                try {
                    Brain<?> brain = maid.getBrain();
                    brain.eraseMemory(MemoryModuleType.WALK_TARGET);
                    brain.eraseMemory(MemoryModuleType.PATH);
                    brain.eraseMemory(MemoryModuleType.LOOK_TARGET);
                    brain.eraseMemory(MemoryModuleType.ATTACK_TARGET);
                    brain.eraseMemory(MemoryModuleType.INTERACTION_TARGET);
                } catch (Throwable t2) {}
            }
            // 7. 重置 AI 状态，强制下一 tick 重新评估
            try {
                maid.setNoAi(true);
                maid.setNoAi(false);
            } catch (Throwable t) {}
            // 8. 解除经营模组的忙碌标记（防止任务异常结束后女仆一直卡住）
            try {
                if (MaidUtils.isOccupied(maid)) {
                    MaidUtils.setOccupied(maid, false);
                }
            } catch (Throwable t) {}
        } catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.error("resetMaidState: failed", t);
        }
        // 9. 清掉各 Bridge 写在 PersistentData 上的流程标记。
        //    不走这一步的女仆在新一轮里会被残留的 BusinessXxxStage 当成「还在流程中」，永远接不到新任务。
        clearBusinessTags(maid);
    }

    /**
     * 便捷重载：调用方手上只有女仆实体时用这个（等价于旧的 {@code TaskSafetyUtils.resetMaidState}）。
     * 非服务端实体（客户端）不做任何事。
     */
    public static void resetMaidState(EntityMaid maid) {
        if (maid == null) return;
        if (maid.level() instanceof ServerLevel level) {
            resetMaidState(level, maid);
        }
    }

    /** 清除所有经营流程写在女仆 PersistentData 上的标记（各 Bridge 的 stage/目标/起点字段）。 */
    public static void clearBusinessTags(EntityMaid maid) {
        if (maid == null) return;
        try {
            CompoundTag data = maid.getPersistentData();
            data.remove("BusinessDeliverCounter");
            data.remove("BusinessDeliverCustomerId");
            data.remove("BusinessDeliverStage");
            data.remove("BusinessPackCounter");
            data.remove("BusinessPackStage");
            data.remove("BusinessWashCounter");
            data.remove("BusinessWashStage");
            data.remove("BusinessCollectPlate");
            data.remove("BusinessCollectStage");
            data.remove("BusinessGreetNpc");
            data.remove("BusinessGreetMachine");
            data.remove("BusinessGreetClip");
            data.remove("BusinessGreetCounter");
            data.remove("BusinessGreetStage");
            data.remove("BusinessGreetOrderId");
            data.remove("BusinessGreetWaitSince");
            data.remove("BusinessGreetStart");
            data.remove("BusinessFetchMachine");
            data.remove("BusinessFetchCounter");
            data.remove("BusinessFetchSource");
            data.remove("BusinessFetchStage");
            data.remove("BusinessFetchSlot");
            data.remove("BusinessFetchClip");
            data.remove("BusinessFetchOrderId");
            data.remove("BusinessFetchDelivery");
            data.remove("BusinessFetchStart");
            data.remove("BusinessFetchWaitSince");
            data.remove("BusinessFetchLock");
            data.remove("BusinessBellMachine");
            data.remove("BusinessBellBellPos");
            data.remove("BusinessBellStage");
            data.remove("BusinessBellStart");
            data.remove("BusinessBellWaitSince");
            data.remove("BusinessBellOrderId");
            data.remove("BusinessBellTarget");
            data.remove("BusinessBellTargetIsCounter");
        } catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.warn("resetMaidState: 清除女仆任务标记失败 {}", t.toString());
        }
    }

    public static boolean isOccupied(EntityMaid maid) {
        return occupiedMaids.contains(maid);
    }

    public static void setOccupied(EntityMaid maid, boolean occupied) {
        if (occupied) {
            occupiedMaids.add(maid);
        } else {
            occupiedMaids.remove(maid);
            // 清除任务跟踪
            taskTracker.remove(maid.getUUID());
        }
    }
    
    /**
     * 检查女仆是否有任务跟踪记录
     */
    public static boolean hasTaskTracker(UUID maidUUID) {
        return taskTracker.containsKey(maidUUID);
    }
    
    /**
     * 标记女仆开始执行任务（记录任务信息用于卡住检测和人数统计）
     */
    public static void startTask(EntityMaid maid, BlockPos machinePos, String taskType, long currentTick) {
        taskTracker.put(maid.getUUID(), new MaidTaskInfo(
            currentTick,
            MaidUtils.getX((Entity)maid),
            MaidUtils.getY((Entity)maid),
            MaidUtils.getZ((Entity)maid),
            machinePos,
            taskType
        ));
    }
    
    /**
     * 检测卡住的女仆并自动重置
     * @param stuckTimeoutTicks 卡住超时时间（tick，默认600=30秒）
     * @param minMoveDistance 最小移动距离（方块，小于此值视为卡住）
     * @return 被重置的女仆数量
     */
    public static int checkAndResetStuckMaids(ServerLevel level, long currentTick, int stuckTimeoutTicks, double minMoveDistance) {
        if (taskTracker.isEmpty()) return 0;
        
        int resetCount = 0;
        // resetMaidState → setOccupied(false) 会 remove taskTracker 条目，必须遍历快照避免 CME
        for (Map.Entry<UUID, MaidTaskInfo> entry : new ArrayList<Map.Entry<UUID, MaidTaskInfo>>(taskTracker.entrySet())) {
            UUID maidUUID = entry.getKey();
            MaidTaskInfo info = entry.getValue();
            
            // 检查任务是否超时
            if (currentTick - info.startTime < stuckTimeoutTicks) continue;
            
            // 只查当前维度：外层 BusinessManager 已逐维度遍历；跨维度/卸载的由 EntityLeaveLevelEvent 清理
            Entity maidEntity = level.getEntity(maidUUID);
            if (!(maidEntity instanceof EntityMaid maid)) {
                continue;
            }

            
            // 检查女仆是否移动了
            double currentX = MaidUtils.getX((Entity)maid);
            double currentY = MaidUtils.getY((Entity)maid);
            double currentZ = MaidUtils.getZ((Entity)maid);
            double moveDist = Math.sqrt(
                (currentX - info.startX) * (currentX - info.startX) +
                (currentY - info.startY) * (currentY - info.startY) +
                (currentZ - info.startZ) * (currentZ - info.startZ)
            );
            
            if (moveDist < minMoveDistance) {
                // 女仆卡住了，重置（日志节流，10秒一条，动作每次执行）
                if (com.icewolf.maidrestaurant.business.util.LogThrottle.allow(
                        "stuck_selfheal:" + maid.getUUID(), currentTick)) {
                    MaidRestaurantBusiness.LOGGER.warn("女仆卡住自愈: 女仆 {} 任务类型={} 超时{}tick 仅移动{}方块，正在重置",
                        maid.getName().getString(), info.taskType, currentTick - info.startTime, moveDist);
                }
                MaidUtils.resetMaidState(level, maid);
                resetCount++;
            } else {
                // 女仆在移动，更新起始位置（延长检测）
                info.startX = currentX;
                info.startY = currentY;
                info.startZ = currentZ;
                info.startTime = currentTick;
            }
        }
        
        return resetCount;
    }
    
    /**
     * 某台打单机还能不能再接一位女仆干活。
     *
     * <p>口径：附近 32 格内、<b>属于本店</b>（执照店名与打单机一致，见 {@link RestaurantOwner}）
     * 且正在工作的女仆数量 < 该店等级允许的人数上限。
     * 没有执照 / 执照没写店名 / 别家店的女仆一概不计入，也不会被派活。
     */
    public static boolean canAcceptWorker(ServerLevel level, BlockPos machinePos) {
        if (machinePos == null) {
            return true;
        }
        int maxWorkers = ProgressionManager.getMaxWorkers(level, machinePos);
        int working = 0;
        List<EntityMaid> maids = (List<EntityMaid>) level.getEntitiesOfClass(EntityMaid.class, new AABB(machinePos).inflate(32.0));
        for (EntityMaid m : maids) {
            if (m == null || !m.isAlive() || !isOccupied(m)) {
                continue;
            }
            if (!RestaurantOwner.canServe(level, m, machinePos)) {
                continue;
            }
            working++;
        }
        return working < maxWorkers;
    }
    
    /**
     * 检测被标记为不忙碌但AI状态卡住的女仆（任务清理不彻底导致的）
     * 这种女仆isOccupied=false，但isMaidBusy=true（大脑中还有WALK_TARGET或PATH记忆）
     * 两类判定都加入连续 {@link #SELF_HEAL_GRACE_TICKS} 宽限期：
     * 烹饪在"两份请求之间 / 站定交互 / 坐凳前后"会短暂没有请求和导航，属于合法空档，
     * 必须连续约10秒查不到任何在制信号才重置，避免误打断正在做的菜。
     * @return 被重置的女仆数量
     */
    public static int checkAndResetIdleStuckMaids(ServerLevel level) {
        int resetCount = 0;
        try {
            // 当前维度全部已加载女仆快照：不能用 getCachedMaids（没激活打单机时为空、范围外漏人）
            List<EntityMaid> allMaids = getLoadedMaids(level);
            long now = level.getGameTime();

            for (EntityMaid maid : allMaids) {
                if (maid == null || !maid.isAlive()) continue;
                UUID maidUUID = maid.getUUID();

                // 检测1：被标记为不忙碌，但大脑残留行走/路径记忆
                if (!isOccupied(maid)) {
                    // 分类切换时清掉另一类计时，保证这一类的 200 tick 宽限连续
                    ghostSuspectSince.remove(maidUUID);
                    if (isMaidBusy(maid) && !isMaidActuallyWorking(maid, level)) {
                        Long first = idleSuspectSince.get(maidUUID);
                        if (first == null) {
                            // 首次疑似，进入宽限，不立即重置
                            idleSuspectSince.put(maidUUID, now);
                        } else if (now - first >= SELF_HEAL_GRACE_TICKS) {
                            if (com.icewolf.maidrestaurant.business.util.LogThrottle.allow(
                                    "idle_stuck_selfheal:" + maidUUID, now)) {
                                MaidRestaurantBusiness.LOGGER.warn("女仆空闲卡住自愈: 女仆 {} 被标记为不忙碌但AI状态卡住（持续{}tick），正在重置",
                                    maid.getName().getString(), now - first);
                            }
                            resetMaidState(level, maid);
                            idleSuspectSince.remove(maidUUID);
                            ghostSuspectSince.remove(maidUUID);
                            resetCount++;
                        }
                    } else {
                        idleSuspectSince.remove(maidUUID);
                    }
                    continue;
                }

                // 检测2：被标记为忙碌，但查不到任何在制任务/烹饪/导航信号（任务异常结束）
                // 分类切换时清掉另一类计时，保证这一类的 200 tick 宽限连续
                idleSuspectSince.remove(maidUUID);
                if (!isMaidActuallyWorking(maid, level)) {
                    Long first = ghostSuspectSince.get(maidUUID);
                    if (first == null) {
                        // 首次疑似，进入宽限（烹饪阶段切换/请求间隙是合法瞬时状态）
                        ghostSuspectSince.put(maidUUID, now);
                    } else if (now - first >= SELF_HEAL_GRACE_TICKS) {
                        if (com.icewolf.maidrestaurant.business.util.LogThrottle.allow(
                                "ghost_busy_selfheal:" + maidUUID, now)) {
                            MaidRestaurantBusiness.LOGGER.warn("女仆幽灵忙碌自愈: 女仆 {} 被标记为忙碌但持续{}tick无任何任务/烹饪/导航信号，清理忙碌标记",
                                maid.getName().getString(), now - first);
                        }
                        setOccupied(maid, false);
                        // 彻底重置女仆状态（含清流程标记）。同类内的重载直接调用，不再反射自己工程的类。
                        try {
                            resetMaidState(level, maid);
                        } catch (Throwable t) {
                            if (com.icewolf.maidrestaurant.business.util.LogThrottle.allow(
                                    "ghost_selfheal_reset_fail:" + maidUUID, now)) {
                                MaidRestaurantBusiness.LOGGER.warn("女仆幽灵忙碌自愈: resetMaidState 失败", t);
                            }
                        }
                        ghostSuspectSince.remove(maidUUID);
                        idleSuspectSince.remove(maidUUID);
                        resetCount++;
                    }
                } else {
                    // 确实在工作，清除疑似记录
                    ghostSuspectSince.remove(maidUUID);
                }
            }
        } catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.error("检测空闲卡住女仆时异常", t);
        }
        return resetCount;
    }

    /**
     * 多信号判断女仆当前是否确实有任务/烹饪在身，供自愈判定使用。
     * 覆盖烹饪在阶段切换、站定交互、坐凳前后等"导航与请求瞬时为空"的合法空档。
     * 注意：不把大脑残留的 WALK_TARGET/PATH 记忆计入在制信号，否则空闲卡住检测会失效。
     */
    private static boolean isMaidActuallyWorking(EntityMaid maid, ServerLevel level) {
        if (maid == null) return false;
        UUID uuid = maid.getUUID();
        // 1. TaskManager 活跃任务（烹饪任务经 createTask 登记，内部还会按 CookRequest 续期）
        try {
            if (TaskManager.getInstance().hasMaidTask(uuid)) return true;
        } catch (Throwable t) {}
        // 2. 旧任务跟踪记录
        if (taskTracker.containsKey(uuid)) return true;
        // 3. 持久化的营业任务标记（送餐/打包/洗碗/收盘/取单/接待/烹饪）
        try {
            net.minecraft.nbt.CompoundTag data = maid.getPersistentData();
            if (data.contains("BusinessDeliverCounter") || data.contains("BusinessPackCounter")
                || data.contains("BusinessWashCounter") || data.contains("BusinessCookCounter")
                || data.contains("BusinessCollectPlate") || data.contains("BusinessFetchMachine")
                || data.contains("BusinessGreetNpc")) {
                return true;
            }
        } catch (Throwable t) {}
        // 4. 女仆餐厅请求总线：该女仆是否还认领着送餐/烹饪请求（0.5.x）
        try {
            if (MaidRestaurantCompat.hasRequests(level, maid)) return true;
        } catch (Throwable t) {}
        // 5. 骑乘 / 坐在厨凳上
        try {
            if (maid.isPassenger()) return true;
        } catch (Throwable t) {}
        // 6. 导航正在执行（真在走路，区别于大脑残留记忆）
        try {
            if (maid.getNavigation().isInProgress()) return true;
        } catch (Throwable t) {}
        // 7. 女仆餐厅目标相位：有 TARGET_POS / TARGET_TYPE 说明正在走本体任务链
        try {
            if (maid.getBrain().hasMemoryValue(com.mastermarisa.maid_restaurant.init.ModEntities.TARGET_POS.get())
                || maid.getBrain().hasMemoryValue(com.mastermarisa.maid_restaurant.init.ModEntities.TARGET_TYPE.get())) {
                return true;
            }
        } catch (Throwable t) {}
        return false;
    }

    public static boolean isMaidBusy(EntityMaid maid) {
        if (MaidUtils.isOccupied(maid)) {
            return true;
        }
        try {
            Brain brain = maid.getBrain();
            MemoryModuleType walkTarget = MemoryModuleType.WALK_TARGET;
            if (brain.hasMemoryValue(walkTarget)) {
                return true;
            }
            MemoryModuleType path = MemoryModuleType.PATH;
            if (brain.hasMemoryValue(path)) {
                return true;
            }
        }
        catch (Throwable throwable) {
            // empty catch block
        }
        return false;
    }

    /**
     * 判断目标是否全部在女仆的工作半径内（与女仆餐厅本体同源，直接调用 TLM 的
     * EntityMaid.isWithinRestriction）。家模式下目标必须在工作点的限制半径内；
     * 跟随模式（无限制）下恒为 true。任一目标在半径外即返回 false。
     * 单个目标判断出错时不拦截（返回 true），避免 API 差异导致女仆完全无法派单。
     */
    public static boolean isWithinMaidRange(EntityMaid maid, BlockPos... targets) {
        if (targets == null) return true;
        for (BlockPos target : targets) {
            if (target == null) continue;
            try {
                if (!maid.isWithinRestriction(target)) return false;
            } catch (Throwable t) {
                return true;
            }
        }
        return true;
    }

    public static EntityMaid findMaid(ServerLevel level, BlockPos center, int range, String taskUid) {
        List<EntityMaid> maids = (List)level.getEntitiesOfClass(EntityMaid.class, new AABB(center).inflate((double)range));
        EntityMaid nearest = null;
        double minDist = Double.MAX_VALUE;
        for (EntityMaid m : maids) {
            double dz;
            double dy;
            double dx;
            double dist;
            // 检查TaskManager任务：避免返回有卡住任务的女仆
            if (TaskManager.getInstance().hasMaidTask(m.getUUID())) continue;
            // 半径同源：目标必须在该女仆工作半径内，避免派了任务走不过去被拉回
            if (!MaidUtils.isWithinMaidRange(m, center)) {
                continue;
            }
            if (MaidUtils.isMaidBusy(m) || !taskMatches(taskUid, MaidUtils.getTaskUid(m)) || !((dist = (dx = MaidUtils.getX((Entity)m) - ((double)center.getX() + 0.5)) * dx + (dy = MaidUtils.getY((Entity)m) - (double)center.getY()) * dy + (dz = MaidUtils.getZ((Entity)m) - ((double)center.getZ() + 0.5)) * dz) < minDist)) continue;
            minDist = dist;
            nearest = m;
        }
        return nearest;
    }

    /**
     * 与 {@link #findMaid} 同口径，但额外要求该女仆“属于这台打单机的餐厅”（见 {@link RestaurantOwner}）。
     * 用于“没有绑定女仆 → 自动分配”的那条回退路径，避免不同店名的女仆互相串门干活。
     */
    public static EntityMaid findMaidForRestaurant(ServerLevel level, BlockPos center, int range,
                                                   String taskUid, BlockPos machinePos) {
        List<EntityMaid> maids = (List<EntityMaid>) level.getEntitiesOfClass(EntityMaid.class, new AABB(center).inflate(range));
        EntityMaid nearest = null;
        double minDist = Double.MAX_VALUE;
        for (EntityMaid m : maids) {
            if (TaskManager.getInstance().hasMaidTask(m.getUUID())) continue;
            if (!MaidUtils.isWithinMaidRange(m, center)) continue;
            if (!taskMatches(taskUid, MaidUtils.getTaskUid(m))) continue;
            if (!RestaurantOwner.canServe(level, m, machinePos)) continue;
            double dx = MaidUtils.getX(m) - ((double) center.getX() + 0.5);
            double dy = MaidUtils.getY(m) - (double) center.getY();
            double dz = MaidUtils.getZ(m) - ((double) center.getZ() + 0.5);
            double dist = dx * dx + dy * dy + dz * dz;
            if (dist < minDist) {
                minDist = dist;
                nearest = m;
            }
        }
        return nearest;
    }

    public static EntityMaid findWaiterMaid(ServerLevel level, BlockPos center, int range) {
        return MaidUtils.findMaid(level, center, range, TASK_WAITER);
    }

    public static EntityMaid findCookMaid(ServerLevel level, BlockPos center, int range) {
        return MaidUtils.findMaid(level, center, range, TASK_COOK);
    }
    
    /**
     * 找一位可以为这台打单机工作的侍者。
     *
     * <p>归属完全由执照决定（{@link RestaurantOwner} 白名单）：没有执照、执照没写店名、
     * 店名与打单机不一致的女仆一律不参与，不再有“健康证/公示栏绑定”那一层。
     */
    public static EntityMaid findBoundWaiterMaid(ServerLevel level, BlockPos center, int range, BlockPos machinePos) {
        return findScopedMaid(level, center, range, machinePos, TASK_WAITER);
    }

    /**
     * 找一位可以为这台打单机工作的厨师；判定口径与 {@link #findBoundWaiterMaid} 完全一致。
     */
    public static EntityMaid findBoundCookMaid(ServerLevel level, BlockPos center, int range, BlockPos machinePos) {
        return findScopedMaid(level, center, range, machinePos, TASK_COOK);
    }

    /**
     * 「本店 + 指定职业 + 范围内 + 不忙 + 工作半径覆盖目标」的最近女仆。
     * 方法名里的 bound 是历史命名，含义已改为「执照绑定」。
     */
    private static EntityMaid findScopedMaid(ServerLevel level, BlockPos center, int range,
                                             BlockPos machinePos, String taskUid) {
        if (center == null) {
            return null;
        }
        // 归属未知时（调用方没拿到操作台→打单机映射）就近取一台已激活打单机；
        // 仍然要求店名可判定，取不到就打单机侧拒绝——不会退回到“随便找个人”。
        if (machinePos == null) {
            machinePos = OrderBridge.nearestActivatedMachine(level, center, 24.0 * 24.0);
        }
        if (machinePos == null) {
            return null;
        }
        List<EntityMaid> maids = (List<EntityMaid>) level.getEntitiesOfClass(EntityMaid.class, new AABB(center).inflate((double) range));
        EntityMaid nearest = null;
        double minDist = Double.MAX_VALUE;
        for (EntityMaid m : maids) {
            if (m == null || !m.isAlive()) continue;
            if (!taskMatches(taskUid, MaidUtils.getTaskUid(m))) continue;
            // 店名闸门：执照店名必须与打单机一致（缺执照/缺店名一律不派）
            if (!RestaurantOwner.canServe(level, m, machinePos)) continue;
            // 半径同源：目标必须在该女仆工作半径内
            if (!MaidUtils.isWithinMaidRange(m, center)) continue;
            // 只看我们自己的占用标记与 TaskManager 账本：
            // 不能用 isMaidBusy——车万女仆的大脑几乎时刻持有 WALK_TARGET/PATH（闲逛、本体侍者任务都会写），
            // 一旦把它算成忙碌，所有侍者/厨师候选都会被过滤掉，表现为“整店没人干活”。
            if (MaidUtils.isOccupied(m)) continue;
            if (TaskManager.getInstance().hasMaidTask(m.getUUID())) continue;
            double dx = MaidUtils.getX((Entity) m) - ((double) center.getX() + 0.5);
            double dy = MaidUtils.getY((Entity) m) - (double) center.getY();
            double dz = MaidUtils.getZ((Entity) m) - ((double) center.getZ() + 0.5);
            double dist = dx * dx + dy * dy + dz * dz;
            if (dist < minDist) {
                minDist = dist;
                nearest = m;
            }
        }
        return nearest;
    }

    /**
     * 智能查找女仆：如果有绑定到该打单机的女仆，只找绑定的；否则回退到自动分配（找最近的空闲女仆）
     */
    /** 侍者候选：只在本店（执照店名一致）里挑，没有就是没有。 */
    public static EntityMaid findWaiterMaidSmart(ServerLevel level, BlockPos center, int range, BlockPos machinePos) {
        return findBoundWaiterMaid(level, center, range, machinePos);
    }

    /**
     * 在给定候选侍者中，挑选职业/绑定匹配、且工作半径覆盖"操作台 + 终点"的最近侍者。
     * 专用于配送双目标：① 操作台永远要求在半径内（且在 range 内）；
     * ② endPos 解析到了才要求在半径内；endPos 为 null（终点业务失败）时只看①，
     * 让女仆走到操作台后由执行阶段的"找不到顾客/速递站"气泡处理。
     */
    public static EntityMaid pickSmartWaiterAmong(ServerLevel level, List<EntityMaid> candidates,
            BlockPos counterPos, BlockPos endPos, int range, BlockPos machinePos) {
        if (candidates == null || candidates.isEmpty() || counterPos == null) return null;
        if (machinePos == null) {
            machinePos = OrderBridge.nearestActivatedMachine(level, counterPos, 24.0 * 24.0);
        }
        if (machinePos == null) return null;
        EntityMaid nearest = null;
        double minDist = Double.MAX_VALUE;
        for (EntityMaid m : candidates) {
            if (!taskMatches(TASK_WAITER, getTaskUid(m))) continue;
            // 店名闸门：不同餐厅的女仆不参与本店派单
            if (!RestaurantOwner.canServe(level, m, machinePos)) continue;
            double dx = getX((Entity) m) - (counterPos.getX() + 0.5);
            double dy = getY((Entity) m) - counterPos.getY();
            double dz = getZ((Entity) m) - (counterPos.getZ() + 0.5);
            double dist = dx * dx + dy * dy + dz * dz;
            boolean counterOk = isWithinMaidRange(m, counterPos);
            boolean endOk = (endPos == null) || isWithinMaidRange(m, endPos);
            // ① 操作台：永远校验（范围 + 半径）
            if (dist > (double) range * range) continue;
            if (!counterOk) continue;
            // ② 终点：仅在解析到（非 null）时校验
            if (!endOk) continue;
            if (dist < minDist) {
                minDist = dist;
                nearest = m;
            }
        }
        return nearest;
    }

    /** 厨师候选：只在本店（执照店名一致）里挑，没有就是没有。 */
    public static EntityMaid findCookMaidSmart(ServerLevel level, BlockPos center, int range, BlockPos machinePos) {
        return findBoundCookMaid(level, center, range, machinePos);
    }

    public static int countItem(IItemHandler inv, ResourceLocation itemId) {
        if (inv == null || itemId == null) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < inv.getSlots(); ++i) {
            ResourceLocation rl;
            ItemStack stack = inv.getStackInSlot(i);
            if (stack.isEmpty() || !itemId.equals((Object)(rl = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem())))) continue;
            count += stack.getCount();
        }
        return count;
    }

    public static int takeItem(IItemHandler from, IItemHandler to, ResourceLocation itemId, int maxCount) {
        if (from == null || to == null || itemId == null) {
            return 0;
        }
        int taken = 0;
        for (int i = 0; i < from.getSlots() && taken < maxCount; ++i) {
            int toTake;
            ItemStack extracted;
            ResourceLocation rl;
            ItemStack stack = from.getStackInSlot(i);
            if (stack.isEmpty() || !itemId.equals((Object)(rl = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()))) || (extracted = from.extractItem(i, toTake = Math.min(stack.getCount(), maxCount - taken), false)).isEmpty()) continue;
            ItemStack remainder = ItemHandlerHelper.insertItemStacked((IItemHandler)to, (ItemStack)extracted, (boolean)false);
            taken += extracted.getCount() - remainder.getCount();
            if (remainder.isEmpty()) continue;
            from.insertItem(i, remainder, false);
        }
        return taken;
    }

    public static int transferFromMaid(EntityMaid maid, String itemId, int maxCount, IItemHandler target) {
        IItemHandler maidInv = MaidUtils.getInventory(maid);
        if (maidInv == null || target == null) {
            return 0;
        }
        ResourceLocation rl = ResourceLocation.tryParse(itemId);
        return MaidUtils.takeItem(maidInv, target, rl, maxCount);
    }

    // ========== 排班表配置检查 ==========
    public static final int SCHED_AUTO_ENABLED = 0;
    public static final int SCHED_AUTO_DELIVERY = 1;
    public static final int SCHED_AUTO_PACKAGING = 2;
    public static final int SCHED_AUTO_COOKING = 3;
    public static final int SCHED_AUTO_PRE_COOKING = 4;
    public static final int SCHED_AUTO_COLLECT = 5;
    public static final int SCHED_AUTO_WASH = 6;
    public static final int SCHED_AUTO_ACCEPT = 7;

    /**
     * 查找打单机附近16格内绑定了该打单机的排班表方块实体
     * 只返回绑定了当前打单机的排班表，避免一个排班表影响多个打单机
     */
    public static com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity getNearbyScheduleBoard(ServerLevel level, BlockPos machinePos) {
        if (level == null || machinePos == null) return null;
        for (BlockPos pos : BlockPos.betweenClosed(machinePos.offset(-16, -8, -16), machinePos.offset(16, 8, 16))) {
            net.minecraft.world.level.block.entity.BlockEntity be = level.getBlockEntity(pos);
            if (be instanceof com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity) {
                com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity board = (com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity) be;
                // 只返回绑定了当前打单机的排班表
                if (board.hasBoundMachine() && machinePos.equals(board.getBoundMachinePos())) {
                    return board;
                }
            }
        }
        return null;
    }

    /**
     * 检查打单机附近的排班表中指定配置是否启用
     * 如果没有排班表，默认返回true（全部启用）
     */
    public static boolean isScheduleBoardEnabled(ServerLevel level, BlockPos machinePos, int configType) {
        com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity board = getNearbyScheduleBoard(level, machinePos);
        if (board == null) return true; // 没有排班表，默认全部启用
        if (!board.isAutoEnabled()) return false; // 总开关关闭，全部禁用
        switch (configType) {
            case SCHED_AUTO_DELIVERY: return board.isAutoDelivery();
            case SCHED_AUTO_PACKAGING: return board.isAutoPackaging();
            case SCHED_AUTO_COOKING: return board.isAutoCooking();
            case SCHED_AUTO_PRE_COOKING: return board.isAutoPreCooking();
            case SCHED_AUTO_COLLECT: return board.isAutoCollect();
            case SCHED_AUTO_WASH: return board.isAutoWash();
            case SCHED_AUTO_ACCEPT: return board.isAutoAccept();
            default: return true;
        }
    }

    /**
     * 获取排班表中的洗碗阈值
     * 获取排班表的洗碗阈值
     * 如果没有排班表，返回0（表示使用配置文件默认值）
     */
    public static int getScheduleBoardMinPlates(ServerLevel level, BlockPos machinePos) {
        com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity board = getNearbyScheduleBoard(level, machinePos);
        if (board == null) return 0;
        return board.getMinPlatesToWash();
    }

    static {
        init = false;
        occupiedMaids = Collections.newSetFromMap(new WeakHashMap());
    }
}
