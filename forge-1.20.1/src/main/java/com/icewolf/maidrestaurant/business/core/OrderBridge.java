package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.OrderMachineBlockEntity;
import cn.breezeth.ordertocook.block.entity.TakeoutBoxBlockEntity;
import com.icewolf.maidrestaurant.business.config.GameplayConfig;
import com.icewolf.maidrestaurant.business.config.PerformanceConfig;
import com.icewolf.maidrestaurant.business.core.BusinessManager;
import com.icewolf.maidrestaurant.business.core.ProgressionManager;
import com.icewolf.maidrestaurant.business.core.WorldScanner;
import com.icewolf.maidrestaurant.business.util.Diag;
import com.mojang.authlib.GameProfile;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.common.util.FakePlayerFactory;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;
import net.minecraftforge.registries.ForgeRegistries;

public class OrderBridge {
    // 记录每个打单机的订单刷新时间（key: machinePos.asLong(), value: 刷新时的游戏tick）
    /** 维度@打单机坐标 → 最近一次观察到「新增订单」的 gameTime（跨维度坐标会撞，必须带维度）。 */
    private static final Map<String, Long> orderRefreshTimes = new HashMap<>();

    /**
     * 打单机上一次观察到的在架订单号集合。
     *
     * <p>替代原先注入 OTC {@code refreshOrders} 的 Mixin：香草纪元是 Forge + Fabric 版 OTC 经 Connector 运行，
     * Forge 的 Mixin 注入不进 Connector 独立类加载器里的 OTC 类，那条路在目标环境里恒不生效。
     * 改为在既有的 10 tick 调度里轮询订单号变化，两条环境行为一致。
     */
    private static final Map<String, Set<String>> machineOrderIds = new HashMap<String, Set<String>>();

    /**
     * 维度 → 上一轮判定为「已激活」的打单机。
     *
     * <p>只用来<b>产生</b>「刚激活 / 刚停用」事件（对比前后两轮），不当作激活状态源——
     * 真正的状态在 {@link ActivationCache}。分维度存放，避免同坐标的机器在两个维度互相顶掉；
     * 若放在 BusinessManager 里还会跨存档残留，导致重进世界后第一次激活不通知。
     */
    private static final Map<String, Set<BlockPos>> notifiedActivated = new HashMap<String, Set<BlockPos>>();


    // 方案A（对齐 OTC 范式）：以打单机为中心局部圆扫附近操作台，替代 WorldScanner 全局扫描。
    // 半径/垂直与 OTC 的 ModConstants 一致（水平24圆形、垂直±8），按机器缓存1秒，
    // 运行时新放/拆除操作台最迟1秒被识别；key = 维度@打单机坐标。
    private static final long COUNTER_SCAN_INTERVAL = 20L;

    /**
     * 丢弃某个维度的运行时索引（维度卸载时调用）。
     *
     * <p>激活播报账本必须一起清：否则维度重载后账本还记着旧状态，真正的第一次状态变化
     * 会被当成「没变」吞掉；订单刷新时间指向旧 gameTime 也会让 acceptDelay 判定错乱。
     * 局部扫描缓存同理——方块可能已经被搬走了。
     */
    public static void clearLevel(ServerLevel level) {
        if (level == null) return;
        String dim = level.dimension().location().toString();
        String prefix = dim + "@";
        notifiedActivated.remove(dim);
        machineOrderIds.remove(dim);
        orderRefreshTimes.keySet().removeIf(k -> k.startsWith(prefix));
        stationCache.keySet().removeIf(k -> k.startsWith(prefix));
        stationScanTick.keySet().removeIf(k -> k.startsWith(prefix));
        availableCache.keySet().removeIf(k -> k.startsWith(prefix));
        availableCacheTick.keySet().removeIf(k -> k.startsWith(prefix));
    }

    /** 服务器启动时清空订单刷新时间与操作台扫描缓存（见 {@link RuntimeState}）。 */
    public static void clearRuntimeState() {
        orderRefreshTimes.clear();
        machineOrderIds.clear();
        notifiedActivated.clear();
        stationCache.clear();
        stationScanTick.clear();
        availableCache.clear();
        availableCacheTick.clear();
    }
    private static final int COUNTER_SCAN_RADIUS = 24;
    private static final int COUNTER_SCAN_VERTICAL = 8;
    
    /**
     * 记录订单刷新时间（轮询检测到新订单时调用）
     */
    public static void onOrderMachineRefreshed(Level level, BlockPos pos) {
        if (level != null && !level.isClientSide) {
            String key = level.dimension().location() + "@" + pos.asLong();
            long now = level.getGameTime();
            orderRefreshTimes.put(key, now);
            // 打单机订单刷新，立即令取单入台的成品候选缓存失效
            if (level instanceof ServerLevel serverLevel) {
                OrderFetchBridge.invalidate(serverLevel, pos);
            }
        }
    }
    
    /**
     * 轮询打单机在架订单，出现新的订单号即视为一次「刷新」（等价于原 Mixin 注入 {@code refreshOrders}）。
     *
     * <p>只认「新增订单号」：顾客/女仆取走订单导致的集合缩小不算刷新，否则每接走一单都会重新等
     * {@code acceptDelay}，主厨会周期性地「发呆」。首次观察只记快照、不触发延迟，与旧行为
     * （从未记录刷新时间就视为已过延迟）保持一致。
     */
    public static void pollOrderRefresh(ServerLevel level, BlockPos machinePos) {
        BlockEntity be = level.getBlockEntity(machinePos);
        if (be == null) return;
        IItemHandler inv = OrderBridge.getItemHandler(be);
        if (inv == null) return;
        Set<String> current = new HashSet<String>();
        for (int slot = 0; slot < inv.getSlots(); slot++) {
            ItemStack stack = inv.getStackInSlot(slot);
            if (stack.isEmpty()) continue;
            CompoundTag tag = stack.getTag();
            String id = tag == null ? "" : tag.getString(cn.breezeth.ordertocook.core.ModConstants.NBT_ORDER_ID);
            if (id.isEmpty()) continue; // 没有订单号的堆叠不是订单，不参与刷新判定
            current.add(id);
        }
        String key = level.dimension().location() + "@" + machinePos.asLong();
        Set<String> previous = machineOrderIds.put(key, current);
        if (previous == null) return;
        for (String id : current) {
            if (!previous.contains(id)) {
                OrderBridge.onOrderMachineRefreshed(level, machinePos);
                return;
            }
        }
    }

    public static void tickOrders(ServerLevel level, BusinessManager manager) {
        // 打单机候选 = 方块实体索引 ∪ 已激活集合。
        // 只信 WorldScanner 会出事：索引是「区块加载事件」快照，一旦漏了（服务器热重载/区块早于事件加载），
        // tickOrders 会在下面直接 return，counterToMachine 永远是空表 → 打包/配送/洗碗全部找不到操作台，
        // 表现为“整店女仆都不干活”。已激活集合由排班表落盘状态推导，更可靠，必须并入。
        List<BlockPos> machines = new ArrayList<BlockPos>();
        try {
            List<BlockPos> scanned = WorldScanner.scan(level, OrderMachineBlockEntity.class);
            if (scanned != null) {
                machines.addAll(scanned);
            }
        } catch (Throwable t) {
            Diag.warnEvery("tick.orders", 1200L, "tickOrders: 扫描打单机失败", t);
        }
        for (BlockPos active : ActivationCache.getActivatedMachines(level)) {
            if (active != null && !machines.contains(active)) {
                machines.add(active);
            }
        }
        if (machines.isEmpty()) {
            return;
        }
        // 方案A：操作台不再全局扫描，改为对每台打单机做局部圆扫（半径24、垂直±8、缓存1秒）。
        // 每台机器记录其局部柜台；同一柜台落在多台机器范围内时归最近的一台（保持原"最近机器"语义）。
        String dimPrefix = level.dimension().location().toString() + "@";
        HashSet<String> liveScanKeys = new HashSet<String>();
        HashMap<BlockPos, List<BlockPos>> countersByMachine = new HashMap<BlockPos, List<BlockPos>>();
        HashMap<BlockPos, BlockPos> newMapping = new HashMap<BlockPos, BlockPos>();
        HashMap<BlockPos, Double> nearestDistByCounter = new HashMap<BlockPos, Double>();
        for (BlockPos machinePos : machines) {
            liveScanKeys.add(dimPrefix + machinePos.asLong());
            try {
                OrderBridge.pollOrderRefresh(level, machinePos);
            } catch (Throwable t) {
                Diag.warnEvery("tick.order_refresh", 1200L, "tickOrders: 轮询订单刷新失败 {}", machinePos, t);
            }
            List<BlockPos> localCounters = OrderBridge.scanCountersAround(level, machinePos);
            countersByMachine.put(machinePos, localCounters);
            for (BlockPos counterPos : localCounters) {
                double d = counterPos.distSqr((Vec3i)machinePos);
                Double prev = nearestDistByCounter.get(counterPos);
                if (prev == null || d < prev) {
                    nearestDistByCounter.put(counterPos, d);
                    newMapping.put(counterPos, machinePos);
                }
            }
        }
        // 清理已拆除打单机遗留的扫描缓存（仅本维度）
        stationCache.keySet().removeIf(k -> k.startsWith(dimPrefix) && !liveScanKeys.contains(k));
        stationScanTick.keySet().removeIf(k -> k.startsWith(dimPrefix) && !liveScanKeys.contains(k));
        manager.getCounterToMachine(level).clear();
        manager.getCounterToMachine(level).putAll(newMapping);
        HashSet<BlockPos> currentActivated = new HashSet<BlockPos>();
        for (BlockPos machinePos : machines) {
            try {
                if (!OrderBridge.isActivated(level, machinePos)) continue;
                currentActivated.add(machinePos);
            }
            catch (Throwable t) {
                Diag.warnEvery("tick.activation", 1200L, "Error checking activation at {}", machinePos, t);
            }
        }
        // 激活态同步：逐台交给 notifyActivation 处理，由它按账本去重（状态没变不会播报）。
        // 这里不再自己比快照——否则即时路径播报过的机器在轮询里又被判成“刚变化”，一次开关出两条消息。
        for (BlockPos pos : machines) {
            OrderBridge.notifyActivation(level, pos, currentActivated.contains(pos));
        }
        notifiedActivated.computeIfAbsent(level.dimension().location().toString(),
                k -> new HashSet<BlockPos>()).retainAll(currentActivated);
        // 自动接单（厨师取单入台）已改为厨师真实寻路完成，见 OrderFetchBridge（由 BusinessManager 每 10tick 调度）。
        // tickOrders 现在只负责维护打单机激活态与“操作台→打单机”归属映射，供其它桥复用。
    }

    /**
     * 打单机内订单是否已过“刷新延迟”（acceptDelay）。供 OrderFetchBridge 判断打单机来源候选。
     */
    static boolean isPastAcceptDelay(ServerLevel level, BlockPos machinePos) {
        // 即时轮询一次，不能只依赖 TaskManager 那条 10tick 轮询：它与取单桥的调度相位
        // 可能错开，出现「OTC 已刷新出一批新单、但这里读到的还是上一批的 refreshTime」，
        // 于是 acceptDelay 被直接跳过，厨师刚刷新就取单。轮询本身幂等（同一批新 id
        // 只会触发一次 onOrderMachineRefreshed），每台机器每 10tick 读几格 NBT，开销可忽略。
        try {
            pollOrderRefresh(level, machinePos);
        } catch (Throwable t) {
            // 轮询失败时沿用已有账本判定，不阻断接单
        }
        Long refreshTime = orderRefreshTimes.get(level.dimension().location() + "@" + machinePos.asLong());
        if (refreshTime == null) {
            // 从未记录到刷新（服务器刚启动 / 热重载后还没轮询到）时不能判「还没到时间」，
            // 否则打单机订单一律进不了取单候选 → 永远搬不上操作台 → 主厨永远没活干。
            return true;
        }
        return level.getGameTime() - refreshTime >= (long) GameplayConfig.acceptDelay;
    }

    /**
     * 离 {@code pos} 最近的已激活打单机；{@code maxDistSqr} 之外返回 null。
     * 用于「调用方没拿到操作台→打单机映射」时做归属兜底（白名单语义不变，仍要求店名可判定）。
     */
    public static BlockPos nearestActivatedMachine(ServerLevel level, BlockPos pos, double maxDistSqr) {
        if (level == null || pos == null) {
            return null;
        }
        BlockPos best = null;
        double bestDist = maxDistSqr <= 0 ? Double.MAX_VALUE : maxDistSqr;
        for (BlockPos machine : ActivationCache.getActivatedMachines(level)) {
            if (machine == null) {
                continue;
            }
            double d = machine.distSqr(pos);
            if (d <= bestDist) {
                bestDist = d;
                best = machine;
            }
        }
        return best;
    }

    /**
     * 检查操作台和冰箱里有没有订单所需的现成成品食物（便利入口，内部先取一份库存快照）。
     *
     * <p>取单入台现在只用它做<b>候选排序</b>（成品已齐的排前面、上台就能出餐），不再当接单闸门：
     * 缺成品的单同样会搬台占位、由烹饪主链现做。一次要判多个订单时请直接用
     * {@link #hasReadyFood(Map, CompoundTag)} 共用同一份快照，避免重复扫描。</p>
     */
    static boolean hasReadyFood(ServerLevel level, BlockPos machinePos, CompoundTag orderNbt) {
        return hasReadyFood(availableFoodCounts(level, machinePos), orderNbt);
    }

    /**
     * 用已统计好的库存快照判断订单成品是否齐。
     *
     * <p>取单桥一轮要判多个候选，逐个调 {@link #hasReadyFood(ServerLevel, BlockPos, CompoundTag)}
     * 会重复走统计入口；先用 {@link #availableFoodCounts} 取一份快照再逐单比较更省，也保证同一轮里
     * 多个候选看到的是同一份库存。判定口径与三参版本完全一致。</p>
     */
    static boolean hasReadyFood(Map<String, Integer> available, CompoundTag orderNbt) {
        if (available == null || orderNbt == null || !orderNbt.contains("FoodList")) {
            return false;
        }
        CompoundTag foodList = orderNbt.getCompound("FoodList");
        for (String key : foodList.getAllKeys()) {
            if (available.getOrDefault(key, 0) < foodList.getInt(key)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 统计某台打单机周围「OTC 打包时真正会取用」的成品数量（物品注册名 -&gt; 数量）。
     *
     * <p>只扫 OTC 操作台（{@code TakeoutBoxBlockEntity}）与冰箱（{@code RefrigeratorBlockEntity}），
     * 半径用 {@code performance.searchRange}。这个口径与 {@link #hasReadyFood} 完全一致，
     * 烹饪派发器也复用它来算「还缺几份」。
     */
    public static Map<String, Integer> availableFoodCounts(ServerLevel level, BlockPos center) {
        Map<String, Integer> available = new HashMap<String, Integer>();
        if (level == null || center == null) {
            return available;
        }
        // 这个扫描是 33³ 个方块实体查询，派发器现在 10tick 一轮，必须缓存。
        String cacheKey = level.dimension().location() + "@" + center.asLong();
        long now = level.getGameTime();
        Map<String, Integer> hit = availableCache.get(cacheKey);
        Long hitTick = availableCacheTick.get(cacheKey);
        if (hit != null && hitTick != null && now - hitTick < AVAILABLE_CACHE_TICKS) {
            return new HashMap<String, Integer>(hit);
        }
        int range = PerformanceConfig.searchRange;
        for (BlockPos check : BlockPos.betweenClosed(
                center.offset(-range, -range, -range),
                center.offset(range, range, range))) {
            try {
                BlockEntity be = level.getBlockEntity(check);
                if (be == null) continue;
                boolean isCounter = be instanceof TakeoutBoxBlockEntity;
                boolean isFridge = be.getClass().getSimpleName().equals("RefrigeratorBlockEntity");
                if (!isCounter && !isFridge) continue;
                if (be instanceof net.minecraft.world.Container) {
                    net.minecraft.world.Container container = (net.minecraft.world.Container) be;
                    for (int i = 0; i < container.getContainerSize(); ++i) {
                        mergeFoodCount(available, container.getItem(i));
                    }
                } else if (isFridge) {
                    // 冰箱不实现 Container，内部是 upperInventory / lowerInventory 两个 NonNullList
                    java.lang.reflect.Field upperField = be.getClass().getDeclaredField("upperInventory");
                    java.lang.reflect.Field lowerField = be.getClass().getDeclaredField("lowerInventory");
                    upperField.setAccessible(true);
                    lowerField.setAccessible(true);
                    mergeInventoryList(available, upperField.get(be));
                    mergeInventoryList(available, lowerField.get(be));
                }
            } catch (Throwable t) {
                Diag.warnEvery("autoaccept.container:" + check.asLong(), 200L,
                        "自动接单: 检查容器 {} 时出错", check, t);
            }
        }
        availableCache.put(cacheKey, available);
        availableCacheTick.put(cacheKey, now);
        return available;
    }

    /** 成品统计缓存（key = 维度@中心坐标）。 */
    private static final Map<String, Map<String, Integer>> availableCache = new HashMap<String, Map<String, Integer>>();
    private static final Map<String, Long> availableCacheTick = new HashMap<String, Long>();
    private static final long AVAILABLE_CACHE_TICKS = 20L;

    /**
     * <b>按台统计</b>：某台操作台「成品格」（槽 1..末，槽 0 是订单本身）里的成品数量。
     *
     * <p>烹饪派发器不再用「打单机为中心的全局成品总数」判断缺口——那样多张订单会共用同一个数字
     * （跨台串味，两台台各缺 1 份时谁都判成“够了”）。改成每台分别统计后，缺口才算得准。
     */
    public static Map<String, Integer> foodInCounter(ServerLevel level, BlockPos pos) {
        Map<String, Integer> out = new HashMap<String, Integer>();
        if (level == null || pos == null) {
            return out;
        }
        BlockEntity be = level.getBlockEntity(pos);
        if (!(be instanceof TakeoutBoxBlockEntity box)) {
            return out;
        }
        NonNullList<ItemStack> items = box.getItems();
        if (items == null) {
            return out;
        }
        for (int i = OtcStorages.ORDER_SLOT + 1; i < items.size(); ++i) {
            mergeFoodCount(out, items.get(i));
        }
        return out;
    }

    /** 单台冰箱的成品统计（OTC 冰箱可能不实现 Container，需读 upper/lower 两个内部清单）。 */
    public static Map<String, Integer> foodInFridge(ServerLevel level, BlockPos pos) {
        Map<String, Integer> out = new HashMap<String, Integer>();
        if (level == null || pos == null) {
            return out;
        }
        try {
            BlockEntity be = level.getBlockEntity(pos);
            if (be == null || !"RefrigeratorBlockEntity".equals(be.getClass().getSimpleName())) {
                return out;
            }
            if (be instanceof net.minecraft.world.Container container) {
                for (int i = 0; i < container.getContainerSize(); ++i) {
                    mergeFoodCount(out, container.getItem(i));
                }
                return out;
            }
            Field upper = be.getClass().getDeclaredField("upperInventory");
            Field lower = be.getClass().getDeclaredField("lowerInventory");
            upper.setAccessible(true);
            lower.setAccessible(true);
            mergeInventoryList(out, upper.get(be));
            mergeInventoryList(out, lower.get(be));
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void mergeInventoryList(Map<String, Integer> available, Object inventory) {
        if (!(inventory instanceof net.minecraft.core.NonNullList)) {
            return;
        }
        for (Object element : (net.minecraft.core.NonNullList<?>) inventory) {
            if (element instanceof ItemStack) {
                mergeFoodCount(available, (ItemStack) element);
            }
        }
    }

    private static void mergeFoodCount(Map<String, Integer> available, ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return;
        }
        ResourceLocation id = ForgeRegistries.ITEMS.getKey(stack.getItem());
        if (id == null) {
            return;
        }
        available.merge(id.toString(), stack.getCount(), Integer::sum);
    }

    public static boolean isActivated(ServerLevel level, BlockPos pos) {
        // 使用集中缓存，O(1)查询，避免每次遍历
        return ActivationCache.isActivated(level, pos);
    }

    /** 解锁功能列表（聊天播报用）：全部走语言键，跟随玩家语言。 */
    private static Component getUnlockedFeatures(ServerLevel level, BlockPos pos) {
        if (!GameplayConfig.levelBasedProgression) {
            return Component.translatable("chat.business.all_features");
        }
        net.minecraft.network.chat.MutableComponent text = Component.translatable("chat.business.unlocked");
        if (ProgressionManager.isDeliveryUnlocked(level, pos)) {
            text.append(" ").append(Component.translatable("chat.business.feature.delivery"));
        }
        if (ProgressionManager.isCookAndPrepUnlocked(level, pos)) {
            text.append(" ").append(Component.translatable("chat.business.feature.cook_prep"));
        }
        if (ProgressionManager.isDishwashingUnlocked(level, pos)) {
            text.append(" ").append(Component.translatable("chat.business.feature.wash"));
        }
        if (ProgressionManager.isAutoOrderUnlocked(level, pos)) {
            text.append(" ").append(Component.translatable("chat.business.feature.auto_order"));
        }
        return text;
    }

    public static void notifyActivation(ServerLevel level, BlockPos pos, boolean activated) {
        // 唯一的播报出口：即时路径（开关/绑定/拆除/方块加载）与 10 tick 轮询路径都走这里，
        // 账本按维度记住“上一次播报的状态”，状态没变就直接返回。
        // 历史实现是两本各算各的账（即时路径无条件发、轮询路径只比自己的快照），
        // 一次开关会连出两条提示——从没进过账本的新维度（如下界餐厅）最明显。
        Set<BlockPos> broadcast = notifiedActivated.computeIfAbsent(
                level.dimension().location().toString(), k -> new HashSet<BlockPos>());
        if (activated == broadcast.contains(pos)) {
            return;
        }
        if (activated) {
            broadcast.add(pos);
        } else {
            broadcast.remove(pos);
        }
        broadcastActivation(level, pos, activated);
    }

    /**
     * 只负责发提示与音效，不动账本。
     *
     * <p>按营业时间（白天/黑天）自动开关打单机时用它：那不是「排班表总开关」的变化，
     * 写进 {@link #notifiedActivated} 会让 10 tick 轮询把 ActivationCache 的状态误判成「刚变化」，
     * 反而补发一条方向相反的提示。
     */
    public static void broadcastActivation(ServerLevel level, BlockPos pos, boolean activated) {
        MutableComponent msg;
        if (activated) {
            int rl = ProgressionManager.getRestaurantLevel(level, pos);
            Component unlocked = OrderBridge.getUnlockedFeatures(level, pos);
            msg = Component.translatable("chat.business.prefix").withStyle(ChatFormatting.GOLD)
                    .append(Component.translatable("chat.business.automation_started", rl, unlocked)
                            .withStyle(ChatFormatting.GREEN));
            level.playSound(null, pos, SoundEvents.EXPERIENCE_ORB_PICKUP, SoundSource.BLOCKS, 0.5f, 1.2f);
            level.playSound(null, pos, SoundEvents.VILLAGER_YES, SoundSource.BLOCKS, 0.3f, 1.0f);
        } else {
            msg = Component.translatable("chat.business.prefix").withStyle(ChatFormatting.GOLD)
                    .append(Component.translatable("chat.business.automation_stopped")
                            .withStyle(ChatFormatting.GRAY));
            level.playSound(null, pos, SoundEvents.VILLAGER_NO, SoundSource.BLOCKS, 0.3f, 0.8f);
        }
        for (ServerPlayer player : level.getPlayers(p -> p.distanceToSqr((double)pos.getX() + 0.5, (double)pos.getY() + 0.5, (double)pos.getZ() + 0.5) <= 64.0)) {
            player.displayClientMessage((Component)msg, false);
        }
    }

    /**
     * OTC 范式：以打单机为中心局部圆扫附近操作台（水平半径24圆形、垂直±8），按机器缓存1秒。
     * 运行时新放/拆除操作台最迟1秒被识别。
     */
    static List<BlockPos> scanCountersAround(ServerLevel level, BlockPos machinePos) {
        return scanStationsAround(level, machinePos).counters;
    }

    /** 打单机周边一站式的“出餐/储存/挂单”落点集合（同一轮扫描，避免重复遍历）。 */
    public static final class NearbyStations {
        /** OTC 操作台（TakeoutBox）：顾客下单的出餐台。 */
        public final List<BlockPos> counters = new ArrayList<BlockPos>();
        /** OTC 冰箱：没有操作台时的回退落点 / 无顾客订单的储存点。 */
        public final List<BlockPos> fridges = new ArrayList<BlockPos>();
        /** 本 mod 的挂单夹：玩家手动挂上来的订单。 */
        public final List<BlockPos> clips = new ArrayList<BlockPos>();

        /** 离 center 最近的操作台，没有返回 null。 */
        public BlockPos nearestCounter(BlockPos center) {
            return nearest(counters, center);
        }

        /** 离 center 最近的冰箱，没有返回 null。 */
        public BlockPos nearestFridge(BlockPos center) {
            return nearest(fridges, center);
        }

        private static BlockPos nearest(List<BlockPos> list, BlockPos center) {
            BlockPos best = null;
            double bestDist = Double.MAX_VALUE;
            for (BlockPos pos : list) {
                double d = pos.distSqr(center);
                if (d < bestDist) {
                    bestDist = d;
                    best = pos;
                }
            }
            return best;
        }
    }

    private static final Map<String, NearbyStations> stationCache = new HashMap<String, NearbyStations>();
    private static final Map<String, Long> stationScanTick = new HashMap<String, Long>();

    /**
     * 一次扫描同时收集操作台 / 冰箱 / 挂单夹，按机器缓存 {@link #COUNTER_SCAN_INTERVAL}。
     * 半径与垂直范围沿用 OTC 的常量口径（水平24圆形、垂直±8）。
     */
    public static NearbyStations scanStationsAround(ServerLevel level, BlockPos machinePos) {
        String key = level.dimension().location().toString() + "@" + machinePos.asLong();
        long now = level.getGameTime();
        NearbyStations cached = stationCache.get(key);
        Long last = stationScanTick.get(key);
        if (cached != null && last != null && now - last < COUNTER_SCAN_INTERVAL) {
            return cached;
        }
        NearbyStations found = new NearbyStations();
        int cx = machinePos.getX();
        int cy = machinePos.getY();
        int cz = machinePos.getZ();
        int minY = level.getMinBuildHeight();
        int maxY = level.getMaxBuildHeight();
        int radiusSqr = COUNTER_SCAN_RADIUS * COUNTER_SCAN_RADIUS;
        // 按区块取「方块实体表」，不再逐格读 BlockState：
        // 半径 24 圆形 × 垂直 ±8 ≈ 3 万格/台，每 20 tick 就要走一遍，其中 99.9% 是空气。
        // 一格一次 getBlockState + hasBlockEntity 的代价，远高于直接遍历区块里那几十个方块实体。
        int minChunkX = (cx - COUNTER_SCAN_RADIUS) >> 4;
        int maxChunkX = (cx + COUNTER_SCAN_RADIUS) >> 4;
        int minChunkZ = (cz - COUNTER_SCAN_RADIUS) >> 4;
        int maxChunkZ = (cz + COUNTER_SCAN_RADIUS) >> 4;
        for (int chunkX = minChunkX; chunkX <= maxChunkX; ++chunkX) {
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; ++chunkZ) {
                net.minecraft.world.level.chunk.LevelChunk chunk;
                try {
                    chunk = level.getChunk(chunkX, chunkZ);
                } catch (Throwable ignored) {
                    continue;
                }
                for (BlockEntity be : chunk.getBlockEntities().values()) {
                    if (be == null || be.isRemoved()) continue;
                    BlockPos pos = be.getBlockPos();
                    int dx = pos.getX() - cx;
                    int dy = pos.getY() - cy;
                    int dz = pos.getZ() - cz;
                    if (dx * dx + dz * dz > radiusSqr) continue;
                    if (dy < -COUNTER_SCAN_VERTICAL || dy > COUNTER_SCAN_VERTICAL) continue;
                    int y = pos.getY();
                    if (y < minY || y >= maxY) continue;
                    if (be instanceof TakeoutBoxBlockEntity) {
                        found.counters.add(pos.immutable());
                    } else if (be.getClass().getSimpleName().equals("RefrigeratorBlockEntity")) {
                        found.fridges.add(pos.immutable());
                    } else if (be instanceof com.icewolf.maidrestaurant.business.block.entity.OrderClipBlockEntity) {
                        found.clips.add(pos.immutable());
                    }
                }
            }
        }
        stationCache.put(key, found);
        stationScanTick.put(key, now);
        return found;
    }

    /**
     * 同 {@link #findNearestFreeCounter(ServerLevel, BlockPos, List, OrderSlots)}，但只取落在女仆工作半径内的空操作台。
     * 换台/兜底落点如果选到女仆工作范围之外，车万女仆不会执行该目标 → 女仆原地不动直到超时自愈。
     */
    static BlockPos findNearestFreeCounter(ServerLevel level, BlockPos machinePos,
                                           List<BlockPos> counters, OrderSlots slots,
                                           com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid maid) {
        BlockPos nearest = null;
        double nearestDist = Double.MAX_VALUE;
        for (BlockPos pos : counters) {
            if (maid != null && !MaidUtils.isWithinMaidRange(maid, pos)) continue;
            double dist = pos.distSqr(machinePos);
            if (dist < nearestDist && slots.available(pos) && isCounterFree(level, pos)) {
                nearest = pos.immutable();
                nearestDist = dist;
            }
        }
        return nearest;
    }

    static BlockPos findNearestFreeCounter(ServerLevel level, BlockPos machinePos,
                                           List<BlockPos> counters, OrderSlots slots) {
        return findNearestFreeCounter(level, machinePos, counters, slots, null);
    }

    /**
     * 操作台当前是否空闲、可直接放入一张订单：是 TakeoutBox、订单槽（槽0）为空、台上（above）是空气。
     * 侍者直接放台与厨师取单入台共用同一判定口径。
     *
     * <p>「是否有在制订单」直接由槽 0 是否为空表达（订单就是槽 0 的物品），
     * 不再额外维护订单表——那张表从未被写入过，判定恒为「没有」。
     * {@code manager} 参数保留是为了不改动 10 处调用点。
     */
    public static boolean isCounterFree(ServerLevel level, BlockPos counter, BusinessManager manager) {
        return isCounterFree(level, counter);
    }

    private static boolean isCounterFree(ServerLevel level, BlockPos counter) {
        if (counter == null || !(level.getBlockEntity(counter) instanceof TakeoutBoxBlockEntity)) {
            return false;
        }
        IItemHandler inv = OrderBridge.getItemHandler(level.getBlockEntity(counter));
        if (inv == null || !inv.getStackInSlot(0).isEmpty()) {
            return false;
        }
        return level.getBlockState(counter.above()).isAir();
    }

    /**
     * 反射操作台 inventory，把订单原子写入订单槽（槽0）；仅当槽0为空时写入成功。
     * 侍者接待直接放台、厨师取单入台共用此入口。写入失败（非操作台 / 槽0已占 / 反射失败）返回 false，调用方负责回滚。
     */
    public static boolean putOrderIntoSlot0(ServerLevel level, BlockPos counter, ItemStack order) {
        if (level == null || counter == null || order == null || order.isEmpty()) {
            return false;
        }
        if (!(level.getBlockEntity(counter) instanceof TakeoutBoxBlockEntity)) {
            return false;
        }
        try {
            Field f = TakeoutBoxBlockEntity.class.getDeclaredField("inventory");
            f.setAccessible(true);
            Object invObj = f.get(level.getBlockEntity(counter));
            if (invObj instanceof List<?> raw) {
                @SuppressWarnings("unchecked")
                List<ItemStack> items = (List<ItemStack>) raw;
                if (!items.isEmpty() && items.get(0).isEmpty()) {
                    items.set(0, order.copy());
                    BlockEntity be = level.getBlockEntity(counter);
                    be.setChanged();
                    level.updateNeighbourForOutputSignal(counter, be.getBlockState().getBlock());
                    return true;
                }
            }
        } catch (Throwable t) {
            Diag.warn("order.write_slot0_fail", "OrderBridge: 写入操作台槽0失败 counter={}", counter, t);
        }
        return false;
    }

    static void spawnCustomerForOrder(ServerLevel level, BlockPos machinePos, CompoundTag nbt) {
        try {
            long expirySys;
            boolean delivery = nbt.getBoolean("Delivery");
            if (delivery) {
                return;
            }
            String orderId = nbt.getString("OrderId");
            String customerName = nbt.getString("CustomerName");
            long expiryTick = nbt.contains("ExpiryTick") ? nbt.getLong("ExpiryTick") : -1L;
            long l = expirySys = nbt.contains("ExpiryTime") ? nbt.getLong("ExpiryTime") : -1L;
            if (orderId.isEmpty()) {
                Diag.warn("autoaccept.no_order_id", "订单ID为空，无法生成顾客");
                return;
            }
            FakePlayer fakePlayer = FakePlayerFactory.get((ServerLevel)level, (GameProfile)new GameProfile(UUID.randomUUID(), "MaidAutoOrder"));
            fakePlayer.moveTo((double)machinePos.getX() + 0.5, (double)machinePos.getY(), (double)machinePos.getZ() + 0.5, 0.0f, 0.0f);
            Class<?> npcManagerClass = Class.forName("cn.breezeth.ordertocook.core.NormalOrderNpcManager");
            Method spawnMethod = npcManagerClass.getMethod("spawn", ServerLevel.class, Player.class, BlockPos.class, String.class, String.class, Long.TYPE, Long.TYPE, CompoundTag.class);
            spawnMethod.invoke(null, level, fakePlayer, machinePos, orderId, customerName, expiryTick, expirySys, nbt);
        }
        catch (Throwable t) {
            Diag.warnEvery("autoaccept.spawn_customer", 600L, "\u81ea\u52a8\u63a5\u5355\u751f\u6210\u987e\u5ba2\u5931\u8d25: {}", t.getMessage(), t);
        }
    }

    public static IItemHandler getItemHandler(BlockEntity be) {
        if (be == null) {
            return null;
        }
        // 特殊处理：TakeoutBoxBlockEntity的capability可能只暴露物品槽(1-12)，不包含订单槽(0)
        // 直接通过反射访问inventory字段，确保能读取到订单槽
        // 同时支持Forge版本(NonNullList)和Fabric版本(DefaultedList)
        if (be instanceof TakeoutBoxBlockEntity) {
            try {
                Field inventoryField = TakeoutBoxBlockEntity.class.getDeclaredField("inventory");
                inventoryField.setAccessible(true);
                Object inventory = inventoryField.get(be);
                if (inventory instanceof List) {
                    return new ItemStackHandlerAdapter(be, (List<ItemStack>)inventory);
                }
            } catch (Throwable t) {
                Diag.warn("orderbox.inventory_field", "OrderBridge: 访问TakeoutBoxBlockEntity.inventory失败，回退到capability", t);
            }
        }
        try {
            LazyOptional cap = be.getCapability(ForgeCapabilities.ITEM_HANDLER);
            if (cap.isPresent()) {
                return (IItemHandler)cap.orElse(null);
            }
        }
        catch (Throwable cap) {
            // empty catch block
        }
        if (be instanceof IItemHandler) {
            IItemHandler handler = (IItemHandler)be;
            return handler;
        }
        try {
            Method method = be.getClass().getMethod("getItems", new Class[0]);
            Object result = method.invoke(be, new Object[0]);
            if (result instanceof NonNullList) {
                NonNullList list = (NonNullList)result;
                return new ItemStackHandlerAdapter(be, list);
            }
        }
        catch (Exception exception) {
            // empty catch block
        }
        return null;
    }

    private static class ItemStackHandlerAdapter
    implements IItemHandler {
        private final BlockEntity be;
        private final List<ItemStack> items;

        ItemStackHandlerAdapter(BlockEntity be, List<ItemStack> items) {
            this.be = be;
            this.items = items;
        }

        public int getSlots() {
            return this.items.size();
        }

        public ItemStack getStackInSlot(int slot) {
            return (ItemStack)this.items.get(slot);
        }

        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            if (stack.isEmpty()) {
                return ItemStack.EMPTY;
            }
            ItemStack existing = (ItemStack)this.items.get(slot);
            if (existing.isEmpty()) {
                if (!simulate) {
                    this.items.set(slot, stack.copy());
                    this.be.setChanged();
                }
                return ItemStack.EMPTY;
            }
            if (ItemHandlerHelper.canItemStacksStack((ItemStack)existing, (ItemStack)stack)) {
                int max = Math.min(existing.getMaxStackSize(), this.getSlotLimit(slot));
                int canAdd = max - existing.getCount();
                int toAdd = Math.min(canAdd, stack.getCount());
                if (!simulate && toAdd > 0) {
                    existing.grow(toAdd);
                    this.be.setChanged();
                }
                return stack.getCount() == toAdd ? ItemStack.EMPTY : stack.copyWithCount(stack.getCount() - toAdd);
            }
            return stack;
        }

        public ItemStack extractItem(int slot, int amount, boolean simulate) {
            ItemStack existing = (ItemStack)this.items.get(slot);
            if (existing.isEmpty()) {
                return ItemStack.EMPTY;
            }
            int toExtract = Math.min(amount, existing.getCount());
            ItemStack result = existing.copyWithCount(toExtract);
            if (!simulate) {
                existing.shrink(toExtract);
                this.be.setChanged();
            }
            return result;
        }

        public int getSlotLimit(int slot) {
            return 64;
        }

        public boolean isItemValid(int slot, ItemStack stack) {
            return true;
        }
    }
}
