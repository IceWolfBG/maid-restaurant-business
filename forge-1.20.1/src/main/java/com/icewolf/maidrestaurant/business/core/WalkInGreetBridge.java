package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.OrderMachineBlockEntity;
import cn.breezeth.ordertocook.block.entity.TakeoutBoxBlockEntity;
import cn.breezeth.ordertocook.core.ModConstants;
import cn.breezeth.ordertocook.core.OrderGenerator;
import cn.breezeth.ordertocook.core.OrderNpcManager;
import cn.breezeth.ordertocook.core.WalkInNpcManager;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.block.entity.OrderClipBlockEntity;
import com.icewolf.maidrestaurant.business.util.Diag;
import com.icewolf.maidrestaurant.business.util.MaidChatBubbleHelper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;

/**
 * 到店顾客（walk-in）自动接待桥。
 *
 * <p>侍者女仆在满足条件时，主动走到“随机刷在店里、需要交互才下单”的到店顾客身边，
 * 复刻下单了(OTC)玩家右键接待的完整流程（生成订单、给顾客打 otc_order 标记、切换队伍），
 * 随后走到归属打单机的操作台：<b>有空操作台就直接把订单放上操作台槽 0（占台等菜、走烹饪主链），
 * 没有空台才把订单夹进该机器的某个空挂单夹暂存</b>（之后由取单入台桥在有空台时自动转台）。</p>
 *
 * <p><b>订单携带方式：</b>接待生成订单后直接放进女仆随身背包（不落到地上、不藏进不可见数据），
 * 这样即使女仆中途卡住 / 寻路失败，玩家也能从女仆背包里取出订单手动完成后续流程；
 * 只有真正放上操作台 / 夹进挂单夹时才从背包取出。</p>
 *
 * <p>门控：全局 AutomationConfig.autoAccept（在 BusinessManager 调度处判断）、排班表“自动接单”、
 * 进度解锁、绑定 / 员工上限、女仆背包至少有一个空槽；<b>有空操作台或空挂单夹其一</b>才接待，两者都没有则不接待。</p>
 *
 * <p>健壮性：走到台边会二次判定，目标台被占就换另一台空台（够近直接放、较远改走过去），再没有才降级夹单；
 * 操作台消失会重新寻找；暂时台夹都满会在原地等待重试（{@link #WAIT_TIMEOUT_TICKS}）；
 * 总时长超过 {@link #TOTAL_TIMEOUT_TICKS} 保底放弃，优先夹单，无可用挂单夹时在女仆身边掉落本次订单。
 * 全部服务端权威，按激活打单机 + 维度隔离，局部扫描。</p>
 */
public class WalkInGreetBridge {

    // 女仆 PersistentData 键
    static final String TAG_NPC = "BusinessGreetNpc";
    private static final String TAG_MACHINE = "BusinessGreetMachine";
    static final String TAG_CLIP = "BusinessGreetClip";
    static final String TAG_COUNTER = "BusinessGreetCounter";
    private static final String TAG_STAGE = "BusinessGreetStage";
    private static final String TAG_ORDER_ID = "BusinessGreetOrderId";
    private static final String TAG_WAIT_SINCE = "BusinessGreetWaitSince";
    private static final String TAG_START = "BusinessGreetStart";
    private static final String TAG_STAND = "BusinessGreetStand";

    // 顾客「没有可站且可达的互动站位」的冷却（按顾客 UUID，gameTime 计）：
    // 没站位/走不到的顾客先晾 10 秒，别每轮调度都重算寻路、也别自愈后立刻又接到同一位
    private static final long NPC_UNREACHABLE_COOLDOWN = 200L;
    private static final Map<UUID, Long> UNREACHABLE_NPC_UNTIL = new HashMap<>();

    private static final int STAGE_GO_TO_NPC = 0;
    private static final int STAGE_GO_TO_COUNTER = 1;
    private static final int STAGE_TAKING_ORDER = 2;

    private static final float MOVEMENT_SPEED = 0.4f;
    private static final double CLOSE_ENOUGH_DIST = 2.5;

    // 与挂单夹归属扫描一致的范围：水平 24、垂直 8
    private static final int RANGE_H = 24;
    private static final int RANGE_V = 8;

    // 到达操作台后暂时没有空夹 / 操作台时的等待上限（15s）
    private static final long WAIT_TIMEOUT_TICKS = 300L;
    // 整个接待任务的总时长保底（60s）：两段路（女仆→顾客→操作台）共用，
    // 24 格半径的大餐厅里 30s 会在正常走位时就被判超时
    private static final long TOTAL_TIMEOUT_TICKS = 1200L;

    // 落单结果
    private static final int PLACE_ON_COUNTER = 0; // 已直接放上操作台槽0
    private static final int PLACE_CLIPPED = 1;    // 没空台，已夹进空挂单夹
    private static final int PLACE_NO_ORDER = 2;   // 背包里已没有订单（玩家接手）
    private static final int PLACE_WAIT = 3;       // 台夹都满，订单已回背包，原地等待
    private static final int PLACE_REPATH = 4;     // 找到另一台较远空台，已改走过去（订单回背包）

    // 我方在顾客实体上打的“已被某位侍者认领”占位标记，防止同一顾客被重复接待
    private static final String CLAIMED_TAG = "business_greet_claimed";
    // OTC 字面量（TAG_NPC 在 OTC 中是 private，只能用字面量）
    private static final String OTC_NPC_TAG = "otc_npc";
    private static final String WALKIN_INTERACTED_TAG = "otc_walkin_interacted";
    private static final String OTC_LEVEL_PREFIX = "otc_level:";

    public static void tickGreet(ServerLevel level, BusinessManager manager) {
        try {
            List<EntityMaid> allMaids = TaskManager.getInstance().getCachedMaids(level);

            // 1. 先推进正在接待途中的侍者
            for (EntityMaid maid : allMaids) {
                if (!MaidUtils.isWaiterMaid(maid)) {
                    continue;
                }
                CompoundTag data = maid.getPersistentData();
                if (!data.contains(TAG_NPC)) {
                    continue;
                }
                if (!MaidUtils.isOccupied(maid)) {
                    MaidUtils.setOccupied(maid, true);
                }
                processGreetingMaid(level, maid, manager);
            }

            // 一名女仆只预留一个实际落点。派单成功后本轮后续侍者立即可见。
            OrderSlots slots = OrderSlots.snapshot(level, null);
            for (EntityMaid maid : allMaids) {
                if (!MaidUtils.isWaiterMaid(maid)) {
                    continue;
                }
                CompoundTag data = maid.getPersistentData();
                if (data.contains(TAG_NPC)) {
                    continue;
                }
                if (TaskManager.getInstance().hasMaidTask(maid.getUUID())) {
                    continue;
                }
                assignGreetTask(level, maid, manager, slots);
            }
        } catch (Throwable t) {
            Diag.warnEvery("tick.greet", 1200L, "到店接待 tick 出错", t);
        }
    }

    /** 为一台机器记录一个可接待候选。 */
    private static final class GreetCandidate {
        LivingEntity npc;
        BlockPos machine;
        BlockPos counter;
        BlockPos clip;

        GreetCandidate(LivingEntity npc, BlockPos machine, BlockPos counter, BlockPos clip) {
            this.npc = npc;
            this.machine = machine;
            this.counter = counter;
            this.clip = clip;
        }
    }

    private static void assignGreetTask(ServerLevel level, EntityMaid maid, BusinessManager manager,
                                        OrderSlots slots) {
        // 幽灵忙碌检测：被标记忙碌但没有任何实际任务时立即清理，否则跳过本轮。
        // 还要排除「真在干活但没登记 taskTracker」的洗碗/收盘/补货女仆（有导航/持久标记/本体任务信号），
        // 否则会把她的占用位清掉、把接待任务叠到同一位女仆身上，两边抢 WALK_TARGET 原地不动
        if (MaidUtils.isOccupied(maid)) {
            if (!MaidUtils.hasTaskTracker(maid.getUUID()) && !MaidUtils.hasActualWorkSignal(maid, level, false)) {
                Diag.flow("greet.ghost:" + maid.getUUID(),
                        "到店接待: 女仆 {} 被标记忙碌但无实际任务，清理忙碌标记", maid.getName().getString());
                MaidUtils.setOccupied(maid, false);
            } else {
                return;
            }
        }

        // 背包必须至少有一个空槽（订单要放进女仆背包，方便卡住时玩家手动取出）
        if (!hasFreeInventorySlot(maid)) {
            return;
        }

        GreetCandidate best = null;
        double bestDist = Double.MAX_VALUE;
        long nowGameTime = level.getGameTime();

        BlockPos maidPos = maid.blockPosition();
        for (BlockPos machine : ActivationCache.getActivatedMachines(level)) {
            // 按打单机隔离：女仆必须在该打单机工作范围内才分配，店外（如出生点）的侍者跳过
            if (Math.abs(maidPos.getX() - machine.getX()) > RANGE_H) continue;
            if (Math.abs(maidPos.getZ() - machine.getZ()) > RANGE_H) continue;
            if (Math.abs(maidPos.getY() - machine.getY()) > RANGE_V) continue;
            // 排班表“自动接单”开关
            if (!MaidUtils.isScheduleBoardEnabled(level, machine, MaidUtils.SCHED_AUTO_ACCEPT)) {
                continue;
            }
            // 进度解锁
            if (!ProgressionManager.isAutoOrderUnlocked(level, machine)) {
                continue;
            }
            // 店名闸门：不同餐厅的女仆不接待本店顾客
            if (!RestaurantOwner.canServe(level, maid, machine)) {
                continue;
            }
            // 该机器归属的操作台（按机器缓存、局部圆扫）
            List<BlockPos> countersAll = OrderBridge.scanCountersAround(level, machine);
            if (countersAll.isEmpty()) {
                continue; // 连操作台都没有，订单无处可落
            }
            // 空台 / 空夹 / 兜底操作台都必须落在该女仆工作半径内：范围外目标车万女仆不会走
            BlockPos free = OrderBridge.findNearestFreeCounter(level, machine, countersAll, slots, maid);
            BlockPos counter = free != null ? free : nearestCounterInRange(countersAll, machine, maid);
            if (counter == null) continue;
            BlockPos clip = free == null ? slots.nearestClip(level, machine, counter, maid) : null;
            if (free == null && clip == null) continue;
            // 该机器待接待的 walk-in 顾客
            List<LivingEntity> npcs = findWalkInNpcs(level, machine);
            if (npcs.isEmpty()) {
                continue;
            }
            int mode = Dispatch.mode(level, machine);
            LivingEntity selected = null;
            double bestScore = Double.POSITIVE_INFINITY;
            double distance = Double.POSITIVE_INFINITY;
            for (LivingEntity npc : npcs) {
                // 半径同源：顾客、落单操作台、兜底挂单夹都必须在该女仆工作半径内，避免中途卡住
                if (!MaidUtils.isWithinMaidRange(maid, npc.blockPosition(), counter, clip)) {
                    continue;
                }
                // 最近判定为「无站位/走不到」的顾客先冷却，跳过不重算
                if (isNpcCoolingDown(npc, nowGameTime)) {
                    continue;
                }
                double d = maid.distanceToSqr(npc);
                double score = Dispatch.guest(level, mode, npc);
                if (score < bestScore || (score == bestScore && d < distance)) {
                    bestScore = score;
                    distance = d;
                    selected = npc;
                }
            }
            if (selected != null && distance < bestDist) {
                bestDist = distance;
                best = new GreetCandidate(selected, machine.immutable(), counter, clip);
            }
        }

        if (best == null) {
            return;
        }

        // 可达性检测：互动站位必须可站、且女仆自己的寻路器能走到（候选点回退见 greetStandPos）。
        // 走不到时不给这位顾客派单并冷却 10 秒，避免「设个走不到的目标 → 原地站 5 秒 → 自愈 → 再派同一单」死循环
        BlockPos greetPos = greetStandPos(level, maid, best.npc.blockPosition());
        if (greetPos == null) {
            coolDownNpc(best.npc, level.getGameTime());
            Diag.flow("greet.unreachable:" + best.npc.getUUID(),
                    "到店接待: 顾客 {} 周围没有可站且可达的互动站位，冷却{}tick后再试",
                    best.npc.getUUID(), NPC_UNREACHABLE_COOLDOWN);
            return;
        }

        // 认领占位，防止其他侍者 / 下一轮重复接待
        best.npc.addTag(CLAIMED_TAG);

        CompoundTag data = maid.getPersistentData();
        data.putUUID(TAG_NPC, best.npc.getUUID());
        data.putLong(TAG_MACHINE, best.machine.asLong());
        if (best.clip != null) {
            data.putLong(TAG_CLIP, best.clip.asLong());
        } else {
            data.remove(TAG_CLIP);
        }
        data.putLong(TAG_COUNTER, best.counter.asLong());
        data.putLong(TAG_STAND, greetPos.asLong());
        data.putInt(TAG_STAGE, STAGE_GO_TO_NPC);
        data.remove(TAG_ORDER_ID);
        data.remove(TAG_WAIT_SINCE);
        // 流程计时按女仆实体 tick：时间停止/冻结实体时 maid.tickCount 不变，超时也随之冻结
        data.putLong(TAG_START, maid.tickCount);

        MaidUtils.setOccupied(maid, true);
        MaidUtils.startTask(maid, best.machine, "greet", manager.getTickCounter());

        String taskId = TaskManager.getInstance().createTask(TaskManager.TYPE_GREET, best.npc.blockPosition(), best.machine);
        if (taskId == null) {
            // 失败退避/无任务：完整回滚接待状态（含顾客身上的认领标记），不启动行走与气泡，避免失败紧循环。
            // 只清一半会让这位女仆永久带着 TAG_NPC 被当成“在途接待”，顾客那边也被永久跳过。
            best.npc.removeTag(CLAIMED_TAG);
            data.remove(TAG_NPC);
            data.remove(TAG_MACHINE);
            data.remove(TAG_CLIP);
            data.remove(TAG_COUNTER);
            data.remove(TAG_STAGE);
            data.remove(TAG_START);
            data.remove(TAG_STAND);
            MaidUtils.setOccupied(maid, false);
            return;
        }
        TaskManager.getInstance().assignTask(maid.getUUID(), TaskManager.TYPE_GREET, level);
        // 立刻标 IN_PROGRESS：接待走路 + 动画 + 等空台/空夹可能超过 ASSIGNED 超时（600t）
        TaskManager.getInstance().startInteraction(maid.getUUID());
        slots.include(data);

        MaidUtils.setWalkTarget(maid, greetPos, MOVEMENT_SPEED, 1);

        // 新接待开始：清除同类去重后打个招呼（受全局 10 秒冷却约束）
        MaidChatBubbleHelper.onStateChanged(maid);
        MaidChatBubbleHelper.waiterGreetCustomer(maid);
    }

    private static void processGreetingMaid(ServerLevel level, EntityMaid maid, BusinessManager manager) {
        CompoundTag data = maid.getPersistentData();
        TaskManager.getInstance().heartbeat(maid.getUUID(), manager.getTickCounter());

        long now = maid.tickCount;
        if (data.contains(TAG_START) && data.getLong(TAG_START) > now) {
            data.putLong(TAG_START, now); // 实体重载导致 tickCount 回绕时重置基准
        }
        // 总时长保底超时：回收当前订单并解除认领
        if (data.contains(TAG_START) && now - data.getLong(TAG_START) > TOTAL_TIMEOUT_TICKS) {
            Diag.flow("greet.timeout", "到店接待: 女仆 {} 接待总时长超限，放弃任务", maid.getName().getString());
            finishGreet(level, maid, false);
            return;
        }

        Entity ne = level.getEntity(data.getUUID(TAG_NPC));
        BlockPos machine = BlockPos.of(data.getLong(TAG_MACHINE));
        BlockPos counterPos = BlockPos.of(data.getLong(TAG_COUNTER));

        int stage = data.getInt(TAG_STAGE);
        if (stage == STAGE_GO_TO_NPC) {
            if (!(ne instanceof LivingEntity npc) || !npc.isAlive()) {
                Diag.flow("greet.customer_gone", "到店接待: 女仆 {} 的顾客已消失，结束接待任务", maid.getName().getString());
                finishGreet(level, maid, false);
                return;
            }
            // 顾客已被玩家手动接待（walk-in 标记被移除、转为正式 otc_npc），放弃本任务
            if (!npc.getTags().contains(OrderNpcManager.TAG_WALKIN)
                    || npc.getTags().contains(WALKIN_INTERACTED_TAG)
                    || npc.getTags().contains(OTC_NPC_TAG)) {
                npc.removeTag(CLAIMED_TAG);
                finishGreet(level, maid, false);
                return;
            }
            BlockPos npcPos = npc.blockPosition();
            BlockPos standPos = data.contains(TAG_STAND) ? BlockPos.of(data.getLong(TAG_STAND)) : null;
            boolean stale = standPos == null
                    || Math.abs(standPos.getX() - npcPos.getX()) > 2
                    || Math.abs(standPos.getY() - npcPos.getY()) > 2
                    || Math.abs(standPos.getZ() - npcPos.getZ()) > 2;
            if (stale) {
                // 旧存档缺字段 / 顾客走开了：按「可站 + 可达」重挑一次（不每轮重算寻路）；
                // 挑不到就结束，不再硬塞一个走不到的目标
                standPos = greetStandPos(level, maid, npcPos);
                if (standPos == null) {
                    Diag.flow("greet.unreachable_runtime", "到店接待: 女仆 {} 的顾客已没有可站且可达的互动站位，结束接待任务",
                            maid.getName().getString());
                    finishGreet(level, maid, false);
                    return;
                }
                data.putLong(TAG_STAND, standPos.asLong());
            }
            double dist = maid.distanceToSqr(standPos.getX() + 0.5, standPos.getY(), standPos.getZ() + 0.5);
            if (dist <= CLOSE_ENOUGH_DIST * CLOSE_ENOUGH_DIST * 2.25) {
                MaidUtils.setLookTarget(maid, npc.blockPosition());
                OrderSlots slots = OrderSlots.snapshot(level, data);
                boolean ready = data.contains(TAG_CLIP)
                        ? slots.freeClip(level, BlockPos.of(data.getLong(TAG_CLIP)))
                        : slots.available(counterPos) && OrderBridge.isCounterFree(level, counterPos, manager);
                if (!ready) {
                    finishGreet(level, maid, false);
                    return;
                }
                // 到达顾客身旁：停下导航，播放接单动画（掏出 → 记单 → 收尾，约 2.35 秒），
                // 播完后在 STAGE_TAKING_ORDER 阶段再执行 doGreet 生成订单
                MaidUtils.stopNavigation(maid);
                data.putInt(TAG_STAGE, STAGE_TAKING_ORDER);
                MaidTakeOrderState.startGreet(maid);
            } else {
                MaidUtils.setWalkTarget(maid, standPos, MOVEMENT_SPEED, 1);
            }
            return;
        }

        // STAGE_TAKING_ORDER：站在顾客身旁播放接单动画，播完后生成订单并转去操作台
        if (stage == STAGE_TAKING_ORDER) {
            LivingEntity npc = ne instanceof LivingEntity le ? le : null;
            if (npc == null || !npc.isAlive()
                    || !npc.getTags().contains(OrderNpcManager.TAG_WALKIN)
                    || npc.getTags().contains(WALKIN_INTERACTED_TAG)
                    || npc.getTags().contains(OTC_NPC_TAG)) {
                if (npc != null) npc.removeTag(CLAIMED_TAG);
                finishGreet(level, maid, false);
                return;
            }
            MaidUtils.setLookTarget(maid, npc.blockPosition());
            MaidUtils.stopNavigation(maid);
            // 等接单动画按实体 tick 自然播完（时间停止/暂停冻结时同步冻结），不再按世界时间直接跳过
            if (MaidTakeOrderState.isActive(maid)) {
                return;
            }
            boolean greeted = doGreet(level, maid, npc, machine, data);
            MaidTakeOrderState.stop(maid);
            if (!greeted) {
                npc.removeTag(CLAIMED_TAG);
                finishGreet(level, maid, false);
                return;
            }
            npc.removeTag(CLAIMED_TAG);
            data.putInt(TAG_STAGE, STAGE_GO_TO_COUNTER);
            data.remove(TAG_WAIT_SINCE);
            MaidUtils.setWalkTarget(maid, counterPos, MOVEMENT_SPEED, 1);
            return;
        }

        // STAGE_GO_TO_COUNTER：此阶段不再依赖顾客实体（订单已在女仆背包）
        // 操作台消失则重新寻找，找不到进入等待
        if (!(level.getBlockEntity(counterPos) instanceof TakeoutBoxBlockEntity)) {
            // 换台也必须落在女仆工作半径内（范围外目标车万女仆不会走）
            BlockPos alt = nearestCounterInRange(OrderBridge.scanCountersAround(level, machine), machine, maid);
            if (alt != null) {
                counterPos = alt.immutable();
                data.putLong(TAG_COUNTER, counterPos.asLong());
                data.remove(TAG_WAIT_SINCE);
                MaidUtils.setWalkTarget(maid, counterPos, MOVEMENT_SPEED, 1);
                return;
            }
            if (waitOrGiveUp(level, maid, data, "操作台")) {
                return;
            }
            return;
        }

        double dist = maid.distanceToSqr(counterPos.getX() + 0.5, counterPos.getY(), counterPos.getZ() + 0.5);
        if (dist > CLOSE_ENOUGH_DIST * CLOSE_ENOUGH_DIST) {
            MaidUtils.setWalkTarget(maid, counterPos, MOVEMENT_SPEED, 1);
            return;
        }
        MaidUtils.setLookTarget(maid, counterPos);

        int placeResult = placeOrder(level, maid, machine, counterPos, data, manager);
        if (placeResult == PLACE_ON_COUNTER || placeResult == PLACE_CLIPPED) {
            // 订单已放上操作台 / 夹进挂单夹，立即令取单入台的候选缓存失效
            OrderFetchBridge.invalidate(level, machine);
            finishGreet(level, maid, true);
        } else if (placeResult == PLACE_NO_ORDER) {
            // 订单已不在背包（玩家取走接手），正常结束，不报错
            finishGreet(level, maid, true);
        } else if (placeResult == PLACE_REPATH) {
            // placeOrder 已把目标改到另一台空台并让女仆走过去，本轮不再处理
            return;
        } else {
            // 暂时既没有空操作台、也没有空挂单夹，原地等待重试；超时则放弃
            waitOrGiveUp(level, maid, data, "空操作台或空挂单夹");
        }
    }

    /**
     * 女仆此刻是否处于「合法原地等待」：接单动画播放中，或已到操作台旁等空操作台/空挂单夹。
     * 这些阶段不移动是设计行为，且各有按实体 tick 的独立上限（动画、{@link #WAIT_TIMEOUT_TICKS}、
     * {@link #TOTAL_TIMEOUT_TICKS}），通用卡住自愈要放行，否则会在 300t 抢先 reset 掉正常接单。
     */
    public static boolean isInStationaryWait(EntityMaid maid) {
        if (maid == null) {
            return false;
        }
        CompoundTag data = maid.getPersistentData();
        if (!data.contains(TAG_NPC)) {
            return false;
        }
        int stage = data.getInt(TAG_STAGE);
        if (stage == STAGE_TAKING_ORDER) {
            return true;
        }
        // 只有 waitOrGiveUp 会写 TAG_WAIT_SINCE：到操作台旁等空台/空夹（≤WAIT_TIMEOUT_TICKS）
        return stage == STAGE_GO_TO_COUNTER && data.contains(TAG_WAIT_SINCE);
    }

    /** 等待重试；返回 true 表示已结束任务（超时放弃）。 */
    private static boolean waitOrGiveUp(ServerLevel level, EntityMaid maid, CompoundTag data, String what) {
        long now = maid.tickCount;
        if (!data.contains(TAG_WAIT_SINCE) || data.getLong(TAG_WAIT_SINCE) > now) {
            data.putLong(TAG_WAIT_SINCE, now);
            return false;
        }
        if (now - data.getLong(TAG_WAIT_SINCE) > WAIT_TIMEOUT_TICKS) {
            Diag.flow("greet.wait_timeout", "到店接待: 女仆 {} 等待{}超时，放弃任务", maid.getName().getString(), what);
            finishGreet(level, maid, false);
            return true;
        }
        // 原地待命，下一 tick（10tick 调度）重新检测
        maid.getNavigation().stop();
        return false;
    }

    /**
     * 复刻 OTC OrderToCookMod#handleWalkInNpc 的接待流程，区别只是订单不发给玩家，
     * 而是直接放进女仆随身背包，稍后夹进挂单夹。
     *
     * @return 是否成功接待（顾客仍是未交互的 walk-in、订单生成并放入背包成功）
     */
    private static boolean doGreet(ServerLevel level, EntityMaid maid, LivingEntity npc,
                                   BlockPos lockedMachine, CompoundTag data) {
        // 到达后再次严格校验，防止并发 / 玩家抢先
        if (!npc.getTags().contains(OrderNpcManager.TAG_WALKIN)
                || npc.getTags().contains(WALKIN_INTERACTED_TAG)
                || npc.getTags().contains(OTC_NPC_TAG)) {
            return false;
        }

        long gameTime = level.getGameTime();

        // 解析生成时刻 tick（缺失则用系统毫秒反算）
        long spawnTick = -1L;
        for (String tag : npc.getTags()) {
            if (tag.startsWith(OrderNpcManager.TAG_WALKIN_SPAWN_TIME)) {
                try {
                    spawnTick = Long.parseLong(tag.substring(OrderNpcManager.TAG_WALKIN_SPAWN_TIME.length()));
                } catch (NumberFormatException ignored) {
                }
                break;
            }
        }
        if (spawnTick == -1L) {
            long spawnSys = -1L;
            for (String tag : npc.getTags()) {
                if (tag.startsWith(OrderNpcManager.TAG_WALKIN_SPAWN_SYSTEM_TIME)) {
                    try {
                        spawnSys = Long.parseLong(tag.substring(OrderNpcManager.TAG_WALKIN_SPAWN_SYSTEM_TIME.length()));
                    } catch (NumberFormatException ignored) {
                    }
                    break;
                }
            }
            if (spawnSys != -1L) {
                long elapsedMs = Math.max(0L, System.currentTimeMillis() - spawnSys);
                long elapsedTicks = (elapsedMs + 49L) / 50L;
                spawnTick = Math.max(0L, gameTime - elapsedTicks);
            }
        }
        if (spawnTick == -1L) {
            spawnTick = gameTime;
        }

        // 订单等级
        int orderLevel = 1;
        for (String tag : npc.getTags()) {
            if (tag.startsWith(OTC_LEVEL_PREFIX)) {
                try {
                    orderLevel = Integer.parseInt(tag.substring(OTC_LEVEL_PREFIX.length()));
                } catch (NumberFormatException ignored) {
                }
                break;
            }
        }
        if (orderLevel <= 0) {
            orderLevel = 1;
        }

        // 归属打单机：以顾客携带的 machine_pos tag 为准（分配时已校验与锁定机器一致）
        BlockPos machinePos = parseMachinePos(npc);
        if (machinePos == null) {
            machinePos = lockedMachine;
        }

        String customerName = npc.getCustomName() != null
                ? npc.getCustomName().getString()
                : Component.translatable("keyword.ordertocook.customer").getString();

        List<net.minecraft.world.item.Item> menuFoods =
                OrderMachineBlockEntity.getBoundBoardMenuFoods(level, machinePos);
        ItemStack order = OrderGenerator.generateWalkInOrder(
                level, npc.blockPosition(), orderLevel, spawnTick, customerName, menuFoods);
        if (order == null || order.isEmpty()) {
            Diag.flow("greet.create_order_fail", "到店接待: 为顾客 {} 生成订单失败", npc.getUUID());
            return false;
        }

        CompoundTag nbt = order.getTag();
        if (nbt == null) {
            nbt = new CompoundTag();
            order.setTag(nbt);
        }
        nbt.putLong(ModConstants.NBT_MACHINE_POS, machinePos.asLong());
        nbt.putString(ModConstants.NBT_MACHINE_DIM, level.dimension().location().toString());
        BlockEntity mbe = level.getBlockEntity(machinePos);
        if (mbe instanceof OrderMachineBlockEntity omb) {
            int machineId = omb.ensureMachineId(level);
            if (machineId > 0) {
                nbt.putInt(ModConstants.NBT_MACHINE_ID, machineId);
            }
        }
        String orderId = nbt.getString(ModConstants.NBT_ORDER_ID);
        long expiryTick = nbt.contains(ModConstants.NBT_EXPIRY_TICK) ? nbt.getLong(ModConstants.NBT_EXPIRY_TICK) : -1L;
        long expirySys = nbt.contains(ModConstants.NBT_EXPIRY_TIME) ? nbt.getLong(ModConstants.NBT_EXPIRY_TIME) : -1L;

        IItemHandler inv = MaidUtils.getInventory(maid);
        if (orderId.isBlank() || inv == null || !ItemHandlerHelper.insertItemStacked(inv, order.copy(), true).isEmpty()) {
            return false;
        }

        // 给顾客打正式订单标记（player 传 null 已验证安全，仅 dev 调试显示用到 player）
        MaidTraining.during(npc, () -> {
            OrderNpcManager.tagNpc(null, orderId, expiryTick, expirySys, npc);
            return true;
        });
        // 切换队伍描边颜色，与玩家右键接待后的表现一致
        WalkInNpcManager.changeToNormalTeam(level, npc);

        level.playSound(null, npc.blockPosition(), SoundEvents.EXPERIENCE_ORB_PICKUP, SoundSource.PLAYERS, 1.0f, 1.0f);

        // 订单放进女仆随身背包（卡住时玩家可从背包取出手动接手）
        ItemStack remainder = ItemHandlerHelper.insertItemStacked(inv, order.copy(), false);
        if (!remainder.isEmpty()) {
            // 理论上分配前已确认有空槽，兜底防止吞单
            Diag.flow("greet.inv_full", "到店接待: 女仆 {} 背包放不下订单，多余订单在女仆脚边掉落", maid.getName().getString());
            net.minecraft.world.Containers.dropItemStack(level, maid.getX(), maid.getY(), maid.getZ(), remainder);
            return false;
        }
        data.putString(TAG_ORDER_ID, orderId);

        return true;
    }

    /**
     * 走到操作台后落单：优先把订单直接放上空闲操作台槽 0（占台等菜、由烹饪主链做菜）；
     * 当前台被占就找另一台空台（够近直接放、较远则改走过去下轮再放）；实在没有空台才夹进空挂单夹暂存；
     * 台夹都满则订单放回背包、原地等待。订单一旦从背包取出，任何失败路径都保证回背包或掉落，绝不吞单。
     */
    private static int placeOrder(ServerLevel level, EntityMaid maid, BlockPos machine,
                                  BlockPos counterPos, CompoundTag data, BusinessManager manager) {
        IItemHandler inv = MaidUtils.getInventory(maid);
        if (inv == null) {
            return PLACE_WAIT;
        }
        ItemStack order = OrderFetchBridge.extractOrderFromInventory(inv, data.getString(TAG_ORDER_ID));
        if (order.isEmpty()) {
            return PLACE_NO_ORDER;
        }

        // 2) 当前走到的操作台仍空闲：直接放上台
        OrderSlots slots = OrderSlots.snapshot(level, data);
        if (slots.available(counterPos) && OrderBridge.isCounterFree(level, counterPos, manager)
                && OrderBridge.putOrderIntoSlot0(level, counterPos, order)) {
            afterPutOnCounter(level, maid, counterPos);
            return PLACE_ON_COUNTER;
        }

        // 3) 当前台被占，找该机器另一台空台（只取落在女仆工作半径内的，避免换到走不到的空台原地站死）
        BlockPos free = OrderBridge.findNearestFreeCounter(
                level, machine, OrderBridge.scanCountersAround(level, machine), slots, maid);
        if (free != null) {
            double d = maid.distanceToSqr(free.getX() + 0.5, free.getY(), free.getZ() + 0.5);
            if (d <= CLOSE_ENOUGH_DIST * CLOSE_ENOUGH_DIST) {
                MaidUtils.setLookTarget(maid, free);
                if (OrderBridge.putOrderIntoSlot0(level, free, order)) {
                    data.putLong(TAG_COUNTER, free.asLong());
                    afterPutOnCounter(level, maid, free);
                    return PLACE_ON_COUNTER;
                }
            } else {
                // 空台较远：订单先回背包，走过去下一轮再放
                returnOrderToBag(level, inv, order, maid.blockPosition());
                data.putLong(TAG_COUNTER, free.asLong());
                data.remove(TAG_CLIP);
                data.remove(TAG_WAIT_SINCE);
                MaidUtils.setWalkTarget(maid, free, MOVEMENT_SPEED, 1);
                return PLACE_REPATH;
            }
        }

        // 4) 没有空台：降级夹进空挂单夹
        if (clipGivenStack(level, machine, data, order, slots)) {
            maid.swing(InteractionHand.OFF_HAND);
            return PLACE_CLIPPED;
        }

        // 5) 台夹都满：订单放回背包，等待下一轮重试
        returnOrderToBag(level, inv, order, maid.blockPosition());
        return PLACE_WAIT;
    }

    /** 直接放台成功后的反馈：放单音效 + 摆副手。walk-in 顾客在接待阶段已生成，这里不再生成顾客。 */
    private static void afterPutOnCounter(ServerLevel level, EntityMaid maid, BlockPos counter) {
        level.playSound(null, counter, SoundEvents.BOOK_PUT, SoundSource.BLOCKS, 0.8f, 1.0f);
        maid.swing(InteractionHand.OFF_HAND);
    }

    /** 把已取出的订单夹进锁定空挂单夹（优先）或该机器任意空挂单夹；成功播放夹单音效。 */
    private static boolean clipGivenStack(ServerLevel level, BlockPos machine, CompoundTag data, ItemStack order, OrderSlots slots) {
        OrderClipBlockEntity target = null;
        if (data.contains(TAG_CLIP)) {
            BlockPos lockedClip = BlockPos.of(data.getLong(TAG_CLIP));
            if (slots.available(lockedClip) && level.getBlockEntity(lockedClip) instanceof OrderClipBlockEntity locked && locked.isEmpty()) {
                target = locked;
            }
        }
        if (target == null) {
            for (BlockPos cp : TaskManager.getInstance().getCachedEmptyClips(level, machine)) {
                if (slots.available(cp) && level.getBlockEntity(cp) instanceof OrderClipBlockEntity c && c.isEmpty()) {
                    target = c;
                    break;
                }
            }
        }
        if (target != null && target.storeOne(order)) {
            level.playSound(null, target.getBlockPos(), SoundEvents.ITEM_FRAME_ADD_ITEM, SoundSource.BLOCKS, 0.8f, 1.0f);
            return true;
        }
        return false;
    }

    /** 订单放回女仆背包；背包放不下则掉在指定位置，绝不吞单。 */
    private static void returnOrderToBag(ServerLevel level, IItemHandler inv, ItemStack order, BlockPos dropPos) {
        ItemStack back = ItemHandlerHelper.insertItemStacked(inv, order, false);
        if (!back.isEmpty()) {
            net.minecraft.world.Containers.dropItemStack(level, dropPos.getX(), dropPos.getY(), dropPos.getZ(), back);
        }
    }

    static void cancelPending(ServerLevel level, EntityMaid maid, CompoundTag data) {
        // 流程是被自愈/强制清理掉的（不是正常落单）：把顾客也冷却 10 秒，避免立刻又派给同一个走不到的人
        coolDownClaimedNpc(level, data);
        releaseClaimed(level, data);
        String id = data.getString(TAG_ORDER_ID);
        if (id.isEmpty()) return;
        ItemStack pending = OrderFetchBridge.extractOrderFromInventory(MaidUtils.getInventory(maid), id);
        if (pending.isEmpty()) return;
        BlockPos machine = BlockPos.of(data.getLong(TAG_MACHINE));
        if (clipGivenStack(level, machine, data, pending, OrderSlots.snapshot(level, data))) {
            OrderFetchBridge.invalidate(level, machine);
        } else {
            net.minecraft.world.Containers.dropItemStack(level, maid.getX(), maid.getY(), maid.getZ(), pending);
        }
    }

    private static void finishGreet(ServerLevel level, EntityMaid maid, boolean success) {
        CompoundTag data = maid.getPersistentData();
        MaidTakeOrderState.stop(maid);
        if (success) releaseClaimed(level, data);
        else cancelPending(level, maid, data);
        if (success) {
            TaskManager.getInstance().completeTask(maid.getUUID());
        } else {
            TaskManager.getInstance().failTask(maid.getUUID(), "greet failed");
        }
        data.remove(TAG_NPC);
        data.remove(TAG_MACHINE);
        data.remove(TAG_CLIP);
        data.remove(TAG_COUNTER);
        data.remove(TAG_STAGE);
        data.remove(TAG_ORDER_ID);
        data.remove(TAG_WAIT_SINCE);
        data.remove(TAG_START);
        data.remove(TAG_STAND);
        MaidUtils.resetMaidState(maid);
    }

    private static boolean isNpcCoolingDown(LivingEntity npc, long gameTime) {
        Long until = UNREACHABLE_NPC_UNTIL.get(npc.getUUID());
        if (until == null) {
            return false;
        }
        if (gameTime >= until) {
            UNREACHABLE_NPC_UNTIL.remove(npc.getUUID());
            return false;
        }
        return true;
    }

    private static void coolDownNpc(LivingEntity npc, long gameTime) {
        if (npc == null) {
            return;
        }
        if (UNREACHABLE_NPC_UNTIL.size() > 256) {
            UNREACHABLE_NPC_UNTIL.entrySet().removeIf(e -> gameTime >= e.getValue());
        }
        UNREACHABLE_NPC_UNTIL.put(npc.getUUID(), gameTime + NPC_UNREACHABLE_COOLDOWN);
    }

    private static void coolDownClaimedNpc(ServerLevel level, CompoundTag data) {
        if (level == null || data == null || !data.hasUUID(TAG_NPC)) {
            return;
        }
        Entity npc = level.getEntity(data.getUUID(TAG_NPC));
        if (npc instanceof LivingEntity living) {
            coolDownNpc(living, level.getGameTime());
        }
    }

    /** 摘掉顾客身上的「已被侍者认领」标记；顾客已不存在时什么也不做（幂等）。 */
    private static void releaseClaimed(ServerLevel level, CompoundTag data) {
        if (level == null || !data.hasUUID(TAG_NPC)) {
            return;
        }
        Entity npc = level.getEntity(data.getUUID(TAG_NPC));
        if (npc instanceof LivingEntity living) {
            living.removeTag(CLAIMED_TAG);
        }
    }

    /** 女仆随身背包是否至少有一个空槽。 */
    private static boolean hasFreeInventorySlot(EntityMaid maid) {
        IItemHandler inv = MaidUtils.getInventory(maid);
        if (inv == null) {
            return false;
        }
        for (int i = 0; i < inv.getSlots(); i++) {
            if (inv.getStackInSlot(i).isEmpty()) {
                return true;
            }
        }
        return false;
    }



    /** 扫描归属某台激活打单机、尚未被接待 / 认领的 walk-in 顾客（局部范围）。 */
    private static List<LivingEntity> findWalkInNpcs(ServerLevel level, BlockPos machine) {
        List<LivingEntity> result = new ArrayList<>();
        long machineKey = machine.asLong();
        AABB aabb = new AABB(
                machine.getX() - RANGE_H, machine.getY() - RANGE_V, machine.getZ() - RANGE_H,
                machine.getX() + RANGE_H, machine.getY() + RANGE_V, machine.getZ() + RANGE_H);
        for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, aabb)) {
            var tags = e.getTags();
            if (!tags.contains(OrderNpcManager.TAG_WALKIN)) {
                continue;
            }
            if (tags.contains(WALKIN_INTERACTED_TAG) || tags.contains(OTC_NPC_TAG) || tags.contains(CLAIMED_TAG)) {
                continue;
            }
            Long mp = parseMachinePosNullable(e);
            if (mp == null || mp != machineKey) {
                continue;
            }
            result.add(e);
        }
        return result;
    }

    private static BlockPos parseMachinePos(LivingEntity npc) {
        Long packed = parseMachinePosNullable(npc);
        return packed == null ? null : BlockPos.of(packed);
    }

    private static Long parseMachinePosNullable(LivingEntity npc) {
        for (String tag : npc.getTags()) {
            if (tag.startsWith(OrderNpcManager.TAG_WALKIN_MACHINE_POS_PREFIX)) {
                try {
                    return Long.parseLong(tag.substring(OrderNpcManager.TAG_WALKIN_MACHINE_POS_PREFIX.length()));
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    /** 从操作台位置列表里取离 center 最近的一台（列表为空返回 null）。 */
    private static BlockPos nearestCounter(List<BlockPos> list, BlockPos center) {
        if (list == null || list.isEmpty()) {
            return null;
        }
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos p : list) {
            double d = center.distSqr(p);
            if (d < bestDist) {
                bestDist = d;
                best = p;
            }
        }
        return best == null ? null : best.immutable();
    }

    /** 从操作台列表里取离 center 最近、且落在女仆工作半径内的操作台。 */
    private static BlockPos nearestCounterInRange(List<BlockPos> list, BlockPos center, EntityMaid maid) {
        if (list == null || list.isEmpty()) {
            return null;
        }
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos p : list) {
            if (!MaidUtils.isWithinMaidRange(maid, p)) {
                continue;
            }
            double d = center.distSqr(p);
            if (d < bestDist) {
                bestDist = d;
                best = p;
            }
        }
        return best == null ? null : best.immutable();
    }


    /**
     * 侍者互动站位：优先顾客（坐椅子时）四向相邻格，其次四角，最后顾客所在格。
     * 每个候选必须「可站（脚下有支撑、脚与头两格无碰撞）+ 女仆寻路可达」；
     * 全部走不到时返回 null，由调用方冷却/放弃，而不是硬塞一个走不到的目标。
     */
    private static BlockPos greetStandPos(ServerLevel level, EntityMaid maid, BlockPos npcPos) {
        int[][] around = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}, {0, 0}};
        for (int[] d : around) {
            BlockPos p = npcPos.offset(d[0], 0, d[1]);
            if (!MaidUtils.isWithinMaidRange(maid, p) || !MaidUtils.isStandable(level, p)) {
                continue;
            }
            if (MaidUtils.canPathTo(level, maid, p)) {
                return p.immutable();
            }
        }
        return null;
    }
}
