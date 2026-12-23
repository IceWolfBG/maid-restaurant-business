package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.OrderMachineBlockEntity;
import cn.breezeth.ordertocook.block.entity.TakeoutBoxBlockEntity;
import cn.breezeth.ordertocook.core.ModConstants;
import cn.breezeth.ordertocook.item.OrderItem;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.block.entity.OrderClipBlockEntity;
import com.icewolf.maidrestaurant.business.config.AutomationConfig;
import com.icewolf.maidrestaurant.business.config.PerformanceConfig;
import com.icewolf.maidrestaurant.business.util.Diag;
import com.icewolf.maidrestaurant.business.util.ItemStackUtils;
import com.mastermarisa.maid_restaurant.core.plan.MaidSupplySource;
import com.mastermarisa.maid_restaurant.core.plan.SupplyTarget;
import com.mastermarisa.maid_restaurant.core.request.CookingRequest;
import com.mastermarisa.maid_restaurant.core.request.CookingRequestBus;
import com.mastermarisa.maid_restaurant.core.request.RequestPool;
import com.mastermarisa.maid_restaurant.core.tree.Progress;
import com.mastermarisa.maid_restaurant.core.tree.RecipeNode;
import com.mastermarisa.maid_restaurant.core.world.MaidWorldView;
import com.mastermarisa.maid_restaurant.data.restaurant.RestaurantKey;
import com.mastermarisa.maid_restaurant.utils.ChatBubbleUtil;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * OTC 订单 → 女仆餐厅 0.5.x 烹饪请求的派发器。
 *
 * <p><b>活源只有两处</b>：{@code 操作台槽 0 的顾客订单} 与 {@code 挂单夹上的预约单}。
 * 打单机内部的订单不直接下厨——它先由 {@link OrderFetchBridge} 搬进操作台，主厨只认操作台上的单。
 *
 * <p><b>落点（D12）</b>：操作台订单 → 这张操作台自身（OTC 打包时就从这里取）；挂单夹 → 24 格内最近的冰箱。
 * 落点通过 {@link OtcStorages#applyServingZone} 临时顶掉主厨的备餐区，请求结束（宽限
 * 后立刻原样还原（不再留宽限窗口），不会改掉玩家自己划的备餐区，也不会影响本体自己的烹饪任务。
 *
 * <p><b>派发规则</b>：
 * <ol>
 *   <li><b>按台统计</b>：缺口 = 订单需求 − 本台槽 1..12 的成品 − 共享冰箱池（多张单按台顺序依次扣减）
 *       − 已派未完成的份数。不再用「打单机为中心的全局成品总数」，避免多张单共用同一个数字
 *       （两台台各缺 1 份时谁都判成“够了”）。</li>
 *   <li><b>成品直取优先</b>：这位厨师的<b>执照储存区 + 随身</b>里已经有这道菜的成品时，派一条
 *       「叶子根节点」请求，交给本体 {@code NodePlanner} 解析成 {@code Resolution.Fetch}
 *       （{@code MaidGatherMaterialTask} 取货 → {@code MaidStoreDishTask} 落台/冰箱）。
 *       这条路径<b>不开火、不需要工作区、也不需要厨具</b>——本体自己点菜就是这个顺序
 *       （{@code resolve} 先 {@code fetch} 再找配方）。这也是「储存区有熟猪排、但没划工作区也能出单」的唯一正确解法。
 *       直取计数必须排除已经作为「已有成品」算过缺口的容器（本台 + 24 格内冰箱），否则会出现
 *       「冰箱取 → 放回冰箱」的无限空转。</li>
 *   <li><b>能做的先派</b>：同一张单的多道菜先按「直取 &gt; 能做 &gt; 有厨具 &gt; 开火次数少」排序再入池。
 *       本体 {@code RequestPool.claim} 是 FIFO，入池顺序就是主厨认领顺序——先派做不了的菜会把主厨卡死，
 *       后面的菜永远轮不到。做不了的菜每台每轮最多留 <b>1 条</b>「提示用」请求，让本体弹缺料/缺厨具气泡。</li>
 *   <li><b>按成品撤销</b>：某道菜的成品已经够了（玩家手动补齐、或上一单剩的），把<b>还没下锅</b>
 *       （未被主厨认领）的请求撤掉；<b>已下锅的保留</b>，让主厨把手上的那份做完，多的成品留在台/冰箱给下一单。</li>
 *   <li><b>账本落盘</b>：{@link CookingLedger} 随存档保存「请求 id → 来源/菜品/份数」。退出重进后池里的请求还在、
 *       账本也还在，不会把同一张单再派一遍（这是上一版任务量翻倍的根因）。</li>
 * </ol>
 *
 * <p>开关：{@code automation.toml -> autoPreCooking}（挂单夹线）与排班表「自动烹饪」（操作台线），
 * 两者都还受打单机等级解锁约束。
 */
public final class CookingDispatcher {

    /**
     * 每台打单机单轮在途请求的<b>硬上限</b>。
     *
     * <p>实际上限是 {@code min(本值, 厨师数)}：0.2.4-fix3 的「一个厨师一次只发布一个任务，
     * 上次任务不做完不发布下一个」口径。之前直接拿 12 当上限，等于允许把整单所有菜一次性
     * 全塞进请求池，3 位主厨也会挂出 5 条以上的任务 → 料没补却越派越多。
     */
    private static final int MAX_REQUESTS_PER_MACHINE = 12;

    /** 某来源某道菜「确定做不出来」（没配方/物品未注册）后多久不再重算（避免每 10 tick 全店扫一遍配方）。 */
    private static final long COOK_FAIL_COOLDOWN = 200L;

    /**
     * 某来源某道菜「缺料/缺厨具」后多久不再重算。
     *
     * <p>沿用 0.2.4-fix3 的 {@code insufficientIngredientsCooldown = 100 tick}：缺料时每 10 tick
     * 重新给每位厨师摊一遍配方树 + 遍历他全部储存容器，纯属白烧 CPU；补料最迟 5 秒后就会重新判定。
     * 「厨师都在忙」不走这个冷却——那只是等人，不是等料。
     */
    private static final long INGREDIENT_COOLDOWN = 100L;

    /**
     * 请求从本体请求池里消失后，账本还要保留多少 tick 再收账。
     *
     * <p>本体 {@code submit()} 一提交，请求立刻从池里消失，但女仆还要走过去把成品放上台/进冰箱；
     * 这段时间占用先别还给「还没下锅的」下一道菜，避免刚落位就多派一份。
     * 40 tick = 2 秒，足够一次搬运；搬运更慢时厨师本人也在忙（{@code hasMaidTask}），不会真的重派。
     */
    private static final long POOL_GONE_GRACE = 40L;

    /** {@link #pickDish} 的失败类型：决定要不要给「这道菜」加 {@link #INGREDIENT_COOLDOWN}。 */
    private static final int SKIP_NONE = 0;
    private static final int SKIP_BUSY = 1;
    private static final int SKIP_NO_TOOL = 2;
    private static final int SKIP_NO_MATERIAL = 3;

    /** RestaurantKey 解析结果缓存时长（执照不会频繁换；玩家换执照 2 秒内生效）。 */
    private static final long KEY_CACHE_TICKS = 40L;

    /** 一条未下锅的请求最多挂多久（无人认领则撤回并冷却），避免空烧食材。 */
    private static final long ENTRY_TIMEOUT = 6000L;

    /** 超时撤回后，同一来源同一道菜多久内不再重试。 */
    private static final long RETRY_COOLDOWN = 6000L;

    /**
     * 本体请求池变更事件（入池/认领/提交/取消/cleanup 都会同步 post）的即时回调：
     * 立刻按当前的池归属重算「该顶的顶、该还的还」，不再等 10 tick 轮询，
     * 杜绝我们请求刚离池、她接了本体单时还读到操作台（以及反向）的窗口。
     */
    public static void onOrdersChanged(ServerLevel level) {
        if (level == null || level.isClientSide) {
            return;
        }
        try {
            new Pass(level).syncServingZones();
        } catch (Throwable ignored) {
        }
    }

    /** 同一张单内多道菜的入池顺序：直取 &gt; 能做 &gt; 有厨具 &gt; 开火次数少 &gt; 缺口大。 */
    private static final Comparator<Dish> DISH_ORDER = (a, b) -> {
        if (a.plan.fromStock != b.plan.fromStock) {
            // 储存区已有成品：不用开火、不用工作方块，让本体先搬这一条
            return a.plan.fromStock ? -1 : 1;
        }
        if (a.plan.canCraft != b.plan.canCraft) {
            return a.plan.canCraft ? -1 : 1;
        }
        if (a.plan.hasTool != b.plan.hasTool) {
            return a.plan.hasTool ? -1 : 1;
        }
        if (a.plan.craftTimes != b.plan.craftTimes) {
            return Integer.compare(a.plan.craftTimes, b.plan.craftTimes);
        }
        return Integer.compare(b.missing, a.missing);
    };

    private static final Map<String, Long> LAST_PASS = new HashMap<String, Long>();
    /** 维度@打单机坐标 → 归属解析结果（坐标在两个维度会重复，键必须带维度）。 */
    private static final Map<String, Scope> KEY_CACHE = new HashMap<String, Scope>();
    /** 失败冷却：来源坐标|菜品 id → 冷却到期 tick（没配方/物品未注册时写入）。 */
    private static final Map<String, Long> BLOCKED_UNTIL = new HashMap<String, Long>();
    private static final Map<String, Long> REJECT_LOG = new HashMap<String, Long>();
    /** 上一次跳过原因：只有原因变化才记一条，避免「没执照」这类稳定状态每 60 秒刷一次。 */
    private static final Map<String, String> REJECT_DETAIL = new HashMap<String, String>();
    /**
     * 「缺料/缺厨具」气泡冷却：厨师 uuid|菜品 id → 到期 tick。
     *
     * <p>现在做不了的菜<b>不再派单</b>，缺什么必须由我们主动喊出来，否则玩家完全看不到原因。
     * 文案直接复用本体的语言键（{@code message.maid_restaurant.missing_item} /
     * {@code no_free_block}）与 {@code ChatBubbleUtil}，气泡样式与本体会话里报缺料时一致。
     */
    private static final Map<String, Long> COMPLAIN_UNTIL = new HashMap<String, Long>();
    /** 同一位厨师对同一道菜的报缺间隔（10 秒），避免刷屏。 */
    private static final long COMPLAIN_COOLDOWN = 200L;

    /**
     * 已经派出去、但目前可能还没被认领的请求：维度@打单机 → (请求 id → 材料占用)。
     *
     * <p><b>为什么不能只从池里读 owner</b>：「全店厨师都能做」时我们会故意留 {@code owner=null}
     * 交给本体原生 claim，这段空窗期在池里查不到归属，材料就会被重复算。
     * 实测（1.21.1，14:20:48）：同一单三道菜分别要 猪肉×3 / ×3 / ×4，共 10 份，
     * 实际只够两道的量，第三条照样派出去了——因为第一、二条的占用在下一轮重建时全丢了。
     *
     * <p>所以派出时就自己记下（不依赖池里 owner），直到请求从池里消失（完成/撤销/过期）才丢。
     */
    private static final Map<String, Map<UUID, Reserved>> COMMITTED =
            new HashMap<String, Map<UUID, Reserved>>();

    /**
     * 一条已派出请求的材料占用，<b>按容器分桶</b>记账：料在哪个箱子，就记在哪个箱子上。
     *
     * <p>桶键见 {@link KitchenStock#bucketOf}/{@link KitchenStock#bucketOfHeld}。
     *
     * <p><b>为什么不再按「厨师」或「储存区集合」记账</b>：
     * <ul>
     *   <li>按厨师分表 → 两位厨师共用同一片储存区时各算一遍；</li>
     *   <li>按「容器集合完全相同」分组 → 储存区只是<b>部分重合</b>时仍各算一遍；</li>
     *   <li>按「有交集就全额扣」→ A 用了冰箱1 的料，B 哪怕只有冰箱2、冰箱3（里面一个猪肉都没有）
     *       也会被凭空扣掉，可算成负数；补了新料仍抵不过旧账，一直派不出去。</li>
     * </ul>
     *
     * <p>按容器记就没有这些近似：判定时厨师只查<b>自己看得见的容器</b>，
     * 每个容器取 {@code max(0, 现有 - 已占)} 再求和——
     * A 用冰箱1 → 只有冰箱1 的账变了；A 用冰箱2（真共用）→ B 才扣；补料给冰箱3 → 立刻生效。
     */
    private static final class Reserved {
        /** 桶键 → (材料 → 份数)。 */
        final Map<String, Map<Item, Integer>> byBucket;

        Reserved(Map<String, Map<Item, Integer>> byBucket) {
            this.byBucket = byBucket == null ? new HashMap<String, Map<Item, Integer>>() : byBucket;
        }
    }

    /**
     * 一条材料需求（哪种材料、要几份）。
     *
     * <p>把 {@code RecipeNode}（0.5.3 起池内 root 也是它）
     * 归一化成同一个形状，分配逻辑就只需要写一份。
     */
    private static final class Demand {
        final Ingredient ingredient;
        final int count;

        Demand(Ingredient ingredient, int count) {
            this.ingredient = ingredient;
            this.count = count;
        }
    }

    /** 维度@坐标：静态表一律用带维度的键，否则下界与主世界同坐标会互相顶掉。 */
    static String machineKey(ServerLevel level, BlockPos machine) {
        return level.dimension().location() + "@" + machine.asLong();
    }

    /** 诊断：派发主循环被真正执行的次数（≥1 才说明链路在跑）。 */
    private static volatile long RUNS = 0L;
    /** 诊断：各维度最后一次真正执行的 gameTime。 */
    private static final Map<String, Long> LAST_RUN_TICK = new HashMap<String, Long>();
    /** 诊断：每台打单机最近一次的判定结论（为什么发/为什么不发）。 */
    /** 维度@坐标 → 最近一次派发判定（键必须带维度，否则两个维度同坐标会串台）。 */
    private static final Map<String, String> VERDICT = new HashMap<String, String>();
    /** 缓存 OTC 打单机的 active 字段（它决定 OTC 本身会不会生成顾客订单）。 */
    private static java.lang.reflect.Field ACTIVE_FIELD;
    private static boolean ACTIVE_FIELD_RESOLVED;
    /** 本体请求池条目上的私有 owner 字段（用于「定向派给某位厨师」）；null = 解析失败，退回 FIFO。 */
    private static java.lang.reflect.Field ENTRY_OWNER_FIELD;
    private static boolean ENTRY_OWNER_RESOLVED;

    /** 备餐区被我们顶掉过的厨师（用于还原）。 */
    private static final Set<UUID> ZONE_OWNERS = new HashSet<UUID>();

    private CookingDispatcher() {
    }

    /**
     * 每 tick 入口。节奏<b>完全</b>交给 {@code BusinessManager}（10 tick 一轮），这里只做
     * 「同一 gameTime 去重」，防止被多个入口重复调用时重复派发。
     *
     * <p><b>历史坑</b>：这里曾经用 {@code now - last < PASS_INTERVAL} 做第二道节流。它和
     * BusinessManager 的 10 tick 节流叠加后，只要两个时钟（tickCounter / level.getGameTime）
     * 存在 1 tick 偏差，每一轮都会判定「间隔不足」而永久跳过——表现为
     * <b>归属、开关、解锁全部正常，请求池永远 0 条，日志一行没有</b>。
     */
    public static void tick(ServerLevel level, BusinessManager manager) {
        if (level == null) {
            return;
        }
        String dim = level.dimension().location().toString();
        long now = level.getGameTime();
        Long last = LAST_PASS.get(dim);
        if (last != null && now <= last) {
            return;
        }
        LAST_PASS.put(dim, now);
        ++RUNS;
        LAST_RUN_TICK.put(dim, now);
        try {
            Pass pass = new Pass(level);
            pass.cleanup();
            pass.buildPendingIndex();
            for (BlockPos machine : ActivationCache.getActivatedMachines(level)) {
                try {
                    // ① 营业中的顾客订单：只认「操作台槽 0 里的订单」
                    if (AutomationConfig.autoAccept
                            && MaidUtils.isScheduleBoardEnabled(level, machine, MaidUtils.SCHED_AUTO_COOKING)
                            && ProgressionManager.isCookAndPrepUnlocked(level, machine)) {
                        pass.publishForCounters(machine);
                    }

                    // ② 挂单夹（玩家挂的预约单）：走预烹饪闸门，成品直接进冰箱
                    pass.publishForClips(machine);
                } catch (Throwable t) {
                    Diag.warnEvery("dispatch.machine:" + machine.asLong(), 400L,
                            "[烹饪派发] 打单机 {} 处理异常", machine, t);
                }
            }
            pass.syncServingZones();
        } catch (Throwable t) {
            Diag.warnEvery("tick.cooking", 1200L, "[烹饪派发] tick 异常", t);
        }
    }

    // ==================== 一轮派发的上下文 ====================

    /**
     * 一轮派发（每 10 tick 一个）的上下文：账本视图、请求池快照缓存、按台已派份数索引。
     *
     * <p>池快照按打单机缓存一次，避免「每条账目都去遍历一遍请求池」。
     */
    private static final class Pass {
        final ServerLevel level;
        final String dim;
        final CookingLedger ledger;
        private final Map<Long, RestaurantKey> keys = new HashMap<Long, RestaurantKey>();
        private final Map<Long, Map<UUID, UUID>> pools = new HashMap<Long, Map<UUID, UUID>>();
        /**
         * 请求池快照里「已经开工」的请求 id（同一趟快照里顺手收集）。
         *
         * <p>原来 {@code isExecuting} 每判一条账目就要把整个池的 entries 再遍历一遍，
         * 而 cleanup/busyCooks/cancelDish 都是「账目数 × 池条目数」的调用量。现在建快照时
         * 一次把 {@code progress != PENDING} 的 id 收进来，判定变 O(1)。
         */
        private final Map<Long, Set<UUID>> executing = new HashMap<Long, Set<UUID>>();
        /** 请求池快照不可信（执照/总线瞬时读不到）：空表不等于「请求真的没了」。 */
        private final Set<Long> untrustedPools = new java.util.HashSet<Long>();
        /** 来源坐标 → 菜品 id → 已派未完成份数。 */
        /**
         * 在途量索引：<b>按订单 id</b> 汇总（没有订单 id 的旧记录回退按来源坐标）。
         *
         * <p>不能只用来源坐标：订单会被搬到本机另一个站点（挂单夹 → 操作台），坐标一变就查不到
         * 在途，同一道菜会被再派一遍。订单 id 在整个搬运过程中不变。
         */
        private final Map<String, Map<String, Integer>> pending = new HashMap<String, Map<String, Integer>>();
        private CookingRequestBus bus;
        private boolean busTried;
        /** 最近一次「这道菜没派出去」的原因，用于诊断输出。 */
        private String lastSkipReason;
        /** 最近一次 {@link #pickDish} 的失败类型（决定要不要加缺料冷却）。 */
        private int lastSkipKind = SKIP_NONE;

        Pass(ServerLevel level) {
            this.level = level;
            this.dim = level.dimension().location().toString();
            this.ledger = CookingLedger.get(level);
        }

        CookingRequestBus bus() {
            if (!busTried) {
                busTried = true;
                try {
                    bus = CookingRequestBus.getInstance(level);
                } catch (Throwable t) {
                    bus = null;
                    Diag.warn("dispatch.no_bus", "[烹饪派发] 取不到烹饪请求总线", t);
                }
            }
            return bus;
        }

        RestaurantKey keyOf(BlockPos machine) {
            Long k = machine.asLong();
            if (keys.containsKey(k)) {
                return keys.get(k);
            }
            RestaurantKey key = resolveKey(level, machine);
            keys.put(k, key);
            return key;
        }

        /** 本店请求池的快照：requestId → 认领者（未认领为 null）。顺带收集「已开工」的 id。 */
        Map<UUID, UUID> poolOf(BlockPos machine) {
            Long k = machine.asLong();
            Map<UUID, UUID> view = pools.get(k);
            if (view != null) {
                return view;
            }
            view = new HashMap<UUID, UUID>();
            Set<UUID> started = new HashSet<UUID>();
            executing.put(k, started);
            CookingRequestBus b = bus();
            RestaurantKey key = keyOf(machine);
            if (b == null || key == null) {
                untrustedPools.add(k);
            } else {
                try {
                    RequestPool<CookingRequest> pool = b.pool(key.uuid());
                    if (pool == null) {
                        untrustedPools.add(k);
                    } else {
                        for (Object raw : pool.getEntries()) {
                            RequestPool.Entry entry = (RequestPool.Entry) raw;
                            view.put(entry.getId(), entry.getOwner());
                            // 本体的「真的开工了」信号是节点进度离开 PENDING（预绑 owner 不算）。
                            // 必须看整棵树：多层树下女仆先在子节点（米饭）上干活时，
                            // 根节点还是 PENDING —— 只看根会把「正在做」误判成「还没开工」，
                            // 于是撤单逻辑会把做到一半的请求撤掉、账本也会提前释放占用。
                            Object payload = entry.getRequest();
                            if (payload instanceof CookingRequest cooking && cooking.root != null
                                    && anyStarted(cooking.root)) {
                                started.add(entry.getId());
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    untrustedPools.add(k);
                }
            }
            pools.put(k, view);
            return view;
        }

        /** 只有确认读到请求池本体时，空快照才代表「请求真的不在池里」。 */
        boolean poolTrusted(BlockPos machine) {
            poolOf(machine);
            return !untrustedPools.contains(machine.asLong());
        }

        /**
         * 这棵树里<b>有没有任何节点</b>已经离开 {@code PENDING}。
         *
         * <p>多层树下「开工」最先发生在叶子（女仆先去汤锅做米饭，根节点的工作台还没轮到），
         * 所以判「已下锅、不能撤」必须递归看整棵树，只看根会把正在做的请求当成还没开工。
         */
        static boolean anyStarted(RecipeNode node) {
            return anyStarted(node, 0);
        }

        private static boolean anyStarted(RecipeNode node, int depth) {
            if (node == null || depth > 16) {
                return false;
            }
            try {
                if (node.getProgress() != Progress.PENDING) {
                    return true;
                }
                for (RecipeNode child : node.getChildren()) {
                    if (anyStarted(child, depth + 1)) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {
            }
            return false;
        }

        /**
         * 本机当前<b>已被占用</b>的材料，逐条列出（每条自带「料在哪个容器」的桶表，见 {@link Reserved}）。
         *
         * <p>两个来源合在一起：
         * <ol>
         *   <li>{@link #COMMITTED}：我们自己派出去的请求（含还没被认领的），跨 tick 保留；
         *       请求从池里消失（完成/撤销/过期）就丢掉。</li>
         *   <li>池里别人建的在途请求（比如升级前留下的、或本体自己发的）：
         *       按 owner 的厨房盘点把用量落到具体容器后记账。</li>
         * </ol>
         *
         * <p>保留<b>逐条</b>而不是先合并成一张表：日志要能单独排除「本轮刚派出去的这一条」
         * （{@link Dish#self}），合并后就分不出来了。
         */
        List<Reserved> reservedOutstanding(BlockPos machine, List<KitchenStock.CookStock> stocks) {
            List<Reserved> out = new ArrayList<Reserved>();
            CookingRequestBus b = bus();
            RestaurantKey key = keyOf(machine);
            boolean canPrune = b != null && key != null;
            // 占用寿命跟<b>账本</b>走，不跟「这一刻能不能从池里读到」走：
            // 池键来自厨师执照（RestaurantKey），换执照/执照缓存刷新/一次瞬时读取失败都会让
            // poolOf 短时间空掉。旧写法按 poolOf 快照 retainAll，仍在做饭的请求占用被抹掉，
            // 下一轮就以为材料又回来了 → 1.21.1 实测 21 个生猪排连派 3+18+15 份。
            // 账本在 cleanup() 里才是「请求真的结束」的权威（且我们菜数缺口也按账本 pending 扣），
            // 两边必须同一口径。
            if (canPrune) {
                Set<UUID> live = new HashSet<UUID>();
                for (CookingLedger.Rec rec : ledger.snapshot()) {
                    if (rec.dim.equals(dim)) {
                        live.add(rec.id);
                    }
                }
                String dimPrefix = dim + "@";
                java.util.Iterator<Map.Entry<String, Map<UUID, Reserved>>> it = COMMITTED.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<String, Map<UUID, Reserved>> entry = it.next();
                    if (!entry.getKey().startsWith(dimPrefix)) {
                        continue;
                    }
                    Map<UUID, Reserved> committed = entry.getValue();
                    if (committed == null) {
                        it.remove();
                        continue;
                    }
                    committed.keySet().retainAll(live);
                    if (committed.isEmpty()) {
                        it.remove();
                        continue;
                    }
                    // 不是只看本机：多张打单机可能共用同一片储存区，A 台占的料 B 台也必须看到。
                    // 桶键已经按容器/RS 网络稳定分桶，区不重合时并进来也不会互相误伤。
                    out.addAll(committed.values());
                }
            } else {
                String dimPrefix = dim + "@";
                for (Map.Entry<String, Map<UUID, Reserved>> e : COMMITTED.entrySet()) {
                    if (e.getKey().startsWith(dimPrefix) && e.getValue() != null) {
                        out.addAll(e.getValue().values());
                    }
                }
            }
            // 池里不归我们记账的在途请求：能认出 owner 就按他的库存分配落桶
            if (canPrune) {
                try {
                    RequestPool<CookingRequest> pool = b.pool(key.uuid());
                    if (pool != null) {
                        for (Object raw : pool.getEntries()) {
                            RequestPool.Entry entry = (RequestPool.Entry) raw;
                            UUID owner = entry.getOwner();
                            if (owner == null || isCommitted(entry.getId())) {
                                continue;
                            }
                            Object request = entry.getRequest();
                            if (!(request instanceof CookingRequest cooking) || cooking.root == null) {
                                continue;
                            }
                            KitchenStock.CookStock cs = stockOf(owner, stocks);
                            EntityMaid ownerMaid = maidOf(owner);
                            List<Demand> demands = demandsOf(cooking.root);
                            if (cs == null || ownerMaid == null || demands.isEmpty()) {
                                continue;
                            }
                            Reserved r = allocate(ownerMaid, cs, demands, mergeAll(out, null));
                            if (!r.byBucket.isEmpty()) {
                                out.add(r);
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            return out;
        }

        /**
         * 把「这道菜会消耗的材料」按本体取料顺序<b>落到具体容器</b>上，返回这条请求的桶表。
         *
         * <p>顺序与 {@link KitchenStock.CookStock#countAvailable} 一致（{@code MaidSupplySource#find}
         * 的 target 顺序 = 女仆真的会按这个顺序取料），所以「记在哪个桶」≈「实际从哪个箱子拿」。
         * 容器不够就依次从随身补；还不够就把剩余记到<b>自己的随身桶</b>——
         * 宁可少算自己的可用量，也不要记到别人看得见的容器上（那会误伤别的厨师）。
         *
         * @param already 已经存在的占用（跨 tick 的 + 本轮已派的），用来算「还剩多少空位」
         */
        Reserved allocate(EntityMaid cook, KitchenStock.CookStock stock, List<Demand> demands,
                          Map<String, Map<Item, Integer>> already) {
            Map<String, Map<Item, Integer>> out = new HashMap<String, Map<Item, Integer>>();
            if (cook == null || stock == null || demands == null || demands.isEmpty()) {
                return new Reserved(out);
            }
            for (Demand demand : demands) {
                if (demand == null || demand.ingredient == null || demand.ingredient.isEmpty()
                        || demand.count <= 0) {
                    continue;
                }
                int left = takeFromContainers(cook, demand.ingredient, demand.count, already, out);
                if (left > 0) {
                    left = takeFromHeld(cook, demand.ingredient, left, already, out);
                }
                if (left > 0) {
                    add(out, KitchenStock.bucketOfHeld(cook.getUUID()), demand.ingredient, left);
                }
            }
            return new Reserved(out);
        }

        /** 按容器顺序取料，取满 {@code amount} 为止；返回还差多少。 */
        private int takeFromContainers(EntityMaid cook, Ingredient ingredient, int amount,
                                       Map<String, Map<Item, Integer>> already,
                                       Map<String, Map<Item, Integer>> self) {
            int left = amount;
            try {
                MaidSupplySource source = MaidSupplySource.of(level, cook);
                if (source == null) {
                    return left;
                }
                // cap 要给「本次需求 + 已占」：find 是按剩余份数截断的，给少了会以为容器里就这么点
                int cap = amount + KitchenStock.reservedTotal(already, ingredient)
                        + KitchenStock.reservedTotal(self, ingredient);
                // 与 KitchenStock.countExcept/countAvailable 同一口径：同一 RS 网络的多个节点只记一次，
                // 否则「按 1 份计数、按 4 个桶记账」互相打架。
                List<SupplyTarget> targets = KitchenStock.dedupTargets(level, source.find(ingredient, cap));
                if (targets == null) {
                    return left;
                }
                for (SupplyTarget target : targets) {
                    if (target == null) {
                        continue;
                    }
                    String bucket = KitchenStock.bucketOf(level, target.pos());
                    int free = Math.max(0, target.available())
                            - KitchenStock.reservedAt(already, bucket, ingredient)
                            - KitchenStock.reservedAt(self, bucket, ingredient);
                    int take = Math.min(Math.max(0, free), left);
                    if (take <= 0) {
                        continue;
                    }
                    add(self, bucket, ingredient, take);
                    left -= take;
                    if (left <= 0) {
                        return 0;
                    }
                }
            } catch (Throwable ignored) {
            }
            return left;
        }

        /** 储存区不够时从随身背包补；返回还差多少。 */
        private int takeFromHeld(EntityMaid cook, Ingredient ingredient, int amount,
                                 Map<String, Map<Item, Integer>> already,
                                 Map<String, Map<Item, Integer>> self) {
            String bucket = KitchenStock.bucketOfHeld(cook.getUUID());
            int held;
            try {
                held = MaidWorldView.of(cook).held(ingredient);
            } catch (Throwable t) {
                return amount;
            }
            int free = Math.max(0, held)
                    - KitchenStock.reservedAt(already, bucket, ingredient)
                    - KitchenStock.reservedAt(self, bucket, ingredient);
            int take = Math.min(Math.max(0, free), amount);
            if (take <= 0) {
                return amount;
            }
            add(self, bucket, ingredient, take);
            return amount - take;
        }

        /** 往桶表里记一笔。key 只记 {@code getItems()[0]}（与 {@code reserve} 同口径，避免标签型原料翻倍）。 */
        private static void add(Map<String, Map<Item, Integer>> buckets, String bucket,
                                Ingredient ingredient, int amount) {
            if (buckets == null || bucket == null || ingredient == null || ingredient.isEmpty()
                    || amount <= 0) {
                return;
            }
            try {
                ItemStack[] items = ingredient.getItems();
                if (items == null || items.length == 0 || items[0] == null || items[0].isEmpty()) {
                    return;
                }
                buckets.computeIfAbsent(bucket, k -> new HashMap<Item, Integer>())
                        .merge(items[0].getItem(), amount, Integer::sum);
            } catch (Throwable ignored) {
            }
        }

        /** 把多条占用合并成一张桶表（{@code exclude} 可排除某一条，比如本轮刚派的自己）。 */
        static Map<String, Map<Item, Integer>> mergeAll(List<Reserved> list, Reserved exclude) {
            Map<String, Map<Item, Integer>> out = new HashMap<String, Map<Item, Integer>>();
            if (list == null) {
                return out;
            }
            for (Reserved r : list) {
                if (r == null || r == exclude) {
                    continue;
                }
                mergeInto(out, r.byBucket);
            }
            return out;
        }

        private static void mergeInto(Map<String, Map<Item, Integer>> into,
                                      Map<String, Map<Item, Integer>> from) {
            if (into == null || from == null || from.isEmpty()) {
                return;
            }
            for (Map.Entry<String, Map<Item, Integer>> e : from.entrySet()) {
                if (e.getKey() == null || e.getValue() == null || e.getValue().isEmpty()) {
                    continue;
                }
                Map<Item, Integer> table = into.computeIfAbsent(e.getKey(), k -> new HashMap<Item, Integer>());
                for (Map.Entry<Item, Integer> m : e.getValue().entrySet()) {
                    if (m.getKey() != null && m.getValue() != null && m.getValue() > 0) {
                        table.merge(m.getKey(), m.getValue(), Integer::sum);
                    }
                }
            }
        }

        /**
         * 交给 {@link CookingTreeBuilder} 的可用量查询：按容器扣掉在途占用。
         *
         * <p>{@code exclude} 用于「打印日志时排除本轮刚派出去的自己」，避免把自己的占用也算进去。
         */
        CookingTreeBuilder.StockQuery queryOf(List<Reserved> outstanding, Reserved exclude) {
            Map<String, Map<Item, Integer>> buckets = mergeAll(outstanding, exclude);
            // 按「同一 RS 网络 = 同一个桶」扣减：KitchenStock.bucketOf 用精致存储自己的
            // 取网络路径识别网络实例，两位厨师即使各自储存区里露出的节点不同，
            // 也会落到同一个 rsN 桶，占用彼此看得见。这里不再加「不分网络的全局闸」——
            // 那会把两个互相独立的 RS 网络/普通箱子里的同种材料当成一份，白白少派。
            if (exclude != null) {
                // 日志路径（materialBrief）排除自己那一条，桶表与判定不同 → 不参与缓存
                return (lv, cook, stock, ingredient, cap) -> stock == null ? 0
                        : stock.countAvailable(lv, cook, ingredient, buckets, null, cap);
            }
            return (lv, cook, stock, ingredient, cap) -> {
                if (stock == null) {
                    return 0;
                }
                AvailKey key = new AvailKey(cook == null ? null : cook.getUUID(), stock,
                        ingredientKey(ingredient), cap);
                Integer hit = availCache.get(key);
                if (hit != null) {
                    return hit;
                }
                int value = stock.countAvailable(lv, cook, ingredient, buckets, null, cap);
                availCache.put(key, value);
                return value;
            };
        }

        /**
         * 本轮<b>同一 tick 内</b>的材料可用量缓存。
         *
         * <p>为什么可以缓存、以及为什么只缓存一个 tick：
         * <ul>
         *   <li>整趟派发（所有打单机 × 所有厨师 × 所有菜 × 所有候选）都在服务器主线程的
         *       <b>同一个 tick</b> 里跑完。玩家开箱子拿/放、漏斗、精致存储自动合成、女仆走动，
         *       全都发生在别的 tick —— 本 tick 执行期间容器内容不会变，读到的数在本趟内始终有效。</li>
         *   <li><b>绝不跨 tick</b>：玩家随时可能搬货，下一轮必须重新读。{@link Pass} 每轮新建，
         *       缓存随对象丢弃，不做任何静态缓存。</li>
         *   <li>本趟里唯一会改变答案的是<b>我们自己的在途占用</b>（{@link #reserveLocal}）——
         *       那里直接 {@link #availCache}{@code .clear()}，所以键里不必带账本版本号。</li>
         * </ul>
         *
         * <p>键里的 {@code ingredient} 按<b>实例身份</b>比较：这些 Ingredient 都来自本体配方缓存的
         * 原始实例，同一配方每次拿到的都是同一个对象；换个实例只是少一次命中，不会读错。
         */
        private final Map<AvailKey, Integer> availCache = new HashMap<AvailKey, Integer>();
        /** Ingredient 实例 → 内容键。同一种材料的 9 条候选各自持有不同实例，必须按内容合并才命中。 */
        private final Map<Ingredient, String> ingredientKeys =
                new java.util.IdentityHashMap<Ingredient, String>();

        /**
         * 材料的内容键：排序后的物品 id + 首个物品 id。
         *
         * <p>为什么要带「首个物品」：在途占用是按 {@code ingredient.getItems()[0]} 记的
         * （见 {@code KitchenStock.reserve/add}），两个物品集合相同但首项不同的 Ingredient
         * 扣减结果可能不同，不能共用一条缓存。
         */
        private String ingredientKey(Ingredient ingredient) {
            if (ingredient == null) {
                return "";
            }
            String cached = ingredientKeys.get(ingredient);
            if (cached != null) {
                return cached;
            }
            StringBuilder sb = new StringBuilder();
            try {
                ItemStack[] items = ingredient.getItems();
                java.util.TreeSet<String> ids = new java.util.TreeSet<String>();
                String first = "";
                for (ItemStack stack : items) {
                    if (stack == null || stack.isEmpty()) {
                        continue;
                    }
                    ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
                    if (id == null) {
                        continue;
                    }
                    if (first.isEmpty()) {
                        first = id.toString();
                    }
                    ids.add(id.toString());
                }
                sb.append(first).append('|');
                for (String id : ids) {
                    sb.append(id).append(';');
                }
            } catch (Throwable ignored) {
            }
            cached = sb.toString();
            ingredientKeys.put(ingredient, cached);
            return cached;
        }

        /** 缓存键：哪位厨师 × 哪个材料内容 × 查询上限（{@code find} 会按 want 逐容器截断，上限不同答案不同）。 */
        private static final class AvailKey {
            final UUID cook;
            /** 这一轮的厨师盘点快照（同一个 uuid 在两台打单机下可能是不同实例，按身份比较更保险）。 */
            final KitchenStock.CookStock stock;
            final String ingredient;
            final int cap;

            AvailKey(UUID cook, KitchenStock.CookStock stock, String ingredient, int cap) {
                this.cook = cook;
                this.stock = stock;
                this.ingredient = ingredient;
                this.cap = cap;
            }

            @Override
            public boolean equals(Object other) {
                if (!(other instanceof AvailKey k)) {
                    return false;
                }
                return cap == k.cap && stock == k.stock && ingredient.equals(k.ingredient)
                        && (cook == null ? k.cook == null : cook.equals(k.cook));
            }

            @Override
            public int hashCode() {
                int h = cook == null ? 0 : cook.hashCode();
                h = h * 31 + System.identityHashCode(stock);
                return (h * 31 + ingredient.hashCode()) * 31 + cap;
            }
        }

        /** 本轮刚派出的菜：立刻把料按容器落桶（同单/同批的后续菜据此扣减）。 */
        void reserveLocal(List<Reserved> outstanding, Dish dish) {
            if (outstanding == null || dish == null || dish.stock == null || dish.plan == null
                    || dish.cook == null) {
                return;
            }
            Reserved r = allocate(dish.cook, dish.stock, demandsOf(dish.plan.node),
                    mergeAll(outstanding, null));
            dish.self = r;
            if (!r.byBucket.isEmpty()) {
                outstanding.add(r);
                // 占用变了：本轮缓存的可用量全部作废（否则同单后面的菜会按旧数字算料）
                availCache.clear();
            }
        }

        /** 入池失败等场景下撤回 {@link #reserveLocal} 记下的占用（按引用移除，精确到这一条）。 */
        void releaseLocal(List<Reserved> outstanding, Dish dish) {
            if (outstanding != null && dish != null && dish.self != null) {
                outstanding.remove(dish.self);
                dish.self = null;
                availCache.clear(); // 占用退回，缓存同样作废
            }
        }

        /** 请求 id 是否已由我们自己记过占用（避免池里再按 owner 估一遍）。 */
        private static boolean isCommitted(UUID requestId) {
            if (requestId == null) {
                return false;
            }
            for (Map<UUID, Reserved> committed : COMMITTED.values()) {
                if (committed != null && committed.containsKey(requestId)) {
                    return true;
                }
            }
            return false;
        }

        /** 入池成功后落到 {@link #COMMITTED}：跨 tick 也要能查到这个占用（未认领也不丢）。 */
        void commit(BlockPos machine, UUID requestId, Dish dish) {
            if (requestId == null || dish == null || dish.self == null || dish.self.byBucket.isEmpty()) {
                return;
            }
            COMMITTED.computeIfAbsent(machineKey(level, machine), k -> new HashMap<UUID, Reserved>())
                    .put(requestId, dish.self);
        }

        /**
         * 从 plan 树取「这道菜真正消耗的材料与份数」。
         *
         * <p><b>必须递归到叶子</b>：0.3.1 只取了一层，展开后会把「3 份拌饭用了 3 份米饭」记成占用，
         * 而实际消耗的是 3 份米 —— 另一单直接要米饭时会以为库存还在，重复承诺（超发）。
         * 判据用 {@code getChildren().isEmpty()}（真叶子）而不是 {@code getStep()==null}：
         * 书解析失败导致「有 step 但没子节点」时，那个节点本身就是一件要向外界索取的材料。
         */
        /** 配方 id → 该配方里「固定 1 份」的输入物品（工具 / 载体）。一轮 Pass 内复用，避免每个叶子都问一遍本体。 */
        private final Map<ResourceLocation, Set<Item>> FIXED_INPUTS = new HashMap<ResourceLocation, Set<Item>>();

        List<Demand> demandsOf(RecipeNode node) {
            List<Demand> out = new ArrayList<Demand>();
            collectDemands(null, node, out, 0);
            return out;
        }

        private void collectDemands(RecipeNode parent, RecipeNode node, List<Demand> out, int depth) {
            if (node == null || depth > 16) {
                return;
            }
            try {
                List<RecipeNode> children = node.getChildren();
                if (children == null || children.isEmpty()) {
                    if (parent != null) {
                        // 工具 / 载体（锅铲、菜刀、面粉筛、雪克杯、玻璃瓶…）开火时不按份数消耗，不进账本：
                        // 记了就会让同批下一道菜以为锅铲已被用掉，去要第二把。
                        // 判据按「这条配方的这个输入会不会随份数增长」问本体（见 isFixedInput），
                        // 不能只看耐久——面粉筛 / 雪克杯都不是耐久物品。
                        if (!CookingTreeBuilder.isReusableTool(node.getIngredient())
                                && !fixedOf(parent).contains(firstItemOf(node.getIngredient()))) {
                            out.add(new Demand(node.getIngredient(), node.getCount()));
                        }
                    }
                    return;
                }
                for (RecipeNode child : children) {
                    collectDemands(node, child, out, depth + 1);
                }
            } catch (Throwable ignored) {
            }
        }

        /** 父节点那条配方里「固定 1 份」的输入物品；算不出来就返回空表（退回旧口径，不会漏记材料）。 */
        private Set<Item> fixedOf(RecipeNode parent) {
            if (parent == null) {
                return new HashSet<Item>();
            }
            com.mastermarisa.maid_restaurant.core.tree.RecipeStep step = parent.getStep();
            if (step == null || step.recipeId() == null) {
                return new HashSet<Item>();
            }
            Set<Item> cached = FIXED_INPUTS.get(step.recipeId());
            if (cached != null) {
                return cached;
            }
            Set<Item> out = new HashSet<Item>();
            try {
                com.mastermarisa.maid_restaurant.api.ICookCapability capability =
                        MaidRestaurantCompat.capability(step.capabilityID());
                // 1.21.1 的 byKey 返回 RecipeHolder，取 value() 才是 Recipe
                net.minecraft.world.item.crafting.RecipeHolder<?> holder =
                        level.getRecipeManager().byKey(step.recipeId()).orElse(null);
                net.minecraft.world.item.crafting.Recipe<?> recipe = holder == null ? null : holder.value();
                if (capability != null && recipe != null) {
                    int resultCount = Math.max(1,
                            recipe.getResultItem(level.registryAccess()).getCount());
                    out = CookingTreeBuilder.fixedItems(capability, recipe, step.recipeId(), resultCount, level);
                }
            } catch (Throwable ignored) {
            }
            FIXED_INPUTS.put(step.recipeId(), out);
            return out;
        }

        /** 取 Ingredient 的第一个候选物品（与本体 {@code getItems()[0]} 同口径）。 */
        private static Item firstItemOf(Ingredient ingredient) {
            if (ingredient == null || ingredient.isEmpty()) {
                return null;
            }
            try {
                ItemStack[] items = ingredient.getItems();
                for (ItemStack stack : items) {
                    if (stack != null && !stack.isEmpty()) {
                        return stack.getItem();
                    }
                }
            } catch (Throwable ignored) {
            }
            return null;
        }

        /** 按 uuid 找本轮盘点里的这位厨师（找不到就返回 null）。 */
        private static KitchenStock.CookStock stockOf(UUID id, List<KitchenStock.CookStock> stocks) {
            if (id == null || stocks == null) {
                return null;
            }
            for (KitchenStock.CookStock cs : stocks) {
                if (cs != null && cs.id.equals(id)) {
                    return cs;
                }
            }
            return null;
        }

        /** 按 uuid 取当前维度的女仆（用于给池里的旧请求做分配）。 */
        private EntityMaid maidOf(UUID id) {
            if (id == null) {
                return null;
            }
            try {
                Entity entity = level.getEntity(id);
                return entity instanceof EntityMaid maid ? maid : null;
            } catch (Throwable t) {
                return null;
            }
        }

        /**
         * 这条请求<b>是否已经真的开工</b>（能不能撤的判据）。
         *
         * <p><b>不能用 owner != null</b>：派发时我们为了「不让做不了的厨师抢走」会<b>预绑定</b>
         * {@code Entry.owner}，绑定瞬间 {@code owner} 就非 null，于是「已认领」恒为真 →
         * 玩家把成品放进台里，请求也撤不掉（0.3.0 的 bug 1）。
         *
         * <p>本体的真实开工信号是 {@code RecipeNode.getProgress()}：
         * {@code MaidApproachWorkBlockTask.onReached} 在女仆站到工作方块旁时把节点改成
         * {@link Progress#EXECUTING}（随后才投料）。所以「{@code progress != PENDING}」= 已下锅、
         * 不能撤（否则锅里半成品没人收）；{@code PENDING} = 只是排队/刚预绑，随时可撤。
         */
        boolean isExecuting(BlockPos machine, UUID requestId) {
            if (requestId == null) {
                return false;
            }
            // 快照里已经收好了「progress != PENDING」的 id（见 poolOf），这里只做一次查表。
            // 快照不可信时（读不到池）集合为空 → 返回 false，与旧实现一致。
            poolOf(machine);
            Set<UUID> started = executing.get(machine.asLong());
            return started != null && started.contains(requestId);
        }

        /** 在途量的分桶键：订单 id 优先（搬运后仍能对上），旧记录回退来源坐标。 */
        static String pendingKey(String orderId, long source) {
            return orderId != null && !orderId.isEmpty() ? "o" + orderId : "s" + source;
        }

        void buildPendingIndex() {
            pending.clear();
            for (CookingLedger.Rec rec : ledger.snapshot()) {
                if (!rec.dim.equals(dim)) {
                    continue;
                }
                addPending(pendingKey(rec.orderId, rec.source), rec.item, rec.count);
            }
        }

        private void addPending(String key, String item, int delta) {
            Map<String, Integer> byItem = pending.get(key);
            if (byItem == null) {
                if (delta <= 0) {
                    return;
                }
                byItem = new HashMap<String, Integer>();
                pending.put(key, byItem);
            }
            int next = byItem.getOrDefault(item, 0) + delta;
            if (next <= 0) {
                byItem.remove(item);
                if (byItem.isEmpty()) {
                    pending.remove(key);
                }
            } else {
                byItem.put(item, next);
            }
        }

        int pendingOf(String orderId, BlockPos source, String item) {
            Map<String, Integer> byItem = pending.get(pendingKey(orderId, source.asLong()));
            return byItem == null ? 0 : byItem.getOrDefault(item, 0);
        }

        /**
         * 清掉这个站点这道菜「本体那边已经结束、账本却还留着」的在途记录。
         *
         * <p>为什么必须做：{@link #pendingOf} 直接当「缺口里已经有人在做」扣掉。请求做完
         * {@code submit()} 后从池里消失，只要账本没跟着收，这个数就一直虚高 ——
         * 1.21.1 实测：糖醋里脊 需要 6 / 现有 4，账本里还压着一条已做完的 x4，于是
         * {@code missing = 6 - 4 - 4 < 0}，整轮静默不派，玩家把订单取下再放回才恢复。
         * 0.2.4-fix3 没有跨 tick 账本，占用只按活着的请求扣，所以旧版没这个漏洞。
         *
         * <p>只删「池里确实读不到、而且没在下锅」的记录，池不可信时一律不动。
         *
         * @return 是否真的删掉了东西（调用方据此重算缺口）
         */
        boolean dropDeadPending(String orderId, BlockPos source, String item) {
            long sourceLong = source.asLong();
            boolean changed = false;
            for (CookingLedger.Rec rec : ledger.snapshot()) {
                if (!rec.dim.equals(dim) || !rec.item.equals(item)) {
                    continue;
                }
                boolean sameOrder = orderId != null && !orderId.isEmpty()
                        ? orderId.equals(rec.orderId) : rec.source == sourceLong;
                if (!sameOrder) {
                    continue;
                }
                BlockPos machine = BlockPos.of(rec.machine);
                if (!poolTrusted(machine) || poolOf(machine).containsKey(rec.id)
                        || isExecuting(machine, rec.id)) {
                    continue;
                }
                ledger.remove(rec.id);
                addPending(pendingKey(rec.orderId, rec.source), item, -rec.count);
                changed = true;
            }
            if (changed) {
                Diag.debug("[烹饪派发] 清理 {} 的 {} 僵尸在途记录（账本残留，请求已不在池里）",
                        source, item);
            }
            return changed;
        }

        /**
         * 池里「有请求、账本里没有记录」的条目 = 老版本（账本尚未落盘时）遗留在存档里的请求。
         * 按菜品汇总成「未知在途量」，算缺口时先扣掉——否则升级后会把同一张单再派一遍（任务翻倍）。
         * 这些请求不归账本管，所以只扣减、不撤销。
         */
        Map<String, Integer> orphanCounts(BlockPos machine) {
            Map<String, Integer> out = new HashMap<String, Integer>();
            CookingRequestBus b = bus();
            RestaurantKey key = keyOf(machine);
            if (b == null || key == null) {
                return out;
            }
            try {
                RequestPool<CookingRequest> pool = b.pool(key.uuid());
                if (pool == null) {
                    return out;
                }
                for (Object raw : pool.getEntries()) {
                    RequestPool.Entry entry = (RequestPool.Entry) raw;
                    if (ledger.get(entry.getId()) != null) {
                        continue;
                    }
                    Object payload = entry.getRequest();
                    if (!(payload instanceof CookingRequest request)) {
                        continue;
                    }
                    String item = itemIdOf(request);
                    if (item == null) {
                        continue;
                    }
                    int count = request.root == null ? 1 : Math.max(1, request.root.getCount());
                    out.merge(item, count, Integer::sum);
                }
            } catch (Throwable ignored) {
            }
            return out;
        }

        // ---------------- 顾客订单：操作台 ----------------

        /**
         * 处理<b>打单机 24 格内、归属本店的出餐台</b>上的订单（操作台槽 0）。
         *
         * <p>一张操作台只会被「离它最近的已激活打单机」处理一次：多台打单机的 24 格往往互相重叠，
         * 不去重就会对同一张单重复发请求。
         */
        void publishForCounters(BlockPos machine) {
            Scope scope = resolveScope(level, machine);
            RestaurantKey key = scope.key;
            if (key == null) {
                verdict(level, machine, "无匹配厨师执照：" + scope.reason);
                rejectOnce(level, machine, "找不到与本机店名一致的厨师执照，无法确定餐厅归属");
                return;
            }
            OrderBridge.NearbyStations stations = OrderBridge.scanStationsAround(level, machine);
            if (stations.counters.isEmpty()) {
                verdict(level, machine, "24 格内没有操作台，顾客订单无处落台");
                return;
            }
            long now = level.getGameTime();
            // 性能：先确认「本机名下真的有待做订单」，再去扫冰箱池 / 盘点厨师 / 盘点材料占用。
            // 顾客没点单是常态（每 10 tick 都会走到这里），旧顺序会把这三轮重活白做一遍。
            if (!hasCookableOrder(machine, stations.counters)) {
                verdict(level, machine, "24 格内操作台都没有待做的顾客订单（订单还没搬上台？）");
                return;
            }
            StockPool fridge = new StockPool(level, stations.fridges);
            // 升级遗留的旧请求按「在途」扣减（不重复派发）
            StockPool orphans = new StockPool(orphanCounts(machine));
            // 先算后派：按厨师逐个盘点（他自己的工作区厨具 + 他执照上的储存区 + 他自己随身），
            // 谁真能做这道菜才派给谁。绝不再「先派任务、再让女仆发现做不了」。
            List<KitchenStock.CookStock> stocks = KitchenStock.cooksOf(level, machine);
            if (stocks.isEmpty()) {
                verdict(level, machine, "没有可派单的主厨（职业/执照/店名任一不匹配）");
                rejectOnce(level, machine, "没有可用的主厨，订单无法开工");
                return;
            }
            Set<UUID> busy = busyCooks(machine, stocks);
            // 性能：所有主厨都已有活（一人一单）→ 整台机器本轮跳过，省掉冰箱扫描/配方树/占用盘点
            if (!hasFreeCook(stocks, busy)) {
                verdict(level, machine, "所有主厨都在忙（一人一单），本轮跳过");
                return;
            }
            List<BlockPos> counters = new ArrayList<BlockPos>(stations.counters);
            counters.sort((a, b) -> Double.compare(a.distSqr(machine), b.distSqr(machine)));
            Dispatch.kitchen(level, machine, counters, fridge.stock);
            // 成品直取要排除的容器：冰箱（已按共享池计过缺口）+ 所有操作台（成品是别张单的，
            // 直取等于抢单；本台自己的成品也已经算进 local）。随循环累积，越往后越严格。
            Set<Long> coveredSupplies = new HashSet<Long>();
            for (BlockPos fridgePos : stations.fridges) {
                coveredSupplies.add(fridgePos.asLong());
            }
            // 材料占用：逐条记「谁的、哪片储存区、占了多少」。
            // 派出时写进 COMMITTED，直到请求从池里消失才丢——未认领的空窗期也不会重复计料
            List<Reserved> outstanding = reservedOutstanding(machine, stocks);
            // 一人一单（回归 0.2.4-fix3 口径）：不再「一次性全部入池」。
            // 在途请求上限 = 厨师数，且每人同时只许有一条；做完手上这条，下一轮才派下一条。
            int cap = Math.max(1, Math.min(MAX_REQUESTS_PER_MACHINE, stocks.size()));
            int published = 0;
            int orders = 0;
            int cancelled = 0;
            int unpickable = 0;
            for (BlockPos counter : counters) {
                if (published >= cap) {
                    break;
                }
                if (!owns(counter, machine)) {
                    continue;
                }
                BlockEntity be = level.getBlockEntity(counter);
                if (!(be instanceof TakeoutBoxBlockEntity box)) {
                    continue;
                }
                NonNullList<ItemStack> items = box.getItems();
                if (items == null || items.size() <= OtcStorages.ORDER_SLOT) {
                    continue;
                }
                ItemStack order = items.get(OtcStorages.ORDER_SLOT);
                if (order.isEmpty() || !(order.getItem() instanceof OrderItem)) {
                    continue;
                }
                CompoundTag nbt = stackTag(order);
                if (nbt == null || !nbt.contains("FoodList")) {
                    continue;
                }
                ++orders;
                CompoundTag foodList = nbt.getCompound("FoodList");
                // 订单 id 在整个搬运过程中不变：在途量按它汇总，订单从挂单夹搬到操作台才不会重复派
                String orderId = nbt.contains(ModConstants.NBT_ORDER_ID)
                        ? nbt.getString(ModConstants.NBT_ORDER_ID) : "";
                Map<String, Integer> local = OrderBridge.foodInCounter(level, counter);
                List<Dish> dishes = new ArrayList<Dish>();
                for (String id : foodList.getAllKeys()) {
                    int need = foodList.getInt(id);
                    if (need <= 0) {
                        continue;
                    }
                    // 按台统计：先本台成品格，再共享冰箱池（多张单按台顺序依次扣减）
                    int covered = Math.min(need, local.getOrDefault(id, 0));
                    covered += fridge.take(id, need - covered);
                    if (covered >= need) {
                        // 成品已经够了：撤掉还没下锅的请求（已下锅的保留，让主厨做完手上那份）
                        cancelled += cancelDish(counter, id, "本台+冰箱已有 " + covered + "/" + need + " 份");
                        continue;
                    }
                    // 缺口算出来是 0 但成品并不够，多半是账本里压着已做完的记录：
                    // 先清一遍僵尸在途，再用干净的 pending 重算，否则这张单会永久缺这几份。
                    if (covered < need && pendingOf(orderId, counter, id) > 0) {
                        dropDeadPending(orderId, counter, id);
                    }
                    int missing = need - covered - pendingOf(orderId, counter, id);
                    if (missing > 0) {
                        missing -= orphans.take(id, missing);
                    }
                    if (missing <= 0) {
                        continue;
                    }
                    String failKey = level.dimension().location() + "@" + counter.asLong() + "|" + id;
                    Long failUntil = BLOCKED_UNTIL.get(failKey);
                    if (failUntil != null) {
                        if (failUntil > now) {
                            continue;
                        }
                        BLOCKED_UNTIL.remove(failKey);
                    }
                    Item item = itemById(id);
                    if (item == null) {
                        rejectOnce(level, counter, "菜品 " + id + " 不是已注册物品，跳过");
                        BLOCKED_UNTIL.put(failKey, now + COOK_FAIL_COOLDOWN);
                        continue;
                    }
                    // 选一位「确实能做这道菜」的厨师；没人能做就不派（旧版的先算后派）
                    // 本台也在排除集里：它自己的成品已经算进 local，直取会取回同一份
                    coveredSupplies.add(counter.asLong());
                    Dish chosen = pickDish(machine, counter, id, orderId, missing, item, stocks, busy,
                            coveredSupplies, queryOf(outstanding, null));
                    if (chosen == null) {
                        ++unpickable;
                        // 缺料/缺厨具：这道菜 100 tick 内不再重算（沿用 0.2.4-fix3 的缺料冷却）。
                        // 「厨师都在忙」不冷却 —— 那只是等人，做完手上这单立刻就派。
                        if (lastSkipKind == SKIP_NO_TOOL || lastSkipKind == SKIP_NO_MATERIAL) {
                            BLOCKED_UNTIL.put(failKey, now + INGREDIENT_COOLDOWN);
                        }
                        continue;
                    }
                    BLOCKED_UNTIL.remove(failKey);
                    dishes.add(chosen);
                    // <b>立刻占住</b>这位厨师：同一张单/后续操作台的其余菜就不能再派给他。
                    // 反例（0.3.0 的 bug）：先收集全部 dish 再统一入池，收集期间 busy 没变，
                    // 三道菜全被判给同一位厨师，另一位从头到尾不动。
                    busy.add(chosen.cook.getUUID());
                    // 同样立刻占住他这份材料：否则同单里共用材料的下一道菜会再算一遍同样的料
                    reserveLocal(outstanding, chosen);
                }
                if (dishes.isEmpty()) {
                    continue;
                }
                dishes.sort(DISH_ORDER);
                for (Dish dish : dishes) {
                    if (published >= cap) {
                        break;
                    }
                    UUID requestId = enqueue(machine, key, counter, counter, dish, outstanding,
                            nbt.getLong("ExpiryTick"), now);
                    if (requestId != null) {
                        ++published;
                        // 一位厨师同一时刻只挂一条：本轮派出去后，别的菜不再派给他
                        busy.add(dish.cook.getUUID());
                        // 跨 tick 记账：池里还没认领（owner=null）时也要能查到这份材料占用
                        commit(machine, requestId, dish);
                    } else {
                        // 入池失败 → 厨师与材料占用都要还回去，否则这道菜的料会被白占，
                        // 同一轮的后续菜 / 下一轮都会被它卡住（注释早就这么写，之前只还了 busy）
                        busy.remove(dish.cook.getUUID());
                        releaseLocal(outstanding, dish);
                    }
                }
            }
            if (orders == 0) {
                verdict(level, machine, "24 格内操作台都没有待做的顾客订单（订单还没搬上台？）");
            } else if (published > 0) {
                verdict(level, machine, "已为操作台订单派发 " + published + " 条请求（定向给能做的厨师），撤销 "
                        + cancelled + " 条" + (unpickable > 0 ? "，" + unpickable + " 道菜没有厨师能做" : ""));
            } else if (unpickable > 0) {
                verdict(level, machine, unpickable + " 道菜本轮未派（" + skipReasonText() + "），等下一轮");
            } else {
                verdict(level, machine, "操作台订单已齐备，本轮无缺口（撤销 " + cancelled + " 条）");
            }
        }

        // ---------------- 挂单夹：预烹饪 ----------------

        /**
         * 挂单夹上的预约单：<b>成品不进操作台，直接进冰箱</b>。
         *
         * <p>三条硬性前提（缺一不发）：排班表允许「自动预烹饪」且等级已解锁、挂单夹在该打单机 24 格内、
         * 24 格内至少一台冰箱（否则做好的菜没地方放）。
         */
        void publishForClips(BlockPos machine) {
            if (!AutomationConfig.autoPreCooking) {
                return;
            }
            OrderBridge.NearbyStations stations = OrderBridge.scanStationsAround(level, machine);
            if (stations.clips.isEmpty()) {
                return;
            }
            if (!MaidUtils.isScheduleBoardEnabled(level, machine, MaidUtils.SCHED_AUTO_PRE_COOKING)) {
                return;
            }
            if (!ProgressionManager.isAutoPreCookingUnlocked(level, machine)) {
                verdict(level, machine, "挂单夹预烹饪未解锁（打单机等级不足）");
                return;
            }
            BlockPos fridgePos = stations.nearestFridge(machine);
            if (fridgePos == null) {
                verdict(level, machine, "挂单夹预烹饪需要 24 格内有冰箱，未找到");
                rejectOnce(level, machine, "24 格内没有冰箱，挂单夹预烹饪跳过");
                return;
            }
            Scope scope = resolveScope(level, machine);
            RestaurantKey key = scope.key;
            if (key == null) {
                return;
            }
            long now = level.getGameTime();
            // 性能：挂单夹里一张单都没有时（常态），不必再扫冰箱池、盘点厨师、盘点材料占用
            if (!hasClipOrder(machine, stations.clips)) {
                return;
            }
            // 挂单夹是备货线：成品口径 = 冰箱
            StockPool fridge = new StockPool(level, stations.fridges);
            StockPool orphans = new StockPool(orphanCounts(machine));
            // 与操作台同一条铁律：按厨师逐个盘点，谁真能做才派给谁
            List<KitchenStock.CookStock> stocks = KitchenStock.cooksOf(level, machine);
            if (stocks.isEmpty()) {
                verdict(level, machine, "挂单夹预烹饪没有可派单的主厨");
                return;
            }
            Set<UUID> busy = busyCooks(machine, stocks);
            // 性能：所有主厨都已有活（一人一单）→ 挂单夹预烹饪本轮跳过
            if (!hasFreeCook(stocks, busy)) {
                verdict(level, machine, "所有主厨都在忙（一人一单），挂单夹本轮跳过");
                return;
            }
            // 挂单夹是「预烹饪」：成品口径就是冰箱，直取时不能再把冰箱里的数算一遍（否则冰箱→冰箱空转）
            Set<Long> coveredSupplies = new HashSet<Long>();
            for (BlockPos coveredFridge : stations.fridges) {
                coveredSupplies.add(coveredFridge.asLong());
            }
            // 材料占用口径与操作台一致（挂单夹同样是一张单多道菜共用料）
            List<Reserved> outstanding = reservedOutstanding(machine, stocks);
            // 与操作台同一口径：一人一单，在途上限 = 厨师数
            int cap = Math.max(1, Math.min(MAX_REQUESTS_PER_MACHINE, stocks.size()));
            int published = 0;
            int cancelled = 0;
            int unpickable = 0;
            for (BlockPos clipPos : stations.clips) {
                if (published >= cap) {
                    break;
                }
                if (!owns(clipPos, machine)) {
                    continue;
                }
                try {
                    BlockEntity be = level.getBlockEntity(clipPos);
                    if (!(be instanceof OrderClipBlockEntity clip)) {
                        continue;
                    }
                    ItemStack order = clip.content();
                    if (order.isEmpty()) {
                        continue;
                    }
                    CompoundTag nbt = stackTag(order);
                    if (nbt == null || !nbt.contains("FoodList")) {
                        continue;
                    }
                    CompoundTag foodList = nbt.getCompound("FoodList");
                    String orderId = nbt.contains(ModConstants.NBT_ORDER_ID)
                            ? nbt.getString(ModConstants.NBT_ORDER_ID) : "";
                    List<Dish> dishes = new ArrayList<Dish>();
                    for (String id : foodList.getAllKeys()) {
                        int need = foodList.getInt(id);
                        if (need <= 0) {
                            continue;
                        }
                        int covered = fridge.take(id, need);
                        if (covered >= need) {
                            cancelled += cancelDish(clipPos, id, "冰箱已有 " + covered + "/" + need + " 份");
                            continue;
                        }
                        if (covered < need && pendingOf(orderId, clipPos, id) > 0) {
                            dropDeadPending(orderId, clipPos, id);
                        }
                        int missing = need - covered - pendingOf(orderId, clipPos, id);
                        if (missing > 0) {
                            missing -= orphans.take(id, missing);
                        }
                        if (missing <= 0) {
                            continue;
                        }
                        String failKey = level.dimension().location() + "@" + clipPos.asLong() + "|" + id;
                        Long failUntil = BLOCKED_UNTIL.get(failKey);
                        if (failUntil != null) {
                            if (failUntil > now) {
                                continue;
                            }
                            BLOCKED_UNTIL.remove(failKey);
                        }
                        Item item = itemById(id);
                        if (item == null) {
                            rejectOnce(level, clipPos, "菜品 " + id + " 不是已注册物品，跳过");
                            BLOCKED_UNTIL.put(failKey, now + COOK_FAIL_COOLDOWN);
                            continue;
                        }
                        Dish chosen = pickDish(machine, clipPos, id, orderId, missing, item, stocks, busy,
                                coveredSupplies, queryOf(outstanding, null));
                        if (chosen == null) {
                            ++unpickable;
                            if (lastSkipKind == SKIP_NO_TOOL || lastSkipKind == SKIP_NO_MATERIAL) {
                                BLOCKED_UNTIL.put(failKey, now + INGREDIENT_COOLDOWN);
                            }
                            continue;
                        }
                        BLOCKED_UNTIL.remove(failKey);
                        dishes.add(chosen);
                        // 与操作台同一条：立刻占住，避免同一张单的菜全堆给同一位厨师
                        busy.add(chosen.cook.getUUID());
                        reserveLocal(outstanding, chosen);
                    }
                    if (dishes.isEmpty()) {
                        continue;
                    }
                    dishes.sort(DISH_ORDER);
                    for (Dish dish : dishes) {
                        if (published >= cap) {
                            break;
                        }
                        UUID requestId = enqueue(machine, key, clipPos, fridgePos, dish, outstanding,
                                nbt.getLong("ExpiryTick"), now);
                        if (requestId != null) {
                            ++published;
                            busy.add(dish.cook.getUUID());
                            commit(machine, requestId, dish);
                        } else {
                            busy.remove(dish.cook.getUUID());
                            releaseLocal(outstanding, dish);
                        }
                    }
                } catch (Throwable t) {
                    Diag.warnEvery("dispatch.clip:" + clipPos.asLong(), 400L,
                            "[烹饪派发] 挂单夹 {} 处理异常", clipPos, t);
                }
            }
            if (published > 0) {
                verdict(level, machine, "已为挂单夹预烹饪派发 " + published + " 条请求（定向给能做的厨师，落点=冰箱 "
                        + fridgePos + "）"
                        + (unpickable > 0 ? "，" + unpickable + " 道菜没有厨师能做" : ""));
            } else if (cancelled > 0) {
                verdict(level, machine, "挂单夹成品已齐，撤销 " + cancelled + " 条未下锅请求");
            } else if (unpickable > 0) {
                verdict(level, machine, "挂单夹有 " + unpickable + " 道菜本轮未派（" + skipReasonText() + "）");
            }
        }

        // ---------------- 选人 / 入池 / 撤销 ----------------

        /**
         * 选一位「确实能做这道菜」的厨师，并顺带按<b>该厨师自己的库存</b>把配方树规划好。
         *
         * <p>这就是旧版 {@code processCounter} 的核心顺序：厨具 → 这位厨师的食材 → 定人 → 才派。
         * 没人能做就返回 null（本轮不派），而不是先发任务让女仆自己去发现做不了。
         *
         * <p><b>空闲优先、其次排队</b>：先找空闲且能做的厨师；都忙时挑一位能做的<b>排队</b>
         * （请求照样入池，等他做完手上那条就接），而不是把这道菜丢掉——本体自己点菜也是这个行为。
         *
         * <p><b>绑定口径</b>（{@link Dish#bind}）：只有「并非全店厨师都能做」时才把请求定向绑给某位厨师。
         * 全店厨师都能做时不绑 owner，交给本体原生 {@code claim}（谁先闲谁接，排队与撤销都最自然，
         * 也不会出现「绑给忙的那位，另一位空闲却抢不到」）。
         *
         * <p>不派的同时会<b>替本体喊出缺什么</b>：缺厨具用 {@code no_free_block}、缺料用
         * {@code missing_item}，两个语言键与 {@link ChatBubbleUtil} 都是本体的，玩家看到的气泡和
         * 本体自己报缺料时完全一致。
         */
        Dish pickDish(BlockPos machine, BlockPos counter, String itemId, String orderId, int missing,
                      Item item, List<KitchenStock.CookStock> stocks, Set<UUID> busy,
                      Set<Long> coveredSupplies, CookingTreeBuilder.StockQuery query) {
            lastSkipKind = SKIP_NONE;
            if (stocks == null || stocks.isEmpty()) {
                lastSkipReason = "没有可用主厨（执照没绑定/店名不符）";
                return null;
            }
            // 这台打单机绑定的排班表里的配方书（null = 没放书，叶子全部不展开）
            RecipeBooks books = booksFor(level, machine);
            List<KitchenStock.CookStock> order = new ArrayList<KitchenStock.CookStock>();
            for (KitchenStock.CookStock cs : stocks) {
                if (cs != null) {
                    order.add(cs);
                }
            }
            // 距操作台近的优先（每人最多一条在途，所以不用再比任务数）
            order.sort((a, b) -> Double.compare(distanceTo(a.id, counter), distanceTo(b.id, counter)));
            int alive = 0;
            boolean hasTool = false;
            /** 有厨师被判「没划工作区」——缺厨具但原因不是「锅不够/被占」，诊断要分开说。 */
            boolean noWorkZone = false;
            /** 至少有一位厨师做不了这道菜 → 请求必须定向绑定，否则会被做不了的厨师抢走卡住。 */
            boolean anyCannot = false;
            CookingTreeBuilder.Plan report = null;
            EntityMaid reporter = null;
            /** {@code report} 这一位是否「没划工作区」——气泡文案与本体一致，但诊断原因要写准。 */
            boolean reportNoWorkZone = false;
            /** 既没有成品可搬、也没有任何配方的厨师数（全部如此才喊「无配方」）。 */
            int noRecipe = 0;
            EntityMaid noRecipeMaid = null;
            CookingTreeBuilder.Plan freePlan = null;
            EntityMaid freeCook = null;
            KitchenStock.CookStock freeStock = null;
            /** 能做这道菜、但手上已经有活的厨师数（一人一单，这轮不派给她）。 */
            int busyButCan = 0;
            for (KitchenStock.CookStock cs : order) {
                Entity entity = level.getEntity(cs.id);
                if (!(entity instanceof EntityMaid maid) || !maid.isAlive()) {
                    continue;
                }
                ++alive;
                // 先查这位厨师自己的储存区有没有成品（本体 NodePlanner 的 fetch 优先），没有才找配方开火
                // 材料可用量按容器扣（他自己看得见的箱子里，已被别的在途请求占掉多少）
                CookingTreeBuilder.Plan plan = CookingTreeBuilder.plan(level, new ItemStack(item),
                        missing, cs, maid, coveredSupplies, query, books);
                if (plan == null) {
                    // 这位厨师既没成品也没配方。不能立刻 return —— 别的厨师储存区可能正好有这道菜的成品
                    //（本体的 fetch 通路压根不需要配方，OTC 里确实有这种菜）。
                    // 同时算「做不了」：否则这条请求不绑 owner，会被这位厨师 claim 走，卡在 NO_SUPPLY 上空转。
                    anyCannot = true;
                    ++noRecipe;
                    if (noRecipeMaid == null) {
                        noRecipeMaid = maid;
                    }
                    continue;
                }
                if (!plan.canCraft) {
                    anyCannot = true;
                    if (plan.hasTool) {
                        hasTool = true;
                    } else if (!cs.unknown() && !cs.hasWorkZone) {
                        // 没划工作区：本体拿到 workZone==null 会直接 return，女仆根本不会去开火
                        noWorkZone = true;
                    }
                    // 留一位「最接近能做」的当报缺对象：有厨具的优先（缺料比缺厨具更值得说）
                    if (report == null || (!report.hasTool && plan.hasTool)) {
                        report = plan;
                        reporter = maid;
                        reportNoWorkZone = !cs.unknown() && !cs.hasWorkZone;
                    }
                    continue;
                }
                if (busy.contains(cs.id)) {
                    // 一人一单（回归 0.2.4 口径）：上次任务不做完，绝不给她派下一条。
                    // 旧写法这里是「排队候选」，请求照样入池 —— 池里能堆到 12 条，
                    // 3 位主厨也会挂出 5 条任务，料却没补，正是玩家看到的「超额发布」。
                    ++busyButCan;
                    continue;
                }
                if (freePlan == null) {
                    freePlan = plan;
                    freeCook = maid;
                    freeStock = cs;
                }
            }
            CookingTreeBuilder.Plan chosenPlan = freePlan;
            EntityMaid chosenCook = freeCook;
            KitchenStock.CookStock chosenStock = freeStock;
            if (chosenPlan == null) {
                if (alive <= 0) {
                    // 厨师不在线：不设冷却，可能下一刻区块就加载回来了
                    lastSkipReason = "厨师都不在线（区块未加载/未召唤）";
                } else if (busyButCan > 0) {
                    // 有厨师能做，只是都在忙：不弹缺料/缺厨具气泡，安静等下一轮；
                    // 也不设缺料冷却，否则她做完这单还要干等 5 秒才接下一道。
                    lastSkipKind = SKIP_BUSY;
                    lastSkipReason = "厨师都在忙（一人一单，做完手上这单再派）";
                    return null;
                } else if (noRecipe >= alive && noRecipeMaid != null) {
                    // 所有在线的厨师都既没成品也没配方：与是谁无关，喊一声
                    lastSkipKind = SKIP_NO_MATERIAL;
                    complainNoRecipe(noRecipeMaid, item, itemId);
                    return null;
                } else if (!hasTool) {
                    lastSkipKind = SKIP_NO_TOOL;
                    lastSkipReason = noWorkZone ? "厨师没划工作区（按缺厨具处理）" : "厨师工作区里没有对应厨具";
                } else {
                    lastSkipKind = SKIP_NO_MATERIAL;
                    lastSkipReason = "厨师储存区材料不够";
                }
                complain(reporter, report, itemId, reportNoWorkZone);
                return null;
            }
            // 必须绑定「算可用量那位厨师」：材料占用是按她的储存区/容器桶记的，
            // 本体 claim() 对 owner=null 的请求会让任意空闲厨师认领，接单者从另一片
            // 储存区取料时扣不到这份占用 → 同一份料被重复承诺（1.21.1 实测超发的根因）。
            // 让「算可用量 = 记账 = 实际取料」三者是同一个人；一人同时只做一条，
            // 绑定不会降低产能（busy 本来就限制同批只派一条）。
            boolean bind = chosenCook != null;
            lastSkipReason = chosenPlan.fromStock
                    ? "派给空闲厨师（储存区已有成品，直取不开火）"
                    : (bind ? "派给空闲厨师（定向）" : "派给空闲厨师（全店都能做，不绑定）");
            // queued 恒 false：改为「一人一单」后不再存在排队入池的请求
            return new Dish(itemId, orderId, missing, chosenPlan, chosenCook, bind, false, chosenStock);
        }

        /**
         * 气泡里的物品名沿用本体报缺时的格式：{@code ItemStack.getDisplayName()} 自带 COMMON 稀有度
         * 的白色样式，直接传进 {@code Component.translatable} 会在车万白底 TYPE_2 气泡上变成白字；
         * 本体 {@code MaidApproachWorkBlockTask} / {@code MaidGatherMaterialTask} 都是先
         * {@code copy().withStyle(GRAY)} 再当参数传，这里照做，保持与本体的气泡完全一致。
         */
        private static Component bubbleName(Component name) {
            return (name == null ? Component.literal("?") : name)
                    .copy().withStyle(net.minecraft.ChatFormatting.GRAY);
        }

        /**
         * 没有任何配方时替厨师喊一声（本体 {@code Resolution.Reason.NO_RECIPE} 只在 GUI tooltip 里体现，
         * 气泡这里补上，免得「不派单 + 不提示」变成黑箱）。
         */
        void complainNoRecipe(EntityMaid maid, Item item, String itemId) {
            if (maid == null || item == null) {
                return;
            }
            lastSkipReason = "没有可用配方";
            bubble(maid, itemId, Component.translatable("message.business.cook.no_recipe",
                    bubbleName(new ItemStack(item).getDisplayName())));
        }

        /**
         * 复用本体的「缺料 / 找不到空闲方块」气泡，替厨师喊出这道菜缺什么。
         *
         * <p>文案与参数格式完全照本体：
         * <ul>
         *   <li>缺厨具 → {@code message.maid_restaurant.no_free_block}，参数 = 厨具图标物品的显示名
         *       （本体 {@code MaidApproachWorkBlockTask} 在 {@code searchWorkBlock} 返回 null 时同样这么发）；</li>
         *   <li>缺材料 → {@code message.maid_restaurant.missing_item}，参数 = 该材料的第一个候选物品显示名
         *       （本体 {@code MaidGatherMaterialTask.complainMissing} 同样取 {@code getItems()[0]}）。</li>
         * </ul>
         * 只对「最接近能做的那位厨师」发，同一厨师同一道菜 10 秒内不重复。
         *
         * @param noWorkZone 这位厨师压根没划工作区（气泡仍用本体的 {@code no_free_block} 保持格式统一，
         *                   只有诊断文字区分开，免得玩家以为「锅不够/被占了」）
         */
        void complain(EntityMaid maid, CookingTreeBuilder.Plan plan, String itemId, boolean noWorkZone) {
            if (maid == null || plan == null) {
                return;
            }
            Component text = null;
            if (!plan.hasTool && plan.capability != null) {
                ItemStack icon = null;
                try {
                    icon = plan.capability.getIcon();
                } catch (Throwable ignored) {
                }
                Component tool = icon == null || icon.isEmpty()
                        ? Component.literal(plan.capability.getID() == null ? "?" : plan.capability.getID().toString())
                        : icon.getDisplayName();
                text = Component.translatable("message.maid_restaurant.no_free_block", bubbleName(tool));
                lastSkipReason = (noWorkZone ? "缺厨具（没划工作区）：" : "缺厨具：") + tool.getString();
            } else if (!plan.missing.isEmpty()) {
                CookingTreeBuilder.Missing first = plan.missing.get(0);
                lastSkipReason = "缺少 " + first.displayName().getString()
                        + "（需" + first.need + "/有" + first.have + "）";
                text = Component.translatable("message.maid_restaurant.missing_item", bubbleName(first.displayName()));
            }
            if (text == null) {
                return;
            }
            bubble(maid, itemId, text);
        }

        /** 发一条气泡（同一厨师同一道菜 10 秒内不重复），失败静默降级。 */
        private void bubble(EntityMaid maid, String itemId, Component text) {
            if (maid == null || text == null) {
                return;
            }
            String key = maid.getUUID() + "|" + itemId;
            long now = level.getGameTime();
            Long until = COMPLAIN_UNTIL.get(key);
            if (until != null && until > now) {
                return;
            }
            COMPLAIN_UNTIL.put(key, now + COMPLAIN_COOLDOWN);
            try {
                ChatBubbleUtil.setTextChatBubble(maid, text);
            } catch (Throwable t) {
                // 本体升级改名时静默降级（气泡只是提示，不能因为提示失败影响派发）
                Diag.warn("dispatch.bubble_fail", "[烹饪派发] 报缺气泡发送失败 菜品={}", itemId, t);
            }
        }

        private String skipReasonText() {
            return lastSkipReason == null ? "缺料/缺厨具/厨师都在忙" : lastSkipReason;
        }

        private double distanceTo(UUID maidId, BlockPos pos) {            Entity entity = level.getEntity(maidId);
            if (entity == null) {
                return Double.MAX_VALUE;
            }
            // 目标可能是船上的 plot 坐标，必须把实体换算到目标所在空间再比
            return SpaceUtil.distSqr(entity, pos);
        }

        /**
         * 当前「已经有活在手上」的厨师：池里任何已被认领的请求（含女仆自己从池里认领的），
         * 加上账本里还没结束且记了归属的请求。
         *
         * <p>口径与旧版「{@code CookRequestHandler.size() > 0} 就跳过该厨师」一致：
         * 一位厨师同一时刻只该有一条烹饪任务，多派会互相踩。
         */
        Set<UUID> busyCooks(BlockPos machine, List<KitchenStock.CookStock> stocks) {
            Set<UUID> busy = new HashSet<UUID>();
            // ① 账本里还没收账、并且请求确实还活着（在池里排队/已认领，或节点已经开始推进）的归属。
            // 本体 claim() 只写 Entry.owner，条目仍在 entries 里，只有 submit()（做完提交）才移除，
            // 所以「池里有这条」= 人还在做这件事，可以放心算忙。
            // 反过来，请求已被本体丢弃/清理掉时不算忙，否则厨师会被僵尸账永久锁死；
            // 材料占用照旧由账本保留（防超发），两者口径分开。
            for (CookingLedger.Rec rec : ledger.snapshot()) {
                if (!rec.dim.equals(dim) || rec.machine != machine.asLong() || rec.owner == null) {
                    continue;
                }
                if (poolOf(machine).containsKey(rec.id) || isExecuting(machine, rec.id)) {
                    busy.add(rec.owner);
                }
            }
            // ② 池里任何已被认领的请求（含本体自己发的、账本没记的）
            for (UUID owner : poolOf(machine).values()) {
                if (owner != null) {
                    busy.add(owner);
                }
            }
            // ③ 女仆手上还有 TaskManager 任务（烹饪收尾/备菜/别的活）：也算忙，避免一人挂两条。
            // hasMaidTask 自带「心跳超时强制释放」，不会把真卡死的女仆永久锁住。
            if (stocks != null) {
                for (KitchenStock.CookStock cs : stocks) {
                    if (cs != null && cs.id != null && TaskManager.getInstance().hasMaidTask(cs.id)) {
                        busy.add(cs.id);
                    }
                }
            }
            return busy;
        }

        /**
         * 本店还有没有空闲主厨（一人一单口径）。
         *
         * <p>沿用 0.2.4-fix3 的 {@code hasIdleChef} 早退：所有主厨都在忙时，整轮派发（冰箱扫描、
         * 逐厨师摊配方树、占用盘点）不可能派出任何一条，纯属白烧 CPU，直接跳过整台机器。
         */
        boolean hasFreeCook(List<KitchenStock.CookStock> stocks, Set<UUID> busy) {
            if (stocks == null || stocks.isEmpty()) {
                return false;
            }
            for (KitchenStock.CookStock cs : stocks) {
                if (cs != null && cs.id != null && !busy.contains(cs.id)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 把刚入池的请求<b>定向绑定</b>给指定厨师。
         *
         * <p>本体 {@code RequestPool} 的 {@code owner} 字段是私有的，且唯一公开的绑定入口
         * {@code claim(maid)} 只能「认领第一条无主请求」——会误抢别人的。这里直接反射写
         * {@code Entry.owner}：之后该厨师 {@code claim} 时第一轮就命中自己这条，别的厨师拿不到。
         *
         * <p>反射失败（本体升级改名）时降级为「不绑定」，退回 FIFO；因为已保证「一位厨师同一时刻
         * 只有一条在途」，误领概率很低，诊断里会看到绑定=false。
         */
        boolean bindOwner(BlockPos machine, UUID requestId, UUID owner) {
            try {
                CookingRequestBus b = bus();
                RestaurantKey key = keyOf(machine);
                if (b == null || key == null) {
                    return false;
                }
                RequestPool<CookingRequest> pool = b.pool(key.uuid());
                if (pool == null) {
                    return false;
                }
                for (Object raw : pool.getEntries()) {
                    if (!(raw instanceof RequestPool.Entry)) {
                        continue;
                    }
                    RequestPool.Entry entry = (RequestPool.Entry) raw;
                    if (!requestId.equals(entry.getId())) {
                        continue;
                    }
                    if (ENTRY_OWNER_FIELD == null && !ENTRY_OWNER_RESOLVED) {
                        ENTRY_OWNER_RESOLVED = true;
                        try {
                            java.lang.reflect.Field f = entry.getClass().getDeclaredField("owner");
                            f.setAccessible(true);
                            ENTRY_OWNER_FIELD = f;
                        } catch (Throwable t) {
                            Diag.warn("dispatch.owner_field", "[烹饪派发] 无法定位请求归属字段（本体可能升级了），退回 FIFO 认领", t);
                        }
                    }
                    if (ENTRY_OWNER_FIELD == null) {
                        return false;
                    }
                    ENTRY_OWNER_FIELD.set(entry, owner);
                    return true;
                }
            } catch (Throwable t) {
                Diag.warn("dispatch.bind_owner", "[烹饪派发] 绑定请求归属失败 请求={}", requestId, t);
            }
            return false;
        }

        /**
         * 派发时的材料快照：每样输入「现有/需要」。
         *
         * <p>只用来看「到底是真缺料，还是我们账算错」——玩家报「多派了」时，
         * 拿这行和箱子里实际数量一对就能定案，不用再猜。
         */
        private String materialBrief(Dish dish, List<Reserved> outstanding) {
            try {
                if (dish == null || dish.plan == null || dish.plan.node == null
                        || dish.stock == null || dish.cook == null) {
                    return "-";
                }
                StringBuilder sb = new StringBuilder();
                // 打印「扣掉在途占用之后」的可用量：否则日志写着「有 6」而判定说不够，
                // 排查时会以为是库存读错（0.3.0 实测踩过）。扣除按容器算，与判定同一口径。
                CookingTreeBuilder.StockQuery query = queryOf(outstanding, dish.self);
                for (var child : dish.plan.node.getChildren()) {
                    if (child == null || child.getIngredient() == null || child.getIngredient().isEmpty()) {
                        continue;
                    }
                    int need = child.getCount();
                    int have = dish.stock.count(level, dish.cook, child.getIngredient());
                    int usable = query.available(level, dish.cook, dish.stock,
                            child.getIngredient(), Math.max(1, have));
                    if (sb.length() > 0) {
                        sb.append(' ');
                    }
                    sb.append(child.getIngredient().getItems()[0].getHoverName().getString())
                      .append(' ').append(have);
                    if (usable < have) {
                        sb.append("->").append(usable);
                    }
                    sb.append('/').append(need);
                }
                return sb.length() == 0 ? "-" : sb.toString();
            } catch (Throwable t) {
                return "-";
            }
        }

        private UUID enqueue(BlockPos machine, RestaurantKey key, BlockPos source, BlockPos landing,
                             Dish dish, List<Reserved> outstanding, long expiry, long now) {
            CookingRequestBus b = bus();
            if (b == null) {
                return null;
            }
            // 账本与在途量记「这一轮实际请求的份数」：有余数时它小于缺口，零头下一轮再派
            int reqCount = dish.plan.node == null ? dish.missing : Math.max(1, dish.plan.node.getCount());
            // 只有「不是全店厨师都能做」时才定向绑定；否则 owner=null，交给本体谁先闲谁接
            UUID owner = (dish.cook != null && dish.bind) ? dish.cook.getUUID() : null;
            try {
                CookingRequest request = new CookingRequest(dish.plan.node);
                // 0.5.4a 的 enqueue 多了一个 createdAt 参数，走兼容层
                if (!MaidRestaurantCompat.enqueueCooking(this.level, key.uuid(), request)) {
                    return null;
                }
                boolean bound = owner != null && bindOwner(machine, request.id, owner);
                if (bound) {
                    // 防御：若该厨师名下已有别的已认领请求（本体自己派给她的任务等），立刻撤回本条。
                    // 同一池里两条 owner=她 会让本体 submit(maid) 撤掉列表里第一条 owner 匹配的条目，
                    // 可能撤错——真正做完的那条永远留在池里变成僵尸认领，之后新单她就再也不接了。
                    boolean conflict = false;
                    for (Map.Entry<UUID, UUID> e : poolOf(machine).entrySet()) {
                        if (!request.id.equals(e.getKey()) && owner.equals(e.getValue())) {
                            conflict = true;
                            break;
                        }
                    }
                    if (conflict) {
                        Diag.warnEvery("dispatch.dup_owner." + owner, 1200L,
                                "[烹饪派发] 厨师 {} 名下已有别的请求（本体任务），本次不派发", owner);
                        try {
                            b.cancel(key.uuid(), request.id);
                        } catch (Throwable ignored) {
                        }
                        return null;
                    }
                }
                ledger.put(new CookingLedger.Rec(request.id, dim, machine.asLong(), source.asLong(),
                        landing == null ? 0L : landing.asLong(), dish.itemId, reqCount, now, expiry,
                        owner, dish.orderId));
                addPending(pendingKey(dish.orderId, source.asLong()), dish.itemId, reqCount);
                // 让本轮后续（特别是备餐区 syncServingZones）立刻看到这条的归属，不必等下一轮。
                // 未绑定时也要登记 id：否则 poolOf 的快照里没有它，下一轮「池里还有哪些请求」就漏了这条
                Map<UUID, UUID> view = pools.get(machine.asLong());
                if (view != null) {
                    view.put(request.id, owner);
                }
                // 派单明细（材料账面 + 配方树）只在 performance.toml 的 debugPerformance 打开时才打：
                // 正常游玩时它是一单一条但会一直滚，排查时才需要。
                if (Diag.on()) {
                    String mode = dish.plan.fromStock
                            ? "储存区直取(不开火)"
                            : "开火" + dish.plan.craftTimes + "次×产出" + dish.plan.resultCount
                              + "=总" + dish.plan.totalOutput + "份(多" + dish.plan.waste + ")";
                    Diag.debug("[烹饪派发] 来源={} 店={} 补做 {}x{}（缺{}）厨师={} 绑定={} 请求={} 落点={} {} 材料={}",
                            source, key.name(), dish.itemId, reqCount, dish.missing,
                            dish.cook == null ? "-" : dish.cook.getName().getString(), bound, request.id, landing,
                            mode, materialBrief(dish, outstanding));
                    // 成品直取：把「本体供给源认为这道成品在哪几个容器、各几个」打出来。
                    // 排查「不做菜直接要成品」时，这一行能直接看出数的是哪口箱子/操作台。
                    if (dish.plan.fromStock && dish.stock != null && dish.plan.node != null) {
                        Diag.debug("[烹饪派发] 直取来源 {}：{}", dish.itemId,
                                dish.stock.supplyDetail(level, dish.cook,
                                        dish.plan.node.getIngredient(), Math.max(1, reqCount)));
                    }
                }
                return request.id;
            } catch (Throwable t) {
                Diag.warn("dispatch.enqueue_fail", "[烹饪派发] 入池失败 菜品={}", dish.itemId, t);
                return null;
            }
        }

        /**
         * 撤销「某来源某道菜」的请求，<b>只撤还没下锅的</b>。
         *
         * <p>「下锅」的判据是 {@link #isExecuting}（本体把节点标成 {@code EXECUTING}），
         * <b>不是</b> {@code owner != null}——我们派发时会预绑 owner，用 owner 判会让请求永远撤不掉。
         *
         * <p>已下锅的保留：主厨可能正拿着半成品，强行撤掉他手上的请求会让他不知道该怎么办，
         * 锅里正在烧的成品也没人收；多做出来的成品留在操作台/冰箱里，下一张单会直接算进「已有」。
         */
        int cancelDish(BlockPos source, String item, String reason) {
            long sourceLong = source.asLong();
            int removed = 0;
            for (CookingLedger.Rec rec : ledger.snapshot()) {
                if (!rec.dim.equals(dim) || rec.source != sourceLong || !rec.item.equals(item)) {
                    continue;
                }
                BlockPos machine = BlockPos.of(rec.machine);
                if (isExecuting(machine, rec.id)) {
                    continue;
                }
                // 成品已经够了：请求可能已被本体提交而从池里消失，cancelRequest 会返回 false。
                // 这里仍必须删账本并归还材料占用，否则成品覆盖了缺口，料却被永久白占。
                boolean poolMissing = poolTrusted(machine) && !poolOf(machine).containsKey(rec.id);
                if (poolMissing || cancelRequest(machine, rec.id)) {
                    ledger.remove(rec.id);
                    addPending(pendingKey(rec.orderId, rec.source), item, -rec.count);
                    ++removed;
                }
            }
            if (removed > 0) {
                Diag.debug("[烹饪派发] 撤销 {} 的 {} 未下锅请求 {} 条（{}）",
                        source, item, removed, reason);
            }
            return removed;
        }

        private boolean cancelRequest(BlockPos machine, UUID requestId) {
            CookingRequestBus b = bus();
            RestaurantKey key = keyOf(machine);
            if (b == null || key == null) {
                return false;
            }
            try {
                return b.cancel(key.uuid(), requestId);
            } catch (Throwable t) {
                return false;
            }
        }

        // ---------------- 回收 ----------------

        void cleanup() {
            long now = level.getGameTime();
            BLOCKED_UNTIL.entrySet().removeIf(e -> e.getValue() == null || e.getValue() <= now);
            for (CookingLedger.Rec rec : ledger.snapshot()) {
                if (!rec.dim.equals(dim)) {
                    continue;
                }
                BlockPos machine = BlockPos.of(rec.machine);
                // 收账口径回到「本体的请求是否还活着」（0.2.4-fix3 的语义）：
                // 请求从池里消失 = 这件事已经结束（做完提交 / 被本体撤销 / 女仆失败后丢弃），
                // 账本必须跟着收。否则账本既白占材料，又让 pendingOf 虚高、把缺口算成已满足 → 漏单。
                // 宽限 POOL_GONE_GRACE 让「提交后女仆走过去放成品」这段先别还料。
                if (poolTrusted(machine) && !poolOf(machine).containsKey(rec.id)
                        && !isExecuting(machine, rec.id)
                        && rec.created > 0 && now - rec.created > POOL_GONE_GRACE) {
                    ledger.remove(rec.id);
                    addPending(pendingKey(rec.orderId, rec.source), rec.item, -rec.count);
                    continue;
                }
                BlockPos source = BlockPos.of(rec.source);
                boolean orderGone = !hasOrderAt(source, rec.orderId);
                if (orderGone) {
                    // 订单可能只是被搬到本机另一个站点（挂单夹 → 操作台）。
                    // 请求还在做，收账会让新站点以为「没有在途」，同一道菜被再做一遍
                    // （实测：挂单夹 2 个青团，订单搬上台后又被派了一次）。
                    // 找到新位置就把来源改过去，账本 / 材料占用 / 在途量全部继续有效。
                    BlockPos moved = locateOrder(machine, rec.orderId);
                    if (moved != null) {
                        if (moved.asLong() != rec.source) {
                            ledger.put(rec.relocated(moved.asLong()));
                            if (rec.orderId.isEmpty()) {
                                // 旧记录的在途量按来源坐标分桶，搬了位置要跟着迁移
                                addPending(pendingKey("", rec.source), rec.item, -rec.count);
                                addPending(pendingKey("", moved.asLong()), rec.item, rec.count);
                            }
                        }
                        continue;
                    }
                }
                boolean expired = rec.expiry > 0 && now > rec.expiry;
                boolean stale = rec.created > 0 && now - rec.created > ENTRY_TIMEOUT;
                if (!orderGone && !expired && !stale) {
                    continue;
                }
                // 已下锅的一律保留：让主厨把手上这份做完，成品落台/冰箱不会丢。
                // 判据用 isExecuting（本体节点进度），不能用 owner（我们预绑过，恒为非 null）。
                // 但「超时到 ENTRY_TIMEOUT 还没做完」说明是真的卡住了（女仆被带走/寻路失败/料被抢），
                // 这时必须撤掉重派，否则订单一直缺这一份。
                if (!stale && isExecuting(machine, rec.id)) {
                    continue;
                }
                // 请求已经不在池里时 cancelRequest 会返回 false，但订单消失/过期/超时都要收账，
                // 否则账本与材料占用永远不结束。只有「池读不到」时才保守不动。
                boolean poolMissing = poolTrusted(machine) && !poolOf(machine).containsKey(rec.id);
                if (poolMissing || cancelRequest(machine, rec.id)) {
                    ledger.remove(rec.id);
                    if (stale && !orderGone && !expired) {
                        // 键必须与派发时的 failKey 同格式（维度@来源坐标|菜品），
                        // 旧写法少了维度前缀，冷却写进去也永远查不到 → 超时重派会被下一轮立刻接上。
                        BLOCKED_UNTIL.put(dim + "@" + rec.source + "|" + rec.item, now + RETRY_COOLDOWN);
                    }
                }
            }
            KEY_CACHE.entrySet().removeIf(e -> now - e.getValue().tick > KEY_CACHE_TICKS * 4);
        }

        /** 本机名下的挂单夹里是否真挂着一张带 FoodList 的订单（重活前的廉价预判）。 */
        boolean hasClipOrder(BlockPos machine, List<BlockPos> clips) {
            if (clips == null || clips.isEmpty()) {
                return false;
            }
            for (BlockPos clipPos : clips) {
                if (!owns(clipPos, machine)) {
                    continue;
                }
                ItemStack order = orderAt(clipPos);
                if (order.isEmpty()) {
                    continue;
                }
                CompoundTag tag = stackTag(order);
                if (tag != null && tag.contains("FoodList")) {
                    return true;
                }
            }
            return false;
        }

        /** 本机名下的操作台上是否真有一张带 FoodList 的订单（重活前的廉价预判）。 */
        boolean hasCookableOrder(BlockPos machine, List<BlockPos> counters) {
            if (counters == null || counters.isEmpty()) {
                return false;
            }
            for (BlockPos counter : counters) {
                if (!owns(counter, machine)) {
                    continue;
                }
                ItemStack order = orderAt(counter);
                if (order.isEmpty()) {
                    continue;
                }
                CompoundTag tag = stackTag(order);
                if (tag != null && tag.contains("FoodList")) {
                    return true;
                }
            }
            return false;
        }

        /** 该站点（操作台/挂单夹）上是否还挂着订单；给了订单 id 就要求是<b>同一张</b>单。 */
        boolean hasOrderAt(BlockPos pos, String orderId) {
            ItemStack stack = orderAt(pos);
            if (stack.isEmpty()) {
                return false;
            }
            if (orderId == null || orderId.isEmpty()) {
                return true;
            }
            CompoundTag tag = stackTag(stack);
            return tag != null && orderId.equals(tag.getString(ModConstants.NBT_ORDER_ID));
        }

        /** 取站点上挂着的订单（挂单夹 / 操作台槽 0），没有则返回 {@link ItemStack#EMPTY}。 */
        ItemStack orderAt(BlockPos pos) {
            BlockEntity be = level.getBlockEntity(pos);
            if (be instanceof OrderClipBlockEntity clip) {
                return clip.content();
            }
            if (be instanceof TakeoutBoxBlockEntity box) {
                NonNullList<ItemStack> items = box.getItems();
                if (items == null || items.size() <= OtcStorages.ORDER_SLOT) {
                    return ItemStack.EMPTY;
                }
                ItemStack stack = items.get(OtcStorages.ORDER_SLOT);
                return !stack.isEmpty() && stack.getItem() instanceof OrderItem ? stack : ItemStack.EMPTY;
            }
            return ItemStack.EMPTY;
        }

        /**
         * 本机 24 格内哪个站点挂着这张订单。
         *
         * <p>订单会在挂单夹和操作台之间被搬运，坐标变了但订单没变。收账前用它区分
         * 「订单被挪走了」和「订单真的被取消了」——前者绝不能收账，否则新位置会重复派单。
         */
        BlockPos locateOrder(BlockPos machine, String orderId) {
            if (orderId == null || orderId.isEmpty()) {
                return null;
            }
            OrderBridge.NearbyStations stations = OrderBridge.scanStationsAround(level, machine);
            List<BlockPos> all = new ArrayList<BlockPos>(stations.counters);
            all.addAll(stations.clips);
            for (BlockPos pos : all) {
                ItemStack stack = orderAt(pos);
                if (stack.isEmpty()) {
                    continue;
                }
                CompoundTag tag = stackTag(stack);
                if (tag != null && orderId.equals(tag.getString(ModConstants.NBT_ORDER_ID))) {
                    return pos.immutable();
                }
            }
            return null;
        }

        // ---------------- 备餐区（D12） ----------------

        /**
         * 让「认领了我们发的请求」的厨师把备餐区指向该请求的落点；请求完毕且超过宽限后还原。
         * 落点从落盘的账本里读，所以重启后也能继续把成品送对地方。
         */
        void syncServingZones() {
            // 只有「该厨师在池里名下确实只有我们这一条请求」时才顶备餐区。
            // 若她还挂着别的已认领请求（例如本体菜单/补货单发给她的烹饪任务），顶掉备餐区会把
            // 本体的成品也引到我们的操作台，本体任务存菜失败或卡死；一人两条 owner 还会让本体
            // submit 撤错条目。这种时候不顶替，宁可我们这条只是分不到厨师也不碰本体任务。
            Map<UUID, BlockPos> desired = new HashMap<UUID, BlockPos>();
            for (CookingLedger.Rec rec : ledger.snapshot()) {
                if (!rec.dim.equals(dim) || rec.landing == 0L) {
                    continue;
                }
                BlockPos machine = BlockPos.of(rec.machine);
                Map<UUID, UUID> view = poolOf(machine);
                UUID owner = view.get(rec.id);
                if (owner == null) {
                    continue;
                }
                int owned = 0;
                for (UUID o : view.values()) {
                    if (owner.equals(o)) {
                        ++owned;
                    }
                }
                if (owned != 1) {
                    Diag.warnEvery("zone.skip_foreign." + owner, 1200L,
                            "[备餐区] 厨师 {} 名下还有别的请求（本体任务），本次不顶替备餐区", owner);
                    continue;
                }
                desired.putIfAbsent(owner, BlockPos.of(rec.landing));
            }
            if (desired.isEmpty() && ZONE_OWNERS.isEmpty()) {
                return;
            }
            Set<UUID> targets = new HashSet<UUID>(ZONE_OWNERS);
            targets.addAll(desired.keySet());
            for (UUID maidId : targets) {
                Entity entity = level.getEntity(maidId);
                if (!(entity instanceof EntityMaid maid) || !maid.isAlive()) {
                    // 女仆不在本维度/未加载：保留快照，等它回来再还原，避免丢掉原备餐区
                    continue;
                }
                BlockPos want = desired.get(maidId);
                if (want != null) {
                    if (OtcStorages.applyServingZone(maid, want)) {
                        ZONE_OWNERS.add(maidId);
                    } else if (OtcStorages.hasServingZone(maid)) {
                        // 之前顶过备餐区、这次却顶不上（如 ChefInformation 被清空）：按快照还原，
                        // 不能把旧快照留在内存里占着位置
                        OtcStorages.restoreServingZone(maid);
                        ZONE_OWNERS.remove(maidId);
                    }
                    continue;
                }
                // 我们的请求已经不在她名下（提交/取消/改挂别人）→ 立刻还原，不再留宽限窗口：
                // 她随时可能接本体自己的单，多顶一秒都是风险。
                if (OtcStorages.hasServingZone(maid)) {
                    OtcStorages.restoreServingZone(maid);
                }
                ZONE_OWNERS.remove(maidId);
            }
        }

        /** 该站点是否归属这台打单机：取距离最近的已激活打单机。 */
        boolean owns(BlockPos pos, BlockPos machine) {
            BlockPos owner = OrderBridge.nearestActivatedMachine(level, pos, 0);
            return owner == null || owner.equals(machine);
        }
    }

    // ==================== 归属解析 ====================

    /**
     * 找出「属于这台打单机这家店」的厨师，并用<b>该厨师执照上的</b> RestaurantKey 作为池键。
     *
     * <p>为什么不用打单机上的店名字段直接拼 key：{@link RestaurantKey} 含 owner UUID，而 OTC 只存
     * 店主显示名，拼不出等价的 UUID；而本体的 {@code isOwnerValid} 要求 key <b>完全相等</b>。
     * 用真实执照的 key 入池，才能保证对应的厨师一定能认领。
     *
     * <p>白名单语义与 {@link RestaurantOwner#canServe} 一致：打单机没登记店名、找不到同店厨师，
     * 一律返回 null（不派发），不再“随便找个厨师”。
     */
    private static Scope resolveScope(ServerLevel level, BlockPos machine) {
        long now = level.getGameTime();
        String cacheKey = level.dimension().location() + "@" + machine.asLong();
        Scope cache = KEY_CACHE.get(cacheKey);
        if (cache != null && now - cache.tick < KEY_CACHE_TICKS) {
            return cache;
        }
        String shopName = RestaurantOwner.normalize(RestaurantOwner.machineName(level, machine));
        if (shopName == null) {
            rejectOnce(level, machine, "打单机没有登记店名（白名单语义下无法判定归属），请先用命名牌/界面给这台打单机起店名");
            Scope empty = new Scope(null, null, now, "打单机没有登记店名");
            KEY_CACHE.put(cacheKey, empty);
            return empty;
        }
        RestaurantKey found = null;
        EntityMaid cook = null;
        for (EntityMaid maid : TaskManager.getInstance().getCachedMaids(level)) {
            if (maid == null || !maid.isAlive() || !MaidUtils.isCookMaid(maid)) {
                continue;
            }
            if (!RestaurantOwner.canServe(level, maid, machine)) {
                continue;
            }
            // 池键必须是「厨师执照」上的 key：侍者执照同名也不算（否则发出去的请求没人认领）。
            RestaurantKey chefKey = RestaurantOwner.chefKeyOf(level, maid);
            if (chefKey != null) {
                found = chefKey;
                cook = maid;
                break;
            }
        }
        Scope fresh = new Scope(found, cook, now,
                found == null ? "附近没有店名一致且持有厨师执照的主厨" : null);
        KEY_CACHE.put(cacheKey, fresh);
        return fresh;
    }

    /** 只取池键（历史调用点用）。 */
    private static RestaurantKey resolveKey(ServerLevel level, BlockPos machine) {
        return resolveScope(level, machine).key;
    }

    // ==================== 杂项 ====================

    /** 取订单物品的 NBT（空物品返回 null）。 */
    private static CompoundTag stackTag(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        return ItemStackUtils.getTag(stack);
    }

    /** 从一条已入池的请求根节点反推它要做哪道菜（升级遗留请求归位用）。 */
    private static String itemIdOf(CookingRequest request) {
        try {
            if (request == null || request.root == null) {
                return null;
            }
            Ingredient ingredient = request.root.getIngredient();
            if (ingredient == null) {
                return null;
            }
            ItemStack[] stacks = ingredient.getItems();
            if (stacks.length == 0 || stacks[0].isEmpty()) {
                return null;
            }
            ResourceLocation id = BuiltInRegistries.ITEM.getKey(stacks[0].getItem());
            return id == null ? null : id.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static Item itemById(String id) {
        try {
            ResourceLocation rl = ResourceLocation.tryParse(id);
            return rl == null ? null : BuiltInRegistries.ITEM.getOptional(rl).orElse(null);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 记录某台打单机最近一次的派发判定（给 {@code /mrb diag} 用）。
     *
     * <p>键必须带维度：主世界与下界同坐标会互相覆盖，玩家看到的判定就变成另一家店的。
     * 这张表只是诊断用，条目数超过上限时整体清空即可（下一轮会重新写）。
     */
    private static void verdict(ServerLevel level, BlockPos machine, String text) {
        if (level == null || machine == null) {
            return;
        }
        try {
            if (VERDICT.size() > 256) {
                VERDICT.clear();
            }
            VERDICT.put(level.dimension().location() + "@" + machine.asLong(), text);
        } catch (Throwable ignored) {
        }
    }

    /** 读 OTC 打单机的营业开关 {@code active}（决定 OTC 会不会生成顾客订单）。 */
    public static boolean isMachineActive(BlockEntity be) {
        try {
            // 拿不到字段时按「已开启」处理，绝不因为反射失败卡住整条链路
            return !resolveActiveField(be) || ACTIVE_FIELD.getBoolean(be);
        } catch (Throwable t) {
            return true;
        }
    }

    private static boolean resolveActiveField(BlockEntity be) {
        if (!ACTIVE_FIELD_RESOLVED) {
            ACTIVE_FIELD_RESOLVED = true;
            try {
                java.lang.reflect.Field field = be.getClass().getDeclaredField("active");
                field.setAccessible(true);
                ACTIVE_FIELD = field;
            } catch (Throwable ignored) {
                ACTIVE_FIELD = null;
            }
        }
        return ACTIVE_FIELD != null;
    }

    /** 派发器运行统计（诊断用，只读）。 */
    public static String runtimeStats() {
        StringBuilder sb = new StringBuilder();
        sb.append("派发器: 已执行 ").append(RUNS).append(" 轮");
        if (!LAST_RUN_TICK.isEmpty()) {
            for (Map.Entry<String, Long> e : LAST_RUN_TICK.entrySet()) {
                sb.append("，").append(e.getKey()).append(" 最后执行于 ").append(e.getValue());
            }
        }
        if (RUNS == 0L) {
            sb.append("  ⚠ 从未执行：检查 BusinessManager 是否在跑、automation.toml 的 autoPreCooking");
        }
        return sb.toString();
    }

    /** 某台打单机最近一次的派发判定（诊断用）。 */
    public static String verdictOf(ServerLevel level, BlockPos machine) {
        if (level == null || machine == null) {
            return null;
        }
        return VERDICT.get(level.dimension().location() + "@" + machine.asLong());
    }

    private static void rejectOnce(ServerLevel level, BlockPos pos, String reason) {
        try {
            long now = level.getGameTime();
            String key = level.dimension().location() + "@" + pos.asLong() + "|" + reason;
            Long last = REJECT_LOG.get(key);
            if (last != null && now - last < 1200L) {
                return;
            }
            REJECT_LOG.put(key, now);
            String posKey = level.dimension().location() + "@" + pos.asLong();
            if (reason.equals(REJECT_DETAIL.put(posKey, reason))) {
                return;
            }
            if (PerformanceConfig.debugPerformance) {
                Diag.debug("[烹饪派发] 来源 {} 跳过：{}", pos, reason);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 调试用：清空本店的烹饪请求池，并抹掉这台打单机名下的账本记录。
     *
     * <p>用途：升级到「账本落盘」之前的存档里可能残留重复请求（旧版本每次重进都会再派一遍）。
     * 那些请求不归账本管，普通撤销逻辑碰不到它们，只能整池清掉重新开始。
     */
    public static String clearRequests(ServerLevel level, BlockPos machine) {
        RestaurantKey key = resolveKey(level, machine);
        if (key == null) {
            return "找不到与本机店名一致的厨师执照，无法定位请求池";
        }
        int pooled;
        try {
            CookingRequestBus bus = CookingRequestBus.getInstance(level);
            RequestPool<CookingRequest> pool = bus.pool(key.uuid());
            pooled = pool == null ? 0 : pool.getEntries().size();
            bus.clear(key.uuid());
        } catch (Throwable t) {
            return "清空请求池失败：" + t;
        }
        int records = 0;
        CookingLedger ledger = CookingLedger.get(level);
        String dim = level.dimension().location().toString();
        for (CookingLedger.Rec rec : ledger.snapshot()) {
            if (rec.dim.equals(dim) && rec.machine == machine.asLong()) {
                ledger.remove(rec.id);
                ++records;
            }
        }
        return "已清空本店烹饪请求 " + pooled + " 条，抹掉账本记录 " + records + " 条";
    }

    /** 供调试命令：输出某台打单机当前会被派发什么。 */
    public static String describe(ServerLevel level, BlockPos machine) {
        StringBuilder sb = new StringBuilder();
        BlockEntity be = level.getBlockEntity(machine);
        if (!(be instanceof OrderMachineBlockEntity)) {
            return "该位置不是下单了打单机";
        }
        String shop = RestaurantOwner.machineName(level, machine);
        RestaurantKey key = resolveKey(level, machine);
        sb.append("店名=").append(shop == null ? "(未命名)" : shop)
          .append("  执照店名=").append(key == null ? "(无匹配厨师执照)" : key.name())
          .append('\n');
        OrderBridge.NearbyStations stations = OrderBridge.scanStationsAround(level, machine);
        BlockPos counter = stations.nearestCounter(machine);
        BlockPos fridge = stations.nearestFridge(machine);
        Pass pass = new Pass(level);
        pass.buildPendingIndex();
        StockPool fridgePool = new StockPool(level, stations.fridges);
        sb.append("派发中：账本 ").append(pass.ledger.size()).append(" 条未完成请求，备餐区接管 ")
          .append(ZONE_OWNERS.size()).append(" 位厨师（认领后 0-1 秒内生效）\n");
        sb.append("厨房（全店并集，仅诊断）：").append(KitchenStock.describe(KitchenStock.of(level, machine))).append('\n');
        sb.append("落点：操作台=").append(counter == null ? "(无)" : counter.toShortString())
          .append("  冰箱=").append(fridge == null ? "(无)" : fridge.toShortString())
          .append("  挂单夹=").append(stations.clips.size()).append(" 个\n");
        // 派发判定用的口径：每位厨师自己的厨具 + 自己的储存区
        List<KitchenStock.CookStock> stocks = KitchenStock.cooksOf(level, machine);
        sb.append("按厨师盘点（派发判定口径）：");
        if (stocks.isEmpty()) {
            sb.append("(没有符合条件的主厨)\n");
        } else {
            sb.append('\n');
            for (KitchenStock.CookStock cs : stocks) {
                sb.append("  - ").append(KitchenStock.describeCook(cs)).append('\n');
            }
        }
        sb.append("操作台订单（只处理 24 格内、归属本机的台；成品口径=本台槽1-12 + 冰箱池）：\n");
        int counterOrders = 0;
        for (BlockPos counterPos : stations.counters) {
            if (!pass.owns(counterPos, machine)
                    || !(level.getBlockEntity(counterPos) instanceof TakeoutBoxBlockEntity box)) {
                continue;
            }
            NonNullList<ItemStack> items = box.getItems();
            if (items == null || items.size() <= OtcStorages.ORDER_SLOT) {
                continue;
            }
            ItemStack order = items.get(OtcStorages.ORDER_SLOT);
            if (order.isEmpty() || !(order.getItem() instanceof OrderItem)) {
                continue;
            }
            ++counterOrders;
            Map<String, Integer> local = OrderBridge.foodInCounter(level, counterPos);
            appendFoodList(sb, "  · 操作台 " + counterPos.toShortString() + ": ", stackTag(order), local,
                    fridgePool, counterPos, pass, level, stocks, diagnosticCovered(stations, counterPos),
                    machine);
        }
        if (counterOrders == 0) {
            sb.append("  （无：24 格内操作台槽 0 都没有订单）\n");
        }
        sb.append("挂单夹订单（预烹饪，成品进冰箱）：\n");
        int clipOrders = 0;
        StockPool clipFridge = new StockPool(level, stations.fridges);
        for (BlockPos clipPos : stations.clips) {
            if (!pass.owns(clipPos, machine)
                    || !(level.getBlockEntity(clipPos) instanceof OrderClipBlockEntity clip)) {
                continue;
            }
            ItemStack order = clip.content();
            if (order.isEmpty()) {
                continue;
            }
            ++clipOrders;
            appendFoodList(sb, "  · 挂单夹 " + clipPos.toShortString() + ": ", stackTag(order),
                    new HashMap<String, Integer>(), clipFridge, clipPos, pass, level, stocks,
                    diagnosticCovered(stations, null), machine);
        }
        if (clipOrders == 0) {
            sb.append("  （无）\n");
        }
        sb.append("附近女仆（判定口径=执照店名 vs 打单机店名）：\n");
        int shown = 0;
        for (EntityMaid maid : level.getEntitiesOfClass(EntityMaid.class,
                SpaceUtil.worldBox(level, machine, 16.0))) {
            if (shown++ >= 20) {
                sb.append("  …\n");
                break;
            }
            String maidVerdict = RestaurantOwner.scopeVerdict(level, maid, machine);
            sb.append("  - ").append(maid.getName().getString())
              .append(" 职业=").append(MaidUtils.getTaskUid(maid))
              .append(maidVerdict == null ? "  ✅可服务" : ("  ❌" + maidVerdict))
              .append('\n');
        }
        return sb.toString();
    }

    /** 诊断用：与派发同口径的「已计入成品」容器集合（24 格内冰箱 + 指定的那台操作台）。 */
    private static Set<Long> diagnosticCovered(OrderBridge.NearbyStations stations, BlockPos extra) {
        Set<Long> out = new HashSet<Long>();
        if (stations != null) {
            for (BlockPos pos : stations.fridges) {
                out.add(pos.asLong());
            }
        }
        if (extra != null) {
            out.add(extra.asLong());
        }
        return out;
    }

    /** 把一张订单的 FoodList 打印成「id 需N 本台M 冰箱K 已派P 缺/足 [配方]」。 */
    /** 打单机 → 排班表 的短期缓存：{@code getNearbyScheduleBoard} 要扫 33x17x33 格，不能每道菜扫一遍。 */
    private static final Map<String, BoardRef> BOARD_CACHE = new HashMap<String, BoardRef>();

    private static final class BoardRef {
        final com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity board;
        final long until;

        BoardRef(com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity board, long until) {
            this.board = board;
            this.until = until;
        }
    }

    /**
     * 这台打单机的配方书（派单与诊断共用同一口径）。
     *
     * <p>只认「绑定了这台打单机」的排班表（{@code getNearbyScheduleBoard} 的语义），
     * 所以「按打单机隔离」是天然成立的，不用再造一层 key。
     *
     * <p>排班表查找按 2 秒缓存：一次查找要扫 33x17x33 格并逐个 {@code getBlockEntity}，
     * 而 {@code pickDish} 是每道菜每轮都调一次。命中缓存后只做一次坐标校验（方块实体没被换掉）。
     * 任何异常都按「没放书」处理——配方制是加分项，不能因为它把派单整条链路打挂。
     */
    static RecipeBooks booksFor(ServerLevel level, BlockPos machine) {
        if (level == null || machine == null) {
            return null;
        }
        try {
            String key = machineKey(level, machine);
            long now = level.getGameTime();
            BoardRef ref = BOARD_CACHE.get(key);
            com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity board;
            if (ref != null && ref.until > now
                    && level.getBlockEntity(ref.board.getBlockPos()) == ref.board
                    && !ref.board.isRemoved()) {
                board = ref.board;
            } else {
                board = MaidUtils.getNearbyScheduleBoard(level, machine);
                if (BOARD_CACHE.size() > 256) {
                    BOARD_CACHE.clear();
                }
                if (board == null) {
                    BOARD_CACHE.remove(key);
                } else {
                    BOARD_CACHE.put(key, new BoardRef(board, now + 40L));
                }
            }
            return board == null ? null : RecipeBooks.cached(board, level);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void appendFoodList(StringBuilder sb, String prefix, CompoundTag nbt,
                                       Map<String, Integer> local, StockPool fridgePool, BlockPos source,
                                       Pass pass, ServerLevel level, List<KitchenStock.CookStock> stocks,
                                       Set<Long> coveredSupplies, BlockPos machine) {
        if (nbt == null || !nbt.contains("FoodList")) {
            sb.append(prefix).append("(订单无 FoodList)\n");
            return;
        }
        sb.append(prefix);
        CompoundTag foodList = nbt.getCompound("FoodList");
        String orderId = nbt.contains(ModConstants.NBT_ORDER_ID)
                ? nbt.getString(ModConstants.NBT_ORDER_ID) : "";
        for (String id : foodList.getAllKeys()) {
            int need = foodList.getInt(id);
            int inCounter = Math.min(need, local.getOrDefault(id, 0));
            int inFridge = fridgePool.take(id, need - inCounter);
            int covered = inCounter + inFridge;
            int pending = pass.pendingOf(orderId, source, id);
            int missing = need - covered - pending;
            Item item = itemById(id);
            String tree = "";
            if (missing > 0 && item != null) {
                StringBuilder perCook = new StringBuilder();
                for (KitchenStock.CookStock cs : stocks) {
                    Entity entity = level.getEntity(cs.id);
                    if (!(entity instanceof EntityMaid maid)) {
                        continue;
                    }
                    CookingTreeBuilder.Plan plan = CookingTreeBuilder.plan(level, new ItemStack(item),
                            missing, cs, maid, coveredSupplies, null, booksFor(level, machine));
                    if (plan == null) {
                        perCook.append(cs.name).append(":无成品无配方 ");
                        continue;
                    }
                    perCook.append(cs.name).append(':');
                    if (plan.fromStock) {
                        perCook.append("直取").append(plan.node == null ? 0 : plan.node.getCount())
                               .append("份(不开火) ");
                        continue;
                    }
                    perCook.append(plan.canCraft ? "能做" : missingBrief(plan))
                           .append("(开火").append(plan.craftTimes).append("次×产出").append(plan.resultCount)
                           .append("=总").append(plan.totalOutput).append("份")
                           .append(plan.waste > 0 ? "，多" + plan.waste + "份" : "，正好")
                           .append(plan.overproduce ? "，单次产出超过缺口" : "")
                           .append(") ");
                }
                tree = perCook.length() == 0 ? " [无可用厨师]" : " [" + perCook.toString().trim() + "]";
            }
            sb.append(id).append(" 需").append(need)
              .append(" 本台").append(inCounter).append(" 冰箱").append(inFridge)
              .append(" 已派").append(pending)
              .append(missing > 0 ? " 缺" : " 足").append(missing > 0 ? missing : 0)
              .append(tree).append(" | ");
        }
        sb.append('\n');
    }

    /**
     * 诊断用的一句话「差在哪」，与派发时弹给玩家的气泡同口径：
     * 缺厨具 → {@code 缺厨具[炒锅]}；缺料 → {@code 缺熟牛肉(需2/有0)}。
     */
    private static String missingBrief(CookingTreeBuilder.Plan plan) {
        if (plan == null) {
            return "?";
        }
        if (!plan.hasTool) {
            String tool = "?";
            try {
                if (plan.capability != null) {
                    ItemStack icon = plan.capability.getIcon();
                    if (icon != null && !icon.isEmpty()) {
                        tool = icon.getDisplayName().getString();
                    } else if (plan.capability.getID() != null) {
                        tool = plan.capability.getID().toString();
                    }
                }
            } catch (Throwable ignored) {
            }
            return "缺厨具[" + tool + "]";
        }
        if (plan.missing.isEmpty()) {
            return "缺料";
        }
        StringBuilder sb = new StringBuilder("缺");
        int shown = 0;
        for (CookingTreeBuilder.Missing m : plan.missing) {
            if (shown > 0) {
                sb.append('、');
            }
            sb.append(m.displayName().getString())
              .append("(需").append(m.need).append("/有").append(m.have).append(')');
            if (++shown >= 3) {
                if (plan.missing.size() > shown) {
                    sb.append(" 等").append(plan.missing.size()).append("样");
                }
                break;
            }
        }
        return sb.toString();
    }

    /** 服务器切换存档时清空运行期状态（账本与请求属于存档，不动）。 */
    public static void clearRuntimeState() {
        LAST_PASS.clear();
        KEY_CACHE.clear();
        REJECT_LOG.clear();
        REJECT_DETAIL.clear();
        BLOCKED_UNTIL.clear();
        COMPLAIN_UNTIL.clear();
        COMMITTED.clear();
        ZONE_OWNERS.clear();
        LAST_RUN_TICK.clear();
        VERDICT.clear();
        RUNS = 0L;
        ENTRY_OWNER_FIELD = null;
        ENTRY_OWNER_RESOLVED = false;
        KitchenStock.clearRuntimeState();
        OtcStorages.clearServingZones();
    }

    /** 可扣减的成品池：冰箱实物、或「池里已有但我们账本没记的旧请求」，按台顺序依次扣减。 */
    private static final class StockPool {
        private final Map<String, Integer> stock = new HashMap<String, Integer>();

        StockPool(ServerLevel level, List<BlockPos> fridges) {
            if (fridges == null) {
                return;
            }
            for (BlockPos pos : fridges) {
                for (Map.Entry<String, Integer> e : OrderBridge.foodInFridge(level, pos).entrySet()) {
                    stock.merge(e.getKey(), e.getValue(), Integer::sum);
                }
            }
        }

        StockPool(Map<String, Integer> initial) {
            if (initial != null) {
                stock.putAll(initial);
            }
        }

        /** 从池里取至多 {@code want} 份并扣掉（取到多少算多少）。 */
        int take(String item, int want) {
            if (want <= 0) {
                return 0;
            }
            int have = stock.getOrDefault(item, 0);
            int got = Math.min(have, want);
            if (got > 0) {
                stock.put(item, have - got);
            }
            return got;
        }
    }

    /** 一道待派发的菜：菜品 id、缺口份数、配方规划结果、以及定向派给的厨师。 */
    private static final class Dish {
        final String itemId;
        final int missing;
        final CookingTreeBuilder.Plan plan;
        /** 这条请求期望由谁做（先算后派：算过他能做才派）。 */
        final EntityMaid cook;
        /**
         * 是否把请求定向绑定给 {@link #cook}（写 {@code Entry.owner}）。
         *
         * <p>只有「并非全店厨师都能做」时才绑 —— 否则会被做不了的厨师 {@code claim} 走，
         * 卡在缺料/缺厨具上一直空转。全店都能做时留 {@code owner=null}，
         * 交给本体原生 claim（谁先闲谁接，取消请求也不会被「已认领」挡住）。
         */
        final boolean bind;
        /** 没有空闲厨师时的排队候选（照样入池，有厨师空闲就接）。 */
        final boolean queued;
        /**
         * 选中这位厨师时的库存快照：材料占用要按<b>他的储存区（容器集合）</b>记账。
         *
         * <p>必须带快照而不是事后用 UUID 反查：两位厨师的储存区可能<b>部分重合</b>，
         * 只有拿 {@link KitchenStock.CookStock#containers} 才能判断「这批料是不是同一批实物」。
         */
        final KitchenStock.CookStock stock;
        /** 这张订单的 id（{@code NBT_ORDER_ID}）；订单在站点之间搬运时不变，用于汇总在途量。 */
        final String orderId;
        /** 本轮为这道菜登记的材料占用条目；打印日志时要把它从「已预约」里排除，否则重复扣。 */
        Reserved self;

        Dish(String itemId, String orderId, int missing, CookingTreeBuilder.Plan plan, EntityMaid cook,
             boolean bind, boolean queued, KitchenStock.CookStock stock) {
            this.itemId = itemId;
            this.orderId = orderId == null ? "" : orderId;
            this.missing = missing;
            this.plan = plan;
            this.cook = cook;
            this.bind = bind;
            this.queued = queued;
            this.stock = stock;
        }
    }

    /** 一次「打单机归属解析」的结果：池键 + 代表厨师（用于估算随身材料）。 */
    private static final class Scope {
        final RestaurantKey key;
        final EntityMaid cook;
        final long tick;
        /** 解析失败时的原因（成功为 null），仅给诊断用。 */
        final String reason;

        Scope(RestaurantKey key, EntityMaid cook, long tick) {
            this(key, cook, tick, null);
        }

        Scope(RestaurantKey key, EntityMaid cook, long tick, String reason) {
            this.key = key;
            this.cook = cook;
            this.tick = tick;
            this.reason = reason;
        }
    }

    /** 诊断用只读快照（{@link PipelineDiagnostics}）。 */
    public static final class ScopeView {
        public final RestaurantKey key;
        public final String reason;
        public final String cookName;

        ScopeView(RestaurantKey key, String reason, String cookName) {
            this.key = key;
            this.reason = reason;
            this.cookName = cookName;
        }
    }

    /** 诊断用：解析打单机归属，并把拒绝原因一并返回（不写缓存、不打日志）。 */
    public static ScopeView scopeOf(ServerLevel level, BlockPos machine) {
        if (level == null || machine == null) {
            return new ScopeView(null, "坐标为空", null);
        }
        String shopName = RestaurantOwner.normalize(RestaurantOwner.machineName(level, machine));
        if (shopName == null) {
            return new ScopeView(null, "打单机没有登记店名", null);
        }
        for (EntityMaid maid : TaskManager.getInstance().getCachedMaids(level)) {
            if (maid == null || !maid.isAlive() || !MaidUtils.isCookMaid(maid)) {
                continue;
            }
            String maidVerdict = RestaurantOwner.scopeVerdict(level, maid, machine);
            if (maidVerdict != null) {
                continue;
            }
            RestaurantKey chefKey = RestaurantOwner.chefKeyOf(level, maid);
            if (chefKey != null) {
                return new ScopeView(chefKey, null, maid.getName().getString());
            }
        }
        return new ScopeView(null, "附近没有店名一致且持有厨师执照的主厨", null);
    }
}
