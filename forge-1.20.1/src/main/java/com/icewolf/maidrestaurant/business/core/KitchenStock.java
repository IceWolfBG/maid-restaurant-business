package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import com.icewolf.maidrestaurant.business.config.PerformanceConfig;
import com.icewolf.maidrestaurant.business.util.Diag;
import com.mastermarisa.maid_restaurant.api.ICookCapability;
import com.mastermarisa.maid_restaurant.api.IMaidStorage;
import com.mastermarisa.maid_restaurant.core.plan.MaidSupplySource;
import com.mastermarisa.maid_restaurant.core.plan.SupplyTarget;
import com.mastermarisa.maid_restaurant.core.world.MaidWorldView;
import com.mastermarisa.maid_restaurant.data.zone.AbstractZone;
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
         * <p><b>口径直接复用本体</b> {@link MaidSupplySource}（{@code MaidRestaurantCompat.storageZone(maid)}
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
            return countExcept(level, cook, ingredient, excluded, cap, true);
        }

        /**
         * 同 {@link #countExcept}，但<b>不把女仆随身背包</b>算进去。
         *
         * <p>成品直取必须用这个口径：本体 {@code NodePlanner.fetch} 只从供给源容器
         * （{@code MaidSupplySource.findFirst}）取货，女仆背包里的东西它根本取不到。
         * 按「储存区 + 随身」判有成品的后果是：派出一条 fetch 请求 → 本体解析成
         * {@code Impossible(NO_SUPPLY)} → 女仆气泡喊「缺少 <成品名>」，看起来像不做菜、只要成品。
         */
        public int countStoredExcept(ServerLevel level, EntityMaid cook, Ingredient ingredient,
                                     Set<Long> excluded, int cap) {
            return countExcept(level, cook, ingredient, excluded, cap, false);
        }

        private int countExcept(ServerLevel level, EntityMaid cook, Ingredient ingredient,
                                Set<Long> excluded, int cap, boolean includeHeld) {
            if (ingredient == null || ingredient.isEmpty() || cap <= 0) {
                return 0;
            }
            int total = 0;
            boolean supplyOk = false;
            if (cook != null) {
                try {
                    MaidSupplySource source = MaidSupplySource.of(level, cook);
                    if (source != null) {
                        List<SupplyTarget> targets = dedupTargets(level, source.find(ingredient, cap));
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
                        IMaidStorage storage = MaidRestaurantCompat.storageAt(level, pos);
                        if (storage != null) {
                            total += storage.count(level, pos, ingredient);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (cook != null && includeHeld) {
                // 随身背包：本体 getExistedInputs 也把「已经拿在手上的」算作已备
                try {
                    total += MaidWorldView.of(cook).held(ingredient);
                } catch (Throwable ignored) {
                }
            }
            return Math.min(total, cap);
        }

        /**
         * 调试用：本体供给源对某材料给出的逐容器结果（位置 + 可用数），末尾附随身数量。
         *
         * <p>只为排查「为什么判定储存区已有这道成品 / 为什么说缺这个材料」——正常游玩不会调用
         * 它（只在 {@code debugPerformance} 的日志分支里才拼字符串）。
         */
        public String supplyDetail(ServerLevel level, EntityMaid cook, Ingredient ingredient, int cap) {
            if (ingredient == null || ingredient.isEmpty()) {
                return "-";
            }
            StringBuilder sb = new StringBuilder();
            try {
                if (cook != null) {
                    MaidSupplySource source = MaidSupplySource.of(level, cook);
                    if (source == null) {
                        return "无供给源";
                    }
                    // 与计数/记账同一口径：RS 网络的多节点塌缩成稳定代表，避免日志显示
                    // 「4 个坐标各 6」而实际只算 1 份，误导排查。
                    List<SupplyTarget> targets = dedupTargets(level, source.find(ingredient, Math.max(1, cap)));
                    if (targets != null) {
                        for (SupplyTarget target : targets) {
                            if (target == null) {
                                continue;
                            }
                            if (sb.length() > 0) {
                                sb.append(' ');
                            }
                            sb.append(target.pos() == null ? "随身?" : target.pos().toShortString());
                            sb.append('x').append(Math.max(0, target.available()));
                        }
                    }
                    int held = MaidWorldView.of(cook).held(ingredient);
                    if (held > 0) {
                        if (sb.length() > 0) {
                            sb.append(' ');
                        }
                        sb.append("手持x").append(held);
                    }
                }
            } catch (Throwable t) {
                return "读取失败:" + t.getClass().getSimpleName();
            }
            return sb.length() == 0 ? "-" : sb.toString();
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
                        // 下限兜底：find 的 want 只做「每容器截断」，给大一些不会多算，
                        // 但 cap=1 时会和「按容器扣占用」叠加成 0（明明有 3 个却读成 0）。
                        long findCap = Math.max(32L, (long) cap + reservedTotal(reservedByBucket, ingredient));
                        List<SupplyTarget> targets = dedupTargets(level, source.find(ingredient,
                                (int) Math.min(Integer.MAX_VALUE, findCap)));
                        if (targets != null) {
                            for (SupplyTarget target : targets) {
                                if (target == null) {
                                    continue;
                                }
                                if (excluded != null && target.pos() != null
                                        && excluded.contains(target.pos().asLong())) {
                                    continue;
                                }
                                String bucket = bucketOf(level, target.pos());
                                int reserved = reservedAt(reservedByBucket, bucket, ingredient);
                                if (bucket != null && bucket.startsWith("c")
                                        && isRsBlock(level, target.pos())) {
                                    // 精致存储节点没读出网络身份 → 无法跨厨师分桶扣减。
                                    // 只在这种确认为 RS 的情况下按全局已承诺保守扣，避免又超发；
                                    // 普通箱子/冰箱仍按自己的桶扣，不互相误伤。
                                    reserved = Math.max(reserved, reservedTotal(reservedByBucket, ingredient));
                                }
                                int avail = Math.max(0, target.available()) - reserved;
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
                // 这里只能按「整个容器」扣——存储接口不提供逐槽视图。
                for (BlockPos pos : containers) {
                    if (excluded != null && excluded.contains(pos.asLong())) {
                        continue;
                    }
                    try {
                        IMaidStorage storage = MaidRestaurantCompat.storageAt(level, pos);
                        if (storage != null) {
                            int avail = storage.count(level, pos, ingredient)
                                    - reservedAt(reservedByBucket, bucketOf(level, pos), ingredient);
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
    /**
     * 把「同一个 RS 网络的多个方块」塌缩成其一。
     *
     * <p>精致存储的终端 / 存储块 / 接口 / 网格等节点通过 {@code ItemHandler} 暴露的是<b>同一份网络库存</b>，
     * 本体 {@code MaidSupplySource.find} 会逐方块各返回一次全量。直接累加会把网络里 6 份 pasta 算成
     * 4×6=24 份、102 个生猪排算成 408，于是「材料明显不够却照样派单」。这里按网络实例身份去重，
     * 普通容器（箱子、冰箱、水晶箱）不受影响。
     *
     * <p>纯反射实现，不硬依赖 RS 的类（跨 Forge/Neo、跨 RS 版本）。反射拿不到身份时返回原列表，
     * 退回旧行为，绝不因此崩溃。
     *
     * <p><b>计数与记账必须共用本方法</b>：{@code countExcept} / {@code countAvailable} 与
     * {@code CookingDispatcher.takeFromContainers} 都调用它，塌缩后保留的那个坐标同时作为桶键，
     * 否则「按 1 份计数、按 4 个桶记账」会互相打架。
     */
    public static List<SupplyTarget> dedupTargets(ServerLevel level, List<SupplyTarget> targets) {
        if (targets == null || targets.size() < 2 || level == null) {
            return targets;
        }
        // RS 网络按身份分组，每组只留「坐标最小」的那一个作为代表；普通容器原样保留。
        // 不能用「第一个遇到的」：本体 MaidSupplySource.find 的返回顺序随 cap/缓存变化，
        // 同一网络这次代表 A、下次代表 B，材料占用就会记到不同坐标桶上，
        // 跨请求扣减时互相扣不到 → 以为还有料 → 派了超额任务（1.21.1 实测）。
        // 坐标是全网络唯一且稳定的，无论 find 顺序如何都塌缩到同一个桶。
        java.util.Map<Object, SupplyTarget> bestByNet = new java.util.IdentityHashMap<Object, SupplyTarget>();
        List<SupplyTarget> plain = new ArrayList<SupplyTarget>();
        for (SupplyTarget t : targets) {
            if (t == null) {
                continue;
            }
            Object net = t.pos() == null ? null : networkKeyOf(level, t.pos());
            if (net == null) {
                if (t.pos() != null && isRsBlock(level, t.pos())) {
                    Diag.flow("rsnet.no_identity:" + t.pos().asLong(),
                            "[RS去重] {} 读不到网络身份，退回坐标桶（可能无法跨厨师扣占用）", t.pos());
                }
                plain.add(t); // 普通容器 / 反射不可用：原样保留，退回旧行为
                continue;
            }
            SupplyTarget prev = bestByNet.get(net);
            if (prev == null || (t.pos() != null && t.pos().asLong() < prev.pos().asLong())) {
                bestByNet.put(net, t);
            }
        }
        List<SupplyTarget> out = new ArrayList<SupplyTarget>(plain.size() + bestByNet.size());
        out.addAll(plain);
        out.addAll(bestByNet.values());
        return out;
    }

    /**
     * 反射取方块所属的 RS 网络实例（同一网络恒返回同一对象）；非 RS 方块或取不到返回 null。
     *
     * <p>严格照抄本体 0.5.3 自己的 RS 适配取网络路径，避免「我们反射出来的网络」和
     * 「本体真正读写的网络」不是同一个：
     * <ul>
     *   <li>RS 2.x（1.21.1）：{@code getContainerProvider().getContainers()} →
     *       {@code InWorldNetworkNodeContainer.getNode()} → {@code NetworkNode.getNetwork()}；</li>
     *   <li>RS 1.12.x（1.20.1）：{@code API.instance().getNetworkNodeManager(level).getNode(pos)}
     *       → {@code INetworkNode.getNetwork()}，方块实体自身的 {@code getNode()} 作备路。</li>
     * </ul>
     * 纯反射，不硬依赖 RS 类；拿不到就返回 null，调用方按坐标桶兜底，绝不崩溃。
     */
    public static Object networkKeyOf(ServerLevel level, BlockPos pos) {
        if (level == null || pos == null) {
            return null;
        }
        net.minecraft.world.level.block.entity.BlockEntity be = level.getBlockEntity(pos);
        if (be == null) {
            return null;
        }
        Object net = networkViaContainers(be);
        if (net != null) {
            return net;
        }
        net = networkViaFields(be);
        if (net != null) {
            return net;
        }
        net = networkViaBeGetNode(be);
        if (net != null) {
            return net;
        }
        return networkViaApiManager(level, pos);
    }

    /** 是不是精致存储的方块（反射失败时给出可诊断的告警）。 */
    public static boolean isRsBlock(ServerLevel level, BlockPos pos) {
        if (level == null || pos == null) {
            return false;
        }
        try {
            net.minecraft.world.level.block.entity.BlockEntity be = level.getBlockEntity(pos);
            return be != null && be.getClass().getName().contains("refinedmods.refinedstorage");
        } catch (Throwable t) {
            return false;
        }
    }

    /** RS 2.x：与本体 RSStorage#getNetwork 完全同路径。 */
    private static Object networkViaContainers(Object be) {
        try {
            Object provider = callNoArg(be, "getContainerProvider");
            Object containers = callNoArg(provider, "getContainers");
            if (!(containers instanceof Iterable<?>)) {
                return null;
            }
            for (Object container : (Iterable<?>) containers) {
                Object net = callNoArg(callNoArg(container, "getNode"), "getNetwork");
                if (net != null) {
                    return net;
                }
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    /** 字段路径：mainNetworkNode / node / networkNode → getNetwork()。 */
    private static Object networkViaFields(Object be) {
        try {
            for (Class<?> c = be.getClass(); c != null; c = c.getSuperclass()) {
                if (!c.getName().contains("refinedmods.refinedstorage")) {
                    continue;
                }
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    String fn = f.getName();
                    if (!("mainNetworkNode".equals(fn) || "node".equals(fn) || "networkNode".equals(fn))) {
                        continue;
                    }
                    f.setAccessible(true);
                    Object net = callNoArg(f.get(be), "getNetwork");
                    if (net != null) {
                        return net;
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    /** RS 1.12.x：方块实体的 getNode() → getNetwork()。 */
    private static Object networkViaBeGetNode(Object be) {
        try {
            for (Class<?> c = be.getClass(); c != null; c = c.getSuperclass()) {
                if (!c.getName().contains("refinedmods.refinedstorage")) {
                    continue;
                }
                Object net = callNoArg(callNoArg(be, "getNode"), "getNetwork");
                if (net != null) {
                    return net;
                }
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    /** RS 1.12.x 备路：API.instance().getNetworkNodeManager(level).getNode(pos).getNetwork()。 */
    private static Object networkViaApiManager(ServerLevel level, BlockPos pos) {
        try {
            Class<?> api = Class.forName("com.refinedmods.refinedstorage.apiimpl.API");
            Object instance = api.getMethod("instance").invoke(null);
            Object manager = null;
            for (java.lang.reflect.Method m : api.getMethods()) {
                if ("getNetworkNodeManager".equals(m.getName()) && m.getParameterCount() == 1) {
                    manager = m.invoke(instance, level);
                    break;
                }
            }
            if (manager == null) {
                return null;
            }
            for (java.lang.reflect.Method m : manager.getClass().getMethods()) {
                if ("getNode".equals(m.getName()) && m.getParameterCount() == 1) {
                    Object net = callNoArg(m.invoke(manager, pos), "getNetwork");
                    if (net != null) {
                        return net;
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    /** 反射调用无参方法（含父类与接口声明）。 */
    private static Object callNoArg(Object target, String name) {
        if (target == null) {
            return null;
        }
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return m.invoke(target);
            } catch (NoSuchMethodException ignore) {
            } catch (Throwable t) {
                return null;
            }
        }
        for (Class<?> i : target.getClass().getInterfaces()) {
            try {
                java.lang.reflect.Method m = i.getMethod(name);
                m.setAccessible(true);
                return m.invoke(target);
            } catch (NoSuchMethodException ignore) {
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    /**
     * RS 网络实例 → 稳定的账本桶 id。
     *
     * <p><b>为什么不能直接用代表节点坐标当桶键</b>：每张女仆的储存区是独立的
     * （{@code ChefInformation#getStorageZone} 存在女仆身上），两位厨师即使共用同一个 RS 网络，
     * 各自 {@code find} 出来的节点集合也可能不同（A 的区里有硬盘+终端，B 的区里只有硬盘），
     * 去重后留下的「最小坐标代表」就不是一个方块。于是 A 的占用记在 {@code c(A)}、B 查的是
     * {@code c(B)}，扣不到 → 同一份猪肉被两位厨师各算一次 → 1.21.1 实测：
     * 网络里 21 个生猪排，却连派 3+18+15=36 份的任务。
     *
     * <p>改成按<b>网络身份</b>分桶后，代表节点是谁都无所谓，谁占的都是同一个 {@code rsN} 桶。
     * 反射拿不到网络身份时退回坐标桶（旧行为）。
     */
    private static final java.util.IdentityHashMap<Object, String> NET_BUCKETS =
            new java.util.IdentityHashMap<Object, String>();
    private static int NEXT_NET_BUCKET = 0;

    public static String bucketOf(ServerLevel level, BlockPos pos) {
        if (pos == null) {
            return null;
        }
        Object net = level == null ? null : networkKeyOf(level, pos);
        if (net == null) {
            return "c" + pos.asLong();
        }
        synchronized (NET_BUCKETS) {
            String id = NET_BUCKETS.get(net);
            if (id == null) {
                id = "rs" + (NEXT_NET_BUCKET++);
                NET_BUCKETS.put(net, id);
            }
            return id;
        }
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
            // 0.5.4a 把选区挪到执照上，本体只在「饰品装上」那一刻同步一次 ChefInformation；
            // 玩家在装备期间重新选区，女仆缓存的区域不会变——盘点前先按执照校正一遍。
            // 0.5.3 没有 ZoneStorage，这里内部直接返回，不会动旧存档。
            MaidRestaurantCompat.syncZonesFromLicense(maid);
            addWorkZone(level, maid);
            addStorageZone(level, maid);
        }

        /** 工作区：记录真实存在的厨具能力。 */
        void addWorkZone(ServerLevel level, EntityMaid maid) {
            AbstractZone zone;
            try {
                zone = MaidRestaurantCompat.workZone(maid);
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
                for (ICookCapability capability : MaidRestaurantCompat.allCapabilities()) {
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
                zone = MaidRestaurantCompat.storageZone(maid);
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
                    if (MaidRestaurantCompat.storageAt(level, pos) != null) {
                        containers.add(pos.immutable());
                    }
                } catch (Throwable ignored) {
                }
            }
        }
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
