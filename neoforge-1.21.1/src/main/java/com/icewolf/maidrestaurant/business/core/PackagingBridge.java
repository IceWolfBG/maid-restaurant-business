package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.TakeoutBagBlockEntity;
import cn.breezeth.ordertocook.block.entity.TakeoutBoxBlockEntity;
import cn.breezeth.ordertocook.core.ModConstants;
import cn.breezeth.ordertocook.item.TakeoutBagItem;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.core.BusinessManager;
import com.icewolf.maidrestaurant.business.core.MaidUtils;
import com.icewolf.maidrestaurant.business.core.OrderBridge;
import com.icewolf.maidrestaurant.business.core.PackagingCompat;
import com.icewolf.maidrestaurant.business.core.ProgressionManager;
import com.icewolf.maidrestaurant.business.util.Diag;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.IItemHandler;

public class PackagingBridge {
    // 键 = 维度@操作台坐标：任务表是全局的，tick 时只处理本维度的键
    private static final Map<String, PackTask> packTasks = new HashMap<String, PackTask>();
    /** 打包到位半径：到操作台周围就算到，到点先停导航，不爬上台顶。 */
    private static final double PACK_REACH_DIST = 2.5;
    /** 走向操作台时的寻路到达半径：2 格处停，不挤到方块中心。 */
    private static final int PACK_WALK_STOP = 2;

    private static String taskKey(ServerLevel level, BlockPos pos) {
        return level.dimension().location() + "@" + pos.asLong();
    }

    /** 服务器启动时清空装盘流程任务（见 {@link RuntimeState}）。 */
    public static void clearRuntimeState() {
        packTasks.clear();
        lastCounterMapUpdate.clear();
    }

    // counterToMachine映射缓存更新间隔（tick）
    private static final long COUNTER_MAP_UPDATE_INTERVAL = 100L; // 5秒更新一次
    private static final Map<ServerLevel,Long> lastCounterMapUpdate = new java.util.WeakHashMap<>();

    public static void tickPackaging(ServerLevel level, BusinessManager manager, java.util.List<Runnable> afterDelivery) {
        PackagingBridge.tickPackTasks(level, manager);

        // 定期更新counterToMachine映射（以激活的打单机为中心，24格范围）
        long currentTick = TaskManager.getInstance().getCurrentTick();
        if (currentTick - lastCounterMapUpdate.getOrDefault(level, -COUNTER_MAP_UPDATE_INTERVAL) >= COUNTER_MAP_UPDATE_INTERVAL) {
            lastCounterMapUpdate.put(level, currentTick);
            updateCounterToMachineMap(level, manager);
        }

        var owners = manager.getCounterToMachine(level);
        java.util.List<BlockPos> candidates = new java.util.ArrayList<>();
        for (BlockPos pos : owners.keySet()) {
            if (!level.hasChunkAt(pos) || packTasks.containsKey(taskKey(level, pos))) continue;
            if (level.getBlockEntity(pos) instanceof TakeoutBoxBlockEntity box
                    && !box.getItems().isEmpty() && !box.getItems().get(OtcStorages.ORDER_SLOT).isEmpty()) candidates.add(pos);
        }
        for (BlockPos counterPos : Dispatch.ordered(level, owners, candidates, false)) {
            BlockPos machinePos = owners.get(counterPos);
            if (machinePos == null) continue;
            boolean deliveryUnlocked = ProgressionManager.isDeliveryUnlocked(level, machinePos);
            boolean activated = OrderBridge.isActivated(level, machinePos);
            if (!deliveryUnlocked || !activated) continue;
            if (Dispatch.mode(level, machinePos) >= ServicePriority.MOOD) {
                afterDelivery.add(() -> startSafely(level, counterPos, manager));
            } else {
                startSafely(level, counterPos, manager);
            }
        }
    }

    /**
     * 以激活的打单机为中心，24格范围扫描操作台，更新counterToMachine映射
     * 替代原来的全局扫描，提升性能
     */
    private static void updateCounterToMachineMap(ServerLevel level, BusinessManager manager) {
        try {
            Set<BlockPos> validCounters = new HashSet<>();
            // 获取所有激活的打单机
            Set<BlockPos> activatedMachines = ActivationCache.getActivatedMachines(level);
            for (BlockPos machinePos : activatedMachines) {
                if (machinePos == null) continue;
                // 以打单机为中心，扫描24格范围内的操作台
                int range = 24;
                for (BlockPos checkPos : BlockPos.betweenClosed(
                        machinePos.offset(-range, -4, -range),
                        machinePos.offset(range, 4, range))) {
                    BlockEntity be = level.getBlockEntity(checkPos);
                    if (!(be instanceof TakeoutBoxBlockEntity)) continue;
                    BlockPos counterPos = checkPos.immutable();
                    validCounters.add(counterPos);
                    // 更新映射（操作台 -> 打单机）
                    manager.getCounterToMachine(level).put(counterPos, machinePos);
                }
            }
            // 清理不在范围内的操作台
            Iterator<BlockPos> it = manager.getCounterToMachine(level).keySet().iterator();
            while (it.hasNext()) {
                BlockPos counterPos = it.next();
                if (!validCounters.contains(counterPos)) {
                    it.remove();
                }
            }
        } catch (Throwable t) {
            Diag.warnEvery("pack.counter_map", 1200L, "更新counterToMachine映射失败", t);
        }
    }

    private static void tickPackTasks(ServerLevel level, BusinessManager manager) {
        String prefix = level.dimension().location() + "@";
        Iterator<Map.Entry<String, PackTask>> it = packTasks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, PackTask> entry = it.next();
            if (!entry.getKey().startsWith(prefix)) continue;
            PackTask task = entry.getValue();
            BlockPos counterPos = task.counterPos;
            EntityMaid maid = (EntityMaid)task.maidRef.get();
            if (maid == null || !(level.getBlockEntity(counterPos) instanceof TakeoutBoxBlockEntity)) {
                // TaskManager：任务失败
                if (maid != null) {
                    TaskManager.getInstance().failTask(maid.getUUID(), "packaging target missing");
                }
                task.cleanup();
                it.remove();
                continue;
            }
            // TaskManager心跳更新
            TaskManager.getInstance().heartbeat(maid.getUUID(), manager.getTickCounter());
            long now = level.getGameTime();
            switch (task.state) {
                case 0: {
                    // 仅当女仆真正走到操作台附近才开始打包；不再有"3s 后强制打包"兜底，
                    // 避免女仆还没走到就被强制打包。若长时间走不到，由 TaskManager
                    // 打包任务超时（默认600tick=30s）判定失败、重新分配，不会卡死。
                    boolean near = MaidUtils.isNear(maid, counterPos, PACK_REACH_DIST);
                    if (near) {
                        // 到周围即停：残留的 WALK_TARGET 会把女仆一路拉到操作台顶上
                        MaidUtils.stopNavigation(maid);
                        // 近距直达也要盯住操作台（走到这里才设 look 的话，一开始就在附近的女仆会盯旧目标）
                        SpaceUtil.setLookTarget(maid, counterPos);
                        task.state = 1;
                        break;
                    }
                    if (now - task.lastChange > 20L) {
                        task.lastChange = now;
                    }
                    // 寻路在离操作台 2 格处就停，不再挤到方块中心/顶面
                    SpaceUtil.setWalkTarget(maid, counterPos, 0.4f, PACK_WALK_STOP);
                    break;
                }
                case 1: {
                    // TaskManager：标记开始交互
                    TaskManager.getInstance().startInteraction(maid.getUUID());
                    boolean packSuccess = PackagingBridge.executePack(level, counterPos, manager);
                    if (packSuccess) {
                        // TaskManager：完成任务
                        TaskManager.getInstance().completeTask(maid.getUUID());
                    } else {
                        Diag.flow("pack.task_fail", "打包失败，标记任务失败: counter={}", counterPos);
                        // TaskManager：失败任务
                        TaskManager.getInstance().failTask(maid.getUUID(), "packaging_failed");
                    }
                    task.cleanup();
                    it.remove();
                }
            }
        }
    }

    private static void startSafely(ServerLevel level, BlockPos counterPos, BusinessManager manager) {
        try {
            checkAndStart(level, counterPos, manager);
        } catch (Throwable t) {
            Diag.warnEvery("tick.pack.check", 1200L, "Error checking pack at {}", counterPos, t);
        }
    }

    private static void checkAndStart(ServerLevel level, BlockPos counterPos, BusinessManager manager) {
        if (packTasks.containsKey(taskKey(level, counterPos))) {
            return;
        }
        // 排班表配置检查：如果附近有排班表且关闭了自动打包，则不执行
        BlockPos machinePos = manager.getCounterToMachine(level).get(counterPos);
        if (machinePos != null && !MaidUtils.isScheduleBoardEnabled(level, machinePos, MaidUtils.SCHED_AUTO_PACKAGING)) {

            return;
        }
        BlockEntity be = level.getBlockEntity(counterPos);
        if (!(be instanceof TakeoutBoxBlockEntity)) {

            return;
        }
        IItemHandler inv = OrderBridge.getItemHandler(be);
        if (inv == null) {

            return;
        }
        ItemStack orderStack = inv.getStackInSlot(0);
        if (orderStack.isEmpty() || !orderStack.is((Item)OtcCompat.ORDER())) {

            return;
        }
        CompoundTag nbt = com.icewolf.maidrestaurant.business.util.ItemStackUtils.getTag(orderStack);
        if (nbt == null) {

            return;
        }
        boolean isDelivery = nbt.getBoolean("Delivery");
        // 使用兼容层执行打包/装盘（同时支持 Forge 和 Fabric 版本）
        boolean success = PackagingCompat.execute(level, counterPos, isDelivery, null, true);
        if (!success) {

            return;
        }
        if (!level.getBlockState(counterPos.above()).isAir()) {

            return;
        }
        if (machinePos == null) {
            machinePos = manager.getCounterToMachine(level).get(counterPos);
        }
        // 智能查找女仆：有绑定女仆时只找绑定的，否则回退到自动分配
        EntityMaid maid = MaidUtils.findWaiterMaidSmart(level, counterPos, 24, machinePos);
        if (maid == null) {

            return;
        }
        // 任务冲突检查：如果女仆已有任务在执行，不分配打包任务
        if (TaskManager.getInstance().hasMaidTask(maid.getUUID())) {

            return;
        }
        if (MaidUtils.isOccupied(maid)) {

            return;
        }


        // TaskManager集成：创建打包任务并分配给女仆
        String taskId = TaskManager.getInstance().createTask(TaskManager.TYPE_PACKAGING, counterPos, machinePos);
        if (taskId != null) {
            packTasks.put(taskKey(level, counterPos), new PackTask(counterPos, maid, machinePos, manager.getTickCounter()));
            TaskManager.getInstance().assignTask(maid.getUUID(), TaskManager.TYPE_PACKAGING, level);
        }
    }

    private static boolean executePack(ServerLevel level, BlockPos counterPos, BusinessManager manager) {
        BlockEntity be = level.getBlockEntity(counterPos);
        if (!(be instanceof TakeoutBoxBlockEntity)) {
            Diag.flow("pack.not_box", "打包失败: 操作台不是TakeoutBoxBlockEntity, pos={}", counterPos);
            return false;
        }
        IItemHandler inv = OrderBridge.getItemHandler(be);
        if (inv == null) {
            Diag.flow("pack.no_handler", "打包失败: 无法获取物品处理器, pos={}", counterPos);
            return false;
        }
        ItemStack orderStack = inv.getStackInSlot(0);
        if (orderStack.isEmpty() || !orderStack.is((Item)OtcCompat.ORDER())) {
            Diag.flow("pack.no_order", "打包失败: 订单不存在或不是订单物品, pos={}", counterPos);
            return false;
        }
        CompoundTag nbt = com.icewolf.maidrestaurant.business.util.ItemStackUtils.getTag(orderStack);
        if (nbt == null) {
            Diag.warn("pack.no_nbt", "打包失败: 订单NBT为空, pos={}", counterPos);
            return false;
        }
        // 打包前捕获玩家包裹信息（此时订单仍在槽0；外卖袋在部分 OTC 版本下不会自动带上这些自定义 NBT，
        // 自定义字段需在打包后显式补回，确保女仆配送能识别）。
        CompoundTag playerPkg = capturePlayerPackage(level, counterPos, nbt);
        // 确保订单NBT中有machineId，用于餐厅统计（解决"不知名餐厅"问题）
        ensureMachineIdInOrder(level, counterPos, nbt, manager);
        boolean isDelivery = nbt.getBoolean("Delivery");
        if (!level.getBlockState(counterPos.above()).isAir()) {
            Diag.flow("pack.blocked_above", "打包失败: 操作台上方不是空气, pos={}", counterPos);
            return false;
        }
        // 使用兼容层执行打包/装盘（同时支持 Forge 和 Fabric 版本）
        boolean save = isDelivery && MaidTraining.saveLeather(level, nbt);
        boolean actual = MaidTraining.during(save ? be : null,
                () -> PackagingCompat.execute(level, counterPos, isDelivery, null, false));
        if (!actual) {
            Diag.flow("pack.execute_fail", "打包失败: PackagingCompat.execute返回false, pos={}", counterPos);
            return false;
        }
        // 玩家包裹补标：OTC（尤其 Fabric 版经 Connector 运行）打包时不会把订单上的自定义 NBT
        // 过到外卖袋，PLAYER_PACKAGE 等字段会缺失，女仆无法识别配送。这里在打包完成后统一补写。
        stampPlayerBagIfNeeded(level, counterPos, playerPkg);
        // 堂食餐盘：Fabric/Connector 下 tryPlateOrder 可能不复制订单自定义 NBT，显式补写；
        // 同时把托管从「订单期」推进到「已打包」（playerPkg 为空也要推进，故不看 playerPkg）。
        if (!isDelivery) {
            stampPlayerPlateIfNeeded(level, counterPos, playerPkg);
        }
        return true;
    }

    /** 堂食装盘后补写玩家 NBT（跨 loader 反射，Neo 需 setTag 回写）。 */
    private static void stampPlayerPlateIfNeeded(ServerLevel level, BlockPos counterPos, CompoundTag playerPkg) {
        BlockEntity aboveBe = level.getBlockEntity(counterPos.above());
        if (aboveBe == null) return;
        ItemStack plate = PlayerOrderManager.readStoredPackageReflective(aboveBe);
        if (plate.isEmpty() || !PlayerOrderManager.isDineInPlateItem(plate)) return;
        CompoundTag plateNbt = com.icewolf.maidrestaurant.business.util.ItemStackUtils.getTag(plate);
        // 托管状态推进必须无条件执行：餐盘装好了却没标「已打包」，开盖时 canUnpack 会当成
        // 未打包订单直接拒绝（表现为「订单已超时或已处理」）。OTC 已复制整份订单 NBT 时，
        // 下面的补写会幂等跳过，但 markPacked 不能跟着一起跳过。
        CompoundTag source = playerPkg != null ? playerPkg : plateNbt;
        String oid = source != null && source.getBoolean(PlayerOrderManager.PLAYER_PACKAGE)
                ? PlayerOrderEscrow.key(source, level) : "";
        if (!oid.isEmpty()) {
            try {
                PlayerOrderEscrow.get(level.getServer()).markPacked(oid);
            } catch (Throwable ignored) {}
        }
        // 订单本身带 PlayerPackage=true，OTC 打包会把整份订单 NBT 抄到餐盘上，
        // 所以「已有 PlayerPackage」不能当成「已写过」——还得看快照有没有真的落上。
        boolean missingSnapshot = playerPkg != null
                && !DeliverySnapshot.hasSnapshot(plateNbt)
                && playerPkg.contains(DeliverySnapshot.MRB_STACKS);
        if (!missingSnapshot && plateNbt != null && plateNbt.getBoolean(PlayerOrderManager.PLAYER_PACKAGE)
                && plateNbt.getBoolean(PlayerOrderManager.DINEIN_ORDER)) {
            return; // NBT 已完整，无需补写
        }
        if (playerPkg == null) return; // 没有可补写的信息（非玩家订单）
        CompoundTag merged = plateNbt != null ? plateNbt.copy() : new CompoundTag();
        for (String key : playerPkg.getAllKeys()) {
            merged.put(key, playerPkg.get(key));
        }
        merged.putBoolean(PlayerOrderManager.DINEIN_ORDER, true);
        merged.putBoolean(PlayerOrderManager.PLAYER_PACKAGE, true);
        com.icewolf.maidrestaurant.business.util.ItemStackUtils.setTag(plate, merged);
        PlayerOrderManager.setStackOnBlockEntityReflective(aboveBe, plate);
    }

    /** 打包前从订单 NBT 捕获玩家包裹信息（仅玩家订单非空）。 */
    private static CompoundTag capturePlayerPackage(ServerLevel level, BlockPos counterPos, CompoundTag orderNbt) {
        if (orderNbt == null || !orderNbt.getBoolean(PlayerOrderManager.PLAYER_ORDER)) {
            return null;
        }
        CompoundTag pkg = new CompoundTag();
        if (orderNbt.contains(ModConstants.NBT_FOOD_LIST)) {
            CompoundTag foodList = orderNbt.getCompound(ModConstants.NBT_FOOD_LIST).copy();
            pkg.put(ModConstants.NBT_FOOD_LIST, foodList);
            // 交付快照：按 OTC 即将扣料的顺序，把真实物品栈（含品质/烟火/酿造等级）记下来。
            // 必须在 PackagingCompat.execute 之前做——此时冰箱里的料还在，扣完就只剩数量了。
            ListTag snapshot = DeliverySnapshot.capture(level, counterPos, foodList);
            if (!snapshot.isEmpty()) {
                pkg.put(DeliverySnapshot.MRB_STACKS, snapshot);
            } else {
                // 只在异常时出：说明没从冰箱/操作台读到真实物品，拆包只能按 id 重建（会丢品质/烟火/酿造等级）。
                Diag.warn("snapshot.empty",
                        "[交付快照] 操作台 {} 没读到可交付的真实物品（订单 {} 种），拆包将按 id 重建", counterPos,
                        foodList.getAllKeys().size());
            }
        }
        pkg.putBoolean(PlayerOrderManager.PLAYER_ORDER, true);
        pkg.putBoolean(PlayerOrderManager.PLAYER_PACKAGE, true);
        if (orderNbt.hasUUID(PlayerOrderManager.BUYER_UUID)) {
            pkg.putUUID(PlayerOrderManager.BUYER_UUID, orderNbt.getUUID(PlayerOrderManager.BUYER_UUID));
        }
        if (orderNbt.contains(PlayerOrderManager.BUYER_NAME)) {
            pkg.putString(PlayerOrderManager.BUYER_NAME, orderNbt.getString(PlayerOrderManager.BUYER_NAME));
        }
        if (orderNbt.contains(PlayerOrderManager.PLAYER_DELIVERY_POS)) {
            pkg.put(PlayerOrderManager.PLAYER_DELIVERY_POS, orderNbt.getCompound(PlayerOrderManager.PLAYER_DELIVERY_POS).copy());
        }
        if (orderNbt.contains(ModConstants.NBT_ORDER_ID)) {
            pkg.putString(ModConstants.NBT_ORDER_ID, orderNbt.getString(ModConstants.NBT_ORDER_ID));
        }
        if (orderNbt.contains(ModConstants.NBT_EXPIRY_TICK)) {
            pkg.putLong(ModConstants.NBT_EXPIRY_TICK, orderNbt.getLong(ModConstants.NBT_EXPIRY_TICK));
        }
        if (orderNbt.contains(ModConstants.NBT_PRESTIGE)) {
            pkg.putInt(ModConstants.NBT_PRESTIGE, orderNbt.getInt(ModConstants.NBT_PRESTIGE));
        }
        if (orderNbt.contains(ModConstants.NBT_MACHINE_POS)) {
            pkg.putLong(ModConstants.NBT_MACHINE_POS, orderNbt.getLong(ModConstants.NBT_MACHINE_POS));
        }
        if (orderNbt.contains(ModConstants.NBT_MACHINE_DIM)) {
            pkg.putString(ModConstants.NBT_MACHINE_DIM, orderNbt.getString(ModConstants.NBT_MACHINE_DIM));
        }
        return pkg;
    }

    /** 打包完成后，把玩家包裹信息补写进生成的外卖袋（已标过的袋子幂等跳过）。 */
    private static void stampPlayerBagIfNeeded(ServerLevel level, BlockPos counterPos, CompoundTag playerPkg) {
        if (playerPkg == null) return;
        BlockEntity aboveBe = level.getBlockEntity(counterPos.above());
        if (!(aboveBe instanceof TakeoutBagBlockEntity bagBe)) return;
        ItemStack bag = bagBe.getBagStack();
        if (bag.isEmpty() || !(bag.getItem() instanceof TakeoutBagItem)) return;
        CompoundTag bagNbt = com.icewolf.maidrestaurant.business.util.ItemStackUtils.getTag(bag);
        // Mark before the snapshot fast path: OTC may have copied the whole tag already.
        String oid = PlayerOrderEscrow.key(playerPkg, level);
        if (!oid.isEmpty()) PlayerOrderEscrow.get(level.getServer()).markPacked(oid);
        // 订单自带 PlayerPackage=true，OTC 会把整份订单 NBT 抄到外卖袋上；只有快照真的在袋子上才算写过。
        boolean missingSnapshot = !DeliverySnapshot.hasSnapshot(bagNbt)
                && playerPkg.contains(DeliverySnapshot.MRB_STACKS);
        if (!missingSnapshot && bagNbt != null && bagNbt.getBoolean(PlayerOrderManager.PLAYER_PACKAGE)) {
            return; // 已标过，避免重复写入
        }
        CompoundTag merged = bagNbt != null ? bagNbt.copy() : new CompoundTag();
        for (String key : playerPkg.getAllKeys()) {
            merged.put(key, playerPkg.get(key));
        }
        com.icewolf.maidrestaurant.business.util.ItemStackUtils.setTag(bag, merged);
        bagBe.setBagStack(bag);
    }

    /**
     * 确保订单NBT中有order_machine.id字段
     * 从对应的订单机获取machineId并写入订单NBT
     */
    private static void ensureMachineIdInOrder(ServerLevel level, BlockPos counterPos, CompoundTag nbt, BusinessManager manager) {
        try {
            // 如果已经有machineId，就不用再设置了
            if (nbt.contains("order_machine.id") && nbt.getInt("order_machine.id") > 0) {
                return;
            }
            // 从manager获取对应的订单机位置
            BlockPos machinePos = manager.getCounterToMachine(level).get(counterPos);
            if (machinePos == null) {
                Diag.flow("pack.no_machine", "打包: 操作台 {} 没有对应的订单机，无法设置machineId", counterPos);
                return;
            }
            BlockEntity machineBe = level.getBlockEntity(machinePos);
            if (machineBe == null) {
                return;
            }
            // 通过反射调用getMachineId()或ensureMachineId()
            int machineId = getMachineIdFromOrderMachine(machineBe, level);
            if (machineId > 0) {
                nbt.putInt("order_machine.id", machineId);
            }
        } catch (Throwable t) {
            Diag.warnEvery("pack.machine_id_set", 600L, "设置订单machineId失败", t);
        }
    }

    /**
     * 通过反射从订单机获取machineId
     */
    private static int getMachineIdFromOrderMachine(BlockEntity machineBe, ServerLevel level) {
        try {
            // 先尝试getMachineId()
            try {
                java.lang.reflect.Method getMachineId = machineBe.getClass().getMethod("getMachineId");
                Object result = getMachineId.invoke(machineBe);
                if (result instanceof Integer && (Integer)result > 0) {
                    return (Integer)result;
                }
            } catch (NoSuchMethodException ignored) {}

            // 再尝试ensureMachineId()（需要ServerWorld参数，Fabric版本）
            try {
                java.lang.reflect.Method ensureMachineId = machineBe.getClass().getMethod("ensureMachineId", level.getClass());
                Object result = ensureMachineId.invoke(machineBe, level);
                if (result instanceof Integer && (Integer)result > 0) {
                    return (Integer)result;
                }
            } catch (NoSuchMethodException ignored) {}

            // 尝试直接读取machineId字段
            try {
                java.lang.reflect.Field field = machineBe.getClass().getDeclaredField("machineId");
                field.setAccessible(true);
                Object result = field.get(machineBe);
                if (result instanceof Integer && (Integer)result > 0) {
                    return (Integer)result;
                }
            } catch (NoSuchFieldException ignored) {}
        } catch (Throwable t) {
            Diag.warnEvery("pack.machine_id_get", 600L, "从订单机获取machineId失败", t);
        }
        return 0;
    }

    private static class PackTask {
        int state = 0;
        long lastChange = 0L;
        final BlockPos counterPos;
        final WeakReference<EntityMaid> maidRef;

        PackTask(BlockPos counterPos, EntityMaid maid, BlockPos machinePos, long currentTick) {
            this.counterPos = counterPos;
            this.maidRef = new WeakReference<EntityMaid>(maid);
            MaidUtils.setOccupied(maid, true);
            MaidUtils.startTask(maid, machinePos, "packaging", currentTick);
            // 显示侍者开始打包气泡
            try {
                com.icewolf.maidrestaurant.business.util.MaidChatBubbleHelper.waiterPacking(maid);
            } catch (Exception e) {}
        }

        void cleanup() {
            EntityMaid maid = (EntityMaid)this.maidRef.get();
            if (maid != null) {
                try {
                    // 调用 MaidUtils.resetMaidState 彻底重置女仆状态
                    MaidUtils.resetMaidState(maid);
                } catch (Throwable t) {
                    Diag.warn("pack.reset_fail", "打包任务清理时MaidUtils.resetMaidState 失败", t);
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
}
