package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.OrderMachineBlockEntity;
import cn.breezeth.ordertocook.core.ModConstants;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.block.OrderClipBlock;
import com.icewolf.maidrestaurant.business.block.entity.OrderClipBlockEntity;
import com.icewolf.maidrestaurant.business.config.AutomationConfig;
import com.icewolf.maidrestaurant.business.config.GameplayConfig;
import com.icewolf.maidrestaurant.business.util.Diag;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;

/**
 * 厨师“取单入台”桥（重铸自动接单沉浸感的阶段④）。
 *
 * <p>取代旧 {@link OrderBridge} 把订单从打单机<b>瞬移</b>进操作台的做法，改为由厨师女仆真实寻路完成：</p>
 * <ul>
 *   <li><b>打单机订单（MACHINE）</b>：厨师先寻路到打单机，从槽内抽出 1 张订单放进自己随身背包，
 *       再寻路到空闲操作台，把订单放入操作台订单槽（槽 0）；<b>操作台全满时改夹进该机器的空挂单夹</b>
 *       （订单不能继续躺在机器里——OTC 每批刷新会 clear 未处理订单，等台空出来时单子可能已被覆盖），
 *       之后由夹单转台分支在有台时搬上台。两段寻路；订单抽出后若任务失败 / 超时，
 *       订单在女仆当前位置掉落，<b>不退回打单机</b>（玩家取出的订单也无法塞回打单机）。</li>
 *   <li><b>挂单夹订单（CLIP，侍者接待到店顾客夹上的单）</b>：厨师只寻路到空闲操作台，到达交互时
 *       直接把挂单夹上的订单传送到操作台槽 0（夹→台，不经过背包、不落地）；放台失败则回滚到原夹。</li>
 * </ul>
 *
 * <p><b>两类订单都不再卡成品：</b>打单机（已付款 / 外送）单与挂单夹（到店）单，只要该机器还有
 * 空闲操作台就搬台、占台等菜，由烹饪主链现做——与侍者接待到店顾客完全同一口径。
 * 「操作台 + 冰箱里是否已有成品」（{@link OrderBridge#hasReadyFood}）<b>只用于排序</b>：
 * 成品已齐、能立即出餐的单排前，其余按订单剩余时间（ExpiryTick）升序，PRESTIGE 模式再按声望降序。
 * 之所以不再拿它当闸门：Lv3 只有到店单能开火（预烹饪 4 级才解锁），付款单若卡成品就永远等不到补货，
 * 会被下一批刷新直接覆盖（OTC 打单机每批刷新会 clear 未处理订单）。
 * “打单机槽 / 挂单夹 / 空闲台”这些轻量状态每 10tick 随调度检测；成品统计要遍历操作台 + 冰箱，
 * 对每台激活打单机做 200tick（10s）候选缓存，在打单机刷新订单、侍者夹单、厨师取单成功时立即失效。</p>
 *
 * <p>每台激活打单机每轮最多派一个取单任务；订单按 orderId（打单机）或挂单夹坐标（夹）锁定，
 * 防止多女仆 / 多轮重复处理。堂食打单机订单在厨师从机器抽出那一刻生成顾客（对齐 OTC
 * OrderSlot#onTake），派单前还要求机器附近有空 OTC 椅子；挂单夹上的 walk-in 订单顾客在接待阶段
 * 已存在（OTC 自己判过空椅），不再生成。全部服务端权威、按激活打单机隔离、局部扫描。</p>
 */
public class OrderFetchBridge {

    // 女仆 PersistentData 键
    static final String F_MACHINE = "BusinessFetchMachine";
    static final String F_COUNTER = "BusinessFetchCounter";
    private static final String F_SOURCE = "BusinessFetchSource";
    private static final String F_STAGE = "BusinessFetchStage";
    private static final String F_SLOT = "BusinessFetchSlot";
    static final String F_CLIP = "BusinessFetchClip";
    private static final String F_ORDER_ID = "BusinessFetchOrderId";
    private static final String F_DELIVERY = "BusinessFetchDelivery";
    private static final String F_START = "BusinessFetchStart";
    private static final String F_WAIT_SINCE = "BusinessFetchWaitSince";
    private static final String F_LOCK = "BusinessFetchLock";
    /** 打单机单的落点是挂单夹（台满时先夹住，等台空出来再由夹单转台）。 */
    static final String F_TO_CLIP = "BusinessFetchToClip";

    private static final byte SRC_MACHINE = 0;
    private static final byte SRC_CLIP = 1;

    private static final int STAGE_TO_SOURCE = 0;
    private static final int STAGE_TO_COUNTER = 1;
    /** 已从打单机取到订单，落点是挂单夹。 */
    private static final int STAGE_TO_CLIP = 2;

    private static final float MOVEMENT_SPEED = 0.4f;
    private static final double CLOSE_ENOUGH_DIST = 2.5;

    // 成品就绪重检测冷却（10s）
    private static final long READY_CACHE_INTERVAL = 200L;
    // 到达操作台后等待空台 / 成品的上限（10s）
    private static final long WAIT_TIMEOUT_TICKS = 200L;
    // 整个取单任务总时长保底（30s）
    private static final long TOTAL_TIMEOUT_TICKS = 600L;

    /** 候选订单（打单机槽 或 挂单夹）。 */
    private static final class Candidate {
        final boolean fromClip;
        final long clipPos;
        final String orderId;
        final boolean delivery;
        final int prestige;
        final CompoundTag nbt;
        /** 成品是否已齐：两类订单都只是排序权重（ready 排前，先出餐），不参与是否接单的判定。 */
        final boolean ready;
        /** 订单到期 tick（ExpiryTick），缺失记 Long.MAX_VALUE，用于未齐夹单按剩余时间升序。 */
        final long expiry;

        Candidate(boolean fromClip, long clipPos, String orderId,
                  boolean delivery, int prestige, CompoundTag nbt, boolean ready, long expiry) {
            this.fromClip = fromClip;
            this.clipPos = clipPos;
            this.orderId = orderId;
            this.delivery = delivery;
            this.prestige = prestige;
            this.nbt = nbt;
            this.ready = ready;
            this.expiry = expiry;
        }

        String lockKey(String dim) {
            return dim + "|" + (fromClip ? "C:" + clipPos : "M:" + orderId);
        }
    }

    // key = dim@machineLong
    private static final Map<String, List<Candidate>> readyCache = new HashMap<>();
    private static final Map<String, Long> readyCacheTick = new HashMap<>();
    // 全局进行中的订单锁定（lockKey -> 加锁时游戏 tick），防多女仆 / 多轮重复。
    // 锁带 TTL：持锁女仆若死亡 / 被遣散 / 被外部重置而没走到 finish，锁会在 LOCK_TTL_TICKS 后自动过期，避免挂单夹订单永久卡死。
    private static final Map<String, Long> lockedAt = new ConcurrentHashMap<>();
    // 锁过期阈值，略大于取单任务总时长保底 TOTAL_TIMEOUT_TICKS(600)，正常流程内绝不过期
    private static final long LOCK_TTL_TICKS = 700L;

    /** 服务器启动时清空成品候选缓存与订单锁定（见 {@link RuntimeState}）。 */
    public static void clearRuntimeState() {
        readyCache.clear();
        readyCacheTick.clear();
        lockedAt.clear();
        EmptyChairCompat.clearRuntimeState();
    }

    /** 打单机订单刷新 / 挂单夹变化 / 取单成功时调用，令该机器的成品候选缓存立即失效。 */
    public static void invalidate(ServerLevel level, BlockPos machine) {
        if (level == null || machine == null || level.isClientSide) {
            return;
        }
        String key = level.dimension().location().toString() + "@" + machine.asLong();
        readyCache.remove(key);
        readyCacheTick.remove(key);
    }

    public static void tickFetch(ServerLevel level, BusinessManager manager) {
        try {
            List<EntityMaid> allMaids = TaskManager.getInstance().getCachedMaids(level);

            // 1. 推进在途取单的厨师
            for (EntityMaid maid : allMaids) {
                if (!MaidUtils.isCookMaid(maid)) {
                    continue;
                }
                CompoundTag data = maid.getPersistentData();
                if (!data.contains(F_MACHINE)) {
                    continue;
                }
                if (!MaidUtils.isOccupied(maid)) {
                    MaidUtils.setOccupied(maid, true);
                }
                processFetchingMaid(level, maid, manager);
            }

            // 2. 为空闲厨师派单（每台激活打单机每轮最多一单）
            for (BlockPos machine : ActivationCache.getActivatedMachines(level)) {
                try {
                    dispatchForMachine(level, machine, allMaids, manager);
                } catch (Throwable t) {
                    Diag.warnEvery("tick.fetch.machine", 1200L, "取单入台: 机器 {} 派单异常", machine, t);
                }
            }
        } catch (Throwable t) {
            Diag.warnEvery("tick.fetch", 1200L, "取单入台 tick 出错", t);
        }
    }

    private static void dispatchForMachine(ServerLevel level, BlockPos machine,
                                           List<EntityMaid> allMaids, BusinessManager manager) {
        if (!MaidUtils.isScheduleBoardEnabled(level, machine, MaidUtils.SCHED_AUTO_ACCEPT)) {
            return;
        }
        if (!ProgressionManager.isAutoOrderUnlocked(level, machine)) {
            return;
        }
        String dim = level.dimension().location().toString();

        // 该机器在途取单任务数（每台机器同时只跑一个取单任务）
        int inFlight = 0;
        for (EntityMaid maid : allMaids) {
            CompoundTag d = maid.getPersistentData();
            if (d.contains(F_MACHINE) && d.getLong(F_MACHINE) == machine.asLong()) {
                inFlight++;
            }
        }
        if (inFlight > 0) {
            return;
        }

        List<Candidate> candidates = getOrComputeReady(level, machine);
        int mode = Dispatch.mode(level, machine);
        if (mode != 0 && candidates.size() > 1) {
            candidates = new ArrayList<>(candidates);
            Dispatch.rank(candidates, order -> Dispatch.score(level, mode, order.nbt, order.ready ? 1 : 0));
        }
        if (candidates.isEmpty()) {
            return;
        }
        List<BlockPos> counters = OrderBridge.scanCountersAround(level, machine);

        OrderSlots slots = OrderSlots.snapshot(level, null);
        for (Candidate cand : candidates) {
            String lockKey = cand.lockKey(dim);
            Long lockedTick = lockedAt.get(lockKey);
            if (lockedTick != null) {
                long lockAge = level.getGameTime() - lockedTick;
                if (lockAge <= LOCK_TTL_TICKS) {
                    continue; // 仍在正常处理窗口内，等持锁女仆完成
                }
                // 僵尸锁：持锁女仆已消失 / 被外部重置且未走 finish，过期释放，允许重新派单
                lockedAt.remove(lockKey);
                Diag.flow("fetch.zombie_lock:" + lockKey,
                        "取单入台: 订单锁 {}tick 未释放，判定僵尸锁并重新派单: {}", lockAge, lockKey);
            }
            // 打单机单抽单那刻会给订单刷顾客（对齐 OTC OrderSlot#onTake），没有空椅就没有交付对象；
            // 挂单夹的 walk-in 顾客在接待时已由 OTC 判过空椅，夹→台只是搬单，不受此限制。
            if (!cand.fromClip && !EmptyChairCompat.hasEmptyChair(level, machine)) {
                continue;
            }
            BlockPos counter = OrderBridge.findNearestFreeCounter(level, machine, counters, slots);
            // 台满时若有空挂单夹，打单机单先夹进夹里暂存：订单不能继续躺在机器里，
            // OTC 每批刷新会 clear 掉未处理的订单，等台空出来时单子可能已经被覆盖了。
            // 夹单（fromClip）本身就是从夹里出来的，只接受直接入台。
            BlockPos clipTarget = null;
            if (counter == null) {
                if (cand.fromClip) {
                    return;
                }
                clipTarget = slots.nearestClip(level, machine, machine);
                if (clipTarget == null) {
                    return; // 台、夹都满，这台机器本轮结束
                }
            }
            BlockPos dest = counter != null ? counter : clipTarget;
            // 打单机单要先去打单机抽单进背包，需要背包空槽；夹单是夹→台直接传送，不经过背包
            // 半径同源：夹单只需覆盖落点；打单机单需同时覆盖打单机(取单)与落点(放单)
            BlockPos[] reachTargets = cand.fromClip
                    ? new BlockPos[]{dest}
                    : new BlockPos[]{machine, dest};
            EntityMaid cook = findFreeCook(level, machine, allMaids, !cand.fromClip, reachTargets);
            if (cook == null) {
                return; // 没有可用厨师，等下一轮
            }

            // 锁定 + 派单
            lockedAt.put(lockKey, level.getGameTime());
            BlockPos sourcePos = cand.fromClip ? dest : machine;
            CompoundTag data = cook.getPersistentData();
            data.putLong(F_MACHINE, machine.asLong());
            data.putLong(F_COUNTER, counter != null ? counter.asLong() : 0L);
            data.putLong(F_CLIP, cand.fromClip ? cand.clipPos
                    : (clipTarget != null ? clipTarget.asLong() : 0L));
            data.putBoolean(F_TO_CLIP, clipTarget != null);
            data.putByte(F_SOURCE, cand.fromClip ? SRC_CLIP : SRC_MACHINE);
            data.putInt(F_STAGE, cand.fromClip ? STAGE_TO_COUNTER : STAGE_TO_SOURCE);
            data.putString(F_ORDER_ID, cand.orderId == null ? "" : cand.orderId);
            data.putBoolean(F_DELIVERY, cand.delivery);
            data.putLong(F_START, level.getGameTime());
            data.remove(F_WAIT_SINCE);
            data.putString(F_LOCK, lockKey);

            MaidUtils.setOccupied(cook, true);
            MaidUtils.startTask(cook, machine, "fetch_order", manager.getTickCounter());
            String taskId = TaskManager.getInstance()
                    .createTask(TaskManager.TYPE_FETCH_ORDER, sourcePos, machine);
            if (taskId == null) {
                lockedAt.remove(lockKey);
                // 失败退避/无任务：完整回滚取单状态，不启动行走，避免失败紧循环
                data.remove(F_MACHINE);
                data.remove(F_COUNTER);
                data.remove(F_SOURCE);
                data.remove(F_STAGE);
                data.remove(F_SLOT);
                data.remove(F_CLIP);
                data.remove(F_ORDER_ID);
                data.remove(F_DELIVERY);
                data.remove(F_START);
                data.remove(F_TO_CLIP);
                data.remove(F_LOCK);
                MaidUtils.setOccupied(cook, false);
                return;
            }
            TaskManager.getInstance().assignTask(cook.getUUID(), TaskManager.TYPE_FETCH_ORDER, level);
            // 立刻标 IN_PROGRESS：否则取单走路 + 等台可能超过 ASSIGNED 超时（600t）被 TaskManager 抢先作废
            TaskManager.getInstance().startInteraction(cook.getUUID());
            MaidUtils.moveToSide(cook, sourcePos, MOVEMENT_SPEED);

            return; // 每机器每轮一单
        }
    }

    /** 计算（或读缓存）某台机器可送台的候选订单：两类订单都只看「有没有空台」；按成品齐→到期时间→声望排序。 */
    private static List<Candidate> getOrComputeReady(ServerLevel level, BlockPos machine) {
        String key = level.dimension().location().toString() + "@" + machine.asLong();
        long now = level.getGameTime();
        // 读缓存之前先即时轮询订单号：TaskManager 那条 10tick 轮询与本桥调度相位可能错开，
        // 若 OTC 刚刷新出一批新单而这里仍旧命中旧缓存，旧候选里的 orderId 会在
        // takeOrderFromMachine 的 fallbackSlot 兜底里被误抽成「新一批」的订单，等于绕过
        // acceptDelay。检测到新 id 时 onOrderMachineRefreshed 会顺带 invalidate 本缓存。
        try {
            OrderBridge.pollOrderRefresh(level, machine);
        } catch (Throwable ignored) {
            // 轮询异常时沿用旧缓存，下一轮再试
        }
        Long last = readyCacheTick.get(key);
        List<Candidate> cached = readyCache.get(key);
        if (cached != null && last != null && now - last < READY_CACHE_INTERVAL) {
            return cached;
        }

        List<Candidate> list = new ArrayList<>();
        Item orderItem = OtcCompat.ORDER();
        // 成品快照：同一轮里所有候选共用一次统计（每个候选各查一次会重复扫 33³ 个方块实体）
        Map<String, Integer> available = null;

        // 一、打单机内订单（需过刷新延迟）
        if (OrderBridge.isPastAcceptDelay(level, machine) && orderItem != null
                && level.getBlockEntity(machine) instanceof OrderMachineBlockEntity mbe) {
            IItemHandler machineInv = OrderBridge.getItemHandler(mbe);
            if (machineInv != null) {
                for (int slot = 0; slot < machineInv.getSlots(); slot++) {
                    ItemStack stack = machineInv.getStackInSlot(slot);
                    if (stack.isEmpty() || !stack.is(orderItem)) {
                        continue;
                    }
                    CompoundTag nbt = stack.getTag();
                    if (nbt == null || !nbt.contains("FoodList")) {
                        continue;
                    }
                    boolean delivery = nbt.getBoolean("Delivery");
                    if (delivery && !AutomationConfig.acceptDelivery) {
                        continue;
                    }
                    // 打单机（已付款 / 外送）单不再要求成品齐：有空操作台就搬台、占台等菜，
                    // 与侍者接待到店顾客同一口径。成品齐只决定排序（能立即出餐的排前面）。
                    if (available == null) {
                        available = OrderBridge.availableFoodCounts(level, machine);
                    }
                    boolean ready = OrderBridge.hasReadyFood(available, nbt);
                    String orderId = nbt.getString("OrderId");
                    if (orderId.isBlank()) continue;
                    long machineExpiry = nbt.contains("ExpiryTick") ? nbt.getLong("ExpiryTick") : Long.MAX_VALUE;
                    list.add(new Candidate(false, 0L, orderId, delivery,
                            nbt.getInt("Prestige"), nbt.copy(), ready, machineExpiry));
                }
            }
        }

        // 二、归属该机器、夹了订单的挂单夹
        for (BlockPos clipPos : TaskManager.getInstance().getCachedClipsWithOrder(level, machine)) {
            if (!(level.getBlockEntity(clipPos) instanceof OrderClipBlockEntity clipBe) || clipBe.isEmpty()) {
                continue;
            }
            ItemStack stack = clipBe.content();
            if (stack.isEmpty() || !OrderClipBlock.isOrderItem(stack)) {
                continue;
            }
            CompoundTag nbt = stack.getTag();
            if (nbt == null || !nbt.contains("FoodList")) {
                continue;
            }
            boolean delivery = nbt.getBoolean("Delivery");
            // 玩家通过菜单下单、由点单铃侍者夹上挂单夹的订单必须能转台：
            // 它天生带 Delivery=true，但已经付过款，不能因为全局「接收外卖」关闭就永远卡在夹里。
            if (delivery && !AutomationConfig.acceptDelivery
                    && !nbt.getBoolean(PlayerOrderManager.PLAYER_ORDER)) {
                continue;
            }
            // 挂单夹（到店）单同样不卡成品：有空台即转台、占台等菜；成品齐的单在排序中优先立即出餐
            if (available == null) {
                available = OrderBridge.availableFoodCounts(level, machine);
            }
            boolean clipReady = OrderBridge.hasReadyFood(available, nbt);
            String orderId = nbt.getString("OrderId");
            long clipExpiry = nbt.contains("ExpiryTick") ? nbt.getLong("ExpiryTick") : Long.MAX_VALUE;
            list.add(new Candidate(true, clipPos.asLong(), orderId, delivery,
                    nbt.getInt("Prestige"), nbt.copy(), clipReady, clipExpiry));
        }

        // 排序：① 成品已齐、能立即出餐的单优先；② 同为就绪/未就绪，按到期 tick 升序（越快超时越先转台）；
        // ③ PRESTIGE 模式下再按声望降序。
        list.sort((a, b) -> {
            if (a.ready != b.ready) {
                return a.ready ? -1 : 1;
            }
            int byExpiry = Long.compare(a.expiry, b.expiry);
            if (byExpiry != 0) {
                return byExpiry;
            }
            if (GameplayConfig.priorityMode == GameplayConfig.PriorityMode.PRESTIGE) {
                return Integer.compare(b.prestige, a.prestige);
            }
            return 0;
        });

        // 空表不缓存：机器刚刷新订单 / 夹刚被夹上单时，缓存一个空表只会让下一轮白白多等一个冷却周期。
        if (list.isEmpty()) {
            readyCache.remove(key);
            readyCacheTick.remove(key);
            return list;
        }
        readyCache.put(key, list);
        readyCacheTick.put(key, now);
        return list;
    }

    private static void processFetchingMaid(ServerLevel level, EntityMaid maid, BusinessManager manager) {
        CompoundTag data = maid.getPersistentData();
        TaskManager.getInstance().heartbeat(maid.getUUID(), manager.getTickCounter());

        long now = level.getGameTime();
        if (data.contains(F_START) && now - data.getLong(F_START) > TOTAL_TIMEOUT_TICKS) {
            Diag.flow("fetch.timeout", "取单入台: 厨师 {} 总时长超限，放弃", maid.getName().getString());
            giveUp(level, maid, data, "总时长超限");
            return;
        }

        BlockPos machine = BlockPos.of(data.getLong(F_MACHINE));
        BlockPos counter = BlockPos.of(data.getLong(F_COUNTER));
        boolean fromClip = data.getByte(F_SOURCE) == SRC_CLIP;
        int stage = data.getInt(F_STAGE);
        String orderId = data.getString(F_ORDER_ID);

        // 阶段 0（仅打单机单）：走到打单机，抽出订单进背包
        if (!fromClip && stage == STAGE_TO_SOURCE) {
            if (!(level.getBlockEntity(machine) instanceof OrderMachineBlockEntity)) {
                giveUp(level, maid, data, "打单机消失");
                return;
            }
            double d = maid.distanceToSqr(machine.getX() + 0.5, machine.getY(), machine.getZ() + 0.5);
            if (d > CLOSE_ENOUGH_DIST * CLOSE_ENOUGH_DIST) {
                MaidUtils.moveToSide(maid, machine, MOVEMENT_SPEED);
                return;
            }
            MaidUtils.setLookTarget(maid, machine);
            // The player may have filled the destination during the walk. Never pull a
            // ticket (and spawn its customer) without somewhere to put it.
            OrderSlots slots = OrderSlots.snapshot(level, data);
            boolean reserved = data.getBoolean(F_TO_CLIP)
                    ? slots.freeClip(level, BlockPos.of(data.getLong(F_CLIP)))
                    : slots.available(counter) && OrderBridge.isCounterFree(level, counter, manager);
            if (!reserved) {
                giveUp(level, maid, data, "预留位置已失效，暂不取单");
                return;
            }
            if (!takeOrderFromMachine(level, maid, machine, orderId)) {
                giveUp(level, maid, data, "打单机内订单已不存在");
                return;
            }
            // 取到单后按派单时定下的落点分流：空台 → 入台；台已满 → 先夹进挂单夹
            boolean toClip = data.getBoolean(F_TO_CLIP);
            data.putInt(F_STAGE, toClip ? STAGE_TO_CLIP : STAGE_TO_COUNTER);
            data.remove(F_WAIT_SINCE);
            MaidUtils.moveToSide(maid, toClip ? BlockPos.of(data.getLong(F_CLIP)) : counter, MOVEMENT_SPEED);
            return;
        }

        // 阶段 1b（仅打单机单、台满时）：走到挂单夹，把订单夹进去
        if (!fromClip && stage == STAGE_TO_CLIP) {
            placeIntoClip(level, maid, data);
            return;
        }

        // 阶段 1：走到操作台，把订单放入槽 0
        // 台失效 / 槽 0 被占：优先换一台空台
        OrderSlots slots = OrderSlots.snapshot(level, data);
        if (!slots.available(counter) || !OrderBridge.isCounterFree(level, counter, manager)) {
            BlockPos alt = OrderBridge.findNearestFreeCounter(
                    level, machine, OrderBridge.scanCountersAround(level, machine), slots, maid);
            if (alt != null) {
                counter = alt.immutable();
                data.putLong(F_COUNTER, counter.asLong());
                data.remove(F_WAIT_SINCE);
                MaidUtils.moveToSide(maid, counter, MOVEMENT_SPEED);
                return;
            }
            if (!fromClip) {
                // 只挑落在女仆工作半径内的空夹：范围外的目标车万女仆不会走，等于原地站到超时
                BlockPos clip = slots.nearestClip(level, machine, machine, maid);
                if (clip != null) {
                    data.putBoolean(F_TO_CLIP, true);
                    data.putLong(F_CLIP, clip.asLong());
                    data.putInt(F_STAGE, STAGE_TO_CLIP);
                    data.remove(F_WAIT_SINCE);
                    MaidUtils.moveToSide(maid, clip, MOVEMENT_SPEED);
                    return;
                }
            }
            if (waitOrGiveUp(level, maid, data, "空闲操作台")) {
                return;
            }
            return;
        }

        double cd = maid.distanceToSqr(counter.getX() + 0.5, counter.getY(), counter.getZ() + 0.5);
        if (cd > CLOSE_ENOUGH_DIST * CLOSE_ENOUGH_DIST) {
            MaidUtils.moveToSide(maid, counter, MOVEMENT_SPEED);
            return;
        }
        MaidUtils.setLookTarget(maid, counter);

        // 取得订单引用与实时 NBT（此步不移除源物品）
        ItemStack order;
        CompoundTag nbt;
        BlockPos clipPos = fromClip ? BlockPos.of(data.getLong(F_CLIP)) : null;
        if (fromClip) {
            if (!(level.getBlockEntity(clipPos) instanceof OrderClipBlockEntity clipCheck) || clipCheck.isEmpty()) {
                giveUp(level, maid, data, "挂单夹订单已不存在");
                return;
            }
            order = clipCheck.content();
            if (order.isEmpty() || !orderId.equals(order.getTag() == null ? "" : order.getTag().getString("OrderId"))) {
                giveUp(level, maid, data, "挂单夹订单不匹配");
                return;
            }
            nbt = order.getTag();
        } else {
            IItemHandler inv = MaidUtils.getInventory(maid);
            ItemStack found = findOrderInInventory(inv, orderId);
            if (found.isEmpty()) {
                // 订单已不在背包（玩家取走接手），正常结束
                finish(level, maid, true);
                return;
            }
            nbt = found.getTag();
        }
        if (nbt == null) {
            giveUp(level, maid, data, "订单NBT缺失");
            return;
        }

        // 放台前不再复核成品：接单口径就是「有空台就接」，占台等菜由烹饪主链现做。
        // （成品统计现在只用于候选排序，见 getOrComputeReady。）

        // 原子转移：先从源取出，再写入台槽 0，失败回滚
        ItemStack moving;
        boolean moved = false;
        if (fromClip) {
            if (!(level.getBlockEntity(clipPos) instanceof OrderClipBlockEntity clipBe)) {
                giveUp(level, maid, data, "挂单夹消失");
                return;
            }
            moving = clipBe.takeOne();
            if (moving.isEmpty()) {
                giveUp(level, maid, data, "挂单夹取单失败");
                return;
            }
            if (OrderBridge.putOrderIntoSlot0(level, counter, moving)) {
                moved = true;
            } else if (!clipBe.storeOne(moving)) {
                // 放台失败且回滚原夹也失败，掉在夹的位置防止吞单
                net.minecraft.world.Containers.dropItemStack(level, maid.getX(), maid.getY(), maid.getZ(), moving);
            }
        } else {
            IItemHandler inv = MaidUtils.getInventory(maid);
            moving = extractOrderFromInventory(inv, orderId);
            if (moving.isEmpty()) {
                finish(level, maid, true); // 玩家取走接手
                return;
            }
            if (OrderBridge.putOrderIntoSlot0(level, counter, moving)) {
                moved = true;
            } else {
                // 回滚到女仆背包，放不下则掉在女仆脚边
                ItemStack rem = ItemHandlerHelper.insertItemStacked(inv, moving, false);
                if (!rem.isEmpty()) {
                    net.minecraft.world.Containers.dropItemStack(level, maid.getX(), maid.getY(), maid.getZ(), rem);
                }
            }
        }

        if (!moved) {
            // 槽 0 刚被占：下一拍会重新找空台
            maid.getNavigation().stop();
            if (!data.contains(F_WAIT_SINCE)) {
                data.putLong(F_WAIT_SINCE, now);
            } else if (now - data.getLong(F_WAIT_SINCE) > WAIT_TIMEOUT_TICKS) {
                giveUp(level, maid, data, "操作台槽位");
                return;
            }
            return;
        }

        // 成功入台
        BlockEntity counterBe = level.getBlockEntity(counter);
        if (counterBe != null) {
            counterBe.setChanged();
            level.updateNeighbourForOutputSignal(counter, counterBe.getBlockState().getBlock());
        }
        maid.swing(InteractionHand.OFF_HAND);
        // 顾客已在 takeOrderFromMachine（从打单机抽出订单）时生成，与 OTC 玩家接单同一时刻；
        // 这里不再重复生成：台满先夹进挂单夹、之后夹→台的单也已经有顾客了。
        invalidate(level, machine);
        finish(level, maid, true);
    }

    /** 阶段0：从打单机抽出订单放进女仆背包。 */
    private static boolean takeOrderFromMachine(ServerLevel level, EntityMaid maid,
                                                BlockPos machine, String orderId) {
        if (!(level.getBlockEntity(machine) instanceof OrderMachineBlockEntity mbe)) {
            return false;
        }
        // 走到打单机后再次核对接单延迟：女仆寻路的这几秒里机器可能已经刷新出下一批订单，
        // 此时旧 orderId 已经失效，绝不能抽走新一批的单（OTC 每批 clear 后按槽重填）。
        if (!OrderBridge.isPastAcceptDelay(level, machine)) {
            return false;
        }
        IItemHandler machineInv = OrderBridge.getItemHandler(mbe);
        if (machineInv == null) {
            return false;
        }
        IItemHandler maidInv = MaidUtils.getInventory(maid);
        if (maidInv == null) return false;
        // The machine may have refreshed, or the maid may have picked up another item en route.
        int ticket = findTicketSlot(machineInv, orderId);
        if (ticket < 0) return false;
        ItemStack offered = machineInv.extractItem(ticket, 1, true);
        if (offered.isEmpty() || !ItemHandlerHelper.insertItemStacked(maidInv, offered, true).isEmpty()) {
            return false;
        }
        ItemStack extracted = machineInv.extractItem(ticket, 1, false);
        if (extracted.isEmpty()) {
            return false;
        }
        // 与玩家在打单机 GUI 中接单完全一致：补全订单 NBT，再清空本批其余未选订单并把打单机动画复位为 IDLE。
        // 女仆直接走物品栏抽取不会触发 GUI 的 onTake；若不调用，同一批刷新的订单会被女仆连续接走，
        // 也可能出现女仆和玩家各接一张的超模情况。
        enrichAcceptedOrderNbt(level, machine, mbe, extracted);
        // 对齐 OTC OrderMachineScreenHandler.OrderSlot#onTake：玩家从打单机取走订单的那一刻
        // 就刷顾客（非外卖单）。女仆取单也必须在这一刻生成——台满时订单会先夹进挂单夹，
        // 而夹→台分支为免 walk-in 单重复生成顾客不会再刷，等到入台才刷就会漏掉这批单。
        OrderBridge.spawnCustomerForOrder(level, machine, extracted.getTag());
        mbe.onOrderAccepted();
        invalidate(level, machine);
        ItemStack rem = ItemHandlerHelper.insertItemStacked(maidInv, extracted, false);
        if (!rem.isEmpty()) {
            net.minecraft.world.Containers.dropItemStack(level, maid.getX(), maid.getY(), maid.getZ(), rem);
        }
        return true;
    }

    /**
     * 复刻 OrderMachineScreenHandler.OrderSlot#onTake 对“被接走的那张订单”补写的 NBT：
     * 机器 ID（排行榜归属，缺失则分配）、机器坐标 / 维度、外卖配送距离、订单类型。
     */
    private static void enrichAcceptedOrderNbt(ServerLevel level, BlockPos machine,
                                               OrderMachineBlockEntity mbe, ItemStack order) {
        CompoundTag nbt = order.getTag();
        if (nbt == null) {
            nbt = new CompoundTag();
            order.setTag(nbt);
        }
        nbt.putInt(ModConstants.NBT_MACHINE_ID, mbe.ensureMachineId(level));
        nbt.putLong(ModConstants.NBT_MACHINE_POS, machine.asLong());
        nbt.putString(ModConstants.NBT_MACHINE_DIM, level.dimension().location().toString());
        if (nbt.getBoolean(ModConstants.NBT_DELIVERY)
                && nbt.contains(ModConstants.NBT_DELIVERY_POS)
                && !nbt.contains(ModConstants.NBT_DELIVERY_DIST)) {
            CompoundTag dp = nbt.getCompound(ModConstants.NBT_DELIVERY_POS);
            nbt.putInt(ModConstants.NBT_DELIVERY_DIST, DeliveryDistance.machine(level, machine,
                    dp.getInt(ModConstants.NBT_X), dp.getInt(ModConstants.NBT_Z)));
        }
        if (!nbt.contains(ModConstants.NBT_ORDER_TYPE) || nbt.getInt(ModConstants.NBT_ORDER_TYPE) != 1) {
            nbt.putInt(ModConstants.NBT_ORDER_TYPE, 0);
        }
    }

    private static int findTicketSlot(IItemHandler inv, String orderId) {
        if (inv == null || orderId == null || orderId.isBlank()) return -1;
        Item ticket = OtcCompat.ORDER();
        if (ticket == null) return -1;
        for (int i = 0; i < inv.getSlots(); i++) {
            ItemStack stack = inv.getStackInSlot(i);
            if (!stack.isEmpty() && stack.is(ticket)
                    && OrderIdentity.matches(orderId, stack.getTag())) return i;
        }
        return -1;
    }

    private static ItemStack findOrderInInventory(IItemHandler inv, String orderId) {
        int slot = findTicketSlot(inv, orderId);
        return slot < 0 ? ItemStack.EMPTY : inv.getStackInSlot(slot);
    }

    static ItemStack extractOrderFromInventory(IItemHandler inv, String orderId) {
        int slot = findTicketSlot(inv, orderId);
        return slot < 0 ? ItemStack.EMPTY : inv.extractItem(slot, 1, false);
    }

    /** 找一台机器可用的空闲厨师（绑定时仅绑定者、员工上限、MACHINE 单需背包有空槽），取离机器最近者。 */
    private static EntityMaid findFreeCook(ServerLevel level, BlockPos machine,
                                          List<EntityMaid> allMaids, boolean needFreeSlot,
                                          BlockPos... reachTargets) {
        EntityMaid best = null;
        double bestDist = Double.MAX_VALUE;
        for (EntityMaid maid : allMaids) {
            if (!MaidUtils.isCookMaid(maid)) {
                continue;
            }
            // 店名闸门：执照店名与打单机店名不一致的厨师，不参与本机取单
            if (!RestaurantOwner.canServe(level, maid, machine)) {
                continue;
            }
            CompoundTag d = maid.getPersistentData();
            if (d.contains(F_MACHINE)) {
                continue;
            }
            if (TaskManager.getInstance().hasMaidTask(maid.getUUID())) {
                continue;
            }
            // 烹饪由本体驱动：不写本模组的 occupied/taskTracker，也不登记 TaskManager 任务。
            // 只看这些标记会把正在炒锅/烤箱/蒸笼前干活的女仆当成空闲，派单写入的 WALK_TARGET
            // 还会顶掉本体烹饪导航（MaidExecuteCookStepTask 靠 TARGET_POS 续约）。
            // 现场核对本体在制信号（TARGET_POS / EXECUTE_COOK_STEP / 导航等）：真在干活就跳过；
            // 只有「标记忙碌但没有任何真实信号」的幽灵才清标记复用。includeTaskFlags=true
            // 已覆盖 taskTracker，此处不必再单独判断。
            if (MaidUtils.hasActualWorkSignal(maid, level, true)) {
                continue;
            }
            if (MaidUtils.isOccupied(maid)) {
                MaidUtils.setOccupied(maid, false);
            }
            if (needFreeSlot && !hasFreeSlot(maid)) {
                continue;
            }
            // 半径同源：取单源点与操作台都必须在该厨师工作半径内，避免取了单送不到台
            if (reachTargets != null && !MaidUtils.isWithinMaidRange(maid, reachTargets)) {
                continue;
            }
            double dist = maid.distanceToSqr(machine.getX() + 0.5, machine.getY(), machine.getZ() + 0.5);
            if (dist < bestDist) {
                bestDist = dist;
                best = maid;
            }
        }
        return best;
    }

    private static boolean hasFreeSlot(EntityMaid maid) {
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

    /**
     * 阶段 1b：订单已在背包，走到挂单夹把它夹进去（台满时的暂存落点）。
     *
     * <p>夹被拆 / 已被别单占用时改找该机器另一口空夹；都找不到就在原地等待
     * （{@link #WAIT_TIMEOUT_TICKS}）后放弃，优先转挂空夹，最后才掉在女仆脚下。</p>
     */
    private static void placeIntoClip(ServerLevel level, EntityMaid maid, CompoundTag data) {
        BlockPos machine = BlockPos.of(data.getLong(F_MACHINE));
        BlockPos clipPos = BlockPos.of(data.getLong(F_CLIP));
        OrderSlots slots = OrderSlots.snapshot(level, data);
        if (!slots.available(clipPos) || !(level.getBlockEntity(clipPos) instanceof OrderClipBlockEntity clipBe) || !clipBe.isEmpty()) {
            BlockPos alt = slots.nearestClip(level, machine, machine, maid);
            if (alt != null) {
                data.putLong(F_CLIP, alt.asLong());
                data.remove(F_WAIT_SINCE);
                MaidUtils.moveToSide(maid, alt, MOVEMENT_SPEED);
                return;
            }
            waitOrGiveUp(level, maid, data, "空挂单夹");
            return;
        }
        double d = maid.distanceToSqr(clipPos.getX() + 0.5, clipPos.getY(), clipPos.getZ() + 0.5);
        if (d > CLOSE_ENOUGH_DIST * CLOSE_ENOUGH_DIST) {
            MaidUtils.moveToSide(maid, clipPos, MOVEMENT_SPEED);
            return;
        }
        MaidUtils.setLookTarget(maid, clipPos);
        IItemHandler inv = MaidUtils.getInventory(maid);
        String orderId = data.getString(F_ORDER_ID);
        ItemStack moving = extractOrderFromInventory(inv, orderId);
        if (moving.isEmpty()) {
            finish(level, maid, true); // 玩家从背包取走接手
            return;
        }
        if (clipBe.storeOne(moving)) {
            level.playSound(null, clipPos, SoundEvents.ITEM_FRAME_ADD_ITEM, SoundSource.BLOCKS, 0.8f, 1.0f);
            Diag.flow("fetch.to_clip:" + orderId,
                    "取单入台: 操作台已满，订单 {} 先夹进挂单夹 {}", orderId, clipPos);
        } else {
            net.minecraft.world.Containers.dropItemStack(level, maid.getX(), maid.getY(), maid.getZ(), moving);
        }
        maid.swing(InteractionHand.OFF_HAND);
        finish(level, maid, true);
    }

    /** 原地等待并重试；返回 true 表示已超时结束。 */
    private static boolean waitOrGiveUp(ServerLevel level, EntityMaid maid, CompoundTag data, String what) {
        long now = level.getGameTime();
        if (!data.contains(F_WAIT_SINCE)) {
            data.putLong(F_WAIT_SINCE, now);
            maid.getNavigation().stop();
            return false;
        }
        if (now - data.getLong(F_WAIT_SINCE) > WAIT_TIMEOUT_TICKS) {
            giveUp(level, maid, data, "等待" + what + "超时");
            return true;
        }
        maid.getNavigation().stop();
        return false;
    }

    /** Preserve the accepted ticket in an unreserved clip, or drop it by the cook. */
    static void cancelPending(ServerLevel level, EntityMaid maid, CompoundTag data) {
        if (data.contains(F_LOCK)) lockedAt.remove(data.getString(F_LOCK));
        String id = data.getString(F_ORDER_ID);
        if (id.isEmpty() || data.getByte(F_SOURCE) != SRC_MACHINE || data.getInt(F_STAGE) < STAGE_TO_COUNTER) return;
        ItemStack pending = extractOrderFromInventory(MaidUtils.getInventory(maid), id);
        if (!pending.isEmpty()) {
            BlockPos machine = BlockPos.of(data.getLong(F_MACHINE));
            OrderSlots slots = OrderSlots.snapshot(level, data);
            BlockPos clip = data.getBoolean(F_TO_CLIP) && data.contains(F_CLIP) ? BlockPos.of(data.getLong(F_CLIP)) : null;
            if (!slots.freeClip(level, clip)) clip = slots.nearestClip(level, machine, machine);
            if (clip != null && level.getBlockEntity(clip) instanceof OrderClipBlockEntity target && target.storeOne(pending)) {
                invalidate(level, machine);
                return;
            }
            net.minecraft.world.Containers.dropItemStack(level, maid.getX(), maid.getY(), maid.getZ(), pending);
        }
    }

    private static void giveUp(ServerLevel level, EntityMaid maid, CompoundTag data, String reason) {
        cancelPending(level, maid, data);
        Diag.flow("fetch.abandon", "取单入台: 厨师 {} 放弃取单任务（{}）", maid.getName().getString(), reason);
        finish(level, maid, false);
    }

    private static void finish(ServerLevel level, EntityMaid maid, boolean success) {
        CompoundTag data = maid.getPersistentData();
        if (data.contains(F_LOCK)) {
            lockedAt.remove(data.getString(F_LOCK));
        }
        if (success) {
            TaskManager.getInstance().completeTask(maid.getUUID());
        } else {
            TaskManager.getInstance().failTask(maid.getUUID(), "fetch_order failed");
        }
        data.remove(F_MACHINE);
        data.remove(F_COUNTER);
        data.remove(F_SOURCE);
        data.remove(F_STAGE);
        data.remove(F_SLOT);
        data.remove(F_CLIP);
        data.remove(F_ORDER_ID);
        data.remove(F_DELIVERY);
        data.remove(F_START);
        data.remove(F_WAIT_SINCE);
        data.remove(F_TO_CLIP);
        data.remove(F_LOCK);
        MaidUtils.resetMaidState(maid);
    }}
