package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.config.GameplayConfig;
import com.icewolf.maidrestaurant.business.config.PerformanceConfig;
import com.icewolf.maidrestaurant.business.util.Diag;
import com.icewolf.maidrestaurant.business.util.MaidChatBubbleHelper;
import com.mastermarisa.maid_restaurant.api.IMaidStorage;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;

/**
 * 侍者自动给 OTC 包装货架（ShelfBlock，属性 papers）补充皮革。NeoForge 1.21.1 版。
 *
 * 机制背景（新版 OrderToCook）：
 *  - 外卖打包耗材是皮革，放在独立的 ShelfBlock（货架）上，方块状态 papers 0~10，
 *    玩家手持皮革右键 +1，操作台打包时从周围 5 格货架抽取。
 *  - 干净盘子走 PlateShelfBlock（plates），已有"收脏盘→洗碗→放回盘子架"闭环；
 *    货架皮革原本只能玩家手动补，本桥补齐这个闭环。
 *
 * 设计（事件驱动、按激活打单机隔离、最大化复用洗碗流程）：
 *  - 仅在酒狐速递站完成一笔外卖结算后打一次"待检查"标记（RestockBridge.requestCheck），
 *    不做持续全局扫描。
 *  - 触发条件：打单机范围内货架总缺额 = 10*货架数 - Σpapers，大于排班表"洗碗阈值"才补。
 *  - 一次只补最近的一个货架、补满到 10（容器里皮革不够就补全部能拿到的）。
 *  - 皮革从厨师取食材的同一套容器（0.5.x：StorageRegistry / IMaidStorage）取，执行/寻路/动画/占用
 *    全部复用洗碗任务，受排班表"自动洗碗"开关控制，不新增配置项与 GUI。
 */
public class RestockBridge {
    private static final int STATE_GO_TO_CONTAINER = 0;
    private static final int STATE_GO_TO_SHELF = 1;
    private static final int STATE_PUT = 2;

    private static final int MAX_SHELF_PAPERS = 10;
    private static final ResourceLocation LEATHER_ID = ResourceLocation.fromNamespaceAndPath("minecraft", "leather");
    // 按音效 id 自行构造来跨 mod 播放 OTC 已注册音效，不直接引用 OTC 的 DeferredHolder，
    // 避免运行环境 OTC 版本与编译期不一致、字段类型不同导致 NoSuchFieldError
    private static final SoundEvent SOUND_BAG_PLACE = SoundEvent.createVariableRangeEvent(ResourceLocation.fromNamespaceAndPath("ordertocook", "bag_place"));

    // 待检查的激活打单机位置（按维度隔离，速递站结算后打标记，带去抖）
    private static final Map<ResourceLocation, Set<BlockPos>> pendingByDim = new HashMap<>();
    // 进行中的补货任务，key=维度@货架位置（多维度同坐标不能互相顶掉）
    private static final Map<String, RestockTask> tasks = new HashMap<>();

    private static String taskKey(ServerLevel level, BlockPos pos) {
        return level.dimension().location() + "@" + pos.asLong();
    }

    /** 服务器启动时清空补货待处理集合与流程任务（见 {@link RuntimeState}）。 */
    public static void clearRuntimeState() {
        pendingByDim.clear();
        tasks.clear();
    }

    /** 酒狐速递站一笔外卖结算完成后调用：给关联打单机打一次补货检查标记。 */
    public static void requestCheck(ServerLevel level, BlockPos machinePos) {
        if (level == null || machinePos == null) return;
        pendingByDim.computeIfAbsent(level.dimension().location(), k -> new HashSet<>()).add(machinePos.immutable());
    }

    /** 与自动洗碗同一个 10tick 节流、同一个 autoWash 开关，由 BusinessManager 调用。 */
    public static void tickRestock(ServerLevel level, BusinessManager manager) {
        try {
            tickTasks(level);
        } catch (Throwable t) {
            Diag.warnEvery("tick.restock", 1200L, "[补货] 任务推进异常", t);
        }
        Set<BlockPos> pending = pendingByDim.remove(level.dimension().location());
        if (pending == null || pending.isEmpty()) return;
        List<BlockPos> machines = new ArrayList<>(pending);
        for (BlockPos machinePos : machines) {
            try {
                scanAndStart(level, machinePos, manager);
            } catch (Throwable t) {
                Diag.warnEvery("tick.restock.scan", 1200L, "[补货] 扫描启动异常 machine={}", machinePos, t);
            }
        }
    }

    // ==================== 扫描与建任务 ====================

    private static void scanAndStart(ServerLevel level, BlockPos machinePos, BusinessManager manager) {
        if (machinePos == null) return;
        // 打单机必须仍处于激活状态（唯一状态源是 ActivationCache，按维度隔离）
        if (!ActivationCache.isActivated(level, machinePos)) return;
        // 绑定排班表"自动洗碗"开关（没有排班表默认开）
        if (!MaidUtils.isScheduleBoardEnabled(level, machinePos, MaidUtils.SCHED_AUTO_WASH)) return;

        int range = PerformanceConfig.dishScanRange;

        // ① 枚举打单机范围内的包装货架（OTC ShelfBlock，papers 属性；排除盘子架 PlateShelfBlock）
        List<BlockPos> shelves = new ArrayList<>();
        int totalPapers = 0;
        BlockPos targetShelf = null;
        int targetPapers = 0;
        double minShelfDist = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.betweenClosed(machinePos.offset(-range, -4, -range),
                                                   machinePos.offset(range, 4, range))) {
            BlockState state = level.getBlockState(pos);
            // 空气直接跳过：立方扫描里绝大多数格是空气
            if (state.isAir()) continue;
            IntegerProperty prop = papersProperty(state);
            if (prop == null) continue;
            int papers = (Integer) state.getValue(prop);
            shelves.add(pos.immutable());
            totalPapers += papers;
            if (papers < MAX_SHELF_PAPERS) {
                double d = pos.distSqr(machinePos);
                if (d < minShelfDist) {
                    minShelfDist = d;
                    targetShelf = pos.immutable();
                    targetPapers = papers;
                }
            }
        }
        if (targetShelf == null) return; // 没有货架，或货架全满

        // ② 总池缺额 = 10*货架数 - Σpapers；缺额 > 洗碗阈值才补（阈值口径与洗碗一致：取全局值与排班表的较小值）
        int threshold = MaidUtils.getScheduleBoardMinPlates(level, machinePos);
        threshold = threshold > 0 ? Math.min(GameplayConfig.minPlatesToWash, threshold) : GameplayConfig.minPlatesToWash;
        int totalCapacity = MAX_SHELF_PAPERS * shelves.size();
        int deficit = totalCapacity - totalPapers;
        if (deficit <= threshold) {
            return;
        }

        // 该货架已有进行中的补货任务，不重复派
        if (tasks.containsKey(taskKey(level, targetShelf))) return;

        int need = MAX_SHELF_PAPERS - targetPapers; // 只补最近这一个货架到满

        // ③ 枚举空闲侍者候选（中心化缓存 + 职业/绑定/占用过滤，与洗碗一致），按到目标货架距离排序
        final BlockPos sortCenter = targetShelf;
        List<EntityMaid> candidates = new ArrayList<>();
        for (EntityMaid candidate : TaskManager.getInstance().getCachedMaidsForMachine(level, machinePos)) {
            if (candidate == null || !candidate.isAlive()) continue;
            if (!MaidUtils.TASK_WAITER.equals(MaidUtils.getTaskUid(candidate))) continue;
            // 店名闸门：不同餐厅的侍者不补本店货架
            if (!RestaurantOwner.canServe(level, candidate, machinePos)) continue;
            if (TaskManager.getInstance().hasMaidTask(candidate.getUUID())) continue;
            if (!MaidUtils.isFreeForBusiness(level, candidate)) continue;
            // 货架必须在女仆工作半径内：范围外 WALK_TARGET 车万女仆不会执行 → 原地站到超时
            if (!MaidUtils.isWithinMaidRange(candidate, targetShelf)) continue;
            candidates.add(candidate);
        }
        candidates.sort((a, b) -> Double.compare(SpaceUtil.distSqr(a, sortCenter),
                                                  SpaceUtil.distSqr(b, sortCenter)));

        // ④ 逐侍者判定：只统计"她自己真实可达范围内的皮革容器 + 她自己背包皮革"——
        //    可达范围与执行期取物同源（中心=居家工作中心/非居家脚下，水平=getRestrictRadius，垂直=2），
        //    与烹饪 CookingBridge 方案 A 口径一致。她够不到的容器不会派给她，避免"机器24格放行、
        //    执行期走不到、原地不动"；选第一个拿得到皮革的侍者。
        EntityMaid maid = null;
        List<BlockPos> maidLeatherContainers = null;
        for (EntityMaid candidate : candidates) {
            IItemHandler candidateInv = MaidUtils.getInventory(candidate);
            int own = candidateInv == null ? 0 : MaidUtils.countItem(candidateInv, LEATHER_ID);
            List<BlockPos> reachable = findReachableLeatherContainers(level, candidate, sortCenter);
            if (own > 0 || !reachable.isEmpty()) {
                maid = candidate;
                maidLeatherContainers = reachable;
                break;
            }
        }
        if (maid == null) {
            // 所有候选侍者背包和"她们各自可达范围"都没有皮革（含只在机器24内、但谁都够不到的情况）：
            // 对最近的候选提示一次（错误类气泡自带同类去重）。
            if (!candidates.isEmpty()) {
                MaidChatBubbleHelper.waiterRestockNoLeather(candidates.get(0));
            }
            return;
        }

        // ⑤ 建任务（状态机会先用她背包皮革，不足再去她可达范围内的容器取）
        String taskId = TaskManager.getInstance().createTask(TaskManager.TYPE_RESTOCK, targetShelf, machinePos);
        if (taskId != null) {
            tasks.put(taskKey(level, targetShelf), new RestockTask(targetShelf, machinePos, maid, need, maidLeatherContainers));
            TaskManager.getInstance().assignTask(maid.getUUID(), TaskManager.TYPE_RESTOCK, level);
        }
        try {
            MaidChatBubbleHelper.waiterRestocking(maid);
        } catch (Throwable t) {}
    }

    /**
     * 扫描某侍者"可达范围"内的皮革容器。
     *
     * <p>0.5.x 起容器识别与厨师取料同源：走 {@link MaidRestaurantCompat#storageAt}（0.5.3 StorageRegistry / 0.5.4a MaidStorageRegistry），
     * 因此普通箱子 / 精致存储 / AE2 / RS / 水果篮 / 桌面等注册过的存储都能被认出，
     * 不再由营业中自行判断 IItemHandler（旧 MaidStorages 已删除）。
     * 返回该侍者真正走得到、且里面有皮革的容器，按到目标货架距离由近到远排序。
     */
    private static List<BlockPos> findReachableLeatherContainers(ServerLevel level, EntityMaid maid,
                                                                 BlockPos targetShelf) {
        List<BlockPos> result = new ArrayList<>();
        try {
            BlockPos center = (maid.isHomeModeEnable() && !SpaceUtil.onShip(maid))
                    ? maid.getRestrictCenter() : SpaceUtil.logicPos(maid).below();
            int h = (int) maid.getRestrictRadius();
            if (h < 0) h = 0;
            Ingredient leather = leatherIngredient();
            for (BlockPos pos : BlockPos.betweenClosed(center.offset(-h, -2, -h), center.offset(h, 2, h))) {
                // 先挡空气：storageAt 会逐个存储类型跑 isValid，空气格没有任何意义。
                if (level.getBlockState(pos).isAir()) continue;
                IMaidStorage storage = storageAt(level, pos);
                if (storage == null) continue;
                if (countLeather(storage, level, pos, leather) > 0) {
                    result.add(pos.immutable());
                }
            }
        } catch (Throwable t) {
            Diag.warn("restock.scan_fail", "[补货] 可达皮革容器扫描出错", t);
        }
        result.sort((a, b) -> Double.compare(a.distSqr(targetShelf), b.distSqr(targetShelf)));
        return result;
    }

    // ==================== 任务状态机 ====================

    private static void tickTasks(ServerLevel level) {
        Iterator<Map.Entry<String, RestockTask>> it = tasks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, RestockTask> entry = it.next();
            RestockTask task = entry.getValue();
            if (!task.dim.equals(level.dimension().location())) continue; // 只推进本维度的任务
            EntityMaid maid = task.maidRef.get();
            if (maid == null) {
                TaskManager.getInstance().failTask(null, "restock maid missing");
                task.cleanup();
                it.remove();
                continue;
            }
            TaskManager.getInstance().heartbeat(maid.getUUID(), TaskManager.getInstance().getCurrentTick());
            long now = level.getGameTime();

            // 总超时保底（500tick=25秒：去容器200 + 去货架200 + 余量）
            if (now - task.startTime > 500L) {
                Diag.flow("restock.timeout", "[补货] 任务总超时，强制结束 女仆={} 货架={}", maid.getName().getString(), task.shelfPos);
                TaskManager.getInstance().failTask(maid.getUUID(), "restock timeout");
                task.cleanup();
                it.remove();
                continue;
            }

            switch (task.state) {
                case STATE_GO_TO_CONTAINER: {
                    IItemHandler maidInv = MaidUtils.getInventory(maid);
                    int held = maidInv == null ? 0 : MaidUtils.countItem(maidInv, LEATHER_ID);
                    if (held >= task.need) {
                        task.state = STATE_GO_TO_SHELF;
                        task.lastChange = now;
                        break;
                    }
                    if (task.containerQueue.isEmpty()) {
                        // 所有容器都试完：完全没拿到皮革（held=0）则直接结束，空手去货架放不了东西、没有意义；
                        // 拿到部分（held>0）仍去货架把手里的放掉。
                        if (held <= 0) {
                            TaskManager.getInstance().failTask(maid.getUUID(), "restock no leather");
                            task.cleanup();
                            it.remove();
                            break;
                        }
                        task.state = STATE_GO_TO_SHELF;
                        task.lastChange = now;
                        break;
                    }
                    BlockPos container = task.containerQueue.get(0);
                    IMaidStorage storage = storageAt(level, container);
                    Ingredient leather = leatherIngredient();
                    if (storage == null || countLeather(storage, level, container, leather) <= 0) {
                        task.containerQueue.remove(0);
                        task.swungAtContainer = false; // 换下一个容器，重置摆臂标记
                        break;
                    }
                    if (MaidUtils.isNear(maid, container, 3.0)) {
                        SpaceUtil.setLookTarget(maid, container);
                        // 对齐女仆餐厅本体取食材（MaidGetFromStorageTask.accept）：到达容器后“一次性拿够”
                        // 所需皮革，takeItem 内部按槽位取至上限。原本每 10tick 只拿 1 个，补满 10 个会被
                        // 10tick 调度放大成 10×10tick≈5 秒，女仆会在容器前呆站约 5 秒。
                        int remaining = task.need - held;
                        int taken = takeLeatherFromStorage(level, container, storage, maidInv, remaining, leather);
                        if (taken > 0 && !task.swungAtContainer) {
                            task.swungAtContainer = true; // 与本体一致：本容器取物只摆一次手
                            try { maid.swing(InteractionHand.OFF_HAND); } catch (Throwable t) {}
                        }
                        task.lastChange = now;
                        // 当前容器拿空 / 背包拿不动：弹出队首，下一拍去队列里下一个容器
                        if (taken <= 0 || countLeather(storage, level, container, leather) <= 0) {
                            task.containerQueue.remove(0);
                            task.swungAtContainer = false;
                        }
                        // 已拿够或已无容器可去：当场判定，省掉最多一次 10tick 轮询等待
                        int nowHeld = MaidUtils.countItem(maidInv, LEATHER_ID);
                        boolean containersDone = task.containerQueue.isEmpty();
                        if (nowHeld <= 0 && containersDone) {
                            // 容器全试完且没拿到任何皮革：直接结束，空手去货架放不了东西、没有意义
                            TaskManager.getInstance().failTask(maid.getUUID(), "restock no leather");
                            task.cleanup();
                            it.remove();
                            break;
                        }
                        if (nowHeld >= task.need || containersDone) {
                            task.state = STATE_GO_TO_SHELF;
                            task.lastChange = now;
                            if (papersProperty(level.getBlockState(task.shelfPos)) != null
                                    && !MaidUtils.isNear(maid, task.shelfPos, 3.0)) {
                                MaidUtils.moveToSide(maid, task.shelfPos, 0.3);
                            }
                        }
                        break;
                    }
                    if (!task.isMoving(maid, now)) {
                        // 连续 100tick（5秒）没移动才判超时（真正卡住 / 走不到），换下一个容器；
                        // 移动期间不断刷新计时，长距离走路不会被误判超时。
                        task.containerQueue.remove(0);
                        task.swungAtContainer = false;
                        task.lastChange = now;
                        break;
                    }
                    MaidUtils.moveToSide(maid, container, 0.3);
                    break;
                }
                case STATE_GO_TO_SHELF: {
                    BlockState state = level.getBlockState(task.shelfPos);
                    if (papersProperty(state) == null) {
                        // 货架被破坏：皮革直接保留在侍者背包里（下次补货还会用到），不吞物品也不掉落
                        TaskManager.getInstance().completeTask(maid.getUUID());
                        task.cleanup();
                        it.remove();
                        break;
                    }
                    if (MaidUtils.isNear(maid, task.shelfPos, 3.0)) {
                        SpaceUtil.setLookTarget(maid, task.shelfPos);
                        task.state = STATE_PUT;
                        task.lastChange = now;
                        break;
                    }
                    if (!task.isMoving(maid, now)) {
                        // 连续 100tick（5秒）没移动才判超时（真正卡住 / 走不到），结束任务
                        Diag.flow("restock.move_stall", "[补货] 去货架移动停滞超时（连续5秒不移动），结束 女仆={} 货架={}", maid.getName().getString(), task.shelfPos);
                        TaskManager.getInstance().failTask(maid.getUUID(), "move to shelf stuck");
                        task.cleanup();
                        it.remove();
                        break;
                    }
                    MaidUtils.moveToSide(maid, task.shelfPos, 0.3);
                    break;
                }
                case STATE_PUT: {
                    int put = 0;
                    try {
                        put = putLeatherToShelf(level, maid, task.shelfPos);
                    } catch (Throwable t) {
                        Diag.warnEvery("restock.shelf_insert_fail", 600L, "[补货] 放入货架异常 女仆={} 货架={}", maid.getName().getString(), task.shelfPos, t);
                    }
                    TaskManager.getInstance().completeTask(maid.getUUID());
                    task.cleanup();
                    it.remove();
                    break;
                }
            }
        }
    }

    // ==================== 存储兼容（0.5.3 StorageRegistry / 0.5.4a MaidStorageRegistry） ====================

    private static Ingredient leatherIngredient() {
        return Ingredient.of(Items.LEATHER);
    }

    /** 该位置是否为本体认可的女仆餐厅存储；不认可返回 null（异常同样返回 null）。 */
    private static IMaidStorage storageAt(ServerLevel level, BlockPos pos) {
        try {
            return MaidRestaurantCompat.storageAt(level, pos);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int countLeather(IMaidStorage storage, ServerLevel level, BlockPos pos, Ingredient leather) {
        try {
            return storage.count(level, pos, leather);
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 从本体存储中取出最多 {@code want} 个皮革并放入女仆背包。
     *
     * <p>不等价于旧 {@code MaidUtils.takeItem}：{@link IMaidStorage#beginExtract} 已经真从容器扣除，
     * 因此背包放不下的部分必须原路插回；仍插不回就就地掉落，绝不让物品凭空消失。
     * 返回实际进入背包的数量。
     */
    private static int takeLeatherFromStorage(ServerLevel level, BlockPos pos, IMaidStorage storage,
                                              IItemHandler maidInv, int want, Ingredient leather) {
        if (storage == null || maidInv == null || want <= 0) return 0;
        List<ItemStack> extracted;
        try {
            // 0.5.6 的抽取是「beginExtract → tick → result」状态机；OTC 存储是即时抽取，
            // 第一次 tick 就是 DONE。拿不到 DONE 说明这次没取成，必须 cancel 掉别留残留状态。
            IMaidStorage.Extraction extraction = storage.beginExtract(level, pos, leather, want);
            if (extraction == null) return 0;
            if (extraction.tick(level, null) != IMaidStorage.Extraction.Status.DONE) {
                extraction.cancel(level);
                return 0;
            }
            extracted = extraction.result();
        } catch (Throwable t) {
            Diag.warn("restock.extract_leather_fail", "[补货] 从存储抽取皮革失败 pos={}", pos, t);
            return 0;
        }
        if (extracted == null || extracted.isEmpty()) return 0;
        int moved = 0;
        // pos 是逻辑坐标：船上的容器要丢到「它在世界里的位置」，否则物品落在 plot 区，玩家拿不到
        BlockPos dropAt = SpaceUtil.worldPos(level, pos);
        for (ItemStack stack : extracted) {
            if (stack == null || stack.isEmpty()) continue;
            ItemStack remainder = ItemHandlerHelper.insertItemStacked(maidInv, stack, false);
            moved += stack.getCount() - remainder.getCount();
            if (remainder.isEmpty()) continue;
            try {
                ItemStack left = storage.insert(level, pos, remainder, false);
                if (!left.isEmpty()) {
                    net.minecraft.world.Containers.dropItemStack(level, dropAt.getX() + 0.5, dropAt.getY() + 1.0, dropAt.getZ() + 0.5, left);
                }
            } catch (Throwable t) {
                net.minecraft.world.Containers.dropItemStack(level, dropAt.getX() + 0.5, dropAt.getY() + 1.0, dropAt.getZ() + 0.5, remainder);
            }
        }
        return moved;
    }

    // ==================== 工具方法 ====================

    /** 若是 OTC 包装货架（ShelfBlock，含 papers 整数属性）返回该属性，否则 null（同时排除盘子架）。 */
    private static IntegerProperty papersProperty(BlockState state) {
        if (state == null) return null;
        // 货架判定与 papers 属性都走 Block 级缓存：这行在立方扫描里每格都要走一次。
        if (WorldScan.kind(state.getBlock()) != WorldScan.KIND_SHELF) return null; // PlateShelfBlock 不算货架
        return WorldScan.intProperty(state, "papers");
    }

    /** 把女仆背包里的皮革放进货架（写 papers 属性），照搬放回盘子架的逻辑，返回放入数量。 */
    private static int putLeatherToShelf(ServerLevel level, EntityMaid maid, BlockPos shelfPos) {
        IItemHandler maidInv = MaidUtils.getInventory(maid);
        if (maidInv == null) return 0;
        BlockState state = level.getBlockState(shelfPos);
        IntegerProperty prop = papersProperty(state);
        if (prop == null) return 0;
        int papers = (Integer) state.getValue(prop);
        int put = 0;
        for (int slot = 0; slot < maidInv.getSlots() && papers < MAX_SHELF_PAPERS; slot++) {
            ItemStack stack = maidInv.getStackInSlot(slot);
            ResourceLocation rl;
            if (stack.isEmpty() || (rl = BuiltInRegistries.ITEM.getKey(stack.getItem())) == null
                    || !rl.equals(LEATHER_ID)) continue;
            int toPut = Math.min(stack.getCount(), MAX_SHELF_PAPERS - papers);
            if (toPut <= 0) continue;
            // 先取后记账：只有真的抽出来才写货架计数，否则皮革没到手、货架数字先涨了
            ItemStack taken = maidInv.extractItem(slot, toPut, false);
            if (taken.isEmpty()) continue;
            int moved = taken.getCount();
            papers += moved;
            put += moved;
        }
        if (put > 0) {
            level.setBlock(shelfPos, state.setValue(prop, Integer.valueOf(papers)), 3);
            // 音效与手臂摇摆各自独立 try-catch，绝不能因播放失败中断补货或让任务残留（皮革已入货架）
            try {
                // OTC 货架放入皮革专用音效 bag_place，与玩家手动补货听感一致
                level.playSound(null, shelfPos, SOUND_BAG_PLACE, SoundSource.BLOCKS, 1.0f, 1.0f);
            } catch (Throwable t) {}
            try {
                maid.swing(InteractionHand.OFF_HAND);
            } catch (Throwable t) {}
        }
        return put;
    }

    // ==================== 任务数据 ====================

    private static class RestockTask {
        final BlockPos shelfPos;
        final BlockPos machinePos;
        final ResourceLocation dim;
        final WeakReference<EntityMaid> maidRef;
        final int need;
        final List<BlockPos> containerQueue;
        int state;
        long lastChange;
        boolean swungAtContainer; // 当前容器取物是否已摆过手臂（每个容器只摆一次，避免每tick取物多重摆臂）
        final long startTime;
        // 停滞检测：女仆“上次位置”和“上次移动时刻”。连续 STUCK_TIMEOUT tick 位置基本不变才判超时；
        // 移动期间（位置持续变化）不断刷新，长距离走路不会被误判超时。
        double lastX, lastY, lastZ;
        long lastMoveTick;
        private static final long STUCK_TIMEOUT = 100L; // 连续 5 秒不移动才超时
        private static final double MOVE_EPSILON = 0.03D; // 位移超过此值视为在移动

        RestockTask(BlockPos shelfPos, BlockPos machinePos, EntityMaid maid, int need, List<BlockPos> containers) {
            this.shelfPos = shelfPos;
            this.machinePos = machinePos;
            this.dim = maid.level().dimension().location();
            this.maidRef = new WeakReference<>(maid);
            this.need = need;
            this.containerQueue = new ArrayList<>(containers);
            this.state = STATE_GO_TO_CONTAINER;
            this.lastChange = maid.level().getGameTime();
            this.startTime = maid.level().getGameTime();
            this.lastX = maid.getX();
            this.lastY = maid.getY();
            this.lastZ = maid.getZ();
            this.lastMoveTick = maid.level().getGameTime();
            MaidUtils.setOccupied(maid, true);
        }

        /**
         * 停滞检测：女仆本拍相对上次记录是否在移动。在移动则刷新计时，返回 true；
         * 连续 STUCK_TIMEOUT tick 未移动返回 false（真正卡住，调用方应放弃当前容器/目标）。
         */
        boolean isMoving(EntityMaid maid, long now) {
            double dx = maid.getX() - lastX;
            double dy = maid.getY() - lastY;
            double dz = maid.getZ() - lastZ;
            if (dx * dx + dy * dy + dz * dz > MOVE_EPSILON * MOVE_EPSILON) {
                lastX = maid.getX();
                lastY = maid.getY();
                lastZ = maid.getZ();
                lastMoveTick = now;
                return true;
            }
            return now - lastMoveTick <= STUCK_TIMEOUT;
        }

        void cleanup() {
            EntityMaid maid = this.maidRef.get();
            if (maid != null) {
                try {
                    MaidUtils.resetMaidState(maid);
                } catch (Throwable t) {
                    Diag.warn("restock.reset_fail", "[补货] 清理时resetMaidState失败", t);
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
