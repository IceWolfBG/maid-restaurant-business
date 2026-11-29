package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.mastermarisa.maid_restaurant.api.ICookCapability;
import com.mastermarisa.maid_restaurant.capability.CapabilityRegistry;
import com.mastermarisa.maid_restaurant.core.recipe.IngredientStack;
import com.mastermarisa.maid_restaurant.core.recipe.RecipeCacheBuilder;
import com.mastermarisa.maid_restaurant.core.tree.ExecutionNode;
import com.mastermarisa.maid_restaurant.core.tree.RecipeNode;
import com.mastermarisa.maid_restaurant.core.tree.RecipeStep;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;

/**
 * 由「一道菜」反推女仆餐厅 0.5.x 的配方树（{@link RecipeNode}）。
 *
 * <p>为什么需要它：OTC 订单只给了 {@code FoodList}（物品注册名 -&gt; 份数），而本体厨师吃的是
 * {@code CookingRequest(RecipeNode)}，节点里必须有 {@link RecipeStep}(capabilityID, recipeId)。
 *
 * <p><b>树只有一层</b>（按需求：先不做子链展开，之后由新机制处理叶子）：
 * 根节点 = 成品 + 选中的配方；子节点 = 该配方的直接输入，一律是叶子（{@code step=null}），
 * 由本体 {@code NodePlanner} 判成「缺料」后交给厨师去取。中间产物（面团之类）目前不会被预加工，
 * 这是已知且被接受的限制。
 *
 * <p><b>成品直取（永远排第一）</b>：这位厨师的执照储存区 + 随身里已经有这道菜的成品时，直接返回一个
 * <b>没有 {@link RecipeStep} 的叶子根节点</b>——本体 {@code NodePlanner.resolve} 会把它解析成
 * {@code Resolution.Fetch}，女仆去储存区取货、落备餐区，<b>不开火、不需要工作区、也不需要厨具</b>。
 * 这与本体自己点菜的顺序一致（先 {@code fetch} 供给源，没有再找配方）。没有这一步，
 * 「储存区有熟猪排但没划工作区」就会被误判成缺厨具而不派单。
 *
 * <p><b>选配方的偏好（优先级从高到低）</b>：
 * <ol>
 *   <li><b>这位厨师的工作区里真的有这种厨具</b>：{@link KitchenStock.CookStock} 只读<b>他本人</b>
 *       执照上的工作区，用 {@link ICookCapability#isValidWorkBlock} 盘点真实存在的厨具。
 *       没有对应厨具的配方降档（不剔除，仍可作诊断提示）。</li>
 *   <li><b>这位厨师真能做</b>（{@code canCraft}）：按<b>他自己</b>的随身 + 他自己执照储存区
 *       算「最多能开火几次」，够 1 次才算能做。不能再用「够的种类数」代替——那是全店口径，
 *       会出现「材料分别在两个厨师身上，谁都凑不齐，系统却以为能做」。</li>
 *   <li><b>不过量产出</b>（{@code resultCount <= 需求}）：这是 0.2.4-fix3 的第一条规则，也是
 *       「需求 3 份却一次做 9 份」的唯一防线。只比开火次数会把「一次产 9 份」排到第一
 *       （{@code ceil(3/9)=1} 次 ≪ 产出 1 的 3 次），结果是白烧 6 份的料、还占满落点格。
 *       所以先按「配方单次产出有没有超过这一单的缺口」分档，超量的一律排后。</li>
 *   <li><b>开火次数更少</b>（{@code craftTimes = ceil(需求 / 配方产出)}）：同档内次数少者优先，
 *       即「有产出 2 的配方就别用产出 1 的做两回」。这一档只在「都不过量」或「都过量」时生效，
 *       不会再把大份配方顶上来。</li>
 *   <li><b>总产出更贴近需求</b>（{@code waste = craftTimes * resultCount - 需求}）：次数打平时
 *       选真正多出来的份数更少的。需求 4 份、配方产出 3 与 2 都是开火 2 次，但前者多 2 份、
 *       后者正好 4 份，取后者。</li>
 *   <li><b>材料更充足</b>：同分时够 1 次的种类越多越优先，便于缺料提示更准确。</li>
 *   <li><b>输入种类更少</b>：同档内取最少的，减少取料趟数与失败面。</li>
 * </ol>
 *
 * <p><b>「没划工作区」一律算缺厨具，不算未知</b>：本体 {@code MaidApproachWorkBlockTask.start}
 * 在 {@code getWorkZone} 返回 null 时直接 return（连 {@code searchWorkBlock} 都不调），
 * 女仆不会走到灶台前。所以没划工作区还派单 = 女仆站着不动、玩家不知道原因。
 * 只有真的「读不到工作区」（本体 API 抛异常，{@link KitchenStock.CookStock#unknown()}）才放行。
 *
 * <p>所有异常一律吞掉并按「没这个配方」处理，绝不让一条异常配方拖垮 tick。
 */
public final class CookingTreeBuilder {

    private CookingTreeBuilder() {
    }

    /**
     * 构建能做出 {@code count} 份 {@code output} 的<b>单层</b>配方树；无可用配方时返回 null。
     *
     * @param stock 本店厨房盘点（可为 null，代表没有厨师上下文：厨具/材料两档都不参与比较）
     * @param cook  将要执行这道菜的厨师（用于估算随身材料，可为 null）
     */
    public static RecipeNode build(ServerLevel level, ItemStack output, int count,
                                   KitchenStock.CookStock stock, EntityMaid cook) {
        Plan plan = plan(level, output, count, stock, cook);
        return plan == null ? null : plan.node;
    }

    /**
     * 与 {@link #build} 相同，但把「这一单到底做不做得出来」一并返回，供派发器决定先后顺序。
     *
     * @return null 表示没有任何配方；否则 {@link Plan#canCraft} 说明材料是否够这一单的量
     */
    public static Plan plan(ServerLevel level, ItemStack output, int count,
                            KitchenStock.CookStock stock, EntityMaid cook) {
        return plan(level, output, count, stock, cook, null);
    }

    /**
     * @param coveredSupplies 已经被「本台成品格 / 24 格内冰箱」计入过的容器坐标（{@code BlockPos#asLong}）。
     *                        成品直取时必须跳过它们，否则会派出一条「从冰箱取、再放回冰箱」的请求，
     *                        成品与缺口都不变，下一轮又派一条，无限空转。可为 null。
     */
    public static Plan plan(ServerLevel level, ItemStack output, int count,
                            KitchenStock.CookStock stock, EntityMaid cook,
                            java.util.Set<Long> coveredSupplies) {
        return plan(level, output, count, stock, cook, coveredSupplies, null);
    }

    /**
     * @param reserved 这位厨师<b>已经被占用</b>的材料（物品 -&gt; 份数）。
     *                 来源有二：① 他池子里还没做完的在途请求（本体请求树的直接输入）；
     *                 ② 本次派发刚刚派给他的其它菜。判「材料够不够」时按此扣减，
     *                 避免一张单里的三道菜共用同一种材料时把料算三遍、最后两条注定做不出来。
     *                 <b>必须是一位厨师自己的预约</b>：{@link KitchenStock.CookStock#count} 只统计
     *                 他本人随身 + 他执照储存区，用全店合计去扣减会误伤储存区互不相交的厨师。
     *                 可为 null（表示不做材料预约，行为与 0.3.0 一致）。
     */
    public static Plan plan(ServerLevel level, ItemStack output, int count,
                            KitchenStock.CookStock stock, EntityMaid cook,
                            java.util.Set<Long> coveredSupplies, Map<Item, Integer> reserved) {
        if (level == null || output == null || output.isEmpty() || count <= 0) {
            return null;
        }
        // ① 成品直取优先：本体 NodePlanner.resolve 的第一步就是 fetch(need, supply)，
        //    供给源（厨师执照储存区 + 随身）里已有这道菜就直接搬运，根本不开火。
        //    我们只构造「开火」计划时，这一步是缺的 —— 于是储存区有熟猪排也照样判缺厨具/缺料、不派单。
        //    这里补一个 step=null 的叶子根节点：本体解析成 Resolution.Fetch，
        //    由 MaidGatherMaterialTask 取货、MaidStoreDishTask 落台/冰箱，不需要工作区也不需要厨具。
        int fromStock = fetchable(level, output, count, stock, cook, coveredSupplies);
        if (fromStock > 0) {
            return fetchPlan(output, count, fromStock);
        }
        Pick pick = pickRecipe(level, output, count, stock, cook, reserved);
        if (pick == null || pick.best == null) {
            return null;
        }
        Choice best = pick.best;
        // 这一轮最多只能做「这位厨师材料够的量」；再按零头对齐（余数留给下一轮补）
        int serveCap = best.maxCraft * best.resultCount;
        int want = serveCap > 0 ? Math.min(count, serveCap) : count;
        int serve = alignedServe(level, want, best, pick.candidates, stock, cook, reserved);
        int craftTimes = (serve + best.resultCount - 1) / best.resultCount;
        int totalOutput = craftTimes * best.resultCount;
        int waste = Math.max(0, totalOutput - count);
        RecipeNode node = new RecipeNode(Ingredient.of(output), serve,
                new RecipeStep(best.capability.getID(), best.recipeId));
        node.setCount(serve);
        for (IngredientStack input : best.inputs) {
            int need = ingredientCount(best.capability, best.recipe, input, serve, level);
            if (need <= 0) {
                continue;
            }
            // 单层：子节点一律是叶子（step=null），交给本体规划器去判「缺料/取料」
            node.addChild(new RecipeNode(input.getIngredient(), need, null));
        }
        return new Plan(node, count, best.canCraft, craftTimes, best.hasTool, best.resultCount,
                best.overproduce, totalOutput, waste, best.maxCraft, best.capability, best.missing,
                false);
    }

    /**
     * 这位厨师的供给源里有多少份<b>成品</b>可以直取（上限 = 本次缺口）。
     *
     * <p>没有厨师上下文（{@code stock}/{@code cook} 为 null）时返回 0：此时连供给源都读不到，
     * 不能凭空认为有货，退回原来的「开火」判定。
     */
    private static int fetchable(ServerLevel level, ItemStack output, int count,
                                 KitchenStock.CookStock stock, EntityMaid cook,
                                 java.util.Set<Long> coveredSupplies) {
        if (stock == null || cook == null) {
            return 0;
        }
        try {
            int have = stock.countExcept(level, cook, Ingredient.of(output), coveredSupplies, count);
            return Math.max(0, Math.min(count, have));
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 构造成品直取计划：根节点<b>没有</b> {@link RecipeStep}（叶子），本体据此走 {@code Resolution.Fetch}。
     *
     * <p>{@code hasTool} 填 true 的理由：这一步本来就不需要工作方块，若填 false 会让排序把它当成
     * 「缺厨具」压到后面；{@code capability} 为 null，因此也不会走到缺厨具/缺料的气泡分支。
     */
    private static Plan fetchPlan(ItemStack output, int demand, int serve) {
        RecipeNode node = new RecipeNode(Ingredient.of(output), serve, null);
        node.setCount(serve);
        return new Plan(node, demand, true, 0, true, 1, false, serve, 0, 0, null,
                new ArrayList<Missing>(), true);
    }

    /**
     * 「这一轮先做多少份」：配方一次产 {@code rc} 份、这一单缺 {@code count} 份时，
     * <ul>
     *   <li>{@code count} 是 {@code rc} 的整数倍 → 一次做完，不分轮；</li>
     *   <li>有零头、且候选里<b>确实有</b>能补上零头的小配方（产出 ≤ 零头、有厨具、<b>材料也够零头</b>）
     *       → 先做整份（{@code count - 零头}），零头下一轮再选小配方，最终不浪费；</li>
     *   <li>补不上（没有更小的配方、或有配方但材料不够）→ 保持一次做完，多出来的份数不可避免，
     *       分轮只会让订单少交付一份、白白多走一趟。</li>
     * </ul>
     * 需求 3 份 + 配方产出 2/1 时：先做 2（1 次），下一轮缺 1 选产出 1，总共 2 次、正好 3 份。
     * 需求 3 份 + 只有产出 9 的配方时：{@code rc > count}，直接按 3 份请求（本体只开火 1 次）。
     */
    private static int alignedServe(ServerLevel level, int count, Choice best, List<Choice> candidates,
                                    KitchenStock.CookStock stock, EntityMaid cook,
                                    Map<Item, Integer> reserved) {
        int rc = best.resultCount;
        if (rc <= 1 || count <= rc) {
            return count;
        }
        int remainder = count % rc;
        if (remainder == 0) {
            return count;
        }
        int aligned = count - remainder;
        if (aligned < rc) {
            return count;
        }
        for (Choice c : candidates) {
            if (c == best || !c.hasTool || c.resultCount > remainder) {
                continue;
            }
            // 零头也要真能开火，否则订单会少交付一份——那比多做一份更糟
            int ready = countReadyInputs(level, c.capability, c.recipe, c.inputs, remainder, stock, cook,
                    reserved);
            if (ready >= c.inputs.size()) {
                return aligned;
            }
        }
        return count;
    }

    /** 兼容旧调用（无厨房盘点、无厨师上下文）。 */
    public static RecipeNode build(ServerLevel level, ItemStack output, int count) {
        return build(level, output, count, null, null);
    }

    private static Pick pickRecipe(ServerLevel level, ItemStack output, int count,
                                   KitchenStock.CookStock stock, EntityMaid cook,
                                   Map<Item, Integer> reserved) {
        List<Choice> candidates = new ArrayList<Choice>();
        for (ICookCapability capability : CapabilityRegistry.getAll()) {
            List<net.minecraft.world.item.crafting.RecipeHolder<?>> recipes;
            try {
                recipes = RecipeCacheBuilder.getAllRecipesFor(level.getRecipeManager(), capability.getRecipeType());
            } catch (Throwable t) {
                continue;
            }
            if (recipes == null) {
                continue;
            }
            for (net.minecraft.world.item.crafting.RecipeHolder<?> holder : recipes) {
                if (holder == null) {
                    continue;
                }
                Recipe<?> recipe = holder.value();
                ItemStack result;
                ResourceLocation recipeId;
                try {
                    result = recipe.getResultItem(level.registryAccess());
                    recipeId = holder.id();
                } catch (Throwable t) {
                    continue;
                }
                if (result == null || result.isEmpty() || !result.is(output.getItem()) || recipeId == null) {
                    continue;
                }
                List<IngredientStack> inputs = inputsOf(capability, recipe, recipeId);
                // 这一单要开火几次：本体按 ceil(份数 / 配方产出) 折算，产出 2 的配方做 2 份只要 1 次
                int resultCount = Math.max(1, result.getCount());
                int craftTimes = (count + resultCount - 1) / resultCount;
                // 单次产出超过这一单的缺口 = 过量配方（一次产 9 份去凑 3 份，料和落点都白搭）
                boolean overproduce = resultCount > count;
                // 实际会做出来的总份数与多出来的份数
                int totalOutput = craftTimes * resultCount;
                int waste = totalOutput - count;
                // 只有「本体读不到工作区」才算未知；没划工作区是明确结论——判缺厨具
                boolean unknown = stock == null || stock.unknown();
                boolean hasTool = unknown || stock.hasCapability(capability.getID());
                int readyInputs = 0;
                int maxCraft = hasTool ? craftTimes : 0;
                List<Missing> missing = new ArrayList<Missing>();
                if (hasTool && !unknown) {
                    // 每样材料只盘一次：同时用于「够几样」「最多能开火几次」「缺什么」
                    for (IngredientStack input : inputs) {
                        int need;
                        try {
                            need = ingredientCount(capability, recipe, input, 1, level);
                        } catch (Throwable t) {
                            need = 1;
                        }
                        if (need <= 0) {
                            ++readyInputs;
                            continue;
                        }
                        // 扣掉已被这位厨师其它在途/本轮已派的菜占用的量，
                        // 否则同一张单里共用同一种材料的两道菜都会以为自己够料
                        int avail = Math.max(0, stock.count(level, cook, input.getIngredient())
                                - reservedOf(reserved, input.getIngredient()));
                        if (avail >= need) {
                            ++readyInputs;
                        } else {
                            missing.add(new Missing(input.getIngredient(), need, avail));
                        }
                        maxCraft = Math.min(maxCraft, avail / need);
                    }
                    if (maxCraft < 0) {
                        maxCraft = 0;
                    }
                } else if (unknown) {
                    readyInputs = inputs.size();
                }
                // 「能做」= 有厨具 + 至少能开火一次；只有真未知（API 读不到）才放行
                boolean canCraft = unknown || (hasTool && maxCraft >= 1);
                candidates.add(new Choice(capability, recipe, recipeId, inputs, hasTool, readyInputs,
                        resultCount, craftTimes, overproduce, totalOutput, waste, maxCraft, canCraft,
                        missing));
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        Choice best = candidates.get(0);
        for (Choice c : candidates) {
            if (better(c, best)) {
                best = c;
            }
        }
        return new Pick(best, candidates);
    }

    /**
     * 优先级：有厨具 &gt; 材料够这一单 &gt; <b>不过量产出</b> &gt; 开火次数少 &gt; 多出的份数少
     * &gt; 够的种类多 &gt; 输入种类少（同分保留先遇到的，保证稳定）。
     *
     * <p>第三档是这次补上的关键：需求 3 份时，产出 9 份的配方开火 1 次、产出 1 份的要 3 次，
     * 只看次数会把「一次做 9 个」选出来。0.2.4-fix3 的做法是「产出超过需求的一律排后」，
     * 这里保留这条，并在同档内继续比次数与浪费量。
     */
    private static boolean better(Choice a, Choice b) {
        if (a.hasTool != b.hasTool) {
            return a.hasTool;
        }
        if (a.canCraft != b.canCraft) {
            return a.canCraft;
        }
        if (a.overproduce != b.overproduce) {
            return !a.overproduce;
        }
        if (a.craftTimes != b.craftTimes) {
            return a.craftTimes < b.craftTimes;
        }
        if (a.waste != b.waste) {
            return a.waste < b.waste;
        }
        if (a.readyInputs != b.readyInputs) {
            return a.readyInputs > b.readyInputs;
        }
        return a.inputs.size() < b.inputs.size();
    }

    /** 该配方有几样输入是「够开火 1 次」的（只看这位厨师自己的库存）。 */
    private static int countReadyInputs(ServerLevel level, ICookCapability capability, Recipe<?> recipe,
                                        List<IngredientStack> inputs, int count,
                                        KitchenStock.CookStock stock, EntityMaid cook,
                                        Map<Item, Integer> reserved) {
        int ready = 0;
        for (IngredientStack input : inputs) {
            try {
                int need = ingredientCount(capability, recipe, input, 1, level);
                if (need <= 0) {
                    ready++;
                    continue;
                }
                if (stock != null && stock.count(level, cook, input.getIngredient())
                        - reservedOf(reserved, input.getIngredient()) >= need) {
                    ready++;
                }
            } catch (Throwable ignored) {
            }
        }
        return ready;
    }

    // ---------------- 材料预约（同一张单的多道菜共用材料时不重复计数） ----------------

    /**
     * 这位厨师已经被占用的材料量：查询时把该 {@link Ingredient} 能匹配到的所有物品的预约量相加。
     * 预约只记在 {@code getItems()[0]} 上（见 {@link #reserveTree(Map, RecipeNode)}），
     * 所以同一条 {@code Ingredient} 只会被扣一次，不会因为标签里有 3 个物品就扣 3 倍。
     */
    private static int reservedOf(Map<Item, Integer> reserved, Ingredient ingredient) {
        if (reserved == null || reserved.isEmpty() || ingredient == null || ingredient.isEmpty()) {
            return 0;
        }
        try {
            int total = 0;
            for (ItemStack stack : ingredient.getItems()) {
                if (stack == null || stack.isEmpty()) {
                    continue;
                }
                Integer amount = reserved.get(stack.getItem());
                if (amount != null && amount > 0) {
                    total += amount;
                }
            }
            return total;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 这份计划会消耗的材料（物品 → 份数）。直取成品时为空（不消耗材料）。 */
    public static Map<Item, Integer> materials(RecipeNode node) {
        Map<Item, Integer> out = new java.util.HashMap<Item, Integer>();
        reserveTree(out, node);
        return out;
    }

    /** 把「这份计划会消耗的材料」记进这位厨师的预约表（直接输入 = 根节点的子节点）。 */
    public static void reserveTree(Map<Item, Integer> reserved, RecipeNode node) {
        if (reserved == null || node == null) {
            return;
        }
        try {
            List<RecipeNode> children = node.getChildren();
            if (children == null) {
                return;
            }
            for (RecipeNode child : children) {
                if (child == null) {
                    continue;
                }
                reserve(reserved, child.getIngredient(), child.getCount());
            }
        } catch (Throwable ignored) {
        }
    }

    /** 同上，用于池里在途请求的 {@link ExecutionNode} 树（烘焙前也能读到直接输入与份数）。 */
    public static void reserveTree(Map<Item, Integer> reserved, ExecutionNode root) {
        if (reserved == null || root == null) {
            return;
        }
        try {
            List<ExecutionNode> children = root.getChildren();
            if (children == null) {
                return;
            }
            for (ExecutionNode child : children) {
                if (child == null) {
                    continue;
                }
                reserve(reserved, child.getIngredient(), child.getCount());
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 记一笔材料预约。只记到 {@code ingredient.getItems()[0]}：
     * 标签型原料如果每个匹配物品都记一遍，{@link #reservedOf} 求和时会变成 3 倍扣减，
     * 把本来能做出来的菜误判成缺料。记第一个物品足以让「同一条 Ingredient 再查一次」扣对。
     */
    private static void reserve(Map<Item, Integer> reserved, Ingredient ingredient, int amount) {
        if (ingredient == null || ingredient.isEmpty() || amount <= 0) {
            return;
        }
        try {
            ItemStack[] items = ingredient.getItems();
            if (items == null || items.length == 0 || items[0] == null || items[0].isEmpty()) {
                return;
            }
            reserved.merge(items[0].getItem(), amount, Integer::sum);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 取配方的输入清单。优先用本体缓存的 {@code getIngredientStacks(recipeId)}（带正确份数）；
     * 缓存尚未构建时退回 {@code getRequiredIngredients}，每项按 1 份处理。
     */
    private static List<IngredientStack> inputsOf(ICookCapability capability, Recipe<?> recipe,
                                                  ResourceLocation recipeId) {
        try {
            List<IngredientStack> cached = RecipeCacheBuilder.getIngredientStacks(recipeId);
            if (cached != null && !cached.isEmpty()) {
                return cached;
            }
        } catch (Throwable ignored) {
        }
        List<IngredientStack> fallback = new ArrayList<IngredientStack>();
        for (Ingredient ingredient : requiredIngredients(capability, recipe)) {
            if (ingredient != null && !ingredient.isEmpty()) {
                fallback.add(new IngredientStack(ingredient, 1));
            }
        }
        return fallback;
    }

    private static List<Ingredient> requiredIngredients(ICookCapability capability, Recipe<?> recipe) {
        try {
            List<Ingredient> list = capability.getRequiredIngredients(recipe);
            return list == null ? new ArrayList<Ingredient>() : list;
        } catch (Throwable t) {
            return new ArrayList<Ingredient>();
        }
    }

    private static int ingredientCount(ICookCapability capability, Recipe<?> recipe, IngredientStack input,
                                       int count, ServerLevel level) {
        try {
            int need = capability.getIngredientCount(recipe, count, input, level.registryAccess());
            if (need > 0) {
                return need;
            }
        } catch (Throwable ignored) {
        }
        return Math.max(1, input.getCount()) * Math.max(1, count);
    }

    /** 配方树摘要，供日志/调试命令输出。 */
    public static String describe(RecipeNode node) {
        StringBuilder sb = new StringBuilder();
        describe(node, sb, 0);
        return sb.toString();
    }

    private static void describe(RecipeNode node, StringBuilder sb, int depth) {
        if (node == null) {
            return;
        }
        if (depth > 0) {
            sb.append(" + ");
        }
        ItemStack[] items = node.getIngredient() == null ? new ItemStack[0] : node.getIngredient().getItems();
        String name = items.length > 0 && !items[0].isEmpty()
                ? items[0].getItem().toString()
                : "?";
        sb.append(name).append('x').append(node.getCount());
        if (node.getStep() != null) {
            sb.append('[').append(node.getStep().recipeId()).append(']');
        }
        for (RecipeNode child : node.getChildren()) {
            describe(child, sb, depth + 1);
        }
    }

    /** 配方的完整候选信息（用于打分，不对外）。 */
    private static final class Choice {
        final ICookCapability capability;
        final Recipe<?> recipe;
        final ResourceLocation recipeId;
        final List<IngredientStack> inputs;
        /** 工作区里有这种厨具（没划工作区 → false；只有 API 读不到才算 true）。 */
        final boolean hasTool;
        /** 材料够的输入种类数。 */
        final int readyInputs;
        /** 配方单次产出份数。 */
        final int resultCount;
        /** 做出「这一单份数」需要开火几次。 */
        final int craftTimes;
        /** 单次产出就超过这一单的缺口（一次产 9 份去凑 3 份）。 */
        final boolean overproduce;
        /** 按这份配方实际会做出来的总份数（craftTimes * resultCount）。 */
        final int totalOutput;
        /** 总份数比需求多出来的部分。 */
        final int waste;
        /** 这位厨师按这份配方最多能开火几次（不超过这一单需要的次数）。 */
        final int maxCraft;
        /** 有厨具且至少能开火 1 次（能立刻开工）。 */
        final boolean canCraft;
        /** 缺哪些材料（本体口径：该厨师储存区 + 随身都不够）。 */
        final List<Missing> missing;

        Choice(ICookCapability capability, Recipe<?> recipe, ResourceLocation recipeId,
               List<IngredientStack> inputs, boolean hasTool, int readyInputs,
               int resultCount, int craftTimes, boolean overproduce, int totalOutput, int waste,
               int maxCraft, boolean canCraft, List<Missing> missing) {
            this.capability = capability;
            this.recipe = recipe;
            this.recipeId = recipeId;
            this.inputs = inputs;
            this.hasTool = hasTool;
            this.readyInputs = readyInputs;
            this.resultCount = resultCount;
            this.craftTimes = craftTimes;
            this.overproduce = overproduce;
            this.totalOutput = totalOutput;
            this.waste = waste;
            this.maxCraft = maxCraft;
            this.canCraft = canCraft;
            this.missing = missing;
        }
    }

    /**
     * 一样没凑齐的材料。
     *
     * <p>字段刻意和本体 {@code NodePlanner} 的 {@code Need}（ingredient + amount）对齐：
     * 提示文案也直接复用本体的 {@code message.maid_restaurant.missing_item}，
     * 玩家看到的气泡与本体自己报缺料时<b>一模一样</b>。
     */
    public static final class Missing {
        public final Ingredient ingredient;
        /** 开火一次需要多少。 */
        public final int need;
        /** 这位厨师手上（储存区 + 随身）现有多少。 */
        public final int have;

        Missing(Ingredient ingredient, int need, int have) {
            this.ingredient = ingredient;
            this.need = need;
            this.have = have;
        }

        /** 用于气泡/诊断的展示名：取该 Ingredient 第一个候选物品的显示名（本体同样取 getItems()[0]）。 */
        public net.minecraft.network.chat.Component displayName() {
            ItemStack[] items = ingredient == null ? new ItemStack[0] : ingredient.getItems();
            if (items.length == 0 || items[0].isEmpty()) {
                return net.minecraft.network.chat.Component.literal("?");
            }
            return items[0].getDisplayName();
        }
    }

    /** 一次选配方的结果：选中的那份 + 全部候选（候选用于判断零头能不能被别的配方补上）。 */
    private static final class Pick {
        final Choice best;
        final List<Choice> candidates;

        Pick(Choice best, List<Choice> candidates) {
            this.best = best;
            this.candidates = candidates;
        }
    }

    /** 选好配方之后的一单计划：配方树 + 可行性，供派发器决定派发顺序与是否值得派。 */
    public static final class Plan {
        public final RecipeNode node;
        /** 这一单原始需求份数（可能大于 {@link #totalOutput}，说明零头留到下一轮）。 */
        public final int demand;
        /** 有厨具且材料够这一单的量（能立刻开火）。 */
        public final boolean canCraft;
        /** 要开火几次。 */
        public final int craftTimes;
        /** 工作区里有对应厨具。 */
        public final boolean hasTool;
        /** 配方单次产出份数。 */
        public final int resultCount;
        /** 单次产出就超过这一单的缺口（说明没有更贴合的配方可选）。 */
        public final boolean overproduce;
        /** 按这份配方实际会做出来的总份数。 */
        public final int totalOutput;
        /** 总份数比需求多出来的部分。 */
        public final int waste;
        /** 这位厨师最多能开火几次（派发时用来决定本轮做多少份）。 */
        public final int maxCraft;
        /** 选中配方用的厨具能力（缺厨具时用它弹本体的「找不到空闲方块」气泡）。 */
        public final ICookCapability capability;
        /** 缺哪些材料（按本体口径算出的；空 = 不缺料）。 */
        public final List<Missing> missing;
        /**
         * 这份计划是「从储存区直取成品」，<b>不开火</b>。
         *
         * <p>{@code node} 是叶子根节点（{@code step == null}），本体 {@code NodePlanner} 会把它解析成
         * {@code Resolution.Fetch}：女仆去储存区取货、落备餐区，全程不需要工作区与厨具。
         * 此时 {@link #craftTimes} 为 0、{@link #resultCount} 为 1，日志/诊断别按「开火次数」展示。
         */
        public final boolean fromStock;

        Plan(RecipeNode node, int demand, boolean canCraft, int craftTimes, boolean hasTool,
             int resultCount, boolean overproduce, int totalOutput, int waste, int maxCraft,
             ICookCapability capability, List<Missing> missing, boolean fromStock) {
            this.node = node;
            this.demand = demand;
            this.canCraft = canCraft;
            this.craftTimes = craftTimes;
            this.hasTool = hasTool;
            this.resultCount = resultCount;
            this.overproduce = overproduce;
            this.totalOutput = totalOutput;
            this.waste = waste;
            this.maxCraft = maxCraft;
            this.capability = capability;
            this.missing = missing == null ? new ArrayList<Missing>() : missing;
            this.fromStock = fromStock;
        }
    }
}
