package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.mastermarisa.maid_restaurant.api.ICookCapability;
import com.mastermarisa.maid_restaurant.api.IMaidStorage;
import com.mastermarisa.maid_restaurant.capability.CapabilityRegistry;
import com.mastermarisa.maid_restaurant.core.plan.MaidSupplySource;
import com.mastermarisa.maid_restaurant.core.plan.SupplyTarget;
import com.mastermarisa.maid_restaurant.core.storage.StorageRegistry;
import com.mastermarisa.maid_restaurant.core.world.MaidWorldView;
import com.mastermarisa.maid_restaurant.data.zone.AbstractZone;
import com.mastermarisa.maid_restaurant.utils.ChefScheduler;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;

/**
 * 「这家店现在到底有什么」——派发前的厨房盘点。
 *
 * <p>为什么需要它：本体 {@code NodePlanner.hasRecipe} 只校验「节点写了 capability 且配方 id 还能查到」，
 * <b>完全不检查工作区里有没有对应的厨具</b>。于是我们按「输入种类最少」随便挑一个配方，
 * 很可能挑中玩家根本没建的灶台（比如只建了烤炉却派了炒锅配方），厨师走到工作区找不到工作方块就干站着。
 *
 * <p><b>两个层次，别混用</b>：
 * <ul>
 *   <li>{@link #of} → {@link Snapshot}：<b>全店并集</b>（所有本店主厨的工作区 + 储存区合并）。只给诊断/展示用。</li>
 *   <li>{@link #cooksOf} → {@link CookStock}：<b>按单个厨师</b>独立盘点（他自己的工作区 + 他自己的储存区 +
 *       他自己的随身）。<b>派发判定必须用这个</b>——0.2.4 的老 bug 就是按全店合并算材料，
 *       结果「两样材料分别放在两个厨师身上，系统以为能做，实际谁都凑不齐」，女仆跑去取料发现拿不到、
 *       原地卡住。</li>
 * </ul>
 *
 * <p>厨师资格口径（两层一致）：候选女仆 = {@link TaskManager#getCachedMaidsForMachine} + 职业主厨
 * （chef，兼容旧版 cook）+ {@link RestaurantOwner#chefKeyOf} 非空且与打单机店名一致
 * （{@link RestaurantOwner#canServe}）。
 *
 * <p>整个盘点按打单机缓存 {@link #CACHE_TICKS}（5 秒）。区域遍历有 {@link #MAX_BLOCKS} 上限，
 * 防止玩家划了一个几百格见方的巨区把服务器卡死。
 */
public final class KitchenStock {

    /** 盘点缓存时长（1 秒 = 20tick；这里取 5 秒，厨具/容器不会频繁变）。 */
    private static final long CACHE_TICKS = 100L;

    /** 单次盘点最多遍历的方块数（工作区 + 储存区合计），超出即截断。 */
    private static final int MAX_BLOCKS = 8192;

    private static final Map<String, Snapshot> CACHE = new ConcurrentHashMap<String, Snapshot>();
    private static final Map<String, List<CookStock>> COOK_CACHE = new ConcurrentHashMap<String, List<CookStock>>();
    /** 按厨师盘点的缓存时间戳（与 {@link #CACHE} 分开，避免两次扫描互相覆盖时间）。 */
    private static final Map<String, Long> COOK_STAMP = new ConcurrentHashMap<String, Long>();

    private KitchenStock() {
    }

    /** 某台打单机所属餐厅的厨房盘点结果（全店并集，仅供诊断/展示）。 */
    public static final class Snapshot {
        /** 工作区里真实存在的厨具能力 id（并集）。 */
        public final Set<ResourceLocation> capabilities = new LinkedHashSet<ResourceLocation>();
        /** 储存区里的容器坐标（去重）。 */
        public final List<BlockPos> containers = new ArrayList<BlockPos>();
        /** 参与盘点的本店主厨（用于合并「每位厨师随身材料」）。 */
        public final List<EntityMaid> cookMaids = new ArrayList<EntityMaid>();
        /** 参与盘点的厨师数量 / 遍历到的方块数（诊断用）。 */
        public int cooks;
        public int zoneBlocks;
        /** 其中确实划过工作区的厨师数；0 = 全店都没划工作区（此时一律判缺厨具）。 */
        public int cooksWithWorkZone;
        /** 是否因为超过 {@link #MAX_BLOCKS} 被截断。 */
        public boolean truncated;
        /** 上次盘点时间（世界 tick，内部用）。 */
        long scanTick;

        /**
         * 该能力对应的厨具是否在工作区里。
         *
         * <p><b>capabilities 为空时一律返回 true</b>：这代表「读不到工作区/没有厨师」，
         * 属于未知状态，不能因此把所有配方都判成不可做。
         */
        public boolean hasCapability(ResourceLocation capabilityId) {
            if (capabilities.isEmpty() || capabilityId == null) {
                return true;
            }
            return capabilities.contains(capabilityId);
        }

        public boolean hasAnyTool() {
            return !capabilities.isEmpty();
        }
    }

    /**
     * <b>单个厨师</b>的独立盘点：他自己执照上的工作区厨具、他自己执照上的储存区容器、他自己的随身。
     *
     * <p>材料统计<b>只看他自己</b>：另一位主厨背包里的同种材料不算进来，否则会重复派发、
     * 并出现「两边各有一半，谁都做不出来」的僵局。
     */
    public static final class CookStock {
        public final UUID id;
        public final String name;
        /** 该厨师工作区里真实存在的厨具能力 id。 */
        public final Set<ResourceLocation> capabilities = new LinkedHashSet<ResourceLocation>();
        /** 该厨师储存区里的容器坐标（去重）。 */
        public final List<BlockPos> containers = new ArrayList<BlockPos>();
        /** 工作区 + 储存区合计遍历到的方块数（诊断用）。 */
        public int zoneBlocks;
        /** 仅工作区遍历到的方块数（<b>仅供诊断</b>，0 不代表未知，见 {@link #workZoneKnown}）。 */
        public int workZoneBlocks;
        /** 执照上确实划了工作区（{@code getWorkZone} 返回非 null）。 */
        public boolean hasWorkZone;
        /**
         * 工作区<b>读取成功</b>（{@code getWorkZone} 没抛异常）。
         *
         * <p>{@code false} 才是真正的「未知」——只在本体 API 改名/内部报错时出现。
         * 「读到了但返回 null」是明确结论：玩家没给这位厨师划工作区。
         */
        public boolean workZoneKnown;
        public boolean truncated;

        CookStock(EntityMaid maid) {
            this.id = maid.getUUID();
            this.name = maid.getName().getString();
        }

        /**
         * 该厨师的工作区里有没有这种厨具。
         *
         * <p><b>「没划工作区」= 缺厨具，不是未知</b>。本体 {@code MaidApproachWorkBlockTask.start}
         * 拿到 {@code workZone == null} 会<b>直接 return</b>，连 {@code searchWorkBlock} 都不调，
         * 女仆压根不会走到灶台前。所以没划工作区还派单，只会让女仆站着不动、玩家还不知道为什么——
         * 必须判「缺厨具」并喊 {@code no_free_block}，这与本体「工作区里搜不到工作方块」的提示完全一致。
         *
         * <p>只有 {@link #unknown()}（本体 API 读不到工作区）才放行，避免接口变动把整店判死。
         * 工作区划了但里面确实没有这种厨具，一律判缺厨具——本体 {@code searchWorkBlock} 同样只在
         * 工作区里找，判定口径一致。
         */
        public boolean hasCapability(ResourceLocation capabilityId) {
            if (capabilityId == null || unknown()) {
                return true;
            }
            return capabilities.contains(capabilityId);
        }

        public boolean hasAnyTool() {
            return unknown() || !capabilities.isEmpty();
        }

        /**
         * 「<b>读不到</b>这位厨师的工作区」——属于未知而不是「什么都没有」。
         *
         * <p>注意与「读到了，但是 null」的区别：后者是玩家没划工作区，必须判缺厨具
         * （见 {@link #hasCapability} 的说明）；这里只兜住本体 API 读取失败。
         */
        public boolean unknown() {
            return !workZoneKnown;
        }

        /**
         * 该厨师此刻能凑到的材料数量：<b>他自己随身</b> + <b>他自己执照储存区</b>。
         *
         * <p><b>口径直接复用本体</b> {@link MaidSupplySource}（{@code ChefScheduler.getStorageZone(maid)}
         * 整块区域，按距离排序、带位置缓存）——这正是本体 {@code NodePlanner} 判定材料、
         * {@code MaidGatherMaterialTask} 实际取料用的同一个来源。用它而不是自己遍历容器，
         * 才能保证「我判定有料」= 「女仆真能取到料」。
         *
         * <p>取不到供给源（本体升级改名 / 没划储存区）时退回自己盘出来的容器列表，行为与旧版一致。
         */
        public int count(ServerLevel level, EntityMaid cook, Ingredient ingredient) {
            return countExcept(level, cook, ingredient, null, Integer.MAX_VALUE);
        }

        /**
         * 同 {@link #count}，但跳过 {@code excluded} 里的容器、且最多只数到 {@code cap} 份。
         *
         * <p>为什么需要排除：派发时「操作台槽位 + 24 格内冰箱」已经作为<b>已有成品</b>计过一次缺口
         * （{@code foodInCounter} / {@code StockPool}）。如果这里再把同一个冰箱数一遍，就会派出一条
         * 「从冰箱取 → 放回冰箱」的直取请求：成品没变、缺口没变，下一轮又派一条，无限空转。
         *
         * <p>{@code cap} 只是省掉无意义的整区遍历（本体 {@code find} 可以按需求份数提前停）。
         */
        public int countExcept(ServerLevel level, EntityMaid cook, Ingredient ingredient,
                               Set<Long> excluded, int cap) {
            if (ingredient == null || ingredient.isEmpty() || cap <= 0) {
                return 0;
            }
            int total = 0;
            boolean supplyOk = false;
            if (cook != null) {
                try {
                    MaidSupplySource source = MaidSupplySource.of(level, cook);
                    if (source != null) {
                        List<SupplyTarget> targets = source.find(ingredient, cap);
                        if (targets != null) {
                            for (SupplyTarget target : targets) {
                                if (target == null) {
                                    continue;
                                }
                                if (excluded != null && target.pos() != null
                                        && excluded.contains(target.pos().asLong())) {
                                    continue;
                                }
                                total += Math.max(0, target.available());
                                if (total >= cap) {
                                    return cap;
                                }
                            }
                        }
                        supplyOk = true;
                    }
                } catch (Throwable ignored) {
                    supplyOk = false;
                }
            }
            if (!supplyOk) {
                for (BlockPos pos : containers) {
                    if (excluded != null && excluded.contains(pos.asLong())) {
                        continue;
                    }
                    try {
                        IMaidStorage storage = StorageRegistry.tryGetAt(level, pos);
                        if (storage != null) {
                            total += storage.count(level, pos, ingredient);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (cook != null) {
                // 随身背包：本体 getExistedInputs 也把「已经拿在手上的」算作已备
                try {
                    total += MaidWorldView.of(cook).held(ingredient);
                } catch (Throwable ignored) {
                }
            }
            return Math.min(total, cap);
        }

        /**
         * 扣掉「按容器记账的在途占用」后，这位厨师<b>实际还能拿到</b>多少份 {@code ingredient}。
         *
         * <p>遍历顺序与 {@link #countExcept} 完全一致（本体 {@code MaidSupplySource#find} 的 target 顺序
         * = 女仆真的会按这个顺序取料），区别只是<b>每个容器各自扣自己的占用</b>：
         * <pre>可用 = Σ max(0, 该容器现有 - 该容器已被占)</pre>
         *
         * <p><b>为什么必须逐桶扣、不能按总量扣</b>：两位厨师的储存区常常部分重合
         * （A = 冰箱1+冰箱2，B = 冰箱2+冰箱3）。若按「相交就全额扣」，
         * A 用了冰箱1 的 3 个猪肉，B 会被凭空扣 3 个——哪怕冰箱2、冰箱3 里一个猪肉都没有，
         * 算出负数，补料也补不回来。逐桶扣后：A 用冰箱1 → 只有冰箱1 的账变了，B 一分不扣；
         * A 用冰箱2（真正共用）→ B 才扣。
         *
         * @param reservedByBucket 桶键 → (材料 → 已占份数)，键见 {@link #bucketOf}/{@link #bucketOfHeld}
         * @param excluded         已经作为成品计过的容器（同 {@link #countExcept}），可为 null
         * @param cap              最多数到多少份（取够即停，只为省遍历）
         */
        public int countAvailable(ServerLevel level, EntityMaid cook, Ingredient ingredient,
                                  Map<String, Map<Item, Integer>> reservedByBucket,
                                  Set<Long> excluded, int cap) {
            if (ingredient == null || ingredient.isEmpty() || cap <= 0) {
                return 0;
            }
            int total = 0;
            boolean supplyOk = false;
            if (cook != null) {
                try {
                    MaidSupplySource source = MaidSupplySource.of(level, cook);
                    if (source != null) {
                        // <b>cap 必须加上「已被占掉的量」再传给 find</b>：本体 find 是按
                        // 「每个容器 min(available, cap)」截断的。若某个容器有 10 份、已被占 5 份，
                        // 用 cap=need(3) 会拿到 available=3，3-5 变 0 → 明明还剩 5 份却判缺料。
                        long findCap = (long) cap + reservedTotal(reservedByBucket, ingredient);
                        List<SupplyTarget> targets = source.find(ingredient,
                                (int) Math.min(Integer.MAX_VALUE, findCap));
                        if (targets != null) {
                            for (SupplyTarget target : targets) {
                                if (target == null) {
                                    continue;
                                }
                                if (excluded != null && target.pos() != null
                                        && excluded.contains(target.pos().asLong())) {
                                    continue;
                                }
                                int avail = Math.max(0, target.available())
                                        - reservedAt(reservedByBucket, bucketOf(target.pos()), ingredient);
                                total += Math.max(0, avail);
                                if (total >= cap) {
                                    return cap;
                                }
                            }
                        }
                        supplyOk = true;
                    }
                } catch (Throwable ignored) {
                    supplyOk = false;
                }
            }
            if (!supplyOk) {
                // 读不到本体供给源（升级改名 / 没划储存区）：退回自己盘出来的容器。
                // 这里只能按「整个容器」扣——StorageRegistry 不提供逐槽视图。
                for (BlockPos pos : containers) {
                    if (excluded != null && excluded.contains(pos.asLong())) {
                        continue;
                    }
                    try {
                        IMaidStorage storage = StorageRegistry.tryGetAt(level, pos);
                        if (storage != null) {
                            int avail = storage.count(level, pos, ingredient)
                                    - reservedAt(reservedByBucket, bucketOf(pos), ingredient);
                            total += Math.max(0, avail);
                            if (total >= cap) {
                                return cap;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (cook != null) {
                // 随身背包：独立成桶（"h"+uuid），只有本人能看到、被扣
                try {
                    int avail = MaidWorldView.of(cook).held(ingredient)
                            - reservedAt(reservedByBucket, bucketOfHeld(cook.getUUID()), ingredient);
                    total += Math.max(0, avail);
                } catch (Throwable ignored) {
                }
            }
            return Math.min(total, cap);
        }
    }

    /** 材料账本的桶键：一个储存容器。 */
    public static String bucketOf(BlockPos pos) {
        return pos == null ? null : "c" + pos.asLong();
    }

    /** 材料账本的桶键：厨师随身背包（仅本人可见）。 */
    public static String bucketOfHeld(UUID cookId) {
        return cookId == null ? null : "h" + cookId;
    }

    /**
     * 某个桶里已经被占掉的某种材料份数。
     *
     * <p>按 {@link Ingredient} 的<b>全部候选物品</b>求和，与 {@code CookingTreeBuilder.reserve}
     * 只记 {@code getItems()[0]} 的口径配套：预约只落一个键，所以求和不会把标签型原料算成 3 倍。
     */
    public static int reservedAt(Map<String, Map<Item, Integer>> byBucket, String bucket,
                                 Ingredient ingredient) {
        if (byBucket == null || byBucket.isEmpty() || bucket == null) {
            return 0;
        }
        return reservedIn(byBucket.get(bucket), ingredient);
    }

    /** 整张桶表里这条材料被占了多少（跨所有容器 + 随身）。 */
    public static int reservedTotal(Map<String, Map<Item, Integer>> byBucket, Ingredient ingredient) {
        if (byBucket == null || byBucket.isEmpty()) {
            return 0;
        }
        int sum = 0;
        for (Map<Item, Integer> table : byBucket.values()) {
            sum += reservedIn(table, ingredient);
        }
        return sum;
    }

    /** 一张「材料 → 份数」表里，这条 {@link Ingredient} 已被占掉多少份。 */
    public static int reservedIn(Map<Item, Integer> table, Ingredient ingredient) {
        if (table == null || table.isEmpty() || ingredient == null || ingredient.isEmpty()) {
            return 0;
        }
        int sum = 0;
        try {
            for (ItemStack stack : ingredient.getItems()) {
                if (stack == null || stack.isEmpty()) {
                    continue;
                }
                Integer v = table.get(stack.getItem());
                if (v != null && v > 0) {
                    sum += v;
                }
            }
        } catch (Throwable ignored) {
        }
        return sum;
    }

    /** 读（带缓存）某台打单机的厨房盘点；不是打单机/无厨师时返回一个空快照（不是 null）。 */
    public static Snapshot of(ServerLevel level, BlockPos machinePos) {
        if (level == null || machinePos == null) {
            return new Snapshot();
        }
        String key = level.dimension().location().toString() + "@" + machinePos.asLong();
        long now = level.getGameTime();
        Snapshot cached = CACHE.get(key);
        if (cached != null && now - cached.scanTick < CACHE_TICKS) {
            return cached;
        }
        Snapshot fresh;
        try {
            fresh = scan(level, machinePos);
        } catch (Throwable t) {
            fresh = new Snapshot();
        }
        fresh.scanTick = now;
        CACHE.put(key, fresh);
        return fresh;
    }

    /**
     * 读（带缓存）<b>每位厨师各自的</b>盘点结果；顺序即厨师列表顺序（稳定）。
     *
     * <p>派发器必须用这个来判「谁能做这道菜」，不要用 {@link #of} 的全店并集。
     */
    public static List<CookStock> cooksOf(ServerLevel level, BlockPos machinePos) {
        if (level == null || machinePos == null) {
            return new ArrayList<CookStock>();
        }
        String key = level.dimension().location().toString() + "@" + machinePos.asLong();
        long now = level.getGameTime();
        List<CookStock> cached = COOK_CACHE.get(key);
        Long stamp = COOK_STAMP.get(key);
        if (cached != null && stamp != null && now - stamp < CACHE_TICKS) {
            boolean alive = true;
            for (CookStock cs : cached) {
                if (cs != null && level.getEntity(cs.id) == null) {
                    alive = false;
                    break;
                }
            }
            if (alive) {
                return cached;
            }
        }
        List<CookStock> fresh;
        try {
            fresh = scanCooks(level, machinePos);
        } catch (Throwable t) {
            fresh = new ArrayList<CookStock>();
        }
        COOK_CACHE.put(key, fresh);
        COOK_STAMP.put(key, now);
        return fresh;
    }

    private static Snapshot scan(ServerLevel level, BlockPos machinePos) {
        Snapshot snap = new Snapshot();
        List<EntityMaid> maids = candidateCooks(level, machinePos);
        if (maids.isEmpty()) {
            return snap;
        }
        ZoneCollector collector = new ZoneCollector();
        for (EntityMaid maid : maids) {
            snap.cooks++;
            if (!snap.cookMaids.contains(maid)) {
                snap.cookMaids.add(maid);
            }
            collector.addCook(level, maid);
            if (collector.exhausted()) {
                break;
            }
        }
        snap.capabilities.addAll(collector.capabilities);
        snap.containers.addAll(collector.containers);
        snap.zoneBlocks = collector.blocks;
        snap.cooksWithWorkZone = collector.workZones;
        snap.truncated = collector.truncated || collector.exhausted();
        return snap;
    }

    private static List<CookStock> scanCooks(ServerLevel level, BlockPos machinePos) {
        List<CookStock> out = new ArrayList<CookStock>();
        List<EntityMaid> maids = candidateCooks(level, machinePos);
        for (EntityMaid maid : maids) {
            CookStock cs = new CookStock(maid);
            ZoneCollector collector = new ZoneCollector();
            boolean failed = false;
            try {
                collector.addCook(level, maid);
            } catch (Throwable t) {
                // 区域遍历本身出错（本体内部异常）：这位厨师的厨房读不准，按「未知」放行
                failed = true;
            }
            cs.capabilities.addAll(collector.capabilities);
            cs.containers.addAll(collector.containers);
            cs.zoneBlocks = collector.blocks;
            cs.workZoneBlocks = collector.workBlocks;
            cs.hasWorkZone = collector.hasWorkZone;
            cs.workZoneKnown = collector.workZoneKnown && !failed;
            cs.truncated = collector.truncated || collector.exhausted();
            out.add(cs);
        }
        return out;
    }

    /**
     * 本店（与该打单机同店名）的主厨列表。
     *
     * <p><b>不按距离筛</b>：厨师的执照储存区/工作区可能在厨房深处，离打单机超过 24 格。
     * 只要执照店名对得上就算本店厨师——这与「食材按执照区域算」是同一套口径。
     * 读不到全量缓存时退回 64 格内扫描。
     */
    private static List<EntityMaid> candidateCooks(ServerLevel level, BlockPos machinePos) {
        List<EntityMaid> maids;
        try {
            maids = TaskManager.getInstance().getCachedMaids(level);
        } catch (Throwable t) {
            maids = level.getEntitiesOfClass(EntityMaid.class,
                    new net.minecraft.world.phys.AABB(machinePos).inflate(64.0));
        }
        List<EntityMaid> out = new ArrayList<EntityMaid>();
        if (maids == null) {
            return out;
        }
        for (EntityMaid maid : maids) {
            if (maid == null || !maid.isAlive() || out.contains(maid)) {
                continue;
            }
            if (!MaidUtils.isCookMaid(maid)) {
                continue;
            }
            if (RestaurantOwner.chefKeyOf(level, maid) == null) {
                continue;
            }
            if (!RestaurantOwner.canServe(level, maid, machinePos)) {
                continue;
            }
            out.add(maid);
        }
        return out;
    }

    /** 遍历一位厨师执照上的工作区 + 储存区，记录厨具能力与容器坐标。 */
    private static final class ZoneCollector {
        final Set<ResourceLocation> capabilities = new LinkedHashSet<ResourceLocation>();
        final List<BlockPos> containers = new ArrayList<BlockPos>();
        int blocks;
        /** 仅工作区遍历到的方块数（诊断用）。 */
        int workBlocks;
        /** {@code getWorkZone} 调用成功（返回 null 也算成功：那就是「没划」）。 */
        boolean workZoneKnown;
        /** 工作区非 null（玩家确实划了）。 */
        boolean hasWorkZone;
        /** 读到非 null 工作区的次数（多位厨师共用一个 collector 时按厨师累计）。 */
        int workZones;
        boolean truncated;

        boolean exhausted() {
            return blocks >= MAX_BLOCKS;
        }

        void addCook(ServerLevel level, EntityMaid maid) {
            addWorkZone(level, maid);
            addStorageZone(level, maid);
        }

        /** 工作区：记录真实存在的厨具能力。 */
        void addWorkZone(ServerLevel level, EntityMaid maid) {
            AbstractZone zone;
            try {
                zone = ChefScheduler.getWorkZone(maid);
                // 读到了就是读到了：null 是「没划工作区」这个明确结论，不是未知
                workZoneKnown = true;
            } catch (Throwable t) {
                return;
            }
            if (zone == null) {
                return;
            }
            hasWorkZone = true;
            workZones++;
            for (BlockPos pos : zone) {
                if (exhausted()) {
                    truncated = true;
                    return;
                }
                blocks++;
                workBlocks++;
                if (pos == null || level.getBlockState(pos).isAir()) {
                    continue;
                }
                for (ICookCapability capability : CapabilityRegistry.getAll()) {
                    if (capability == null || capability.getID() == null) {
                        continue;
                    }
                    if (capabilities.contains(capability.getID())) {
                        continue;
                    }
                    try {
                        if (capability.isValidWorkBlock(level, pos)) {
                            capabilities.add(capability.getID());
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        /** 储存区：记录能被本体存储体系认出的容器坐标。 */
        void addStorageZone(ServerLevel level, EntityMaid maid) {
            AbstractZone zone;
            try {
                zone = ChefScheduler.getStorageZone(maid);
            } catch (Throwable t) {
                return;
            }
            if (zone == null) {
                return;
            }
            for (BlockPos pos : zone) {
                if (exhausted()) {
                    truncated = true;
                    return;
                }
                blocks++;
                if (pos == null || containers.contains(pos)) {
                    continue;
                }
                try {
                    if (StorageRegistry.tryGetAt(level, pos) != null) {
                        containers.add(pos.immutable());
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 某位厨师此刻能凑到的材料数量：<b>女仆随身背包</b> + <b>全店储存区容器</b>。
     *
     * <p><b>仅供诊断/展示</b>。派发判定请用 {@link CookStock#count}（只算该厨师自己）。
     * 口径与本体 {@code MaidSupplySource}（储存区）+ {@code MaidWorldView}（随身）一致，
     * 只是这里只做「够不够」的估算，不移动物品。
     */
    public static int countMaterial(ServerLevel level, EntityMaid cook, Snapshot snap, Ingredient ingredient) {
        if (ingredient == null || ingredient.isEmpty()) {
            return 0;
        }
        int total = 0;
        if (cook != null) {
            try {
                total += MaidWorldView.of(cook).held(ingredient);
            } catch (Throwable ignored) {
            }
        }
        // 其余本店主厨随身也一并计入（这里的口径是「全店合计」，只给诊断看）
        if (snap != null) {
            for (EntityMaid other : snap.cookMaids) {
                if (other == null || other == cook || !other.isAlive()) {
                    continue;
                }
                try {
                    total += MaidWorldView.of(other).held(ingredient);
                } catch (Throwable ignored) {
                }
            }
        }
        if (snap != null && !snap.containers.isEmpty()) {
            for (BlockPos pos : snap.containers) {
                try {
                    IMaidStorage storage = StorageRegistry.tryGetAt(level, pos);
                    if (storage != null) {
                        total += storage.count(level, pos, ingredient);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return total;
    }

    /** 诊断输出：本店有哪些厨具、几个容器。 */
    public static String describe(Snapshot snap) {
        if (snap == null) {
            return "(未盘点)";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("厨师=").append(snap.cooks).append(" 位（划过工作区 ")
          .append(snap.cooksWithWorkZone).append(" 位），遍历=").append(snap.zoneBlocks).append(" 格")
          .append(snap.truncated ? "(已截断)" : "");
        String tools;
        if (snap.cooksWithWorkZone <= 0) {
            tools = snap.cooks <= 0 ? "(没有主厨)" : "(全店都没划工作区→一律判缺厨具)";
        } else {
            tools = snap.capabilities.isEmpty() ? "(工作区里没有厨具)" : snap.capabilities.toString();
        }
        sb.append("，厨具=").append(tools)
          .append("，储存容器=").append(snap.containers.size()).append(" 个");
        return sb.toString();
    }

    /** 诊断输出：单个厨师的厨具与容器（派发判定实际使用的口径）。 */
    public static String describeCook(CookStock cs) {
        if (cs == null) {
            return "(无)";
        }
        String tools;
        if (cs.unknown()) {
            tools = "读不到工作区(按未知放行)";
        } else if (!cs.hasWorkZone) {
            tools = "未划工作区(按缺厨具处理)";
        } else {
            tools = cs.capabilities.isEmpty() ? "工作区里没有厨具" : cs.capabilities.toString();
        }
        return cs.name + "[厨具=" + tools
                + "，容器=" + cs.containers.size() + " 个，工作区=" + cs.workZoneBlocks
                + " 格/合计" + cs.zoneBlocks + " 格"
                + (cs.truncated ? "(已截断)" : "") + "]";
    }

    /** 服务器切换存档时清缓存。 */
    public static void clearRuntimeState() {
        CACHE.clear();
        COOK_CACHE.clear();
        COOK_STAMP.clear();
    }
}
