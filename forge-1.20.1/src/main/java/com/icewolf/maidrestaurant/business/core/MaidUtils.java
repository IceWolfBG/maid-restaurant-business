package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.util.Diag;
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
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.BlockPosTracker;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.registries.ForgeRegistries;

public class MaidUtils {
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
        /** 上一次位移/延长检测时的女仆实体 tickCount（卡住判定只累计实体真实 tick，暂停/时停冻结）。 */
        public long stuckTick;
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
            Diag.warn("maid.init.reflect", "MaidUtils: maid methods failed: {}", t.toString());
        }
        init = true;
    }

    public static double getX(Entity e) {
        return e.getX();
    }

    public static double getY(Entity e) {
        return e.getY();
    }

    public static double getZ(Entity e) {
        return e.getZ();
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
            Diag.warnEvery("maid.inventory", 1200L, "MaidUtils: getInventory failed", t);
        }
        return null;
    }

    public static boolean isNear(EntityMaid maid, BlockPos target, double range) {
        double dz;
        double dy;
        double dx = MaidUtils.getX((Entity)maid) - ((double)target.getX() + 0.5);
        return dx * dx + (dy = MaidUtils.getY((Entity)maid) - (double)target.getY()) * dy + (dz = MaidUtils.getZ((Entity)maid) - ((double)target.getZ() + 0.5)) * dz < range * range;
    }

    /**
     * 该格能否让女仆站住：脚下有坚实支撑面、脚与头顶两格无碰撞且不是液体。
     * 供接待/配送挑选互动站位时过滤「是空气但悬空 / 在桌子底下 / 被方块堵住」的格子。
     */
    public static boolean isStandable(ServerLevel level, BlockPos pos) {
        if (level == null || pos == null) return false;
        try {
            BlockPos wp = worldCheckPos(level, pos);
            net.minecraft.world.level.block.state.BlockState feet = level.getBlockState(wp);
            if (!feet.getFluidState().isEmpty() || !feet.getCollisionShape(level, wp).isEmpty()) return false;
            BlockPos headPos = wp.above();
            net.minecraft.world.level.block.state.BlockState head = level.getBlockState(headPos);
            if (!head.getFluidState().isEmpty() || !head.getCollisionShape(level, headPos).isEmpty()) return false;
            BlockPos belowPos = wp.below();
            // 支撑判定用碰撞箱非空而不是 isFaceSturdy：土径/耕地的顶面不是完整方块面但女仆照常能站；
            // 地毯/雪片在脚下格里没有碰撞，下面的真实地板仍会命中
            return !level.getBlockState(belowPos).getCollisionShape(level, belowPos).isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 女仆能不能走到该格：用她自己的寻路器试算一次路径，不改动当前导航/路径记忆。
     * 用来在派单前筛掉走不到的互动站位，避免女仆原地干站到卡住自愈。
     * 寻路器本身异常时返回 true（不拦截，避免版本/模组差异把派单整个卡死）。
     */
    public static boolean canPathTo(ServerLevel level, EntityMaid maid, BlockPos target) {
        if (level == null || maid == null || target == null) return false;
        try {
            BlockPos wp = worldCheckPos(level, target);
            net.minecraft.world.entity.ai.navigation.PathNavigation nav = maid.getNavigation();
            if (nav == null) return true;
            net.minecraft.world.level.pathfinder.Path path = nav.createPath(wp, 1);
            return path != null && path.canReach();
        } catch (Throwable t) {
            return true;
        }
    }

    /** 逻辑坐标 → 检查方块/寻路用的世界坐标（forge 无物理结构，恒等；neo 覆写换算）。 */
    private static BlockPos worldCheckPos(ServerLevel level, BlockPos pos) {
        return pos;
    }

    /**
     * 自愈日志的现场明细（位置 / 步行目标 / 流程阶段 / hasPath）。
     * 只在 debugPerformance 打开时由调用点调用：关闭时不拼字符串、不读额外状态，日志格式保持原样。
     */
    public static String stuckDebugDetail(ServerLevel level, EntityMaid maid, MaidTaskInfo info) {
        StringBuilder sb = new StringBuilder("[");
        try {
            BlockPos pos = maid.blockPosition();
            sb.append("pos=").append(pos.getX()).append(',').append(pos.getY()).append(',').append(pos.getZ());
            sb.append(" walkTarget=");
            try {
                java.util.Optional<WalkTarget> target = maid.getBrain().getMemory(MemoryModuleType.WALK_TARGET);
                if (target != null && target.isPresent()) {
                    BlockPos tp = target.get().getTarget().currentBlockPosition();
                    sb.append(tp.getX()).append(',').append(tp.getY()).append(',').append(tp.getZ());
                } else {
                    sb.append("none");
                }
            } catch (Throwable t) {
                sb.append("err");
            }
            if (info != null) {
                String type = info.taskType == null ? "" : info.taskType;
                CompoundTag data = maid.getPersistentData();
                switch (type) {
                    case "greet":
                        sb.append(" stage=greet:").append(data.getInt("BusinessGreetStage"))
                                .append(" stand=").append(posTag(data, "BusinessGreetStand"))
                                .append(" counter=").append(posTag(data, "BusinessGreetCounter"))
                                .append(" waiting=").append(data.contains("BusinessGreetWaitSince"));
                        break;
                    case "delivery":
                        sb.append(" stage=delivery:").append(data.getInt("BusinessDeliverStage"))
                                .append(" counter=").append(posTag(data, "BusinessDeliverCounter"))
                                .append(" stand=").append(posTag(data, "BusinessDeliverStand"));
                        break;
                    case "fetch_order":
                        sb.append(" stage=fetch:").append(data.getInt("BusinessFetchStage"))
                                .append(" counter=").append(posTag(data, "BusinessFetchCounter"))
                                .append(" waiting=").append(data.contains("BusinessFetchWaitSince"));
                        break;
                    case "packaging":
                        sb.append(" stage=pack:").append(data.getInt("BusinessPackStage"))
                                .append(" counter=").append(posTag(data, "BusinessPackCounter"));
                        break;
                    default:
                        sb.append(" stage=").append(type);
                        break;
                }
                if (info.machinePos != null) {
                    sb.append(" machine=").append(info.machinePos.getX()).append(',')
                            .append(info.machinePos.getY()).append(',').append(info.machinePos.getZ());
                }
            }
            boolean hasPath = false;
            boolean navActive = false;
            try {
                hasPath = maid.getNavigation().getPath() != null;
                navActive = maid.getNavigation().isInProgress();
            } catch (Throwable ignored) {
            }
            sb.append(" hasPath=").append(hasPath).append(" navActive=").append(navActive);
        } catch (Throwable t) {
            sb.append("err=").append(t.getClass().getSimpleName());
        }
        return sb.append(']').toString();
    }

    private static String posTag(CompoundTag data, String key) {
        if (data == null || !data.contains(key)) return "none";
        BlockPos p = BlockPos.of(data.getLong(key));
        return p.getX() + "," + p.getY() + "," + p.getZ();
    }

    public static boolean moveTo(EntityMaid maid, BlockPos target, double speed) {
        try {
            // 使用 Brain Memory 系统寻路，与女仆餐厅保持一致
            // 到达距离为 1 格，确保女仆能精确到达目标位置（同时设 LOOK_TARGET 盯着目标）
            setWalkTarget(maid, target, (float)speed, 1);
            return true;
        }
        catch (Throwable t) {
            // Brain Memory 失败时回退到原版寻路
            try {
                return maid.getNavigation().moveTo((double)target.getX() + 0.5, target.getY(), (double)target.getZ() + 0.5, MaidTraining.speed(maid, (float) speed));
            } catch (Throwable t2) {
                return false;
            }
        }
    }

    public static boolean moveToSide(EntityMaid maid, BlockPos target, double speed) {
        try {
            // 对齐女仆餐厅本体（MaidGetFromStorageTask / BehaviorUtils.setWalkTargetMemory）：
            // WALK_TARGET 直接设为「目标方块本身」、到达距离 0，由车万 Brain 的 WalkToTarget
            // 行为驱动 navigation 自行找路。对实心方块 / 高差 / 四周被围的目标，navigation 会
            // 自动停在最近的可达相邻格（含下方或隔层）。旧实现只枚举「与目标同层、脚下有支撑」
            // 的侧面，对厨房站（比女仆高 1 格、水平侧脚下悬空）会算出 bestSide=null，女仆原地不动。
            // 是否真正到达由调用方统一用 isNear(maid, target, closeEnough) 判定。
            setWalkTarget(maid, target, (float) speed, 0);
            return true;
        }
        catch (Throwable t) {
            Diag.warnEvery("maid.move_side", 1200L, "MaidUtils: moveToSide failed to {}", target, t);
            // 回退到原版寻路
            try {
                return maid.getNavigation().moveTo((double)target.getX() + 0.5, target.getY(), (double)target.getZ() + 0.5, MaidTraining.speed(maid, (float) speed));
            } catch (Throwable t2) {
                return false;
            }
        }
    }

    /**
     * 只停止移动：擦掉 WALK_TARGET 并停导航，不动占用标记 / TaskManager / PersistentData。
     *
     * <p>用于「到目标周围即停、原地动作」的场景（打包/配送/洗碗）：残留指向方块的
     * WALK_TARGET 会把女仆一路推到方块顶上（方块顶部是离目标中心最近的可站格）。
     * 不能调 resetMaidState——那会清掉正在跑的任务标记。</p>
     */
    public static void stopNavigation(EntityMaid maid) {
        if (maid == null) return;
        try {
            maid.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
        } catch (Throwable t) {}
        try {
            maid.getNavigation().stop();
        } catch (Throwable t) {}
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
        // 强制重置/任务结束时立即收起接单动画，不留幽灵道具与姿态
        MaidTakeOrderState.stop(maid);
        // 她是否还认领着「不是营业中账本里的」请求（本体/别的模组自己发的）：
        // 是的话说明本体的厨师/侍者行为正在驱动她，这里只能收掉我们自己的东西，
        // 不能照拆除那套停导航、擦 TARGET_POS、放占块——那会把本体的任务也打断。
        boolean nativeBusy = false;
        try {
            nativeBusy = MaidRestaurantCompat.hasForeignClaims(level, maid);
        } catch (Throwable ignored) {
        }
        if (nativeBusy) {
            try {
                MaidRestaurantCompat.releaseBusinessClaims(level, maid);
            } catch (Throwable ignored) {
            }
            try {
                if (MaidUtils.isOccupied(maid)) {
                    MaidUtils.setOccupied(maid, false);
                }
            } catch (Throwable ignored) {
            }
            clearBusinessTags(maid);
            return;
        }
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
                Diag.warn("maid.reset.clear_memories", "resetMaidState: erase brain memories failed", t);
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
            Diag.warnEvery("maid.reset", 600L, "resetMaidState: failed", t);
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
            // A stuck-task reset bypasses the bridges' ordinary finish paths.
            if (maid.level() instanceof ServerLevel server) {
                if (data.contains("BusinessGreetNpc")) WalkInGreetBridge.cancelPending(server, maid, data);
                if (data.contains("BusinessFetchMachine")) OrderFetchBridge.cancelPending(server, maid, data);
                if (data.contains("BusinessBellMachine")) PlayerOrderBellBridge.cancelPending(server, maid, data);
                if (data.contains("BusinessDeliverCounter")) DeliveryBridge.cancelPending(server, maid, data);
            }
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
            data.remove("BusinessGreetStand");
            data.remove("BusinessFetchMachine");
            data.remove("BusinessFetchCounter");
            data.remove("BusinessFetchSource");
            data.remove("BusinessFetchStage");
            data.remove("BusinessFetchSlot");
            data.remove("BusinessFetchClip");
            data.remove("BusinessFetchToClip");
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
            data.remove("BusinessBellClip");
            data.remove("BusinessBellStand");
            data.remove("BusinessBellTargetIsCounter");
        } catch (Throwable t) {
            Diag.warn("maid.reset.clearflag", "resetMaidState: 清除女仆任务标记失败 {}", t.toString());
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
        MaidTaskInfo info = new MaidTaskInfo(
            currentTick,
            MaidUtils.getX((Entity)maid),
            MaidUtils.getY((Entity)maid),
            MaidUtils.getZ((Entity)maid),
            machinePos,
            taskType
        );
        info.stuckTick = maid.tickCount;
        taskTracker.put(maid.getUUID(), info);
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
            
            // 铃流程侍者走到铃边后必须原地等玩家点单（WAIT_TICKS=100，全程上限 1800tick）。
            // 「不移动」是等单的正常状态，不是卡住：通用自愈只看位移，会把等单侍者
            // resetMaidState 清掉标记 → 玩家敲铃后订单交不出去、还被告知没有空闲侍者。
            // 铃流程自己有 5 秒等单计时、1800tick 保底和 TaskManager 心跳超时兜底，这里放行。
            if ("bell_order".equals(info.taskType)) {
                continue;
            }

            // 只查当前维度：外层 BusinessManager 已逐维度遍历；跨维度/卸载的由 EntityLeaveLevelEvent 清理
            Entity maidEntity = level.getEntity(maidUUID);
            if (!(maidEntity instanceof EntityMaid maid)) {
                continue;
            }

            // 到店接待（greet）的合法原地等待：接单动画播放中 / 已到操作台旁等空操作台或空挂单夹。
            // 这些阶段不移动是设计行为，且各有按实体 tick 的独立上限（动画、等夹 WAIT_TIMEOUT_TICKS=300、总时长 1200），
            // 通用自愈若参与会在 300t 处抢先 reset 掉正常接单；放行时刷新基线，等完后重新给满 300t 预算
            if ("greet".equals(info.taskType) && WalkInGreetBridge.isInStationaryWait(maid)) {
                info.startX = MaidUtils.getX((Entity) maid);
                info.startY = MaidUtils.getY((Entity) maid);
                info.startZ = MaidUtils.getZ((Entity) maid);
                info.startTime = currentTick;
                info.stuckTick = maid.tickCount;
                continue;
            }

            // 卡住计时按女仆实体自身 tick 累计：时间停止/实体冻结时 maid.tickCount 不走，不会误判卡住
            long entityTick = maid.tickCount;
            if (info.stuckTick == 0L && entityTick > 0L) {
                info.stuckTick = entityTick;
            }
            long stuckElapsed = entityTick - info.stuckTick;
            if (stuckElapsed < 0L) {
                info.stuckTick = entityTick;
                continue;
            }
            if (stuckElapsed < stuckTimeoutTicks) continue;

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
                // 重要：在重置前，先检查女仆是否正在烹饪
                // 如果女仆正在烹饪（有CookRequest或坐在椅子上），不要重置她，延长检测时间
                boolean isMaidCooking = false;
                try {
                    // 0.5.x：用本体目标记忆判断是否处于投料烹饪相位
                    isMaidCooking = com.mastermarisa.maid_restaurant.utils.MemoryUtil.isTarget(maid,
                            com.mastermarisa.maid_restaurant.maid.behavior.TargetType.EXECUTE_COOK_STEP);
                } catch (Throwable t) {}
                if (maid.isPassenger()) {
                    isMaidCooking = true;
                }
                
                if (isMaidCooking) {
                    // 女仆正在烹饪，延长检测时间（更新起始位置和时间）
                    info.startX = currentX;
                    info.startY = currentY;
                    info.startZ = currentZ;
                    info.startTime = currentTick;
                    info.stuckTick = entityTick;
                } else {
                    // 女仆确实卡住了，重置（日志节流，10秒一条，动作每次执行）
                    // 自愈说明「本该结束的流程没结束」，保留 WARN 让玩家/我们看得见；按女仆 60 秒节流
                    // 现场明细（位置/目标/阶段/hasPath）只在 debugPerformance 打开时附加，关闭时日志与原来一致
                    if (com.icewolf.maidrestaurant.business.config.PerformanceConfig.debugPerformance) {
                        Diag.warnEvery("selfheal.stuck:" + maid.getUUID(), 1200L,
                                "女仆卡住自愈: 女仆 {} 任务类型={} 超时{}tick 仅移动{}方块，正在重置 {}",
                                maid.getName().getString(), info.taskType, stuckElapsed, moveDist,
                                stuckDebugDetail(level, maid, info));
                    } else {
                        Diag.warnEvery("selfheal.stuck:" + maid.getUUID(), 1200L,
                                "女仆卡住自愈: 女仆 {} 任务类型={} 超时{}tick 仅移动{}方块，正在重置",
                                maid.getName().getString(), info.taskType, stuckElapsed, moveDist);
                    }
                    MaidUtils.resetMaidState(level, maid);
                    resetCount++;
                }
            } else {
                // 女仆在移动，更新起始位置（延长检测）
                info.startX = currentX;
                info.startY = currentY;
                info.startZ = currentZ;
                info.startTime = currentTick;
                info.stuckTick = entityTick;
            }
        }
        
        return resetCount;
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

            for (EntityMaid maid : allMaids) {
                if (maid == null || !maid.isAlive()) continue;
                UUID maidUUID = maid.getUUID();
                // 空闲/幽灵卡住宽限也按女仆实体 tick 累计：时间停止/冻结时不计时
                long now = maid.tickCount;

                // 检测1：被标记为不忙碌，但大脑残留行走/路径记忆
                if (!isOccupied(maid)) {
                    // 分类切换时清掉另一类计时，保证这一类的 200 tick 宽限连续
                    ghostSuspectSince.remove(maidUUID);
                    if (isMaidBusy(maid) && !isMaidActuallyWorking(maid, level)) {
                        Long first = idleSuspectSince.get(maidUUID);
                        if (first == null || first > now) {
                            // 首次疑似（或实体 tickCount 回绕），进入宽限，不立即重置
                            idleSuspectSince.put(maidUUID, now);
                        } else if (now - first >= SELF_HEAL_GRACE_TICKS) {
                            if (com.icewolf.maidrestaurant.business.config.PerformanceConfig.debugPerformance) {
                                Diag.warnEvery("selfheal.idle:" + maidUUID, 1200L,
                                        "女仆空闲卡住自愈: 女仆 {} 被标记为不忙碌但AI状态卡住（持续{}tick），正在重置 {}",
                                        maid.getName().getString(), now - first, stuckDebugDetail(level, maid, null));
                            } else {
                                Diag.warnEvery("selfheal.idle:" + maidUUID, 1200L,
                                        "女仆空闲卡住自愈: 女仆 {} 被标记为不忙碌但AI状态卡住（持续{}tick），正在重置",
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
                    if (first == null || first > now) {
                        // 首次疑似（或实体 tickCount 回绕），进入宽限（烹饪阶段切换/请求间隙是合法瞬时状态）
                        ghostSuspectSince.put(maidUUID, now);
                    } else if (now - first >= SELF_HEAL_GRACE_TICKS) {
                        if (com.icewolf.maidrestaurant.business.config.PerformanceConfig.debugPerformance) {
                            Diag.warnEvery("selfheal.ghost:" + maidUUID, 1200L,
                                    "女仆幽灵忙碌自愈: 女仆 {} 被标记为忙碌但持续{}tick无任何任务/烹饪/导航信号，清理忙碌标记 {}",
                                    maid.getName().getString(), now - first, stuckDebugDetail(level, maid, null));
                        } else {
                            Diag.warnEvery("selfheal.ghost:" + maidUUID, 1200L,
                                    "女仆幽灵忙碌自愈: 女仆 {} 被标记为忙碌但持续{}tick无任何任务/烹饪/导航信号，清理忙碌标记",
                                    maid.getName().getString(), now - first);
                        }
                        setOccupied(maid, false);
                        // 彻底重置女仆状态（含清流程标记）。同类内的重载直接调用，不再反射自己工程的类。
                        try {
                            resetMaidState(level, maid);
                        } catch (Throwable t) {
                            Diag.warn("selfheal.ghost.reset_fail", "女仆幽灵忙碌自愈: resetMaidState 失败", t);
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
            Diag.warnEvery("maid.stuck_scan", 1200L, "检测空闲卡住女仆时异常", t);
        }
        return resetCount;
    }

    /**
     * 多信号判断女仆当前是否确实有任务/烹饪在身，供自愈判定使用。
     * 覆盖烹饪在阶段切换、站定交互、坐凳前后等"导航与请求瞬时为空"的合法空档。
     * 注意：不把大脑残留的 WALK_TARGET/PATH 记忆计入在制信号，否则空闲卡住检测会失效。
     */
    private static boolean isMaidActuallyWorking(EntityMaid maid, ServerLevel level) {
        return hasActualWorkSignal(maid, level, true);
    }

    /**
     * 这位女仆现在有没有<b>真实的</b>在制信号（不含单纯的「忙碌标记」）。
     *
     * <p>给点单铃等「临时找空闲女仆」的入口现场核对用：自愈重置 / 流程异常结束可能只清掉
     * PersistentData 流程标记，却把 {@code isOccupied} 或 TaskManager 任务留下，女仆站着不动，
     * 玩家看起来明明空闲，派活入口却一直跳过她。这里把「标记」和「真的在干活」分开，
     * 让调用方可以安全地把幽灵标记清掉再重新使用这位女仆。
     *
     * @param includeTaskFlags 是否把 TaskManager / taskTracker 也算作信号。
     *                         现场核对「标记是不是残留」时必须传 false，否则会自己证明自己。
     */
    public static boolean hasActualWorkSignal(EntityMaid maid, ServerLevel level, boolean includeTaskFlags) {
        if (maid == null) return false;
        UUID uuid = maid.getUUID();
        if (includeTaskFlags) {
            // 1. TaskManager 活跃任务（营业中烹饪每 tick 心跳，最可靠）
            try {
                if (TaskManager.getInstance().hasMaidTask(uuid)) return true;
            } catch (Throwable t) {}
            // 2. 旧任务跟踪记录
            if (taskTracker.containsKey(uuid)) return true;
        }
        // 3. 持久化的营业任务标记（送餐/打包/洗碗/取单/接待/烹饪）
        try {
            net.minecraft.nbt.CompoundTag data = maid.getPersistentData();
            if (data.contains("BusinessDeliverCounter") || data.contains("BusinessPackCounter")
                || data.contains("BusinessWashCounter") || data.contains("BusinessCookCounter")
                || data.contains("MRB_DishTask") || data.contains("BusinessFetchMachine")
                || data.contains("BusinessGreetNpc")) {
                return true;
            }
        } catch (Throwable t) {}
        // 3b. 收盘子任务表在制（内存判定：任务本身不持久化，不写存档标记，退出重进不会留脏状态）
        try {
            if (DishwashingBridge.isCollecting(maid)) return true;
        } catch (Throwable t) {}
        // 4. 本体目标记忆：投料烹饪相位
        try {
            if (com.mastermarisa.maid_restaurant.utils.MemoryUtil.isTarget(maid,
                    com.mastermarisa.maid_restaurant.maid.behavior.TargetType.EXECUTE_COOK_STEP)) return true;
        } catch (Throwable t) {}
        // 5. 骑乘 / 坐在厨凳上
        try {
            if (maid.isPassenger()) return true;
        } catch (Throwable t) {}
        // 6. 导航正在执行（真在走路，区别于大脑残留记忆）
        try {
            if (maid.getNavigation().isInProgress()) return true;
        } catch (Throwable t) {}
        // 7. 女仆餐厅烹饪大脑信号：目标厨具位 / 餐椅位 / 烹饪状态 COOK
        try {
            Brain<?> brain = maid.getBrain();
            if (brain.hasMemoryValue(com.mastermarisa.maid_restaurant.init.ModEntities.TARGET_POS.get())
                || brain.hasMemoryValue(com.mastermarisa.maid_restaurant.init.ModEntities.TARGET_TYPE.get())) {
                return true;
            }
            // 0.5.x 已无 MaidStateManager，烹饪相位已由上面的 MemoryUtil.isTarget 覆盖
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
     * forge 端没有 sable：走路目标直接 new WalkTarget（BlockPosTracker），视线目标照抄本体
     * {@code MemoryUtil.setWalkAndLookTargetMemories} 的 {@code lookPos.above()}。
     */
    public static void setWalkAndLookTarget(EntityMaid maid, BlockPos walkPos, BlockPos lookPos,
                                            float speed, int closeDistance) {
        if (maid == null || walkPos == null) return;
        try {
            maid.getBrain().setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(walkPos, MaidTraining.speed(maid, speed), closeDistance));
            if (lookPos != null) {
                maid.getBrain().setMemory(MemoryModuleType.LOOK_TARGET, new BlockPosTracker(lookPos.above()));
            }
        } catch (Throwable ignored) {
        }
    }

    /** 走位并盯着该目标（替代裸 {@code new WalkTarget(target, ...)}）。 */
    public static void setWalkTarget(EntityMaid maid, BlockPos target, float speed, int closeDistance) {
        setWalkAndLookTarget(maid, target, target, speed, closeDistance);
    }

    /** 单独设置视线目标（到位交互 / 等待时用）。 */
    public static void setLookTarget(EntityMaid maid, BlockPos target) {
        if (maid == null || target == null) return;
        try {
            maid.getBrain().setMemory(MemoryModuleType.LOOK_TARGET, new BlockPosTracker(target.above()));
        } catch (Throwable ignored) {
        }
    }

    /** 女仆身上是否挂着本体的任务相位（{@code TARGET_POS} / {@code TARGET_TYPE}）。 */
    public static boolean hasNativeTaskPhase(EntityMaid maid) {
        if (maid == null) return false;
        try {
            Brain<?> brain = maid.getBrain();
            return brain.hasMemoryValue(com.mastermarisa.maid_restaurant.init.ModEntities.TARGET_POS.get())
                    || brain.hasMemoryValue(com.mastermarisa.maid_restaurant.init.ModEntities.TARGET_TYPE.get());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 现在能不能把营业中的任务派给这位女仆：营业中未占用/无任务 + 本体无任务相位、总线上无认领请求。
     * 刻意不用 {@link #isMaidBusy}（会把闲逛/跟随的 WALK_TARGET/PATH 算忙）。
     */
    public static boolean isFreeForBusiness(ServerLevel level, EntityMaid maid) {
        if (maid == null || !maid.isAlive()) return false;
        try {
            if (isOccupied(maid)) return false;
        } catch (Throwable ignored) {
            return false;
        }
        try {
            if (TaskManager.getInstance().hasMaidTask(maid.getUUID())) return false;
        } catch (Throwable ignored) {
        }
        if (hasNativeTaskPhase(maid)) return false;
        try {
            if (MaidRestaurantCompat.hasRequests(level, maid)) return false;
        } catch (Throwable ignored) {
        }
        return true;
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
            // 统一「可派」判定：我们自己的占用/任务账本 + 本体任务相位/请求 claim 都算忙。
            // 不能直接用 isMaidBusy——车万女仆的大脑几乎时刻持有 WALK_TARGET/PATH（闲逛），
            // 一旦把它算成忙碌，所有侍者/厨师候选都会被过滤掉，表现为“整店没人干活”。
            if (!isFreeForBusiness(level, m)) continue;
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
            // 统一可派判定：我们自己的占用/任务 + 本体任务相位/请求 claim 都算忙
            if (!isFreeForBusiness(level, m)) continue;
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

    /** 侍者候选：只在本店（执照店名一致）里挑，没有就是没有。 */
    public static EntityMaid findWaiterMaidSmart(ServerLevel level, BlockPos center, int range, BlockPos machinePos) {
        return findBoundWaiterMaid(level, center, range, machinePos);
    }

    public static int countItem(IItemHandler inv, ResourceLocation itemId) {
        if (inv == null || itemId == null) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < inv.getSlots(); ++i) {
            ResourceLocation rl;
            ItemStack stack = inv.getStackInSlot(i);
            if (stack.isEmpty() || !itemId.equals((Object)(rl = ForgeRegistries.ITEMS.getKey(stack.getItem())))) continue;
            count += stack.getCount();
        }
        return count;
    }

    // ========== 排班表配置检查 ==========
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
    private static final class BoardIndex {
        long tick = Long.MIN_VALUE;
        final java.util.Map<BlockPos, BlockPos> boards = new java.util.HashMap<>();
    }
    private static final java.util.Map<ServerLevel, BoardIndex> BOARD_INDEX = new java.util.WeakHashMap<>();

    public static com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity getNearbyScheduleBoard(ServerLevel level, BlockPos machinePos) {
        if (level == null || machinePos == null) return null;
        BoardIndex index = BOARD_INDEX.computeIfAbsent(level, ignored -> new BoardIndex());
        long tick = TaskManager.getInstance().getCurrentTick();
        if (tick != index.tick) {
            index.boards.clear();
            index.tick = tick;
        }
        if (!index.boards.containsKey(machinePos)) {
            BlockPos best = null;
            int cx = machinePos.getX() >> 4, cz = machinePos.getZ() >> 4;
            for (int z = cz - 1; z <= cz + 1; z++) for (int x = cx - 1; x <= cx + 1; x++) {
                var chunk = level.getChunkSource().getChunkNow(x, z);
                if (chunk == null) continue;
                for (var be : chunk.getBlockEntities().values()) {
                    if (!(be instanceof com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity board)
                            || board.isRemoved() || !machinePos.equals(board.getBoundMachinePos())) continue;
                    BlockPos p = board.getBlockPos();
                    if (Math.abs(p.getX() - machinePos.getX()) > 16 || Math.abs(p.getZ() - machinePos.getZ()) > 16
                            || Math.abs(p.getY() - machinePos.getY()) > 8) continue;
                    // Match the old betweenClosed ordering (X fastest).
                    if (best == null || p.getZ() < best.getZ() || (p.getZ() == best.getZ()
                            && (p.getY() < best.getY() || (p.getY() == best.getY() && p.getX() < best.getX())))) best = p;
                }
            }
            index.boards.put(machinePos.immutable(), best);
        }
        BlockPos p = index.boards.get(machinePos);
        if (p != null && level.hasChunkAt(p)
                && level.getBlockEntity(p) instanceof com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity board
                && machinePos.equals(board.getBoundMachinePos())) return board;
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
