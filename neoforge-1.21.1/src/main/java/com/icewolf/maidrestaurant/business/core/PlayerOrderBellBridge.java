package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.TakeoutBoxBlockEntity;
import cn.breezeth.ordertocook.core.ModConstants;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import com.icewolf.maidrestaurant.business.block.entity.OrderClipBlockEntity;
import com.icewolf.maidrestaurant.business.config.AutomationConfig;
import com.icewolf.maidrestaurant.business.config.PerformanceConfig;
import com.icewolf.maidrestaurant.business.util.Diag;
import com.icewolf.maidrestaurant.business.util.ItemStackUtils;
import com.icewolf.maidrestaurant.business.util.MaidChatBubbleHelper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
    static final String TAG_MACHINE = "BusinessBellMachine";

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
    static final String TAG_STAGE = "BusinessBellStage";
    private static final String TAG_START = "BusinessBellStart";
    private static final String TAG_WAIT_SINCE = "BusinessBellWaitSince";
    private static final String TAG_ORDER_ID = "BusinessBellOrderId";
    private static final String TAG_STAND = "BusinessBellStand";
    static final String TAG_TARGET = "BusinessBellTarget";
    /** 没有空操作台时锁定的空挂单夹；有空台时为 null。 */
    static final String TAG_CLIP = "BusinessBellClip";

    private static final int STAGE_TO_BELL = 0;
    private static final int STAGE_WAIT = 1;
    static final int STAGE_PLACE = 2;
    /** 交单后原地播记单 + 收尾动画（播完才走向操作台）。 */
    static final int STAGE_GIVE_ANIM = 3;
    /** 等单超时后原地播收尾动画（播完再离开）。 */
    static final int STAGE_TIMEOUT_ANIM = 4;

    // 落单阶段的返回值：与 WalkInGreetBridge 同口径，不能把「改走另一台」当成失败。
    private static final int PLACE_DONE = 0;
    private static final int PLACE_NO_ORDER = 1;
    private static final int PLACE_REPATH = 2;
    private static final int PLACE_WAIT = 3;
    private static final long PLACE_WAIT_TICKS = 200L;

    /**
     * 落点组合：寻路目标永远是操作台；只有「没有空操作台」时才锁一个空挂单夹兜底。
     * 这与接 NPC 到店顾客的单完全一致——夹单也要先走到操作台。
     */
    private static final class Landing {
        final BlockPos counter;
        final BlockPos clip;

        Landing(BlockPos counter, BlockPos clip) {
            this.counter = counter;
            this.clip = clip;
        }
    }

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
        Landing landing = findLandingTarget(serverLevel, machine, manager);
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
        if (!summon(serverLevel, maid, bell, machine, landing)) {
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
        if (orderTag == null || orderTag.getString(ModConstants.NBT_ORDER_ID).isBlank()
                || packed != machine.asLong() || !dim.equals(serverLevel.dimension().location().toString())) {
            // 用户口径：错机器订单直接拒绝，不消耗
            actionBar(player, "message.business.bell.wrong_machine", ChatFormatting.RED);
            return;
        }

        Landing landing = findLandingTarget(serverLevel, machine, MaidRestaurantBusiness.getManager());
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
            // Only a copy was offered. The player still has the original.
            actionBar(player, "message.business.bell.bag_full", ChatFormatting.RED);
            finish(serverLevel, maid, false);
            return;
        }
        held.shrink(1);

        // 与接 NPC 到店顾客的单一致：交单后不直接操作 BlockEntity，
        // 而是进入落单阶段走到操作台；即使最终夹进挂单夹，寻路目标也仍是操作台。
        // 交单后先原地播完「记单 + 收尾」动画（约 1.85s），播完再进入落单阶段走向操作台
        data.putInt(TAG_STAGE, STAGE_GIVE_ANIM);
        data.putLong(TAG_TARGET, landing.counter.asLong());
        if (landing.clip != null) {
            data.putLong(TAG_CLIP, landing.clip.asLong());
        } else {
            data.remove(TAG_CLIP);
        }
        data.putString(TAG_ORDER_ID, orderTag.getString(ModConstants.NBT_ORDER_ID));
        data.remove(TAG_WAIT_SINCE);
        MaidTakeOrderState.beginWrite(maid);
        clearMovement(maid);
        // 玩家可能站在这里等了几十秒才交单：交单后重新给落单阶段计满 90 秒，
        // 否则「全程 1800tick」会在她走向操作台的路上到期，订单被当成 abandoned 掉回铃边。
        data.putLong(TAG_START, maid.tickCount);
        if (PerformanceConfig.debugPerformance) {
            Diag.flow("bell.submit", "[点单铃] 玩家交单成功 侍者={} 订单={} 寻路操作台={} 兜底挂单夹={}",
                    maid.getName().getString(), data.getString(TAG_ORDER_ID), landing.counter, landing.clip);
        }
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
                        Diag.warnEvery("bell.rescan:" + dim.location(), 1200L,
                                "[点单铃] 维度 {} 兜底重扫失败", dim.location(), t);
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
                    Diag.warnEvery("bell.waiter_advance", 600L, "[点单铃] 侍者 {} 推进异常，结束任务", maid.getName().getString(), t);
                    abandon(level, maid);
                }
            }
        } catch (Throwable t) {
            Diag.warnEvery("tick.bell", 1200L, "[点单铃] tickActive 异常", t);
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
        // 心跳必须写 TaskManager 自己的时钟：它按 currentTick - lastHeartbeat 判超时。
        // 以前传 level.getGameTime()，和 BusinessManager 的 tickCounter 差了几十万，
        // 日志里出现「最后心跳=-409382tick前」，超时判定完全失准。
        long tick = TaskManager.getInstance().getCurrentTick();
        TaskManager.getInstance().heartbeat(maid.getUUID(), tick);
        // 用女仆自身实体 tick 作为流程时钟：时间停止/冻结实体时 maid.tickCount 不增长，
        // 等单 5 秒、落单等待与全程超时都会随之冻结，不会在停止期间误超时
        return maid.tickCount;
    }

    private static void process(long now, EntityMaid maid, ServerLevel level, BusinessManager manager) {
        CompoundTag data = maid.getPersistentData();
        // TaskManager 已强制释放（超时/卡住）→ 状态兜底，绝不留下幽灵等单侍者
        if (!TaskManager.getInstance().hasMaidTask(maid.getUUID())) {
            abandon(level, maid);
            return;
        }
        if (data.contains(TAG_START) && data.getLong(TAG_START) > now) {
            data.putLong(TAG_START, now); // 实体重载导致 tickCount 回绕时重置基准
        }
        if (data.contains(TAG_START) && now - data.getLong(TAG_START) > TOTAL_TIMEOUT_TICKS) {
            Diag.flow("bell.timeout", "[点单铃] 侍者 {} 全程超时，结束任务", maid.getName().getString());
            abandon(level, maid);
            return;
        }

        int stage = data.getInt(TAG_STAGE);
        BlockPos bell = BlockPos.of(data.getLong(TAG_BELL));

        if (stage == STAGE_TO_BELL) {
            // 站位在召唤时算一次并缓存：bellStandPos 带可达性试算（A*），不能每 tick 重算
            BlockPos stand = data.contains(TAG_STAND) ? BlockPos.of(data.getLong(TAG_STAND)) : bellStandPos(level, maid, bell);
            if (!data.contains(TAG_STAND)) {
                data.putLong(TAG_STAND, stand.asLong());
            }
            if (SpaceUtil.distSqr(maid, stand)
                    <= ARRIVE_DIST * ARRIVE_DIST) {
                data.putInt(TAG_STAGE, STAGE_WAIT);
                data.putLong(TAG_WAIT_SINCE, now);
                // 到达后原地待命：停导航并清掉 WALK_TARGET，防止本体常驻任务把侍者拉走。
                // 不摆臂：走到铃边只是「站好等单」，挥手没有对应动作，看起来像在乱比划。
                clearMovement(maid);
                SpaceUtil.setLookTarget(maid, bell);
                // 到达铃边进入等单：掏出板、笔并循环等单动画（等玩家交单或 5 秒超时）
                MaidTakeOrderState.startBellWait(maid);
            } else {
                // 每 tick 续约 WALK_TARGET（限制/归家开关不动，严格只从附近走过来）
                MaidUtils.moveTo(maid, stand, MOVEMENT_SPEED);
            }
            return;
        }

        if (stage == STAGE_WAIT) {
            clearMovement(maid);
            long since = data.contains(TAG_WAIT_SINCE) ? data.getLong(TAG_WAIT_SINCE) : now;
            if (since > now) {
                since = now;
                data.putLong(TAG_WAIT_SINCE, now);
            }
            if (now - since > WAIT_TICKS) {
                // 玩家没交互：先原地播 0.45s 收尾动画，播完再离开，订单仍在玩家手里
                if (PerformanceConfig.debugPerformance) {
                    Diag.flow("bell.waiter_idle", "[点单铃] 侍者 {} 等单 5 秒无交互，播收尾后离开",
                            maid.getName().getString());
                }
                data.putInt(TAG_STAGE, STAGE_TIMEOUT_ANIM);
                MaidTakeOrderState.beginOutro(maid);
                clearMovement(maid);
            }
            return;
        }

        if (stage == STAGE_GIVE_ANIM) {
            clearMovement(maid);
            if (!MaidTakeOrderState.isActive(maid)) {
                // 记单 + 收尾播完 → 进入现有落单流程走向操作台
                data.putInt(TAG_STAGE, STAGE_PLACE);
            }
            return;
        }

        if (stage == STAGE_TIMEOUT_ANIM) {
            clearMovement(maid);
            if (!MaidTakeOrderState.isActive(maid)) {
                finish(level, maid, false);
            }
            return;
        }

        if (stage == STAGE_PLACE) {
            BlockPos machine = BlockPos.of(data.getLong(TAG_MACHINE));
            BlockPos counter = BlockPos.of(data.getLong(TAG_TARGET));
            // 寻路目标必须是操作台；目标消失就重新找一台，绝不因为曾是挂单夹而原地落单。
            if (!(level.getBlockEntity(counter) instanceof TakeoutBoxBlockEntity)) {
                // 换台也必须落在女仆工作半径内（范围外目标车万女仆不会走）
                BlockPos alt = nearestCounterInRange(OrderBridge.scanCountersAround(level, machine), machine, maid);
                if (alt != null) {
                    counter = alt.immutable();
                    data.putLong(TAG_TARGET, counter.asLong());
                    data.remove(TAG_CLIP);
                    data.remove(TAG_WAIT_SINCE);
                    return;
                }
                waitOrDrop(level, maid, data, now, "操作台");
                return;
            }
            // 每 tick 续约 WALK_TARGET：本体 MaidAwaitTask / MaidNodeEvaluator 会清限制外目标，
            // 只写一次会在长距离路上被抹掉，女仆站在原地不动。
            if (SpaceUtil.distSqr(maid, counter)
                    > ARRIVE_DIST * ARRIVE_DIST) {
                MaidUtils.moveTo(maid, counter, MOVEMENT_SPEED);
                return;
            }
            int result = placeOrder(level, maid, manager);
            if (result == PLACE_DONE || result == PLACE_NO_ORDER) {
                finish(level, maid, true);
            } else if (result == PLACE_REPATH) {
                // placeOrder 已把目标改到另一台空台并写回 WALK_TARGET 的下一轮目标，本轮不再处理
                return;
            } else {
                waitOrDrop(level, maid, data, now, "空操作台或空挂单夹");
            }
        }
    }

    // ===== 4. 落单：已走到操作台，直接放台优先，没空台才夹入挂单夹；二次复核，绝不吞单 =====

    /** @return {@link #PLACE_DONE}/{@link #PLACE_NO_ORDER}/{@link #PLACE_REPATH}/{@link #PLACE_WAIT} */
    private static int placeOrder(ServerLevel level, EntityMaid maid, BusinessManager manager) {
        CompoundTag data = maid.getPersistentData();
        BlockPos machine = BlockPos.of(data.getLong(TAG_MACHINE));
        IItemHandler inv = MaidUtils.getInventory(maid);
        if (inv == null) {
            return PLACE_WAIT;
        }
        String wantId = data.contains(TAG_ORDER_ID) ? data.getString(TAG_ORDER_ID) : null;
        ItemStack order = extractPlayerOrder(inv, wantId);
        if (order.isEmpty()) {
            // 订单已被玩家取走，视为交接完成
            return PLACE_NO_ORDER;
        }

        BlockPos counter = BlockPos.of(data.getLong(TAG_TARGET));
        if (PerformanceConfig.debugPerformance) {
            BlockEntity targetBe = level.getBlockEntity(counter);
            Diag.flow("bell.place_try", "[点单铃] 落单尝试 订单={} 操作台={} 目标方块={} 兜底挂单夹={}",
                    wantId, counter, targetBe == null ? "无" : targetBe.getClass().getSimpleName(),
                    data.contains(TAG_CLIP) ? BlockPos.of(data.getLong(TAG_CLIP)) : "无");
        }
        // 1) 走到的操作台仍空闲：直接放槽 0（与接 NPC 到店顾客的单一致）
        OrderSlots slots = OrderSlots.snapshot(level, data);
        if (slots.available(counter) && OrderBridge.isCounterFree(level, counter, manager)
                && OrderBridge.putOrderIntoSlot0(level, counter, order)) {
            data.remove(TAG_CLIP);
            afterPlace(level, maid, machine, counter);
            return PLACE_DONE;
        }
        // 2) 当前台被占：找另一台空台；够近直接放，较远则改走过去下轮再放
        // 2) 当前台被占：找另一台空台（只取落在女仆工作半径内的，避免换到走不到的空台原地站死）
        BlockPos free = OrderBridge.findNearestFreeCounter(
                level, machine, OrderBridge.scanCountersAround(level, machine), slots, maid);
        if (free != null) {
            double d = SpaceUtil.distSqr(maid, free);
            if (d <= ARRIVE_DIST * ARRIVE_DIST
                    && OrderBridge.putOrderIntoSlot0(level, free, order)) {
                data.putLong(TAG_TARGET, free.asLong());
                data.remove(TAG_CLIP);
                afterPlace(level, maid, machine, free);
                return PLACE_DONE;
            }
            // 空台较远：订单先回背包，收尾收敛到 resetMaidState，下一 tick 从新目标续约
            returnOrderToBag(level, inv, order, maid.blockPosition());
            data.putLong(TAG_TARGET, free.asLong());
            data.remove(TAG_CLIP);
            data.remove(TAG_WAIT_SINCE);
            return PLACE_REPATH;
        }
        // 3) 没有空台：才降级夹进空挂单夹（锁定的优先，缓存可能过期时用 ClipIndex 实时补）
        if (storeInClip(level, machine, data, order, slots)) {
            afterPlace(level, maid, machine, BlockPos.of(data.getLong(TAG_CLIP)));
            return PLACE_DONE;
        }
        // 先回背包，由上层决定等待还是掉铃边，绝不吞单
        returnOrderToBag(level, inv, order, maid.blockPosition());
        if (PerformanceConfig.debugPerformance) {
            Diag.flow("bell.place_fail", "[点单铃] 落单兜底全失败 侍者={} 订单={} 空夹数={}",
                    maid.getName().getString(), wantId,
                    TaskManager.getInstance().getCachedEmptyClips(level, machine).size());
        }
        return PLACE_WAIT;
    }

    /** 优先锁定的空挂单夹，其次打单机附近任意实时空夹；成功返回 true。 */
    private static boolean storeInClip(ServerLevel level, BlockPos machine, CompoundTag data, ItemStack order, OrderSlots slots) {
        if (data.contains(TAG_CLIP)) {
            BlockPos locked = BlockPos.of(data.getLong(TAG_CLIP));
            if (slots.available(locked) && level.getBlockEntity(locked) instanceof OrderClipBlockEntity clip
                    && clip.isEmpty() && clip.storeOne(order)) {
                return true;
            }
        }
        java.util.Set<BlockPos> candidates = new java.util.LinkedHashSet<BlockPos>(
                TaskManager.getInstance().getCachedEmptyClips(level, machine));
        int flat = com.icewolf.maidrestaurant.business.config.PerformanceConfig.dishScanRange;
        for (BlockPos indexed : ClipIndex.get(level)) {
            if (indexed.distSqr(machine) <= (long) flat * flat + 64L) {
                candidates.add(indexed);
            }
        }
        for (BlockPos clipPos : candidates) {
            if (slots.available(clipPos) && level.getBlockEntity(clipPos) instanceof OrderClipBlockEntity clip
                    && clip.isEmpty() && clip.storeOne(order)) {
                data.putLong(TAG_CLIP, clipPos.asLong());
                return true;
            }
        }
        return false;
    }

    /** 订单放回女仆背包；背包放不下则掉在指定位置。 */
    private static void returnOrderToBag(ServerLevel level, IItemHandler inv, ItemStack order, BlockPos dropPos) {
        ItemStack back = ItemHandlerHelper.insertItemStacked(inv, order, false);
        if (!back.isEmpty()) {
            net.minecraft.world.Containers.dropItemStack(level, dropPos.getX(), dropPos.getY(), dropPos.getZ(), back);
        }
    }

    /** 台夹暂时都满：原地等待重试，超时才把订单掉回铃边（与等单 5 秒语义分开）。 */
    private static void waitOrDrop(ServerLevel level, EntityMaid maid,
                                   CompoundTag data, long now, String what) {
        maid.getNavigation().stop();
        if (!data.contains(TAG_WAIT_SINCE) || data.getLong(TAG_WAIT_SINCE) > now) {
            data.putLong(TAG_WAIT_SINCE, now);
            return;
        }
        if (now - data.getLong(TAG_WAIT_SINCE) <= PLACE_WAIT_TICKS) {
            return;
        }
        if (PerformanceConfig.debugPerformance) {
            Diag.flow("bell.wait_timeout", "[点单铃] 侍者 {} 等待{}超时，订单掉回铃边",
                    maid.getName().getString(), what);
        }
        cancelPending(level, maid, data);
        finish(level, maid, false);
    }

    /** 从操作台列表里取离 center 最近的一台。 */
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

    /** 从挂单夹列表里取离 center 最近的一个。 */
    private static BlockPos nearestTo(List<BlockPos> list, BlockPos center) {
        if (list == null || list.isEmpty()) {
            return null;
        }
        BlockPos best = list.get(0);
        double bestDist = center.distSqr(best);
        for (BlockPos p : list) {
            double d = center.distSqr(p);
            if (d < bestDist) {
                bestDist = d;
                best = p;
            }
        }
        return best.immutable();
    }

    private static void afterPlace(ServerLevel level, EntityMaid maid, BlockPos machine, BlockPos target) {
        level.playSound(null, target, SoundEvents.BOOK_PUT, SoundSource.BLOCKS, 0.8f, 1.0f);
        maid.swing(InteractionHand.OFF_HAND);
        // 立即让挂单夹/操作台候选缓存失效，进入现有取单入台 → 烹饪 → 打包 → 配送链
        OrderFetchBridge.invalidate(level, machine);
    }

    // ===== 5. 召唤、候选与收尾 =====

    private static boolean summon(ServerLevel level, EntityMaid maid, BlockPos bell, BlockPos machine,
                                  Landing landing) {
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
        data.putLong(TAG_TARGET, landing.counter.asLong());
        if (landing.clip != null) {
            data.putLong(TAG_CLIP, landing.clip.asLong());
        } else {
            data.remove(TAG_CLIP);
        }
        data.putInt(TAG_STAGE, STAGE_TO_BELL);
        data.putLong(TAG_START, maid.tickCount);
        data.remove(TAG_WAIT_SINCE);
        data.remove(TAG_ORDER_ID);
        // 站位只算一次（含可达性试算），站到铃边前不重复寻路
        BlockPos bellStand = bellStandPos(level, maid, bell);
        data.putLong(TAG_STAND, bellStand.asLong());

        ACTIVE.put(maid.getUUID(), level.dimension());
        MaidUtils.setOccupied(maid, true);
        MaidUtils.startTask(maid, machine, "bell_order", tick);
        // 立刻标成 IN_PROGRESS：走路 + 5s 等待期间由每 tick 心跳续命，
        // 否则 ASSIGNED 超时（默认 30s）会在女仆慢慢走过来时把任务抢先作废。
        TaskManager.getInstance().startInteraction(maid.getUUID());
        MaidUtils.moveTo(maid, bellStand, MOVEMENT_SPEED);
        MaidChatBubbleHelper.onStateChanged(maid);
        return true;
    }

    private static EntityMaid findCandidate(ServerLevel level, BlockPos bell, BlockPos machine, Landing landing) {
        EntityMaid best = null;
        double bestDist = Double.MAX_VALUE;
        StringBuilder skipped = com.icewolf.maidrestaurant.business.config.PerformanceConfig.debugPerformance
                ? new StringBuilder() : null;
        for (EntityMaid maid : level.getEntitiesOfClass(EntityMaid.class, SpaceUtil.worldBox(level, bell, BELL_RANGE))) {
            if (!maid.isAlive() || !MaidUtils.isWaiterMaid(maid)) {
                continue;
            }
            CompoundTag data = maid.getPersistentData();
            boolean hasTask;
            try {
                hasTask = TaskManager.getInstance().hasMaidTask(maid.getUUID());
            } catch (Throwable t) {
                hasTask = false;
            }
            if (data.contains(TAG_MACHINE)) {
                // 铃流程标记 = 她正站在铃边等玩家点单（TaskManager 心跳每 tick 续着）。
                // 绝不能在这里清理：0.3.1 实测误把等单/洗碗中的侍者判成「幽灵」failTask，
                // 结果订单交不出去、还被告知没有空闲侍者。只有任务确实已不存在时才收残留标记。
                if (hasTask) {
                    if (skipped != null) skipped.append(maid.getName().getString()).append("=等待中;");
                    continue;
                }
                releaseStaleBellState(maid);
            }
            if (MaidUtils.isOccupied(maid) || hasTask) {
                // 同上：判据必须带上 TaskManager，否则正在执行 dishwashing/bell_order 的女仆
                // 会因为「没有 PersistentData 营业标记」被误清（实测 failTask 杀掉活跃洗碗任务）。
                if (hasTask || MaidUtils.hasActualWorkSignal(maid, level, true)) {
                    if (skipped != null) skipped.append(maid.getName().getString()).append("=有在制任务;");
                    continue;
                }
                releaseStaleBellState(maid);
            }
            // 执照店名白名单 = 与该打单机绑定
            if (!RestaurantOwner.canServe(level, maid, machine)) {
                if (skipped != null) skipped.append(maid.getName().getString()).append("=店名不符;");
                continue;
            }
            // 只从附近走过来：铃、机器、落单点都必须落在女仆现有工作半径内，
            // 不碰 Home 开关、不调用 restrictTo(-1)，避免跨存档永久副作用。
            if (!MaidUtils.isWithinMaidRange(maid, bell, machine, landing.counter, landing.clip)) {
                if (skipped != null) skipped.append(maid.getName().getString()).append("=超出范围;");
                continue;
            }
            if (!hasFreeInventorySlot(maid)) {
                if (skipped != null) skipped.append(maid.getName().getString()).append("=背包满;");
                continue;
            }
            double d = SpaceUtil.distSqr(maid, bell);
            if (d < bestDist) {
                bestDist = d;
                best = maid;
            }
        }
        if (best == null && skipped != null && skipped.length() > 0) {
            Diag.flow("bell.no_candidate", "[点单铃] 找不到候选侍者：{}", skipped.toString());
        }
        return best;
    }

    /**
     * 清掉「流程已结束但标记残留」的侍者，让她可以立刻被下一次敲铃选中。
     *
     * <p><b>绝不调用 failTask</b>：只清标记与占用位，TaskManager 里的任务由它自己的心跳/超时
     * 自愈负责。0.3.1 在这里 failTask 把正在等单的 bell_order 和正在执行的 dishwashing
     * 一起杀掉，玩家看到「订单交不出去 + 没有空闲侍者」。调用方必须先确认
     * {@code !hasMaidTask}，才能走到这里。
     */
    private static void releaseStaleBellState(EntityMaid maid) {
        ACTIVE.remove(maid.getUUID());
        MaidUtils.setOccupied(maid, false);
        MaidUtils.resetMaidState(maid);
    }

    /**
     * 选落点，与接 NPC 到店顾客的单同一口径：
     * <ol>
     *   <li>必须有操作台（没有操作台就不召唤）；</li>
     *   <li>有空操作台 → 走那台，直接放台；</li>
     *   <li>没有空台但有空挂单夹 → <b>仍走到最近的操作台</b>，到位后再夹单；</li>
     *   <li>台夹都满 → 返回 null，拒绝召唤/交单。</li>
     * </ol>
     */
    private static Landing findLandingTarget(ServerLevel level, BlockPos machine, BusinessManager manager) {
        List<BlockPos> counters = OrderBridge.scanCountersAround(level, machine);
        if (counters.isEmpty()) {
            return null;
        }
        OrderSlots slots = OrderSlots.snapshot(level, null);
        BlockPos free = OrderBridge.findNearestFreeCounter(level, machine, counters, slots);
        if (free != null) {
            return new Landing(free.immutable(), null);
        }
        // 没有空台：寻路目标仍是一台操作台，挂单夹只是到位后的兜底落点。
        BlockPos counter = nearestCounter(counters, machine);
        if (counter == null) {
            return null;
        }
        java.util.Set<BlockPos> candidates = new java.util.LinkedHashSet<BlockPos>(
                TaskManager.getInstance().getCachedEmptyClips(level, machine));
        int flat = com.icewolf.maidrestaurant.business.config.PerformanceConfig.dishScanRange;
        for (BlockPos indexed : ClipIndex.get(level)) {
            if (indexed.distSqr(machine) <= (long) flat * flat + 64L) {
                candidates.add(indexed);
            }
        }
        List<BlockPos> emptyClips = new ArrayList<BlockPos>();
        for (BlockPos p : candidates) {
            if (slots.freeClip(level, p)) {
                emptyClips.add(p);
            }
        }
        BlockPos clip = nearestTo(emptyClips, counter);
        return clip == null ? null : new Landing(counter, clip);
    }

    private static boolean hasWaitingMaid(ServerLevel level, BlockPos bell) {
        long key = bell.asLong();
        for (EntityMaid maid : MaidUtils.getLoadedMaids(level)) {
            CompoundTag data = maid.getPersistentData();
            int stage = data.getInt(TAG_STAGE);
            if (data.contains(TAG_BELL) && (stage == STAGE_WAIT || stage == STAGE_GIVE_ANIM
                    || stage == STAGE_TIMEOUT_ANIM) && data.getLong(TAG_BELL) == key) {
                return true;
            }
        }
        return false;
    }

    private static ItemStack extractPlayerOrder(IItemHandler inv, String id) {
        if (inv == null || id == null || id.isBlank()) return ItemStack.EMPTY;
        for (int i = 0; i < inv.getSlots(); i++) {
            ItemStack stack = inv.getStackInSlot(i);
            if (isPlayerOrder(stack) && OrderIdentity.matches(id, ItemStackUtils.getTag(stack))) {
                return inv.extractItem(i, 1, false);
            }
        }
        return ItemStack.EMPTY;
    }

    static void cancelPending(ServerLevel level, EntityMaid maid, CompoundTag data) {
        ACTIVE.remove(maid.getUUID());
        int cancelStage = data.getInt(TAG_STAGE);
        if (cancelStage != STAGE_PLACE && cancelStage != STAGE_GIVE_ANIM) return;
        ItemStack order = extractPlayerOrder(MaidUtils.getInventory(maid), data.getString(TAG_ORDER_ID));
        if (order.isEmpty()) return;
        BlockPos bell = BlockPos.of(data.getLong(TAG_BELL));
        if (data.contains(TAG_BELL) && level.hasChunkAt(bell) && isOrderBell(level, bell)) {
            BlockPos pos = SpaceUtil.worldPos(level, bell);
            net.minecraft.world.Containers.dropItemStack(level, pos.getX(), pos.getY() + 1, pos.getZ(), order);
        } else {
            net.minecraft.world.Containers.dropItemStack(level, maid.getX(), maid.getY(), maid.getZ(), order);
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
        if (PerformanceConfig.debugPerformance) {
            Diag.flow("bell.abandon", "[点单铃] abandon 侍者={} 阶段={} 落点={} 订单={}",
                    maid.getName().getString(), data.getInt(TAG_STAGE),
                    data.contains(TAG_TARGET) ? BlockPos.of(data.getLong(TAG_TARGET)) : "无",
                    data.getString(TAG_ORDER_ID));
        }
        cancelPending(level, maid, data);
        TaskManager.getInstance().failTask(maid.getUUID(), "bell order abandoned");
        clearState(maid);
        MaidUtils.resetMaidState(maid);
    }

    private static void clearState(EntityMaid maid) {
        MaidTakeOrderState.stop(maid);
        ACTIVE.remove(maid.getUUID());
        CompoundTag data = maid.getPersistentData();
        data.remove(TAG_MACHINE);
        data.remove(TAG_BELL);
        data.remove(TAG_STAGE);
        data.remove(TAG_START);
        data.remove(TAG_WAIT_SINCE);
        data.remove(TAG_ORDER_ID);
        data.remove(TAG_TARGET);
        data.remove(TAG_CLIP);
        data.remove(TAG_STAND);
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
    /**
     * 铃边站位：候选四向相邻 → 四角，要求「可站（脚下有支撑、脚与头两格无碰撞）+ 女仆寻路可达」；
     * 全都不行就退回铃本身（原行为，由导航自行找相邻可达格）。
     */
    private static BlockPos bellStandPos(ServerLevel level, EntityMaid maid, BlockPos bell) {
        int[][] around = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
        for (int[] d : around) {
            BlockPos p = bell.offset(d[0], 0, d[1]);
            if (!MaidUtils.isWithinMaidRange(maid, p) || !MaidUtils.isStandable(level, p)) {
                continue;
            }
            if (MaidUtils.canPathTo(level, maid, p)) {
                return p.immutable();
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
            // 不擦 LOOK_TARGET：站铃边等待时由到达分支设成盯铃，擦掉会变回看别处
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
    }}
