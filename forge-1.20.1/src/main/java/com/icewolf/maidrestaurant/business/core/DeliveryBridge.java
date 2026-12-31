package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.FoodPlateBlockEntity;
import cn.breezeth.ordertocook.block.entity.TakeoutBoxBlockEntity;
import cn.breezeth.ordertocook.entity.CustomerEntity;
import cn.breezeth.ordertocook.item.TakeoutBagItem;
import com.github.tartaricacid.touhoulittlemaid.api.task.IMaidTask;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.config.AutomationConfig;
import com.icewolf.maidrestaurant.business.config.GameplayConfig;
import com.icewolf.maidrestaurant.business.core.CustomerCompat;
import com.icewolf.maidrestaurant.business.util.Diag;
import com.icewolf.maidrestaurant.business.util.MaidChatBubbleHelper;
import com.mastermarisa.maid_restaurant.maid.task.TaskWaiter;
import com.mojang.authlib.GameProfile;
import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.common.util.FakePlayerFactory;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;
import net.minecraftforge.items.wrapper.CombinedInvWrapper;
import net.minecraftforge.registries.ForgeRegistries;

public class DeliveryBridge {
    private static final String TAG_COUNTER_POS = "BusinessDeliverCounter";
    private static final String TAG_CUSTOMER_ID = "BusinessDeliverCustomerId";
    private static final String TAG_STAGE = "BusinessDeliverStage";
    private static final String TAG_PLATE_PICKUP_RETRY = "BusinessDeliverPlateRetry";
    private static final String TAG_IS_TAKEOUT = "BusinessDeliverIsTakeout";
    private static final String TAG_STATION_POS = "BusinessDeliverStationPos";
    private static final String TAG_CARGO = "BusinessDeliverOrderId";
    private static final String TAG_PLAYER_POS = "BusinessDeliverPlayerPos";
    private static final String TAG_STAND = "BusinessDeliverStand";
    private static final int STAGE_GO_TO_COUNTER = 0;
    private static final int STAGE_GO_TO_CUSTOMER = 1;
    private static final int STAGE_GO_TO_STATION = 2;
    private static final int STAGE_GO_TO_PLAYER_POS = 3;
    private static final float MOVEMENT_SPEED = 0.4f;
    private static final double CLOSE_ENOUGH_DIST = 2.0;
    /**
     * 操作台 / 速递站这类固定方块「到周围就算到」的半径：到点先停导航再交互。
     * 它们是 1 格高的实心块，如果寻路目标指到方块中心（top 距中心仅 0.5），
     * 女仆会踩到方块顶上；提前在周围停下就不会爬上去。
     */
    private static final double REACH_DIST = 2.5;
    /** 走向操作台 / 速递站时的寻路到达半径：2 格处停，不用挤到方块中心。 */
    private static final int WORK_WALK_STOP = 2;
    // 玩家外卖袋放下距离：比交接点更宽松（站到送餐点方块顶面上会先吃掉 1 格垂直距离）
    private static final double PLAYER_DELIVERY_PLACE_DIST = 3.0;
    private static final int MAX_PLATE_PICKUP_RETRY = 3;

    public static void tickDelivery(ServerLevel level, BusinessManager manager) {
        if (!AutomationConfig.waiterDeliver) {
            return;
        }
        try {
            tickMaidDelivery(level, manager);
        } catch (Throwable t) {
            Diag.warnEvery("tick.delivery", 1200L, "Delivery tick error", t);
        }
    }

    private static void tickMaidDelivery(ServerLevel level, BusinessManager manager) {
        // 使用TaskManager的中心化检索缓存，避免重复获取所有女仆
        List<EntityMaid> allMaids = TaskManager.getInstance().getCachedMaids(level);

        // 清理已不在配送任务里的残留端盘状态（任务被外部重置/清理时兜底）
        for (EntityMaid maid : allMaids) {
            if (MaidCarryState.isCarrying(maid) && !maid.getPersistentData().contains(TAG_COUNTER_POS)) {
                MaidCarryState.clear(maid);
            }
        }

        // 1. 处理正在送餐的女仆
        for (EntityMaid maid : allMaids) {
            if (!isWaiterMaid(maid)) continue;
            CompoundTag data = maid.getPersistentData();
            if (!data.contains(TAG_COUNTER_POS)) continue;
            // 确保正在送餐的女仆被标记为忙碌（防止标记丢失导致任务冲突）
            if (!MaidUtils.isOccupied(maid)) {
                MaidUtils.setOccupied(maid, true);
            }
            processDeliveringMaid(level, maid, manager);
        }

        // 2. 统一分配：收集空闲侍者，由 TaskManager 缓存统一扫待配送操作台，逐个定向分配
        //    （不再让每个女仆各自扫餐盘，避免多个侍者抢同一个餐盘）
        java.util.List<EntityMaid> idleWaiters = new java.util.ArrayList<EntityMaid>();
        for (EntityMaid maid : allMaids) {
            if (!isWaiterMaid(maid)) continue;
            CompoundTag data = maid.getPersistentData();
            if (data.contains(TAG_COUNTER_POS)) continue;
            // TaskManager智能任务分配：检查女仆是否有任务在执行，避免任务冲突
            if (TaskManager.getInstance().hasMaidTask(maid.getUUID())) continue;
            if (MaidUtils.isOccupied(maid)) {
                // 幽灵忙碌检测：被标记忙碌但没有实际任务标记，清理后视为空闲
                boolean hasTask = data.contains(TAG_COUNTER_POS) ||
                                  data.contains("BusinessPackCounter") ||
                                  data.contains("BusinessWashCounter") ||
                                  data.contains("BusinessCookCounter");
                if (!hasTask && !MaidUtils.hasTaskTracker(maid.getUUID())
                        && !MaidUtils.hasActualWorkSignal(maid, level, false)) {
                    Diag.flow("deliver.ghost:" + maid.getUUID(),
                            "送餐: 女仆 {} 被标记为忙碌但没有实际任务，立即清理忙碌标记", maid.getName().getString());
                    MaidUtils.setOccupied(maid, false);
                    if (MaidUtils.isFreeForBusiness(level, maid)) {
                        idleWaiters.add(maid);
                    }
                }
                continue;
            }
            // 本体正在驱动这位侍者（有任务相位 / 总线 claim）：不能和她抢 WALK_TARGET
            if (MaidUtils.isFreeForBusiness(level, maid)) {
                idleWaiters.add(maid);
            }
        }
        assignDeliveryTasks(level, manager, idleWaiters);
    }

    private static boolean isWaiterMaid(EntityMaid maid) {
        try {
            IMaidTask task = maid.getTask();
            if (task == null) return false;
            boolean isWaiter = task instanceof TaskWaiter;
            return isWaiter;
        } catch (Throwable t) {
            Diag.warnEvery("deliver.is_waiter", 1200L, "isWaiterMaid error for maid {}: {}", maid.getName().getString(), t.toString());
            return false;
        }
    }

    /**
     * 统一分配送餐任务：由 TaskManager 缓存统一收集待配送操作台，逐个定向分配给最近的空闲侍者。
     * 每个操作台只可能被建一个任务、钉给一个女仆，避免多个侍者抢同一个餐盘。
     */
    private static void assignDeliveryTasks(ServerLevel level, BusinessManager manager, List<EntityMaid> idleWaiters) {
        if (idleWaiters.isEmpty()) return;

        TaskManager tasks = TaskManager.getInstance();
        var bags = tasks.getCachedCountersWithTakeoutBags(level);
        var plates = tasks.getCachedCountersWithPlates(level);
        java.util.List<BlockPos> work = new java.util.ArrayList<>();
        if (bags != null) work.addAll(bags);
        if (plates != null) work.addAll(plates);
        if (work.isEmpty()) return;
        java.util.Set<BlockPos> takeout = bags == null ? java.util.Set.of() : new java.util.HashSet<>(bags);
        for (BlockPos pos : Dispatch.ordered(level, manager.getCounterToMachine(level), work, true)) {
            if (idleWaiters.isEmpty()) break;
            if (tasks.hasTaskAt(pos, TaskManager.TYPE_DELIVERY)) continue;
            boolean bag = takeout.contains(pos);
            EntityMaid maid = pickDeliveryWaiter(level, pos, manager, idleWaiters, bag);
            if (maid != null && startDeliveryTo(level, maid, pos, manager, bag)) idleWaiters.remove(maid);
        }
    }

    /**
     * 为某操作台挑选配送侍者，与打包/洗碗同口径（MaidUtils.findWaiterMaidSmart）：
     * 打单机有绑定员工时只在绑定侍者中挑，无绑定则自动分配最近空闲侍者。
     * 候选再限定为本轮空闲列表，做范围/忙碌/绑定双重过滤，避免把绑定门店的柜台派给
     * 非绑定侍者，或把同一侍者派给多个柜台。无合适侍者时返回 null，由调用方跳过该柜台。
     */
    private static EntityMaid pickDeliveryWaiter(ServerLevel level, BlockPos counterPos, BusinessManager manager, List<EntityMaid> idleWaiters, boolean isTakeout) {
        if (idleWaiters.isEmpty()) return null;
        BlockPos machinePos = manager.getCounterToMachine(level).get(counterPos);
        BlockPos endPos = resolveDeliveryEnd(level, counterPos, isTakeout);
        // 遍历本轮空闲侍者：操作台永远校验、终点解析到才校验，避免"先选一个再判"漏掉可覆盖终点的人
        return MaidUtils.pickSmartWaiterAmong(level, idleWaiters, counterPos, endPos, 24, machinePos);
    }

    /**
     * 解析操作台上方包裹的配送终点。
     * 玩家包裹→送餐点；普通外卖袋→酒狐速递站；堂食餐盘→按 OrderId 找顾客。
     * 返回 null 表示终点解析不到（业务失败），此时仅校验操作台、由执行阶段气泡处理。
     */
    private static BlockPos resolveDeliveryEnd(ServerLevel level, BlockPos counterPos, boolean isTakeout) {
        BlockEntity aboveBe = level.getBlockEntity(counterPos.above());
        if (aboveBe == null) return null;
        ItemStack aboveStack = getTakeoutBagStack(aboveBe);
        CompoundTag aboveTag = aboveStack.getTag();
        if (aboveTag == null) return null;

        // 玩家包裹：读送餐点
        if (aboveTag.getBoolean(PlayerOrderManager.PLAYER_PACKAGE)) {
            CompoundTag dp = aboveTag.getCompound(PlayerOrderManager.PLAYER_DELIVERY_POS);
            if (dp.contains("x")) {
                return new BlockPos(dp.getInt("x"), dp.getInt("y"), dp.getInt("z"));
            }
            return null;
        }
        // 普通外卖袋：找速递站
        if (isTakeout) {
            com.icewolf.maidrestaurant.business.block.entity.JiuhuStationBlockEntity station =
                    com.icewolf.maidrestaurant.business.block.entity.JiuhuStationBlockEntity.findNearbyStation(level, counterPos, 24);
            return station != null ? station.getBlockPos() : null;
        }
        // 堂食餐盘：读 OrderId 找顾客
        String orderId = aboveTag.contains("OrderId") ? aboveTag.getString("OrderId") : "";
        if (orderId.isEmpty()) return null;
        LivingEntity customer = findCustomerByOrderId(level, counterPos, orderId);
        return customer != null ? customer.blockPosition() : null;
    }

    /**
     * 把指定操作台的配送任务定向发起给 maid。
     * 校验不通过或任务认领失败时不发寻路、并回滚忙碌标记，返回 false。
     */
    private static boolean startDeliveryTo(ServerLevel level, EntityMaid maid, BlockPos counterPos, BusinessManager manager, boolean isTakeout) {
        MaidCarryState.clear(maid);
        // 直接复用操作台归属的打单机（counterToMachine 按水平24/垂直±8建立，与打包同源），
        // 不再用三维8格独立扫描，避免操作台落在8~24格时打包正常、配送却被误拦。
        // 无归属或归属机器未激活时本轮不派，下周期(20tick≈1s)归属重建后自动重试。
        BlockPos machinePos = manager.getCounterToMachine(level).get(counterPos);
        if (machinePos == null || !OrderBridge.isActivated(level, machinePos)) {
            return false;
        }
        if (!ProgressionManager.isDeliveryUnlocked(level, machinePos)) {
            return false;
        }
        if (!MaidUtils.isScheduleBoardEnabled(level, machinePos, MaidUtils.SCHED_AUTO_DELIVERY)) {
            return false;
        }

        // 判断台上方是否玩家包裹：玩家包裹直接送到玩家送餐点，不需要酒狐速递站
        boolean isPlayerPkg = false;
        BlockEntity aboveBe0 = level.getBlockEntity(counterPos.above());
        if (aboveBe0 != null) {
            ItemStack aboveBag = getTakeoutBagStack(aboveBe0);
            CompoundTag aboveTag = aboveBag.getTag();
            isPlayerPkg = aboveTag != null && aboveTag.getBoolean(PlayerOrderManager.PLAYER_PACKAGE);
        }

        // 普通外卖袋操作台附近必须有酒狐速递站；玩家包裹不需要
        if (isTakeout && !isPlayerPkg) {
            com.icewolf.maidrestaurant.business.block.entity.JiuhuStationBlockEntity station =
                com.icewolf.maidrestaurant.business.block.entity.JiuhuStationBlockEntity.findNearbyStation(level, counterPos, 24);
            if (station == null) {
                return false;
            }
        }

        CompoundTag data = maid.getPersistentData();
        clearDeliveryTags(data);
        data.putLong(TAG_COUNTER_POS, counterPos.asLong());
        data.remove(TAG_CUSTOMER_ID);
        data.putInt(TAG_STAGE, STAGE_GO_TO_COUNTER);
        MaidUtils.setOccupied(maid, true);
        MaidUtils.startTask(maid, machinePos, "delivery", manager.getTickCounter());
        try {
            MaidChatBubbleHelper.waiterStartDelivery(maid);
        } catch (Exception e) {
            Diag.warnEvery("deliver.start", 600L, "waiterStartDelivery 调用失败 maid={} error={}", maid.getName().getString(), e.toString(), e);
        }

        String taskId = TaskManager.getInstance().createTask(TaskManager.TYPE_DELIVERY, counterPos, machinePos);
        if (taskId == null) {
            data.remove(TAG_COUNTER_POS);
            data.remove(TAG_STAGE);
            MaidUtils.setOccupied(maid, false);
            return false;
        }
        if (!TaskManager.getInstance().assignSpecificTask(maid.getUUID(), taskId)) {
            TaskManager.getInstance().discardTask(taskId);
            data.remove(TAG_COUNTER_POS);
            data.remove(TAG_STAGE);
            MaidUtils.setOccupied(maid, false);
            return false;
        }
        // 立刻标 IN_PROGRESS：长距离走位 / 玩家送餐点可能超过 ASSIGNED 超时（600t），避免被 TaskManager 抢先作废
        TaskManager.getInstance().startInteraction(maid.getUUID());

        MaidUtils.setWalkTarget(maid, counterPos, (float) MOVEMENT_SPEED, WORK_WALK_STOP);
        return true;
    }

    private static void processDeliveringMaid(ServerLevel level, EntityMaid maid, BusinessManager manager) {
        CompoundTag data = maid.getPersistentData();
        int stage = data.getInt(TAG_STAGE);
        BlockPos counterPos = BlockPos.of(data.getLong(TAG_COUNTER_POS));

        // TaskManager心跳更新
        TaskManager.getInstance().heartbeat(maid.getUUID(), manager.getTickCounter());

        // 目标消失检测：操作台是否还存在
        if (!(level.getBlockEntity(counterPos) instanceof TakeoutBoxBlockEntity)) {
            Diag.flow("deliver.counter_gone", "送餐: 女仆 {} 的操作台 {} 已消失，立即结束任务", maid.getName().getString(), counterPos);
            finishDelivery(maid, false);
            return;
        }

        if (stage == STAGE_GO_TO_COUNTER) {
            double dist = maid.distanceToSqr(counterPos.getX() + 0.5, counterPos.getY(), counterPos.getZ() + 0.5);
            if (dist <= REACH_DIST * REACH_DIST) {
                // 到操作台周围先停：不让残留/续约的 WALK_TARGET 把女仆拉上台顶
                MaidUtils.stopNavigation(maid);
                MaidUtils.setLookTarget(maid, counterPos);
                // 先尝试拿取餐盘（堂食）
                ItemStack plate = pickUpPlate(level, counterPos, maid);
                if (!plate.isEmpty()) {
                    // 取到餐盘：通知客户端播放端盘/顶盘动画（交付/失败/取消时清除）
                    MaidCarryState.setCarryingPlate(maid);
                    // 拿到餐盘，重置重试计数器
                    data.remove(TAG_PLATE_PICKUP_RETRY);
                    data.putBoolean(TAG_IS_TAKEOUT, false);
                    String orderId = "";
                    CompoundTag plateTag = plate.getTag();
                    if (plateTag != null && plateTag.contains("OrderId")) {
                        orderId = plateTag.getString("OrderId");
                    }
                    data.putString(TAG_CARGO, orderId);
                    if (plateTag != null && plateTag.getBoolean(PlayerOrderManager.PLAYER_PACKAGE)) {
                        startGoToPlayerPos(data, maid, plateTag);
                        return;
                    }
                    LivingEntity customer = null;
                    if (!orderId.isEmpty()) {
                        customer = findCustomerByOrderId(level, counterPos, orderId);
                    }
                    if (customer == null) {
                        Diag.flow("deliver.no_customer", "送餐: 未找到匹配顾客 orderId={}, 结束任务", orderId);
                        MaidChatBubbleHelper.waiterCustomerNotFound(maid);
                        finishDelivery(maid, false);
                        return;
                    }
                    // 记实体 UUID：跨顾客类型（普通顾客 / 车万女仆）都稳定，
                    // 不像 getCustomerId() 那样只对 CustomerEntity 有效。
                    // 旧存档里可能还是 OTC 的 customer.id，findCustomerById 两种都认。
                    data.putString(TAG_CUSTOMER_ID, customer.getUUID().toString());
                    data.putInt(TAG_STAGE, STAGE_GO_TO_CUSTOMER);
                    // 送餐站位：可站 + 女仆寻路可达（候选点由近到远回退），挑不到就放弃本单，
                    // 不硬塞一个走不到的目标让女仆原地站到卡住自愈
                    BlockPos targetPos = findSafeDeliveryPos(level, maid, customer);
                    if (targetPos == null) {
                        Diag.flow("deliver.unreachable_customer", "送餐: 顾客 {} 周围没有可站且可达的送餐站位，放弃本单",
                                customer.getUUID());
                        finishDelivery(maid, false);
                        return;
                    }
                    data.putLong(TAG_STAND, targetPos.asLong());
                    // 走位落点是顾客旁边的空气格，但视线要盯着顾客（不然会盯旁格）
                    MaidUtils.setWalkAndLookTarget(maid, targetPos, customer.blockPosition(), (float) MOVEMENT_SPEED, 1);
                } else {
                    // 没有餐盘，尝试拿取外卖袋
                    ItemStack takeoutBag = pickUpTakeoutBag(level, counterPos, maid);
                    if (!takeoutBag.isEmpty()) {
                        // 玩家订单包裹：直接送到玩家送餐点，不进速递站
                        CompoundTag bagTag0 = takeoutBag.getTag();
                        data.putString(TAG_CARGO, bagTag0 == null ? "" : bagTag0.getString("OrderId"));
                        if (bagTag0 != null && bagTag0.getBoolean(PlayerOrderManager.PLAYER_PACKAGE)) {
                            data.putBoolean(TAG_IS_TAKEOUT, true);
                            startGoToPlayerPos(data, maid, bagTag0);
                            return;
                        }
                        // 拿到外卖袋，查找附近的酒狐速递站
                        data.putBoolean(TAG_IS_TAKEOUT, true);
                        com.icewolf.maidrestaurant.business.block.entity.JiuhuStationBlockEntity station = 
                            com.icewolf.maidrestaurant.business.block.entity.JiuhuStationBlockEntity.findNearbyStation(level, counterPos, 24);
                        if (station != null) {
                            data.putLong(TAG_STATION_POS, station.getBlockPos().asLong());
                            data.putInt(TAG_STAGE, STAGE_GO_TO_STATION);
                            BlockPos stationPos = station.getBlockPos();
                            MaidUtils.setWalkTarget(maid, stationPos, (float)MOVEMENT_SPEED, WORK_WALK_STOP);
                        } else {
                            Diag.flow("deliver.no_station", "外卖配送: 附近没有酒狐速递站，放弃外卖配送");
                            finishDelivery(maid, false);
                            return;
                        }
                    } else {
                        // 既没有餐盘也没有外卖袋，增加重试计数
                        int retry = data.getInt(TAG_PLATE_PICKUP_RETRY) + 1;
                        data.putInt(TAG_PLATE_PICKUP_RETRY, retry);
                        if (retry >= MAX_PLATE_PICKUP_RETRY) {
                            Diag.flow("deliver.plate_retry", "送餐: 女仆 {} 连续 {} 次未拿到餐盘/外卖袋，放弃任务", maid.getName().getString(), retry);
                            finishDelivery(maid, false);
                            return;
                        }
                        // 到位后拿不到：原地等下一轮重试，不再把目标设回操作台（否则会被寻路一步步拉上台顶）
                        MaidUtils.stopNavigation(maid);
                    }
                }
            } else {
                if (data.contains(TAG_PLATE_PICKUP_RETRY)) {
                    data.remove(TAG_PLATE_PICKUP_RETRY);
                }
                MaidUtils.setWalkTarget(maid, counterPos, (float)MOVEMENT_SPEED, WORK_WALK_STOP);
            }
        } else if (stage == STAGE_GO_TO_CUSTOMER) {
            String customerId = data.getString(TAG_CUSTOMER_ID);
            LivingEntity customer = findCustomerById(level, counterPos, customerId);
            if (customer == null) {
                Diag.flow("deliver.no_customer_id", "送餐: 女仆 {} 找不到顾客 customerId={}, 立即结束任务", maid.getName().getString(), customerId);
                MaidChatBubbleHelper.waiterCustomerNotFound(maid);
                finishDelivery(maid, false);
                return;
            }
            // 顾客消失检测：顾客是否还活着
            if (!customer.isAlive()) {
                Diag.flow("deliver.customer_dead", "送餐: 女仆 {} 的顾客 {} 已死亡，立即结束任务", maid.getName().getString(), customerId);
                finishDelivery(maid, false);
                return;
            }
            // 送餐站位在转阶段时已按「可站 + 可达」选好并存下，这里不每轮重算寻路；
            // 只有缺字段（旧档）或站位被方块占了才重挑，仍挑不到就结束任务（失败退避 200t 防复现）
            BlockPos targetPos = data.contains(TAG_STAND) ? BlockPos.of(data.getLong(TAG_STAND)) : null;
            BlockPos customerPos = customer.blockPosition();
            boolean stale = targetPos == null || !MaidUtils.isStandable(level, targetPos)
                    || Math.abs(targetPos.getX() - customerPos.getX()) > 2
                    || Math.abs(targetPos.getY() - customerPos.getY()) > 2
                    || Math.abs(targetPos.getZ() - customerPos.getZ()) > 2;
            if (stale) {
                targetPos = findSafeDeliveryPos(level, maid, customer);
                if (targetPos == null) {
                    Diag.flow("deliver.unreachable_customer", "送餐: 顾客 {} 周围没有可站且可达的送餐站位，放弃本单",
                            customer.getUUID());
                    finishDelivery(maid, false);
                    return;
                }
                data.putLong(TAG_STAND, targetPos.asLong());
            }
            double dist = maid.distanceToSqr(targetPos.getX() + 0.5, targetPos.getY(), targetPos.getZ() + 0.5);
            if (dist <= CLOSE_ENOUGH_DIST * CLOSE_ENOUGH_DIST * 2.25) {
                MaidUtils.setLookTarget(maid, customer.blockPosition());
                deliverToCustomer(level, maid, customer, counterPos, manager);
            } else {
                // 走位落点是顾客旁边的空气格，视线要盯着顾客
                MaidUtils.setWalkAndLookTarget(maid, targetPos, customer.blockPosition(), (float) MOVEMENT_SPEED, 1);
            }
        } else if (stage == STAGE_GO_TO_STATION) {
            // 外卖配送：前往酒狐速递站
            if (!data.contains(TAG_STATION_POS)) {
                Diag.flow("deliver.bag_no_station_pos", "外卖配送: 没有速递站位置，结束任务");
                finishDelivery(maid, false);
                return;
            }
            BlockPos stationPos = BlockPos.of(data.getLong(TAG_STATION_POS));
            // 速递站消失检测
            BlockEntity stationBe = level.getBlockEntity(stationPos);
            if (!(stationBe instanceof com.icewolf.maidrestaurant.business.block.entity.JiuhuStationBlockEntity station)) {
                Diag.flow("deliver.bag_station_gone", "外卖配送: 酒狐速递站 {} 已消失，结束任务", stationPos);
                finishDelivery(maid, false);
                return;
            }
            // 检查速递站是否还有空格
            if (!station.hasEmptySlot()) {
                Diag.flow("deliver.bag_station_full", "外卖配送: 酒狐速递站 {} 已满，结束任务", stationPos);
                MaidChatBubbleHelper.waiterStationFull(maid);
                finishDelivery(maid, false);
                return;
            }
            double dist = maid.distanceToSqr(stationPos.getX() + 0.5, stationPos.getY(), stationPos.getZ() + 0.5);
            if (dist <= REACH_DIST * REACH_DIST) {
                MaidUtils.stopNavigation(maid);
                MaidUtils.setLookTarget(maid, stationPos);
                // 到达速递站，放入外卖袋
                BlockPos machinePos = manager.getCounterToMachine(level).get(counterPos);
                boolean success = deliverToStation(level, maid, station, machinePos);
                if (success) {
                    manager.getCounterToMachine(level).remove(counterPos);
                    finishDelivery(maid, true);
                } else {
                    Diag.flow("deliver.bag_insert_fail", "外卖配送: 放入速递站失败，结束任务");
                    finishDelivery(maid, false);
                }
            } else {
                MaidUtils.setWalkTarget(maid, stationPos, (float)MOVEMENT_SPEED, WORK_WALK_STOP);
            }
        } else if (stage == STAGE_GO_TO_PLAYER_POS) {
            // 玩家订单：前往买家选定的送餐点
            if (!data.contains(TAG_PLAYER_POS)) {
                // 数据异常：找到女仆身上的玩家包裹，按送达失败半退并掉落
                CombinedInvWrapper pinv0 = maid.getAvailableInv(false);
                int s0 = findPlayerPackageSlot(pinv0, data.getString(TAG_CARGO));
                if (s0 >= 0) {
                    ItemStack pkg0 = pinv0.extractItem(s0, 1, false);
                    PlayerOrderManager.handleDeliveryFailure(level, pkg0, maid);
                }
                finishDelivery(maid, false);
                return;
            }
            CompoundTag dp = data.getCompound(TAG_PLAYER_POS);
            BlockPos target = new BlockPos(dp.getInt("x"), dp.getInt("y"), dp.getInt("z"));
            double pdist = maid.distanceToSqr(target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5);
            if (pdist <= PLAYER_DELIVERY_PLACE_DIST * PLAYER_DELIVERY_PLACE_DIST) {
                MaidUtils.setLookTarget(maid, target);
                CombinedInvWrapper pinv = maid.getAvailableInv(false);
                int slot = findPlayerPackageSlot(pinv, data.getString(TAG_CARGO));
                if (slot < 0) {
                    finishDelivery(maid, false);
                    return;
                }
                ItemStack pkg = pinv.extractItem(slot, 1, false);
                boolean ok = PlayerOrderManager.placePackageAt(level, pkg, target);
                if (ok) {
                    // 玩家订单不经过速递站，送达成功后在此补一次包装货架补皮革检查（与普通外卖放入速递站等价）
                    BlockPos machinePos = manager.getCounterToMachine(level).get(counterPos);
                    manager.getCounterToMachine(level).remove(counterPos);
                    finishDelivery(maid, true);
                    try {
                        if (machinePos != null) RestockBridge.requestCheck(level, machinePos);
                    } catch (Throwable t) {}
                } else {
                    // 上一单外卖袋没拿、送餐点被它挡住：不算送达失败。包裹还是原来那一个，
                    // 没超时也没消失，托管保持有效，掉在女仆脚边供玩家拾取后正常拆包。
                    // 只有容器满/找不到送餐点等真失败才半退并作废。
                    boolean blockedByOldPackage = PlayerOrderManager.isBlockedByUncollectedPackage(level, target);
                    PlayerOrderManager.handleDeliveryFailure(level, pkg, maid, !blockedByOldPackage);
                    finishDelivery(maid, false);
                }
            } else {
                MaidUtils.setWalkTarget(maid, target, (float)MOVEMENT_SPEED, 1);
            }
        }
    }

    private static void startGoToPlayerPos(CompoundTag data, EntityMaid maid, CompoundTag packageTag) {
        CompoundTag dp = packageTag.getCompound(PlayerOrderManager.PLAYER_DELIVERY_POS);
        data.put(TAG_PLAYER_POS, dp);
        data.putInt(TAG_STAGE, STAGE_GO_TO_PLAYER_POS);
        BlockPos target = new BlockPos(dp.getInt("x"), dp.getInt("y"), dp.getInt("z"));
        MaidUtils.setWalkTarget(maid, target, (float)MOVEMENT_SPEED, 1);
    }

    private static int findPlayerPackageSlot(CombinedInvWrapper inv, String orderId) {
        if (inv == null) return -1;
        for (int i = 0; i < inv.getSlots(); i++) {
            ItemStack s = inv.getStackInSlot(i);
            if (s.isEmpty() || (!isTakeoutBag(s) && !s.is((Item) OtcCompat.FOOD_PLATE()))) continue;
            if (OrderIdentity.cargo(orderId, s.getTag(), true)) {
                return i;
            }
        }
        return -1;
    }

    private static void deliverToCustomer(ServerLevel level, EntityMaid maid, LivingEntity customer, BlockPos counterPos, BusinessManager manager) {
        // TaskManager：标记开始交互
        TaskManager.getInstance().startInteraction(maid.getUUID());

        CombinedInvWrapper inv = maid.getAvailableInv(false);
        if (inv == null) {
            finishDelivery(maid, false);
            return;
        }
        String expected = maid.getPersistentData().getString(TAG_CARGO);
        int plateSlot = -1;
        ItemStack plateStack = ItemStack.EMPTY;
        for (int i = 0; i < inv.getSlots(); ++i) {
            ItemStack s = inv.getStackInSlot(i);
            if (s.isEmpty() || !s.is((Item) OtcCompat.FOOD_PLATE())) continue;
            if (!OrderIdentity.cargo(expected, s.getTag(), false)) continue;
            plateSlot = i;
            plateStack = s.copy();
            break;
        }
        if (plateStack.isEmpty()) {
            Diag.flow("deliver.no_plate_in_bag", "送餐: 女仆背包中没有餐盘");
            finishDelivery(maid, false);
            return;
        }

        // 检查订单匹配
        String plateOrderId = expected;
        CompoundTag plateTag = plateStack.getTag();
        if (!OrderIdentity.liveDineIn(plateTag, level.getGameTime(), System.currentTimeMillis())) {
            finishDelivery(maid, false);
            return;
        }
        if (!CustomerCompat.hasOrderTag(customer, plateOrderId)) {
            LivingEntity correctCustomer = findCustomerByOrderId(level, counterPos, plateOrderId);
            if (correctCustomer != null) {
                customer = correctCustomer;
            } else {
                Diag.flow("deliver.plate_no_customer", "送餐: 没有匹配顾客 orderId={}", plateOrderId);
                finishDelivery(maid, false);
                return;
            }
        }

        // 使用女仆主人身份交付
        Player deliverPlayer = getMaidOwner(level, maid);
        if (deliverPlayer == null) {
            deliverPlayer = FakePlayerFactory.get((ServerLevel) level, (GameProfile) new GameProfile(UUID.randomUUID(), "MaidWaiter"));
            deliverPlayer.moveTo(maid.getX(), maid.getY(), maid.getZ(), maid.getYRot(), maid.getXRot());
        }

        // OTC writes physical payouts into the courier inventory. An OtcPlus receipt
        // or an SDM wallet deposit creates no items, so it must not be credited again.
        boolean offline = deliverPlayer instanceof FakePlayer && deliverPlayer.getUUID().equals(maid.getOwnerUUID())
                && cn.breezeth.ordertocook.util.CoinUtils.countCoins(deliverPlayer.getInventory()) == 0;
        try {
            settlePlate(level, maid, customer, counterPos, manager, inv, plateSlot, plateStack, deliverPlayer);
        } catch (RuntimeException e) {
            // Another mod can throw after paying. Do not attempt the same delivery next tick.
            Diag.warnEvery("deliver.settle_error", 600L, "送餐结算异常，未重复付款", e);
            finishDelivery(maid, false);
        } finally {
            if (offline) PlayerRefunds.collectOfflineCoins(level.getServer(), deliverPlayer);
        }
    }

    private static void settlePlate(ServerLevel level, EntityMaid maid, LivingEntity customer, BlockPos counterPos,
                                    BusinessManager manager, CombinedInvWrapper inv, int plateSlot,
                                    ItemStack plateStack, Player deliverPlayer) {
        InteractionResult result = TakeoutBagItem.trySubmitDineInFromEntityUse((ServerLevel) level, (Player) deliverPlayer, (ItemStack) plateStack.copy(), (Entity) customer);
        if (result.consumesAction()) {
            inv.extractItem(plateSlot, 1, false);
            manager.getCounterToMachine(level).remove(counterPos);
            // 好感度收益加成
            applyFavorabilityBonus(level, maid, plateStack, deliverPlayer);
            // 显示送餐完成气泡
            try {
                com.icewolf.maidrestaurant.business.util.MaidChatBubbleHelper.waiterDeliveryDone(maid);
            } catch (Exception e) {}
            finishDelivery(maid, true);
        } else {
            // Fallback: 通过反射直接调用completeDelivery，确保收益发放
            Diag.warn("deliver.api_result", "送餐: API交付失败 result={}, 尝试反射调用completeDelivery", result);
            try {
                CompoundTag nbt = plateStack.getTag();
                if (nbt != null) {
                    // 使用更灵活的方式查找completeDelivery方法（兼容Forge和Fabric的不同参数类型）
                    Method completeDelivery = findCompleteDeliveryMethod();
                    if (completeDelivery != null) {
                        completeDelivery.setAccessible(true);
                        completeDelivery.invoke(null, level, deliverPlayer, plateStack.copy(), nbt, (Entity) customer);
                        inv.extractItem(plateSlot, 1, false);
                        manager.getCounterToMachine(level).remove(counterPos);
                        // 好感度收益加成
                        applyFavorabilityBonus(level, maid, plateStack, deliverPlayer);
                        // 显示送餐完成气泡
                        try {
                            com.icewolf.maidrestaurant.business.util.MaidChatBubbleHelper.waiterDeliveryDone(maid);
                        } catch (Exception e) {}
                        finishDelivery(maid, true);
                    } else {
                        // 终极回退：手动发放收益
                        Diag.warn("deliver.no_complete_method", "送餐: 无法找到completeDelivery方法，手动发放收益");
                        manuallyGiveReward(level, deliverPlayer, plateStack.copy(), nbt);
                        inv.extractItem(plateSlot, 1, false);
                        manager.getCounterToMachine(level).remove(counterPos);
                        // 好感度收益加成
                        applyFavorabilityBonus(level, maid, plateStack, deliverPlayer);
                        finishDelivery(maid, true);
                    }
                } else {
                    Diag.warnEvery("deliver.no_nbt", 600L, "送餐: 餐盘没有NBT数据，无法交付");
                    finishDelivery(maid, false);
                }
            } catch (Throwable t) {
                // OTC may have paid before an optional hook threw. Never issue a second payout.
                Diag.warnEvery("deliver.complete_fail", 600L, "OTC delivery failed, payment status unknown", t);
                finishDelivery(maid, false);
            }
        }
    }

    private static Player getMaidOwner(ServerLevel level, EntityMaid maid) {
        try {
            // 直接调用getOwnerUUID()（EntityMaid继承自TamableAnimal，该方法是public的）
            UUID ownerUuid = maid.getOwnerUUID();
            if (ownerUuid == null) {
                Diag.flow("deliver.no_owner", "送餐: maid.getOwnerUUID()返回null");
                return null;
            }
            
            if (level.getServer() != null) {
                ServerPlayer realPlayer = level.getServer().getPlayerList().getPlayer(ownerUuid);
                if (realPlayer != null) {
                    return realPlayer;
                }
                // 真实玩家不在线，创建使用主人UUID的FakePlayer
                GameProfile profile = new GameProfile(ownerUuid, "MaidOwner");
                FakePlayer fakePlayer = FakePlayerFactory.get(level, profile);
                fakePlayer.moveTo(maid.getX(), maid.getY(), maid.getZ(), maid.getYRot(), maid.getXRot());
                return fakePlayer;
            }
        } catch (Throwable t) {
            Diag.warn("deliver.owner_fail", "送餐: 获取主人失败", t);
        }
        return null;
    }

    private static void finishDelivery(EntityMaid maid, boolean success) {
        MaidCarryState.clear(maid);
        // TaskManager：完成或失败任务
        if (success) {
            TaskManager.getInstance().completeTask(maid.getUUID());
        } else {
            TaskManager.getInstance().failTask(maid.getUUID(), "delivery failed");
        }

        if (success) clearDeliveryTags(maid.getPersistentData());
        MaidUtils.resetMaidState(maid);
    }

    private static void clearDeliveryTags(CompoundTag data) {
        data.remove(TAG_COUNTER_POS);
        data.remove(TAG_CUSTOMER_ID);
        data.remove(TAG_STAGE);
        data.remove(TAG_CARGO);
        data.remove(TAG_PLATE_PICKUP_RETRY);
        data.remove(TAG_IS_TAKEOUT);
        data.remove(TAG_STATION_POS);
        data.remove(TAG_PLAYER_POS);
        data.remove(TAG_STAND);
    }

    // This also runs when the task watchdog resets the maid before finishDelivery.
    static void cancelPending(ServerLevel level, EntityMaid maid, CompoundTag data) {
        MaidCarryState.clear(maid);
        String id = data.getString(TAG_CARGO);
        int stage = data.getInt(TAG_STAGE);
        clearDeliveryTags(data);
        if (id.isBlank()) return;
        CombinedInvWrapper inv = maid.getAvailableInv(false);
        if (inv == null) return;
        boolean player = stage == STAGE_GO_TO_PLAYER_POS;
        for (int i = 0; i < inv.getSlots(); i++) {
            ItemStack stack = inv.getStackInSlot(i);
            if (stack.isEmpty()) continue;
            boolean plate = stack.is((Item) OtcCompat.FOOD_PLATE());
            if (!plate && !isTakeoutBag(stack)) continue;
            if (!OrderIdentity.cargo(id, stack.getTag(), player)) continue;
            ItemStack pending = inv.extractItem(i, 1, false);
            if (pending.isEmpty()) return;
            // A failed NPC plate is discarded as before. Bags and player parcels remain recoverable.
            if (player || !plate) {
                net.minecraft.world.Containers.dropItemStack(level, maid.getX(), maid.getY(), maid.getZ(), pending);
            }
            return;
        }
    }

    /**
     * 灵活查找completeDelivery方法（兼容Forge和Fabric的不同参数类型）
     */
    private static Method findCompleteDeliveryMethod() {
        try {
            Method[] methods = TakeoutBagItem.class.getDeclaredMethods();
            for (Method m : methods) {
                if (m.getName().equals("completeDelivery") && m.getParameterCount() == 5) {
                    return m;
                }
            }
        } catch (Throwable t) {
            Diag.warnEvery("deliver.complete_missing", 600L, "查找completeDelivery方法失败", t);
        }
        return null;
    }

    /**
     * 手动发放收益（当反射调用 completeDelivery 失败时的终极回退）。
     * 必须真正调用 OTC 的 CoinUtils.giveCoins 发钱；若发钱 API 不可用则不发“到账”消息，避免玩家看到虚假到账提示。
     */
    private static void manuallyGiveReward(ServerLevel level, Player player, ItemStack plateStack, CompoundTag nbt) {
        try {
            int baseCoin = nbt.contains("Prestige") ? nbt.getInt("Prestige") : 0;
            boolean isUrgent = nbt.getBoolean("Urgent");
            String customer = nbt.contains("CustomerName") ? nbt.getString("CustomerName") : "";
            if (customer == null || customer.isBlank()) {
                customer = net.minecraft.network.chat.Component.translatable("keyword.ordertocook.customer").getString();
            }

            // 小费按 OTC 配置计算（反射；读取失败则不计小费，但本金 Prestige 一定发放）
            int tipCoin = computeFallbackTip(level, isUrgent);
            int finalCoin = baseCoin + tipCoin;

            boolean paid = invokeGiveCoins(player, finalCoin);
            if (paid) {
                // 记录声望（失败不影响收款）
                invokeAddPrestige(player, finalCoin);
                // 与 OTC 正常结算一致的到账提示
                player.displayClientMessage(PlayerOrderManager.orderEarnedMessage(finalCoin, customer, tipCoin), false);
            } else {
                Diag.warnEvery("deliver.pay_fallback_fail", 600L, "送餐: 兜底发薪失败，未能向 {} 发放 {} 金币（已避免虚假到账提示）", player.getName().getString(), finalCoin);
            }

            // 消耗餐盘（与 OTC completeDelivery 末尾的 stack.shrink(1) 对齐）
            plateStack.shrink(1);
        } catch (Throwable t) {
            Diag.warnEvery("deliver.manual_pay_fail", 600L, "手动发放收益失败", t);
        }
    }

    // ===== OTC 收益 API 反射缓存（跨版本解耦，避免直接引用字段在运行期类型不一致） =====
    private static Method coinGiveMethod;
    private static boolean coinGiveResolved;
    private static Method prestigeAddMethod;
    private static boolean prestigeResolved;

    private static boolean invokeGiveCoins(Player player, int amount) {
        if (amount <= 0) return true;
        if (!coinGiveResolved) {
            coinGiveResolved = true;
            try {
                Class<?> coinUtils = Class.forName("cn.breezeth.ordertocook.util.CoinUtils");
                coinGiveMethod = coinUtils.getMethod("giveCoins", Player.class, int.class);
            } catch (Throwable t) {
                Diag.warn("deliver.no_coin_api", "送餐: 未找到 OTC CoinUtils.giveCoins，兜底收益将无法发放", t);
            }
        }
        if (coinGiveMethod == null) return false;
        try {
            coinGiveMethod.invoke(null, player, amount);
            return true;
        } catch (Throwable t) {
            Diag.warnEvery("deliver.coin_call_fail", 600L, "送餐: 调用 CoinUtils.giveCoins 失败", t);
            return false;
        }
    }

    private static void invokeAddPrestige(Player player, int amount) {
        if (amount <= 0) return;
        if (!prestigeResolved) {
            prestigeResolved = true;
            try {
                Class<?> prestigeManager = Class.forName("cn.breezeth.ordertocook.core.PrestigeManager");
                prestigeAddMethod = prestigeManager.getMethod("addPlayerPrestige", Player.class, int.class);
            } catch (Throwable ignored) {}
        }
        if (prestigeAddMethod == null) return;
        try {
            prestigeAddMethod.invoke(null, player, amount);
        } catch (Throwable ignored) {}
    }

    /** 反射读取 OTC 配置计算小费，复刻 TakeoutBagItem.completeDelivery 的普通/急单/下雨逻辑；任何失败返回 0。 */
    private static int computeFallbackTip(ServerLevel level, boolean isUrgent) {
        try {
            Class<?> cfgManager = Class.forName("cn.breezeth.ordertocook.config.ConfigManager");
            Object cfg = cfgManager.getMethod("get").invoke(null);
            if (cfg == null) return 0;
            Class<?> cfgClass = cfg.getClass();
            double chance = isUrgent ? reflectDouble(cfg, cfgClass, "tipUrgentChance") : reflectDouble(cfg, cfgClass, "tipNormalChance");
            int min = level.isRaining() ? reflectInt(cfg, cfgClass, "rainTipMin") : reflectInt(cfg, cfgClass, "tipMin");
            int max = level.isRaining() ? reflectInt(cfg, cfgClass, "rainTipMax") : reflectInt(cfg, cfgClass, "tipMax");
            if (level.random.nextDouble() < chance) {
                int span = Math.max(1, max - min + 1);
                return min + level.random.nextInt(span);
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private static double reflectDouble(Object cfg, Class<?> cfgClass, String name) throws Exception {
        java.lang.reflect.Field f = findField(cfgClass, name);
        return f != null ? f.getDouble(cfg) : 0.0;
    }

    private static int reflectInt(Object cfg, Class<?> cfgClass, String name) throws Exception {
        java.lang.reflect.Field f = findField(cfgClass, name);
        return f != null ? f.getInt(cfg) : 0;
    }

    private static java.lang.reflect.Field findField(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {}
        }
        return null;
    }

    /**
     * 好感度收益加成：根据女仆好感度等级给玩家额外金币
     * 公共方法，供 DeliveryBridge 统一配送系统调用
     */
    public static void applyFavorabilityBonus(ServerLevel level, EntityMaid maid, ItemStack plateStack, Player deliverPlayer) {
        try {
            double bonusPerLevel = GameplayConfig.favorabilityBonus;
            // 确定给哪个玩家发额外金币：优先女仆主人，其次deliverPlayer（如果是真实玩家）
            Player bonusPlayer = deliverPlayer != null && deliverPlayer.getUUID().equals(maid.getOwnerUUID())
                    ? deliverPlayer : getMaidOwner(level, maid);
            if (bonusPlayer == null && deliverPlayer instanceof ServerPlayer) {
                bonusPlayer = deliverPlayer;
            }
            if (bonusPerLevel > 0 && bonusPlayer != null) {
                // 获取女仆好感度等级（0-3）
                int favorability = maid.getFavorability();
                int favorLevel = favorability < 64 ? 0 : (favorability < 192 ? 1 : (favorability < 384 ? 2 : 3));
                if (favorLevel > 0) {
                    // 从餐盘NBT中获取订单基础报酬
                    CompoundTag plateTag = plateStack.getTag();
                    int baseCoin = plateTag != null ? plateTag.getInt("Prestige") : 0;
                    if (baseCoin > 0) {
                        // 按好感度等级概率触发小费
                        // 1级: 15%, 2级: 20%, 3级及以上: 30%
                        double triggerChance;
                        if (favorLevel >= 3) {
                            triggerChance = 0.30;
                        } else if (favorLevel == 2) {
                            triggerChance = 0.20;
                        } else {
                            triggerChance = 0.15;
                        }
                        double roll = level.getRandom().nextDouble();
                        if (roll >= MaidTraining.tip(level, maid, plateTag, triggerChance)) {
                            return;
                        }
                        // 向上取整，确保至少给1金币
                        int bonusCoin = (int)Math.ceil(baseCoin * favorLevel * bonusPerLevel);
                        // 最高小费不超过基础收益的300%
                        int maxBonus = baseCoin * 3;
                        if (bonusCoin > maxBonus) {
                            bonusCoin = maxBonus;
                        }
                        if (bonusCoin > 0) {
                            // 给玩家额外金币
                            Class<?> coinUtils = Class.forName("cn.breezeth.ordertocook.util.CoinUtils");
                            java.lang.reflect.Method giveCoins = coinUtils.getMethod("giveCoins", net.minecraft.world.entity.player.Player.class, int.class);
                            giveCoins.invoke(null, bonusPlayer, bonusCoin);
                            // 发送可爱的提示句子
                            // 小费播报也走语言键，英文环境不再冒出中文
                            net.minecraft.network.chat.Component message = net.minecraft.network.chat.Component.translatable(
                                    "message.business.delivery.cute_tip." + level.getRandom().nextInt(5), bonusCoin)
                                    .withStyle(net.minecraft.ChatFormatting.LIGHT_PURPLE);
                            bonusPlayer.displayClientMessage(message, false);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Diag.warn("deliver.favor_fail", "好感度加成: failed", t);
        }
    }


    private static ItemStack pickUpPlate(ServerLevel level, BlockPos counterPos, EntityMaid maid) {
        CombinedInvWrapper inv = maid.getAvailableInv(false);
        if (inv == null) return ItemStack.EMPTY;
        // 只从操作台正上方取待配送餐盘，与 OTC 装盘位置(above())一致
        BlockPos abovePos = counterPos.above();
        BlockEntity be = level.getBlockEntity(abovePos);
        if (be instanceof FoodPlateBlockEntity plateBe) {
            ItemStack plateStack = plateBe.getPlateStack().copy();
            if (!plateStack.isEmpty()) {
                ItemStack remainder = ItemHandlerHelper.insertItemStacked((IItemHandler) inv, (ItemStack) plateStack, true);
                if (!remainder.isEmpty()) {
                    Diag.flow("deliver.bag_full_plate", "送餐: 女仆背包已满, 无法拿起餐盘");
                    return ItemStack.EMPTY;
                }
                plateBe.setPlateStack(ItemStack.EMPTY);
                level.removeBlock(abovePos, false);
                ItemHandlerHelper.insertItemStacked((IItemHandler) inv, (ItemStack) plateStack, false);
                return plateStack;
            }
        }
        return ItemStack.EMPTY;
    }

    private static LivingEntity findCustomerByOrderId(ServerLevel level, BlockPos counterPos, String orderId) {
        return CustomerCompat.findCustomerByOrderId(level, counterPos, orderId, 32.0);
    }

    private static LivingEntity findCustomerById(ServerLevel level, BlockPos counterPos, String customerId) {
        return CustomerCompat.findCustomerById(level, counterPos, customerId, 32.0);
    }

    /**
     * 顾客落座时餐盘放在旁边空格，站着则落在脚下。
     *
     * <p>判「坐着」以实体为准，不看方块 ID：座椅可被别的模组赋能（如 OtcPlus 的座位铭牌把
     * 楼梯/沙发/高脚凳登记成 OTC 座位），方块 ID 既不含 {@code chair} 也不是 {@code ordertocook:chair}，
     * 但顾客一样会骑上 SeatEntity。所以优先看坐骑，方块 ID 只作兜底。
     */
    /**
     * 送餐站位：顾客落座时优先取旁边一圈（不做椅子方块），没落座先试顾客所在格；
     * 候选由近到远回退（1 格圈 → 2 格圈），每个候选必须「可站 + 女仆寻路可达」。
     * 找不到时返回 null，由调用方放弃本单（失败退避避免反复接同一单）。
     */
    private static BlockPos findSafeDeliveryPos(ServerLevel level, EntityMaid maid, LivingEntity customer) {
        if (customer == null) {
            return null;
        }
        BlockPos customerPos = customer.blockPosition();
        boolean seated = CustomerCompat.isChairCustomer(customer) || isChairBlock(level, customerPos);
        java.util.List<BlockPos> candidates = new java.util.ArrayList<>();
        if (!seated) {
            candidates.add(customerPos);
        }
        for (int r = 1; r <= 2; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    BlockPos checkPos = customerPos.offset(dx, 0, dz);
                    if (isChairBlock(level, checkPos)) continue;
                    candidates.add(checkPos);
                }
            }
        }
        for (BlockPos p : candidates) {
            if (!MaidUtils.isWithinMaidRange(maid, p)) continue;
            if (!MaidUtils.isStandable(level, p)) continue;
            if (MaidUtils.canPathTo(level, maid, p)) return p.immutable();
        }
        return null;
    }

    private static boolean isChairBlock(ServerLevel level, BlockPos pos) {
        try {
            BlockState state = level.getBlockState(pos);
            String blockName = ForgeRegistries.BLOCKS.getKey(state.getBlock())
                    .toString().toLowerCase(java.util.Locale.ROOT);
            // 只作兜底：OTC 椅子 + 常见第三方椅凳/沙发命名（赋能后这些方块也可能在当椅子）
            return blockName.equals("ordertocook:chair") || blockName.contains("chair")
                    || blockName.contains("stool") || blockName.contains("sofa")
                    || blockName.contains("couch") || blockName.contains("bench")
                    || blockName.contains("seat");
        } catch (Exception e) {
            return false;
        }
    }

    // ========== 外卖配送（酒狐速递站） ==========


    /**
     * 从外卖袋BlockEntity中获取物品栈（参考FoodPlateBlockEntity.getPlateStack）
     */
    static ItemStack getTakeoutBagStack(BlockEntity be) {
        if (be == null) return ItemStack.EMPTY;
        if (be instanceof FoodPlateBlockEntity plate) return plate.getPlateStack();
        try {
            // 尝试通过方法名获取
            for (java.lang.reflect.Method m : be.getClass().getMethods()) {
                if (m.getName().equals("getBagStack") || m.getName().equals("getTakeoutStack") || 
                    m.getName().equals("getItemStack") || m.getName().equals("getPlateStack")) {
                    Object result = m.invoke(be);
                    if (result instanceof ItemStack) {
                        return (ItemStack) result;
                    }
                }
            }
            // 如果实现了Container接口，检查第一个格子
            if (be instanceof net.minecraft.world.Container container) {
                for (int i = 0; i < Math.min(container.getContainerSize(), 5); i++) {
                    ItemStack stack = container.getItem(i);
                    if (!stack.isEmpty() && isTakeoutBag(stack)) {
                        return stack;
                    }
                }
            }
        } catch (Exception e) {
            // 静默失败
        }
        return ItemStack.EMPTY;
    }

    /**
     * 检查物品是否是外卖袋
     */
    static boolean isTakeoutBag(ItemStack stack) {
        if (stack.isEmpty()) return false;
        try {
            return stack.getItem() instanceof TakeoutBagItem;
        } catch (Throwable t) {
            String itemName = ForgeRegistries.ITEMS.getKey(stack.getItem()).toString();
            return itemName.contains("takeout") || itemName.contains("bag");
        }
    }

    /**
     * 从操作台拿取外卖袋
     */
    private static ItemStack pickUpTakeoutBag(ServerLevel level, BlockPos counterPos, EntityMaid maid) {
        CombinedInvWrapper inv = maid.getAvailableInv(false);
        if (inv == null) return ItemStack.EMPTY;
        // 只从操作台正上方取外卖袋，与 OTC 打包位置(above())口径一致 / OTC 打包位置(above())一致。
        // 不再扫描周围 5x3x5、也不扫地面掉落物，避免跑到邻近操作台或空地拿错袋（参考 pickUpPlate 单格逻辑）。
        BlockPos abovePos = counterPos.above();
        BlockEntity be = level.getBlockEntity(abovePos);
        if (be == null) return ItemStack.EMPTY;
        ItemStack bagStack = getTakeoutBagStack(be);
        if (bagStack.isEmpty() || !isTakeoutBag(bagStack)) return ItemStack.EMPTY;
        ItemStack copy = bagStack.copy();
        ItemStack remainder = ItemHandlerHelper.insertItemStacked((IItemHandler) inv, copy, true);
        if (!remainder.isEmpty()) {
            Diag.flow("deliver.bag_full", "外卖配送: 女仆背包已满, 无法拿起外卖袋");
            return ItemStack.EMPTY;
        }
        // 清空外卖袋BlockEntity并移除（参考餐盘的处理方式）
        clearTakeoutBag(be, abovePos, level);
        ItemHandlerHelper.insertItemStacked((IItemHandler) inv, copy, false);
        return copy;
    }
    
    /**
     * 清空外卖袋BlockEntity（参考plateBe.setPlateStack + removeBlock）
     */
    private static void clearTakeoutBag(BlockEntity be, BlockPos pos, ServerLevel level) {
        try {
            // 尝试通过方法名设置为空
            for (java.lang.reflect.Method m : be.getClass().getMethods()) {
                if (m.getName().equals("setBagStack") || m.getName().equals("setTakeoutStack") || 
                    m.getName().equals("setItemStack") || m.getName().equals("setPlateStack")) {
                    m.invoke(be, ItemStack.EMPTY);
                    break;
                }
            }
            // 移除方块（参考餐盘的处理方式）
            level.removeBlock(pos, false);
        } catch (Exception e) {
            // 静默失败
        }
    }

    /**
     * 把外卖袋放入酒狐速递站
     */
    private static boolean deliverToStation(ServerLevel level, EntityMaid maid, com.icewolf.maidrestaurant.business.block.entity.JiuhuStationBlockEntity station, BlockPos machinePos) {
        try {
            CombinedInvWrapper inv = maid.getAvailableInv(false);
            if (inv == null) return false;
            // 查找女仆背包中的外卖袋
            int bagSlot = -1;
            String id = maid.getPersistentData().getString(TAG_CARGO);
            for (int i = 0; i < inv.getSlots(); i++) {
                ItemStack s = inv.getStackInSlot(i);
                if (!s.isEmpty() && isTakeoutBag(s) && OrderIdentity.cargo(id, s.getTag(), false)) {
                    bagSlot = i;
                    break;
                }
            }
            if (bagSlot < 0) {
                Diag.flow("deliver.no_bag_in_inv", "外卖配送: 女仆背包中没有外卖袋");
                return false;
            }
            // 放入速递站（传入女仆主人的UUID用于收益）
            java.util.UUID ownerUuid = maid.getOwnerUUID();
            if (ownerUuid == null) return false;
            ItemStack moving = inv.extractItem(bagSlot, 1, false);
            if (moving.isEmpty()) return false;
            if (station.addDeliveryBag(moving, machinePos, ownerUuid)) {
                // 手臂摇摆动画：女仆把外卖袋放入速递站
                try {
                    maid.swing(net.minecraft.world.InteractionHand.OFF_HAND);
                } catch (Throwable t) {}
                return true;
            } else {
                ItemStack back = ItemHandlerHelper.insertItemStacked(inv, moving, false);
                if (!back.isEmpty()) net.minecraft.world.Containers.dropItemStack(level, maid.getX(), maid.getY(), maid.getZ(), back);
                Diag.flow("deliver.bag_station_full2", "外卖配送: 酒狐速递站已满，无法放入外卖袋");
                return false;
            }
        } catch (Exception e) {
            Diag.warnEvery("deliver.bag_insert_fail", 600L, "外卖配送: 放入速递站失败", e);
            return false;
        }
    }
}
