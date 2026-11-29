package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.core.ModConstants;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import com.icewolf.maidrestaurant.business.block.entity.OrderClipBlockEntity;
import com.icewolf.maidrestaurant.business.config.AutomationConfig;
import com.icewolf.maidrestaurant.business.util.ItemStackUtils;
import com.icewolf.maidrestaurant.business.util.LogThrottle;
import com.icewolf.maidrestaurant.business.util.MaidChatBubbleHelper;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 玩家订单点单铃召唤侍者（玩家自动接单扩展）。
 *
 * <p><b>触发</b>：右键女仆餐厅本体的点单铃 {@code maid_restaurant:order_bell}。
 * 手持铃菜单（bell_menu）时放行本体 GUI，不接管。</p>
 *
 * <p><b>三道闸门</b>：全局 autoAccept、排班表自动接单、打单机 3 级解锁；
 * 铃 24 格内必须有一台激活打单机。同一个点单铃同时只允许一位侍者等单。</p>
 *
 * <p><b>流程</b>：从附近（不解除工作区/归家限制）召唤一名绑定该机器的空闲侍者走到铃边，
 * 到达后原地等单 5 秒（100 tick）；玩家右键侍者交一张该机器的玩家订单，
 * 订单进侍者背包，侍者走到该机器的空闲操作台槽 0 或空挂单夹落单，进入现有烹饪/打包/配送链。</p>
 *
 * <p><b>拒绝与不吞单</b>：交单时台夹都满 → 提示已满、订单不消耗、结束等待；
 * 订单机器与召唤机器不一致 → 拒绝；落单二次复核失败 → 订单掉在点单铃旁；
 * 玩家不交互 5 秒 → 静默结束，订单仍在玩家手里。所有状态写在女仆自己的 PersistentData，
 * 由 {@link MaidUtils#resetMaidState(EntityMaid)} 统一兜底清理。</p>
 */
@EventBusSubscriber(modid = MaidRestaurantBusiness.MOD_ID, bus = EventBusSubscriber.Bus.GAME)
public final class PlayerOrderBellBridge {

    private PlayerOrderBellBridge() {}

    // 点单铃与铃菜单：只用注册名识别，不 import 本体类（兼容 Connector/跨 loader）
    private static final ResourceLocation BELL_ID = ResourceLocation.fromNamespaceAndPath("maid_restaurant", "order_bell");
    private static final String BELL_MENU_PATH = "bell_menu";
    private static final int BELL_RANGE = 24;
    private static final long WAIT_TICKS = 100L;              // 5 秒等单
    private static final long TOTAL_TIMEOUT_TICKS = 1800L;    // 全程保底（含走路与落单）
    private static final double ARRIVE_DIST = 2.4D;
    private static final double MOVEMENT_SPEED = 0.4D;

    // 女仆 PersistentData 键（与 WalkInGreetBridge / OrderFetchBridge 完全隔离）
    private static final String TAG_MACHINE = "BusinessBellMachine";

    /**
     * 正在执行点单铃流程的侍者：uuid → 所在维度。
     *
     * <p>原来每 tick 调 {@code MaidUtils.getLoadedMaids(level)}（即 {@code getAllEntities()} 全量快照），
     * 只为在几百个实体里找身上带 {@link #TAG_MACHINE} 的那一两个侍者。改成注册表后每 tick 只查表里的
     * uuid；只有「本维度一条登记都没有」时（服务端重启 / 维度重载）才每 5 秒兜底重扫一次。
     * 重扫走 {@code level.getAllEntities()} 的维度快照，不做 AABB 空间查询：覆盖整个维度已加载实体，
     * 没有「只扫出生点附近」的范围限制，也不会触发 Sable 拒绝无限 AABB 查询（PR #3）那类问题。
     */
    private static final Map<UUID, ResourceKey<Level>> ACTIVE = new LinkedHashMap<UUID, ResourceKey<Level>>();
    private static final Map<ResourceKey<Level>, Long> LAST_RESCAN = new HashMap<ResourceKey<Level>, Long>();
    private static final long RESCAN_INTERVAL = 100L;

    private static final String TAG_BELL = "BusinessBellBellPos";
    private static final String TAG_STAGE = "BusinessBellStage";
    private static final String TAG_START = "BusinessBellStart";
    private static final String TAG_WAIT_SINCE = "BusinessBellWaitSince";
    private static final String TAG_ORDER_ID = "BusinessBellOrderId";
    private static final String TAG_TARGET = "BusinessBellTarget";
    private static final String TAG_TARGET_COUNTER = "BusinessBellTargetIsCounter";

    private static final int STAGE_TO_BELL = 0;
    private static final int STAGE_WAIT = 1;
    private static final int STAGE_PLACE = 2;

    // ===== 1. 右键点单铃：三闸门 + 单选侍者 + 召唤 =====

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        Level level = event.getLevel();
        if (level == null || level.isClientSide) {
            return;
        }
        BlockPos bell = event.getPos();
        if (!isOrderBell(level, bell)) {
            return;
        }
        // 铃菜单交给本体打开点单 GUI
        if (isBellMenu(event.getItemStack())) {
            return;
        }

        // 命中点单铃交互：取消本体摇铃的 PASS/SUCCESS 处理，改走本扩展
        event.setCanceled(true);
        event.setCancellationResult(InteractionResult.SUCCESS);

        Player player = event.getEntity();
        ServerLevel serverLevel = (ServerLevel) level;
        // 铃的动画与音效无条件播放（本体 animate() 内部就会播 ORDER_BELL 音效），
        // 后续无论召唤成功还是任一闸门拒绝，都保持本体右键铃的表现。
        animateBell(serverLevel, bell);
        if (!AutomationConfig.autoAccept) {
            actionBar(player, "message.business.bell.disabled", ChatFormatting.RED);
            return;
        }
        BlockPos machine = nearestActivatedMachine(serverLevel, bell);
        if (machine == null) {
            actionBar(player, "message.business.bell.no_machine", ChatFormatting.RED);
            return;
        }
        if (!MaidUtils.isScheduleBoardEnabled(serverLevel, machine, MaidUtils.SCHED_AUTO_ACCEPT)
                || !ProgressionManager.isAutoOrderUnlocked(serverLevel, machine)) {
            actionBar(player, "message.business.bell.disabled", ChatFormatting.RED);
            return;
        }
        // 用户口径：同一个点单铃只允许一位侍者处于等单状态（不同铃可各叫各的）
        if (hasWaitingMaid(serverLevel, bell)) {
            actionBar(player, "message.business.bell.busy", ChatFormatting.YELLOW);
            return;
        }

        BusinessManager manager = MaidRestaurantBusiness.getManager();
        boolean[] isCounter = new boolean[1];
        BlockPos landing = findLandingTarget(serverLevel, machine, manager, isCounter);
        if (landing == null) {
            // 召唤前就满：直接拒绝，避免女仆白跑一趟
            actionBar(player, "message.business.bell.full", ChatFormatting.RED);
            return;
        }

        EntityMaid maid = findCandidate(serverLevel, bell, machine, landing);
        if (maid == null) {
            actionBar(player, "message.business.bell.no_waiter", ChatFormatting.RED);
            return;
        }
        if (!summon(serverLevel, maid, bell, machine, landing, isCounter[0])) {
            actionBar(player, "message.business.bell.no_waiter", ChatFormatting.RED);
            return;
        }
        // 召唤成功不提示，保持交互沉浸感（只有失败才提示）
    }

    // ===== 2. 右键等单侍者：校验订单并交给侍者 =====

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        Level level = event.getLevel();
        if (level == null || level.isClientSide) {
            return;
        }
        if (!(event.getTarget() instanceof EntityMaid maid)) {
            return;
        }
        CompoundTag data = maid.getPersistentData();
        if (!data.contains(TAG_MACHINE) || data.getInt(TAG_STAGE) != STAGE_WAIT) {
            return;
        }
        Player player = event.getEntity();
        ItemStack held = event.getItemStack();

        // 只有手持订单才接管；其余交互（喂食、打开女仆 GUI 等）放行
        if (!isPlayerOrder(held)) {
            return;
        }
        event.setCanceled(true);
        event.setCancellationResult(InteractionResult.SUCCESS);

        ServerLevel serverLevel = (ServerLevel) level;
        BlockPos machine = BlockPos.of(data.getLong(TAG_MACHINE));
        BlockPos bell = BlockPos.of(data.getLong(TAG_BELL));
        CompoundTag orderTag = ItemStackUtils.getTag(held);
        String dim = orderTag != null ? orderTag.getString(ModConstants.NBT_MACHINE_DIM) : "";
        long packed = orderTag != null ? orderTag.getLong(ModConstants.NBT_MACHINE_POS) : Long.MIN_VALUE;
        if (packed != machine.asLong() || !dim.equals(serverLevel.dimension().location().toString())) {
            // 用户口径：错机器订单直接拒绝，不消耗
            actionBar(player, "message.business.bell.wrong_machine", ChatFormatting.RED);
            return;
        }

        boolean[] isCounter = new boolean[1];
        BlockPos landing = findLandingTarget(serverLevel, machine, MaidRestaurantBusiness.getManager(), isCounter);
        if (landing == null) {
            actionBar(player, "message.business.bell.full", ChatFormatting.RED);
            // 交单失败即结束本次等待，订单仍在玩家手里
            finish(serverLevel, maid, false);
            return;
        }

        IItemHandler inv = MaidUtils.getInventory(maid);
        if (inv == null || !hasFreeInventorySlot(maid)) {
            actionBar(player, "message.business.bell.bag_full", ChatFormatting.RED);
            finish(serverLevel, maid, false);
            return;
        }
        ItemStack one = held.copy();
        one.setCount(1);
        ItemStack remainder = ItemHandlerHelper.insertItemStacked(inv, one, false);
        if (!remainder.isEmpty()) {
            Block.popResource(serverLevel, maid.blockPosition(), remainder);
            actionBar(player, "message.business.bell.bag_full", ChatFormatting.RED);
            finish(serverLevel, maid, false);
            return;
        }
        held.shrink(1);

        data.putInt(TAG_STAGE, STAGE_PLACE);
        data.putLong(TAG_TARGET, landing.asLong());
        data.putBoolean(TAG_TARGET_COUNTER, isCounter[0]);
        data.putString(TAG_ORDER_ID, orderTag != null ? orderTag.getString(ModConstants.NBT_ORDER_ID) : "");
        data.remove(TAG_WAIT_SINCE);
        maid.swing(InteractionHand.OFF_HAND);
        // 交单成功不提示，保持交互沉浸感（只有失败才提示）
    }

    // ===== 3. 每 tick 推进（不走 10tick 调度，保证 WALK_TARGET 续约与 5s 计时准确） =====

    public static void tickActive(ServerLevel level) {
        try {
            BusinessManager manager = MaidRestaurantBusiness.getManager();
            ResourceKey<Level> dim = level.dimension();
            // 兜底重扫只在「本维度没有任何登记」时做：正常召唤由 summon() 直接写入注册表，
            // 不需要周期性把整个维度的实体过一遍；重启/维度重载后表为空时才会走到这里。
            if (!hasActiveIn(dim)) {
                long now = level.getGameTime();
                Long last = LAST_RESCAN.get(dim);
                if (last == null || now - last.longValue() >= RESCAN_INTERVAL) {
                    LAST_RESCAN.put(dim, Long.valueOf(now));
                    try {
                        rescanActive(level);
                    } catch (Throwable t) {
                        // 兜底扫描失败不能拖垮每 tick 的推进，也不能让堆栈每 tick 刷一次屏
                        if (LogThrottle.allow("bell_rescan:" + dim.location(), now, 1200L)) {
                            MaidRestaurantBusiness.LOGGER.warn("[点单铃] 维度 {} 兜底重扫失败", dim.location(), t);
                        }
                    }
                }
            }
            // 快照迭代：process 收尾会走 clearState → ACTIVE.remove，直接迭代会 CME
            for (Map.Entry<UUID, ResourceKey<Level>> entry : new ArrayList<>(ACTIVE.entrySet())) {
                if (!dim.equals(entry.getValue())) {
                    continue;
                }
                Entity entity = level.getEntity(entry.getKey());
                if (!(entity instanceof EntityMaid maid) || !maid.isAlive()
                        || !maid.getPersistentData().contains(TAG_MACHINE)) {
                    ACTIVE.remove(entry.getKey());
                    continue;
                }
                try {
                    process(serverTick(maid, level), maid, level, manager);
                } catch (Throwable t) {
                    MaidRestaurantBusiness.LOGGER.error("[点单铃] 侍者 {} 推进异常，结束任务", maid.getName().getString(), t);
                    abandon(level, maid);
                }
            }
        } catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.error("[点单铃] tickActive 异常", t);
        }
    }

    /** 按当前维度兜底重扫：把身上带 {@link #TAG_MACHINE} 的侍者补进注册表，并清掉已失效的条目。 */
    private static void rescanActive(ServerLevel level) {
        ResourceKey<Level> dim = level.dimension();
        for (Entity entity : level.getAllEntities()) {
            if (entity instanceof EntityMaid maid && maid.getPersistentData().contains(TAG_MACHINE)) {
                ACTIVE.put(maid.getUUID(), dim);
            }
        }
        ACTIVE.entrySet().removeIf(entry -> dim.equals(entry.getValue())
                && !(level.getEntity(entry.getKey()) instanceof EntityMaid maid
                     && maid.getPersistentData().contains(TAG_MACHINE)));
    }

    /** 本维度是否已有登记（有就不再做兜底全量扫描）。 */
    private static boolean hasActiveIn(ResourceKey<Level> dim) {
        for (ResourceKey<Level> key : ACTIVE.values()) {
            if (dim.equals(key)) {
                return true;
            }
        }
        return false;
    }

    /** 服务端启动时清空注册表：新服务端的 uuid 集合与旧存档无关。 */
    public static void clearRuntimeState() {
        ACTIVE.clear();
        LAST_RESCAN.clear();
    }

    /** TaskManager 的 heartbeat 用的字段是它自己的 currentTick，这里传一个明确值便于未来排查。 */
    private static long serverTick(EntityMaid maid, ServerLevel level) {
        long tick = level.getGameTime();
        TaskManager.getInstance().heartbeat(maid.getUUID(), tick);
        return tick;
    }

    private static void process(long now, EntityMaid maid, ServerLevel level, BusinessManager manager) {
        CompoundTag data = maid.getPersistentData();
        // TaskManager 已强制释放（超时/卡住）→ 状态兜底，绝不留下幽灵等单侍者
        if (!TaskManager.getInstance().hasMaidTask(maid.getUUID())) {
            abandon(level, maid);
            return;
        }
        if (data.contains(TAG_START) && now - data.getLong(TAG_START) > TOTAL_TIMEOUT_TICKS) {
            MaidRestaurantBusiness.LOGGER.warn("[点单铃] 侍者 {} 全程超时，结束任务", maid.getName().getString());
            abandon(level, maid);
            return;
        }

        int stage = data.getInt(TAG_STAGE);
        BlockPos bell = BlockPos.of(data.getLong(TAG_BELL));

        if (stage == STAGE_TO_BELL) {
            BlockPos stand = bellStandPos(level, bell);
            if (maid.distanceToSqr(stand.getX() + 0.5D, stand.getY(), stand.getZ() + 0.5D)
                    <= ARRIVE_DIST * ARRIVE_DIST) {
                data.putInt(TAG_STAGE, STAGE_WAIT);
                data.putLong(TAG_WAIT_SINCE, now);
                // 到达后原地待命：停导航并清掉 WALK_TARGET，防止本体常驻任务把侍者拉走。
                // 不摆臂：走到铃边只是「站好等单」，挥手没有对应动作，看起来像在乱比划。
                clearMovement(maid);
            } else {
                // 每 tick 续约 WALK_TARGET（限制/归家开关不动，严格只从附近走过来）
                MaidUtils.moveTo(maid, stand, MOVEMENT_SPEED);
            }
            return;
        }

        if (stage == STAGE_WAIT) {
            clearMovement(maid);
            long since = data.contains(TAG_WAIT_SINCE) ? data.getLong(TAG_WAIT_SINCE) : now;
            if (now - since > WAIT_TICKS) {
                // 玩家没交互：正常收尾，订单仍在玩家手里
                finish(level, maid, false);
            }
            return;
        }

        if (stage == STAGE_PLACE) {
            BlockPos target = BlockPos.of(data.getLong(TAG_TARGET));
            if (maid.distanceToSqr(target.getX() + 0.5D, target.getY(), target.getZ() + 0.5D)
                    > ARRIVE_DIST * ARRIVE_DIST) {
                MaidUtils.moveToSide(maid, target, MOVEMENT_SPEED);
                return;
            }
            if (placeOrder(level, maid, manager)) {
                finish(level, maid, true);
            } else {
                // 用户口径：落单最终失败，订单掉在点单铃旁（玩家容易发现）
                dropOrdersAtBell(level, maid, bell);
                finish(level, maid, false);
            }
        }
    }

    // ===== 4. 落单：操作台槽 0 优先，空挂单夹兜底；二次复核，绝不吞单 =====

    /** @return true=订单已落台/夹或已不在背包；false=仍持有订单且台夹都放不下 */
    private static boolean placeOrder(ServerLevel level, EntityMaid maid, BusinessManager manager) {
        CompoundTag data = maid.getPersistentData();
        BlockPos machine = BlockPos.of(data.getLong(TAG_MACHINE));
        IItemHandler inv = MaidUtils.getInventory(maid);
        if (inv == null) {
            return false;
        }
        String wantId = data.contains(TAG_ORDER_ID) ? data.getString(TAG_ORDER_ID) : null;
        ItemStack order = ItemStack.EMPTY;
        for (int i = 0; i < inv.getSlots(); i++) {
            ItemStack stack = inv.getStackInSlot(i);
            if (stack.isEmpty() || !isPlayerOrder(stack)) {
                continue;
            }
            if (wantId != null && !wantId.isEmpty()) {
                CompoundTag tag = ItemStackUtils.getTag(stack);
                if (!wantId.equals(tag != null ? tag.getString(ModConstants.NBT_ORDER_ID) : "")) {
                    continue;
                }
            }
            order = inv.extractItem(i, 1, false);
            if (!order.isEmpty()) {
                break;
            }
        }
        if (order.isEmpty()) {
            // 订单已被玩家取走，视为交接完成
            return true;
        }

        BlockPos target = BlockPos.of(data.getLong(TAG_TARGET));
        if (data.getBoolean(TAG_TARGET_COUNTER)) {
            if (OrderBridge.isCounterFree(level, target, manager)
                    && OrderBridge.putOrderIntoSlot0(level, target, order)) {
                afterPlace(level, maid, machine, target);
                return true;
            }
        } else if (level.getBlockEntity(target) instanceof OrderClipBlockEntity clip
                && clip.isEmpty() && clip.storeOne(order)) {
            afterPlace(level, maid, machine, target);
            return true;
        }

        // 锁定目标失效：重新找空台，再退空夹
        BlockPos free = OrderBridge.findNearestFreeCounter(
                level, machine, OrderBridge.scanCountersAround(level, machine), manager);
        if (free != null && OrderBridge.putOrderIntoSlot0(level, free, order)) {
            afterPlace(level, maid, machine, free);
            return true;
        }
        for (BlockPos clipPos : TaskManager.getInstance().getCachedEmptyClips(level, machine)) {
            if (level.getBlockEntity(clipPos) instanceof OrderClipBlockEntity clip
                    && clip.isEmpty() && clip.storeOne(order)) {
                afterPlace(level, maid, machine, clipPos);
                return true;
            }
        }

        // 全失败：先回背包（外层掉铃边兜底）
        ItemStack back = ItemHandlerHelper.insertItemStacked(inv, order, false);
        if (!back.isEmpty()) {
            Block.popResource(level, maid.blockPosition(), back);
        }
        return false;
    }

    private static void afterPlace(ServerLevel level, EntityMaid maid, BlockPos machine, BlockPos target) {
        level.playSound(null, target, SoundEvents.BOOK_PUT, SoundSource.BLOCKS, 0.8f, 1.0f);
        maid.swing(InteractionHand.OFF_HAND);
        // 立即让挂单夹/操作台候选缓存失效，进入现有取单入台 → 烹饪 → 打包 → 配送链
        OrderFetchBridge.invalidate(level, machine);
    }

    // ===== 5. 召唤、候选与收尾 =====

    private static boolean summon(ServerLevel level, EntityMaid maid, BlockPos bell, BlockPos machine,
                                  BlockPos landing, boolean asCounter) {
        BusinessManager manager = MaidRestaurantBusiness.getManager();
        long tick = manager != null ? manager.getTickCounter() : level.getGameTime();
        String taskId = TaskManager.getInstance().createTask(TaskManager.TYPE_BELL_ORDER, bell, machine);
        if (taskId == null || !TaskManager.getInstance().assignSpecificTask(maid.getUUID(), taskId)) {
            if (taskId != null) {
                TaskManager.getInstance().discardTask(taskId);
            }
            return false;
        }

        CompoundTag data = maid.getPersistentData();
        data.putLong(TAG_MACHINE, machine.asLong());
        data.putLong(TAG_BELL, bell.asLong());
        data.putLong(TAG_TARGET, landing.asLong());
        data.putBoolean(TAG_TARGET_COUNTER, asCounter);
        data.putInt(TAG_STAGE, STAGE_TO_BELL);
        data.putLong(TAG_START, level.getGameTime());
        data.remove(TAG_WAIT_SINCE);
        data.remove(TAG_ORDER_ID);

        ACTIVE.put(maid.getUUID(), level.dimension());
        MaidUtils.setOccupied(maid, true);
        MaidUtils.startTask(maid, machine, "bell_order", tick);
        // 立刻标成 IN_PROGRESS：走路 + 5s 等待期间由每 tick 心跳续命，
        // 否则 ASSIGNED 超时（默认 30s）会在女仆慢慢走过来时把任务抢先作废。
        TaskManager.getInstance().startInteraction(maid.getUUID());
        MaidUtils.moveTo(maid, bellStandPos(level, bell), MOVEMENT_SPEED);
        MaidChatBubbleHelper.onStateChanged(maid);
        return true;
    }

    private static EntityMaid findCandidate(ServerLevel level, BlockPos bell, BlockPos machine, BlockPos landing) {
        if (!MaidUtils.canAcceptWorker(level, machine)) {
            return null;
        }
        EntityMaid best = null;
        double bestDist = Double.MAX_VALUE;
        for (EntityMaid maid : level.getEntitiesOfClass(EntityMaid.class, new AABB(bell).inflate(BELL_RANGE))) {
            if (!maid.isAlive() || !MaidUtils.isWaiterMaid(maid)) {
                continue;
            }
            CompoundTag data = maid.getPersistentData();
            if (data.contains(TAG_MACHINE)) {
                continue;
            }
            if (MaidUtils.isOccupied(maid) || TaskManager.getInstance().hasMaidTask(maid.getUUID())) {
                continue;
            }
            // 执照店名白名单 = 与该打单机绑定
            if (!RestaurantOwner.canServe(level, maid, machine)) {
                continue;
            }
            // 只从附近走过来：铃、机器、落单点都必须落在女仆现有工作半径内，
            // 不碰 Home 开关、不调用 restrictTo(-1)，避免跨存档永久副作用。
            if (!MaidUtils.isWithinMaidRange(maid, bell, machine, landing)) {
                continue;
            }
            if (!hasFreeInventorySlot(maid)) {
                continue;
            }
            double d = maid.distanceToSqr(bell.getX() + 0.5D, bell.getY(), bell.getZ() + 0.5D);
            if (d < bestDist) {
                bestDist = d;
                best = maid;
            }
        }
        return best;
    }

    /** 选中落单点：有空操作台优先，否则锁一个空挂单夹；两者都无可则返回 null。 */
    private static BlockPos findLandingTarget(ServerLevel level, BlockPos machine, BusinessManager manager,
                                              boolean[] isCounter) {
        BlockPos free = OrderBridge.findNearestFreeCounter(
                level, machine, OrderBridge.scanCountersAround(level, machine), manager);
        if (free != null) {
            isCounter[0] = true;
            return free.immutable();
        }
        List<BlockPos> clips = TaskManager.getInstance().getCachedEmptyClips(level, machine);
        if (clips != null && !clips.isEmpty()) {
            BlockPos best = clips.get(0);
            double bestDist = machine.distSqr(best);
            for (BlockPos p : clips) {
                double d = machine.distSqr(p);
                if (d < bestDist) {
                    bestDist = d;
                    best = p;
                }
            }
            isCounter[0] = false;
            return best.immutable();
        }
        return null;
    }

    private static boolean hasWaitingMaid(ServerLevel level, BlockPos bell) {
        long key = bell.asLong();
        for (EntityMaid maid : MaidUtils.getLoadedMaids(level)) {
            CompoundTag data = maid.getPersistentData();
            if (data.contains(TAG_BELL) && data.getLong(TAG_BELL) == key) {
                return true;
            }
        }
        return false;
    }

    /** 把背包里剩余的本流程订单全部掉在点单铃旁边，绝不吞单。 */
    private static void dropOrdersAtBell(ServerLevel level, EntityMaid maid, BlockPos bell) {
        IItemHandler inv = MaidUtils.getInventory(maid);
        if (inv == null) {
            return;
        }
        for (int i = 0; i < inv.getSlots(); i++) {
            ItemStack stack = inv.getStackInSlot(i);
            if (stack.isEmpty() || !isPlayerOrder(stack)) {
                continue;
            }
            ItemStack dropped = inv.extractItem(i, stack.getCount(), false);
            if (!dropped.isEmpty()) {
                Block.popResource(level, bell.above(), dropped);
            }
        }
    }

    private static void finish(ServerLevel level, EntityMaid maid, boolean success) {
        // 无论是否落单成功都按「任务已处理完毕」收尾：等单超时、满载拒绝、错机器拒绝都是
        // 正常业务结束，走 failTask 会给铃位置登记 200tick 退避，玩家短时间内无法重新召唤。
        // 真正的异常（总超时 / 任务被强制释放 / 推进异常）才走 abandon → failTask。
        TaskManager.getInstance().completeTask(maid.getUUID());
        clearState(maid);
        MaidUtils.resetMaidState(maid);
    }

    private static void abandon(ServerLevel level, EntityMaid maid) {
        CompoundTag data = maid.getPersistentData();
        BlockPos bell = data.contains(TAG_BELL) ? BlockPos.of(data.getLong(TAG_BELL)) : maid.blockPosition();
        dropOrdersAtBell(level, maid, bell);
        TaskManager.getInstance().failTask(maid.getUUID(), "bell order abandoned");
        clearState(maid);
        MaidUtils.resetMaidState(maid);
    }

    private static void clearState(EntityMaid maid) {
        ACTIVE.remove(maid.getUUID());
        CompoundTag data = maid.getPersistentData();
        data.remove(TAG_MACHINE);
        data.remove(TAG_BELL);
        data.remove(TAG_STAGE);
        data.remove(TAG_START);
        data.remove(TAG_WAIT_SINCE);
        data.remove(TAG_ORDER_ID);
        data.remove(TAG_TARGET);
        data.remove(TAG_TARGET_COUNTER);
    }

    // ===== 6. 小工具 =====

    private static boolean isOrderBell(Level level, BlockPos pos) {
        Block block = level.getBlockState(pos).getBlock();
        return BELL_ID.equals(BuiltInRegistries.BLOCK.getKey(block));
    }

    private static boolean isBellMenu(ItemStack stack) {
        if (stack.isEmpty()) {
            return false;
        }
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return id != null && id.getNamespace().equals("maid_restaurant") && id.getPath().equals(BELL_MENU_PATH);
    }

    private static boolean isPlayerOrder(ItemStack stack) {
        if (stack.isEmpty()) {
            return false;
        }
        Item order = OtcCompat.ORDER();
        if (order == null || !stack.is(order)) {
            return false;
        }
        CompoundTag tag = ItemStackUtils.getTag(stack);
        return tag != null && tag.getBoolean(PlayerOrderManager.PLAYER_ORDER);
    }

    private static BlockPos nearestActivatedMachine(ServerLevel level, BlockPos bell) {
        BlockPos best = null;
        double bestDist = (double) BELL_RANGE * BELL_RANGE;
        for (BlockPos machine : ActivationCache.getActivatedMachines(level)) {
            double d = machine.distSqr(bell);
            if (d <= bestDist) {
                bestDist = d;
                best = machine;
            }
        }
        return best == null ? null : best.immutable();
    }

    /** 铃边站位：优先四个相邻空气格；都不可用就用铃本身（由导航自行找可达相邻格）。 */
    private static BlockPos bellStandPos(Level level, BlockPos bell) {
        int[][] around = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : around) {
            BlockPos p = bell.offset(d[0], 0, d[1]);
            if (level.getBlockState(p).isAir() && level.getBlockState(p.above()).isAir()) {
                return p;
            }
        }
        return bell;
    }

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

    private static void clearMovement(EntityMaid maid) {
        try {
            maid.getNavigation().stop();
        } catch (Throwable ignored) {
        }
        try {
            maid.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
            maid.getBrain().eraseMemory(MemoryModuleType.PATH);
            maid.getBrain().eraseMemory(MemoryModuleType.LOOK_TARGET);
        } catch (Throwable ignored) {
        }
    }

    /** 本体铃的动画方法名稳定（animate(Level)），反射调用，失败只记录不中断流程。 */
    private static void animateBell(ServerLevel level, BlockPos bell) {
        try {
            BlockEntity be = level.getBlockEntity(bell);
            if (be == null) {
                return;
            }
            java.lang.reflect.Method m = be.getClass().getMethod("animate", Level.class);
            m.invoke(be, level);
        } catch (Throwable ignored) {
            // 动画不是功能的一部分，静默降级
        }
    }

    private static void actionBar(Player player, String key, ChatFormatting color, Object... args) {
        player.displayClientMessage(Component.translatable(key, args).withStyle(color), true);
    }
}
