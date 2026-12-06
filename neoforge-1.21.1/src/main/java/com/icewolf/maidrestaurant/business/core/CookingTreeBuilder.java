package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.mastermarisa.maid_restaurant.api.ICookCapability;
import com.mastermarisa.maid_restaurant.core.recipe.IngredientStack;
import com.mastermarisa.maid_restaurant.core.recipe.RecipeCacheBuilder;
import com.mastermarisa.maid_restaurant.core.tree.RecipeNode;
import com.mastermarisa.maid_restaurant.core.tree.RecipeStep;
import com.icewolf.maidrestaurant.business.config.GameplayConfig;
import com.icewolf.maidrestaurant.business.util.Diag;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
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
     * 构建能做出 {@code count} 份 {@code output} 的配方树；无可用配方时返回 null。
     *
     * <p>有书时整棵树按书（{@link RecipeBooks.Book}），没书时每层由 {@link AutoRecipes} 自动挑。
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
     * 「这位厨师现在还能拿到多少某材料」的查询入口。
     *
     * <p>做成回调而不是传一张「已占用量」的表，是因为**占用量必须落到具体容器上**
     * （同一个箱子里有多少、已经被谁占了多少），由调用方维护的账本按桶扣减；
     * 只传一个总数就只能「全额扣」，储存区部分重合的厨师会互相误伤（实测补料也补不回来）。
     *
     * <p>{@code cap} 是「最多数到多少份」，取够即停，实现方可以据此提前结束遍历。
     */
    public interface StockQuery {
        int available(ServerLevel level, EntityMaid cook, KitchenStock.CookStock stock,
                      Ingredient ingredient, int cap);
    }

    /**
     * @param query 材料可用量查询（负责扣掉在途占用）；可为 <b>null</b>——
     *              此时退回 {@link KitchenStock.CookStock#count}，不做任何扣减（与 0.3.0 行为一致）。
     */
    public static Plan plan(ServerLevel level, ItemStack output, int count,
                            KitchenStock.CookStock stock, EntityMaid cook,
                            java.util.Set<Long> coveredSupplies, StockQuery query) {
        return plan(level, output, count, stock, cook, coveredSupplies, query, null);
    }

    /**
     * @param books 这台打单机对应排班表里的配方书（可为 null = 没有书，全走自动展开）。
     *              成品在书里被指定时<b>整棵树按书</b>、不做深度检查；否则走自动，
     *              受 {@code recipeMaxDepth} 与 {@link #NODE_BUDGET} 约束。
     */
    public static Plan plan(ServerLevel level, ItemStack output, int count,
                            KitchenStock.CookStock stock, EntityMaid cook,
                            java.util.Set<Long> coveredSupplies, StockQuery query, RecipeBooks books) {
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
        // ② 有书：整条路线按书走，和下面的自动展开互斥。
        //    书是玩家手动画的树（可以比 recipeMaxDepth 更深），所以不做深度检查。
        if (books != null) {
            RecipeBooks.Book book = books.bookFor(output.getItem());
            if (book != null) {
                return planByBook(level, output, count, stock, cook, query, book);
            }
        }
        Pick pick = pickRecipe(level, output, count, stock, cook, query);
        if (pick == null || pick.best == null) {
            return null;
        }
        Choice best = pick.best;
        // 这一轮最多只能做「这位厨师材料够的量」；再按零头对齐（余数留给下一轮补）
        int serveCap = best.maxCraft * best.resultCount;
        int want = serveCap > 0 ? Math.min(count, serveCap) : count;
        int serve = alignedServe(level, want, best, pick.candidates, stock, cook, query);
        int craftTimes = (serve + best.resultCount - 1) / best.resultCount;
        int totalOutput = craftTimes * best.resultCount;
        int waste = Math.max(0, totalOutput - count);
        RecipeNode node = new RecipeNode(Ingredient.of(output), serve,
                new RecipeStep(best.capability.getID(), best.recipeId));
        node.setCount(serve);
        // 环检测的起点：成品自己已经在路径上，任何书都不许再"做出成品"
        java.util.Set<net.minecraft.world.item.Item> path = new java.util.HashSet<net.minecraft.world.item.Item>();
        path.add(output.getItem());
        int[] budget = new int[]{NODE_BUDGET};
        for (IngredientStack input : best.inputs) {
            int need = ingredientCount(best.capability, best.recipe, input, serve, level);
            if (need <= 0) {
                continue;
            }
            // 没书 → 自动展开：厨师有对应厨具就往下追，最多 recipeMaxDepth 层、单树 NODE_BUDGET 个节点
            node.addChild(buildChild(level, input.getIngredient(), need, 1, budget, stock, cook, path));
        }
        path.remove(output.getItem());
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
            // 只数储存区容器：本体 fetch 只认供给源，女仆背包里的成品它取不到
            int have = stock.countStoredExcept(level, cook, Ingredient.of(output), coveredSupplies, count);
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

    /** 单棵树最多展开多少个节点（自动展开用）。超深链会指数膨胀，这里兜底。 */
    private static final int NODE_BUDGET = 512;

    /**
     * 按玩家指定的书生成计划：整棵树原样使用，<b>不做深度检查</b>。
     *
     * <p>书是玩家在烹饪指南里手动画出来的路线，展开多少层由他决定，和
     * {@code recipeMaxDepth}（自动展开的上限）无关——这是书相对于「自动」的唯一特权。
     *
     * <p>逐层校验设备：书里任何一层要求的厨具这位厨师没有，就判「缺厨具」并弹本体气泡，
     * <b>绝不偷偷换成自动选的配方</b>。玩家写了书就是为了指定做法，偷换等于剥夺控制权。
     */
    private static Plan planByBook(ServerLevel level, ItemStack output, int count,
                                   KitchenStock.CookStock stock, EntityMaid cook, StockQuery query,
                                   RecipeBooks.Book book) {
        RecipeNode node = RecipeBooks.copyOf(book.root);
        if (node == null) {
            return null;
        }
        node.setCount(count);
        int resultCount = Math.max(1, book.resultCount);
        int craftTimes = (count + resultCount - 1) / resultCount;
        ICookCapability missingTool = firstMissingTool(level, node, stock);
        if (missingTool != null) {
            return new Plan(node, count, false, 0, false, resultCount, false, 0, 0, 0,
                    missingTool, new ArrayList<Missing>(), false);
        }
        // 材料预检：沿书树算，书没展开的层按「要现成」检查。
        // 不预检的话 canCraft 恒为 true，会派出一条注定 Impossible 的单，女仆领了又退。
        List<Missing> missing = new ArrayList<Missing>();
        collectBookMissing(level, node, count, stock, cook, query, missing, 0);
        boolean canCraft = missing.isEmpty();
        return new Plan(node, count, canCraft, canCraft ? craftTimes : 0, true, resultCount, false,
                canCraft ? craftTimes * resultCount : 0,
                canCraft ? Math.max(0, craftTimes * resultCount - count) : 0,
                canCraft ? craftTimes : 0, null, missing, false);
    }

    /**
     * 沿书树逐层核算材料：书展开到哪里就检查到哪里，<b>书没展开的层一律按「要现成」算</b>。
     *
     * <p>本体 {@code NodePlanner.resolve} 的第一步永远是 {@code fetch}，所以即使某个节点带着
     * {@link RecipeStep}，只要储存区有现成就会被直接取用；既没现成、书里又没展开子层时，
     * 本体判 {@code NO_SUPPLY}。这里照同一口径预检，避免派出一条注定做不出来的单。
     *
     * <p>子节点的份数用 {@code RecipeCacheBuilder.findStack} 拿缓存实例再折算——和本体
     * {@code RecipeNode.required()} 完全一致，自己 {@code new Ingredient} 会匹配不上导致算 0。
     */
    private static void collectBookMissing(ServerLevel level, RecipeNode node, int need,
                                           KitchenStock.CookStock stock, EntityMaid cook,
                                           StockQuery query, List<Missing> sink, int depth) {
        if (node == null || need <= 0 || sink == null || depth > RecipeBooks.MAX_BOOK_DEPTH) {
            return;
        }
        List<RecipeNode> children = node.getChildren();
        if (children.isEmpty()) {
            int have = 0;
            try {
                have = stock == null ? 0
                        : availOf(level, cook, stock, node.getIngredient(), need, query);
            } catch (Throwable ignored) {
            }
            if (have < need) {
                recordMissing(sink, node.getIngredient(), need, have);
            }
            return;
        }
        RecipeStep step = node.getStep();
        if (step == null) {
            return;
        }
        ICookCapability capability = MaidRestaurantCompat.capability(step.capabilityID());
        Recipe<?> recipe = recipeOf(level, step.recipeId());
        if (capability == null || recipe == null) {
            return; // 进槽校验已经拦过，这里不重复报
        }
        for (RecipeNode child : children) {
            int sub;
            try {
                IngredientStack stack = RecipeCacheBuilder.findStack(step.recipeId(), child.getIngredient());
                if (stack == null) {
                    sub = Math.max(1, child.getCount());
                } else {
                    sub = capability.getIngredientCount(recipe, need, stack, level.registryAccess());
                }
            } catch (Throwable t) {
                sub = Math.max(1, child.getCount());
            }
            if (sub <= 0) {
                continue;
            }
            collectBookMissing(level, child, sub, stock, cook, query, sink, depth + 1);
        }
    }

    /** 书树里第一个「这位厨师没有的厨具」；全都满足返回 null。 */
    private static ICookCapability firstMissingTool(ServerLevel level, RecipeNode node,
                                                    KitchenStock.CookStock stock) {
        if (node == null) {
            return null;
        }
        RecipeStep step = node.getStep();
        if (step != null) {
            ICookCapability capability = MaidRestaurantCompat.capability(step.capabilityID());
            if (capability == null || recipeOf(level, step.recipeId()) == null) {
                return null; // 厨具/配方本身不存在：书在进槽时就被拦了，这里不重复报
            }
            if (stock != null && !stock.unknown() && !stock.hasCapability(step.capabilityID())) {
                return capability;
            }
        }
        for (RecipeNode child : node.getChildren()) {
            ICookCapability missing = firstMissingTool(level, child, stock);
            if (missing != null) {
                return missing;
            }
        }
        return null;
    }

    /** 按 id 取配方；失效/不存在返回 null。 */
    private static Recipe<?> recipeOf(ServerLevel level, ResourceLocation recipeId) {
        if (recipeId == null) {
            return null;
        }
        try {
            return level.getRecipeManager().byKey(recipeId)
                    .map(net.minecraft.world.item.crafting.RecipeHolder::value).orElse(null);
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== 叶子展开（配方制） ====================

    /**
     * 把一个叶子节点按<b>自动配方</b>展开成子树；不满足条件时原样返回叶子。
     *
     * <p>展开条件：<b>厨师工作区真有这种厨具（{@link AutoRecipes#pick} 内部判）+ 未超
     * {@code GameplayConfig.recipeMaxDepth} 层 + 单树预算 {@link #NODE_BUDGET} 没用完 + 不构成环</b>。
     *
     * <p><b>刻意不查库存</b>：本体 {@code NodePlanner.resolve} 对每个节点第一步就是
     * {@code fetch} 供给源，储存区有现成就不开火。建树时若因为「料不够」退回叶子，
     * 玩家囤的半成品就永远轮不到本体去取，囤料失去意义。
     *
     * <p><b>子节点的 Ingredient 必须原样沿用 {@link RecipeCacheBuilder#getIngredientStacks}
     * 里的实例</b>（{@link AutoRecipes.Candidate#inputs}）。本体
     * {@code RecipeNode.getCachedIngredient()} 走 {@code findStack} + {@code IngredientUtil.equals}，
     * 后者按「物品列表 + tag 集合完全一致」比较；父配方若是 tag 原料（{@code #forge:cooked_rice}），
     * 自造 {@code Ingredient.of(单物品)} 会集合长度不等 → 匹配失败 → {@code required()} 返回 0 →
     * <b>本体静默少做料，不报错但菜永远做不完</b>。
     *
     * @param budget 单树剩余可展开节点数，递归共享；耗尽即退回叶子
     * @param path   递归路径上已出现过的产物物品，用于阻断 A→B→A 的循环（不能只看深度）
     */
    private static RecipeNode buildChild(ServerLevel level, Ingredient ingredient, int need, int depth,
                                         int[] budget, KitchenStock.CookStock stock, EntityMaid cook,
                                         java.util.Set<net.minecraft.world.item.Item> path) {
        RecipeNode leaf = new RecipeNode(ingredient, need, null);
        leaf.setCount(need);
        if (stock == null || need <= 0 || budget == null || budget[0] <= 0
                || depth > GameplayConfig.getRecipeMaxDepth()) {
            return leaf;
        }
        AutoRecipes.Candidate ex = pickIntermediate(level, ingredient, need, stock, cook, path);
        if (ex == null) {
            return leaf;
        }
        net.minecraft.world.item.Item key = ex.outputItem;
        if (key != null && path.contains(key)) {
            return leaf; // 环：这一支会把路径上的东西再做一遍，退回叶子让本体去取现成
        }
        --budget[0];
        RecipeNode cooked = new RecipeNode(ingredient, need,
                new RecipeStep(ex.capabilityId, ex.recipeId));
        cooked.setCount(need);
        if (key != null) {
            path.add(key);
        }
        boolean anyChild = false;
        for (IngredientStack input : ex.inputs) {
            // 可复用工具（锅铲 / 菜刀 / 面粉筛）不是中间产物：
            // ① 不随份数增长，永远只要 1 个；② 不许被「做出来」——否则某些模组里
            //    「铁锅铲可合成」会让女仆先去打一把锅铲，白跑一趟还占工作区。
            // 所以直接当叶子，由本体在运行时按「取现成」处理。
            if (isFixedInput(ex.capability, ex.recipe, input, ex.resultCount, level)) {
                RecipeNode tool = new RecipeNode(input.getIngredient(), 1, null);
                tool.setCount(1);
                cooked.addChild(tool);
                anyChild = true;
                continue;
            }
            int sub;
            try {
                // 第二个参数是「要做出几份成品」，不是开火次数：
                // 本体 getIngredientCount 内部自己 ceil(output / resultCount) 折算。
                sub = ex.capability.getIngredientCount(ex.recipe, need, input, level.registryAccess());
            } catch (Throwable t) {
                sub = Math.max(1, input.getCount())
                        * (int) Math.ceil((double) need / Math.max(1, ex.resultCount));
            }
            if (sub <= 0) {
                continue;
            }
            cooked.addChild(buildChild(level, input.getIngredient(), sub, depth + 1,
                    budget, stock, cook, path));
            anyChild = true;
        }
        if (key != null) {
            path.remove(key);
        }
        // 一个子节点都没有（配方输入全被判成不需要）→ 展开没有意义，保持叶子
        return anyChild ? cooked : leaf;
    }

    /**
     * 「这位厨师现在到底能凑出多少个 {@code ingredient}」——把可展开的叶子按书递归折算到基础材料。
     *
     * <p>返回的是<b>材料个数</b>（≤ {@code need}），不是开火次数；调用方要按「每次消耗 per 个」自己除。
     *
     * <p>递归终点（没有书 / 超深度 / 环 / 没厨具）会把缺口写进 {@code sink}，
     * 所以「能不能做」和「气泡喊缺什么」用的是同一套判定，不会出现「说缺米饭、其实是缺米」。
     *
     * @param depth 从成品的直接子节点算第 1 层
     */
    private static int capacityOf(ServerLevel level, Ingredient ingredient, int need, int depth,
                                  int[] budget, KitchenStock.CookStock stock, EntityMaid cook,
                                  StockQuery query, java.util.Set<net.minecraft.world.item.Item> path,
                                  List<Missing> sink) {
        if (need <= 0) {
            return 0;
        }
        if (ingredient == null || ingredient.isEmpty()) {
            return need; // 空原料视为不消耗
        }
        // 查询上限不要等于 need：need=1 时读出来的量可能反而不如 need=3 准（见 countAvailable）。
        // 这里只关心「到底有多少」，真正截断由 Math.min(need, ...) 负责。
        int raw = availOf(level, cook, stock, ingredient, Math.max(need, 8), query);
        int have = Math.max(0, Math.min(need, raw));
        if (have >= need) {
            return need;
        }
        if (stock == null || budget == null || budget[0] <= 0
                || depth > GameplayConfig.getRecipeMaxDepth()) {
            recordMissing(sink, ingredient, need, have);
            return have;
        }
        AutoRecipes.Candidate ex = pickIntermediate(level, ingredient, need - have, stock, cook, path);
        if (ex == null) {
            recordMissing(sink, ingredient, need, have);
            return have;
        }
        net.minecraft.world.item.Item key = ex.outputItem;
        if (key != null && path.contains(key)) {
            recordMissing(sink, ingredient, need, have);
            return have;
        }
        int perCraft = Math.max(1, ex.resultCount);
        int runs = (need - have + perCraft - 1) / perCraft;
        if (key != null) {
            path.add(key);
        }
        --budget[0];
        int affordableRuns = runs;
        for (IngredientStack input : ex.inputs) {
            if (isFixedInput(ex.capability, ex.recipe, input, ex.resultCount, level)) {
                // 工具不限制开火次数，但「凑不到 1 把」同样开不了火：不挡就会出现
                // 「这一单算能做、派下去本体 NO_SUPPLY 又退回来」的假阳性。
                int held = 0;
                try {
                    held = stock == null ? 0 : stock.count(level, cook, input.getIngredient());
                } catch (Throwable ignored) {
                }
                if (held < 1) {
                    affordableRuns = 0;
                    recordMissing(sink, input.getIngredient(), 1, held);
                    break;
                }
                continue;
            }
            // 一次开火要多少这种料（本体 getIngredientCount 的参数是「产出件数」，
            // 传 perCraft 恰好就是「开一次火」的量，内部会自己折算）
            int perRun;
            try {
                perRun = ex.capability.getIngredientCount(ex.recipe, perCraft, input,
                        level.registryAccess());
            } catch (Throwable t) {
                perRun = Math.max(1, input.getCount());
            }
            if (perRun <= 0) {
                continue;
            }
            int got = capacityOf(level, input.getIngredient(), perRun * runs, depth + 1,
                    budget, stock, cook, query, path, sink);
            affordableRuns = Math.min(affordableRuns, got / perRun);
            if (affordableRuns <= 0) {
                break;
            }
        }
        if (key != null) {
            path.remove(key);
        }
        return Math.min(need, have + affordableRuns * perCraft);
    }

    /**
     * 中间产物挑做法：在 {@link AutoRecipes#candidates} 的偏好顺序里，优先取「直接输入现在凑得到」的那条。
     *
     * <p>为什么不能只看第一条：同一种中间产物常有多条做法。1.20.1 实测「裹馅面食」既能用森罗面粉做，
     * 也能用农夫乐事面团做（后者一次出 3 个）。按「要几份」排出的第一条，在需求 1 份时是面粉那条——
     * 玩家没面粉就整单判「缺料」；而需求 3 份时排在前面的是面团那条，反而「能做」。于是同一个订单
     * 被判成「1 份做不出来、3 份能做」，成品配方最后选了锅的一次产 3 份，白多做 2 个。
     *
     * <p>这里只比对<b>直接输入现在有没有</b>（不往生产链深处追、不算在途占用），因此不改变
     * 「本体逐节点 fetch 优先」的次序：现成的中间产物仍会被先取走，只有在必须自己现做的那一层，
     * 才用这份判断决定「用哪条做法」。都凑不到就退回第一条，让缺口按原来的口径如实上报。
     */
    private static AutoRecipes.Candidate pickIntermediate(ServerLevel level, Ingredient ingredient, int need,
                                                          KitchenStock.CookStock stock, EntityMaid cook,
                                                          java.util.Set<net.minecraft.world.item.Item> path) {
        List<AutoRecipes.Candidate> list = AutoRecipes.candidates(level, ingredient, need, stock, path);
        if (list.isEmpty()) {
            return null;
        }
        AutoRecipes.Candidate fallback = list.get(0);
        // 只有一条做法时没必要再查库存（绝大多数的叶子都走这一支，热路径不能多一次容器遍历）
        if (list.size() == 1 || stock == null || need <= 0) {
            return fallback;
        }
        for (int i = 0; i < list.size() && i < 3; ++i) {
            AutoRecipes.Candidate candidate = list.get(i);
            if (candidate.outputItem != null && path != null && path.contains(candidate.outputItem)) {
                continue; // 环：这一支已经做过它了
            }
            if (inputsPresent(level, candidate, need, stock, cook)) {
                return candidate;
            }
        }
        return fallback;
    }

    /** 这条做法的<b>直接输入</b>现在是否够做满 {@code need} 份（只看现有量，不算在途占用）。 */
    private static boolean inputsPresent(ServerLevel level, AutoRecipes.Candidate candidate, int need,
                                         KitchenStock.CookStock stock, EntityMaid cook) {
        int perCraft = Math.max(1, candidate.resultCount);
        int runs = Math.max(1, (need + perCraft - 1) / perCraft);
        for (IngredientStack input : candidate.inputs) {
            int perRun;
            try {
                perRun = candidate.capability.getIngredientCount(candidate.recipe, perCraft, input,
                        level.registryAccess());
            } catch (Throwable t) {
                perRun = Math.max(1, input.getCount());
            }
            if (perRun <= 0) {
                continue;
            }
            // 工具只要求凑得到 1 把，不随份数增长
            int want = isFixedInput(candidate.capability, candidate.recipe, input, candidate.resultCount, level)
                    ? 1 : perRun * runs;
            int avail;
            try {
                avail = stock.count(level, cook, input.getIngredient());
            } catch (Throwable t) {
                return false;
            }
            if (avail < want) {
                return false;
            }
        }
        return true;
    }

    /** 记录一条缺口；同一物品只留缺口最大的那条（递归会在多个分支重复报到同一材料）。 */
    private static void recordMissing(List<Missing> sink, Ingredient ingredient, int need, int have) {
        if (sink == null || need <= have) {
            return;
        }
        net.minecraft.world.item.Item key = firstItem(itemsOf(ingredient));
        for (int i = 0; i < sink.size(); i++) {
            Missing old = sink.get(i);
            if (firstItem(itemsOf(old.ingredient)) == key) {
                if (need - have > old.need - old.have) {
                    sink.set(i, new Missing(ingredient, need, have));
                }
                return;
            }
        }
        sink.add(new Missing(ingredient, need, have));
    }

    /** 把递归收来的缺口并进候选的缺口表，同一物品只保留缺口最大的一条。 */
    private static void mergeMissing(List<Missing> target, List<Missing> from) {
        for (Missing m : from) {
            net.minecraft.world.item.Item key = firstItem(itemsOf(m.ingredient));
            boolean merged = false;
            for (int i = 0; i < target.size(); i++) {
                Missing old = target.get(i);
                if (firstItem(itemsOf(old.ingredient)) == key) {
                    if (m.need - m.have > old.need - old.have) {
                        target.set(i, m);
                    }
                    merged = true;
                    break;
                }
            }
            if (!merged) {
                target.add(m);
            }
        }
    }

    private static ItemStack[] itemsOf(Ingredient ingredient) {        try {
            return ingredient == null ? new ItemStack[0] : ingredient.getItems();
        } catch (Throwable t) {
            return new ItemStack[0];
        }
    }

    private static net.minecraft.world.item.Item firstItem(java.util.Set<net.minecraft.world.item.Item> items) {
        if (items == null || items.isEmpty()) {
            return null;
        }
        return items.iterator().next();
    }

    private static net.minecraft.world.item.Item firstItem(ItemStack[] items) {
        if (items == null) {
            return null;
        }
        for (ItemStack s : items) {
            if (s != null && !s.isEmpty()) {
                return s.getItem();
            }
        }
        return null;
    }

    /**
     * 该材料是不是「可重复使用的工具」。
     *
     * <p>本体的厨具兼容层会把炒锅 / 砧板 / 筛子要用的<b>工具</b>（锅铲、菜刀、面粉筛）也塞进
     * {@code getRequiredIngredients}，但它们是<b>拿着开火用的，不会被消耗</b>；而它们又确实出现在
     * 请求树里（本体要靠它去 {@code MaidGatherMaterialTask} 里取一次）。
     *
     * <p>如果按普通材料记账，同一批的第二道菜就会把「第一道菜占着的那把锅铲」当成已用掉，
     * 判定 {@code 锅铲 0/1} → 气泡喊缺锅铲，女仆跑去要第二把（1.21.1 实测）。
     * 所以：<b>工具不参与按份数的材料占用，只要求「凑得到 1 个」</b>。
     *
     * <p>判据用「有耐久」：这些工具都是 {@code ShovelItem} / {@code SwordItem} 子类，
     * 而食材、油、碗等真正被消耗的材料都没有耐久。比写死物品 id 更耐跨模组。
     */
    public static boolean isReusableTool(Ingredient ingredient) {
        if (ingredient == null || ingredient.isEmpty()) {
            return false;
        }
        try {
            for (ItemStack stack : ingredient.getItems()) {
                if (!stack.isEmpty() && stack.isDamageableItem()) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 这个输入是不是「每次请求固定 1 份」的工具 / 载体（锅铲、菜刀、面粉筛、雪克杯、玻璃瓶…）。
     *
     * <p><b>为什么不能只看耐久</b>：本体对各厨具的重写并不统一——锅 {@code PotCapability} 把
     * {@code KITCHEN_SHOVEL} 写死成 1、砧板把 {@code KITCHEN_KNIFE} 写死成 1，而烘焙坊的
     * {@code FlourSieveCapability}、酒馆的 {@code ShakerCapability}、搅拌机的玻璃瓶同样写死成 1，
     * 这几个是<b>非耐久物品</b>，按「有耐久 = 工具」判会漏掉，被当成普通材料按份数放大：
     * 一次产 1 份的菜要 4 份，就会算成「要 4 个面粉筛」→ 产能被压成每轮 1 份，还会误报缺料。
     *
     * <p><b>判据直接问本体</b>：同一个输入，要 1 份产出和要 2×产出份数时，{@code getIngredientCount}
     * 返回的量一样 = 它不随份数增长，就是「拿着用」的工具 / 载体。这样辣椒炒肉（产出 1、要 4 份时
     * 量从 1 涨到 4）不会被误判成工具，而上面那些写死 1 的物品都会被认出来。
     */
    public static boolean isFixedInput(ICookCapability capability, Recipe<?> recipe, IngredientStack input,
                                       int resultCount, ServerLevel level) {
        if (capability == null || recipe == null || input == null) {
            return false;
        }
        if (isReusableTool(input.getIngredient())) {
            return true; // 耐久工具（锅铲 / 菜刀）：快速判定，不必再问本体
        }
        try {
            int probe = Math.max(2, Math.max(1, resultCount) * 2);
            int one = capability.getIngredientCount(recipe, 1, input, level.registryAccess());
            int many = capability.getIngredientCount(recipe, probe, input, level.registryAccess());
            return one > 0 && many <= one;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 某个配方里所有「固定 1 份」的输入物品（工具 / 载体），给材料账本用来排除它们。 */
    public static java.util.Set<net.minecraft.world.item.Item> fixedItems(ICookCapability capability,
                                                                          Recipe<?> recipe,
                                                                          ResourceLocation recipeId,
                                                                          int resultCount,
                                                                          ServerLevel level) {
        java.util.Set<net.minecraft.world.item.Item> out = new java.util.HashSet<net.minecraft.world.item.Item>();
        if (capability == null || recipe == null || recipeId == null || level == null) {
            return out;
        }
        try {
            List<IngredientStack> stacks = RecipeCacheBuilder.getIngredientStacks(recipeId);
            if (stacks == null) {
                return out;
            }
            for (IngredientStack stack : stacks) {
                if (isFixedInput(capability, recipe, stack, resultCount, level)) {
                    net.minecraft.world.item.Item item = firstItem(itemsOf(stack.getIngredient()));
                    if (item != null) {
                        out.add(item);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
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
                                    StockQuery query) {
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
            int ready = countReadyInputs(level, c.capability, c.recipe, c.inputs, remainder,
                    c.resultCount, stock, cook, query);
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
                                   StockQuery query) {
        List<Choice> candidates = new ArrayList<Choice>();
        // 结果物品就是这道菜的配方条数：用来判断「小份配方在不在候选里」（仅为诊断）
        int seen = 0;
        for (ICookCapability capability : MaidRestaurantCompat.allCapabilities()) {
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
                ++seen;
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
                int expanded = 0;
                List<Missing> missing = new ArrayList<Missing>();
                /** 开火必需的工具（锅铲/菜刀/面粉筛）这一单凑不凑得到 —— 不限制份数，但没有就开不了火。 */
                boolean toolsOk = true;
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
                        // 工具（锅铲/菜刀/面粉筛）不消耗：不扣在途占用，只看「现在凑不凑得到 1 个」。
                        // 否则同批第二道菜会看到锅铲被第一道占掉，误判缺工具、喊着要第二把。
                        int avail;
                        if (isFixedInput(capability, recipe, input, resultCount, level)) {
                            avail = stock == null ? 0 : stock.count(level, cook, input.getIngredient());
                            // 关键：工具不能参与「最多能开几次火」的压制。锅铲只有 1 把、每次「要 1 把」，
                            // 一旦写成 maxCraft = min(maxCraft, 1/1) 就会把这一单钉死成 1 份：
                            // 缺口 6 份 → 每轮派 1 条请求 → 池里堆 6 条同菜任务（玩家看到的「超额任务」）。
                            // 但「凑不到 1 把」必须挡住这一单：否则会派出一条本体注定 NO_SUPPLY 的请求，
                            // 女仆领了又退，气泡还得由本体来喊。这里顺手把缺口记上，气泡能直接说「缺锅铲」。
                            if (avail < 1) {
                                toolsOk = false;
                                missing.add(new Missing(input.getIngredient(), 1, avail));
                            }
                        } else {
                            // 扣掉已被其它在途/本轮已派的菜占用的量（按容器扣，见 StockQuery），
                            // 并且把「能不能用书自己做」一并算进来（配方制）。
                            // 上限取「开火次数 × 每次用量」：超过这一单需要的部分数了也没用
                            java.util.Set<net.minecraft.world.item.Item> path =
                                    new java.util.HashSet<net.minecraft.world.item.Item>();
                            path.add(output.getItem());
                            List<Missing> sink = new ArrayList<Missing>();
                            avail = capacityOf(level, input.getIngredient(),
                                    Math.max(need, craftTimes * need), 1, new int[]{NODE_BUDGET},
                                    stock, cook, query, path, sink);
                            // 只有真正被消耗的材料才限制产能
                            maxCraft = Math.min(maxCraft, avail / need);
                            // 诊断/排序用：这个原料能不能自动做（能 = 女仆会自己做，不必提前囤）
                            if (stock != null
                                    && AutoRecipes.pick(level, input.getIngredient(), need, stock, path) != null) {
                                ++expanded;
                            }
                            if (avail < need && sink.isEmpty()) {
                                // 递归一个缺口都没记（理论上不会发生）→ 退回「这一层缺什么」，
                                // 保证气泡永远有话说，不会出现「不能做但什么都不提示」
                                sink.add(new Missing(input.getIngredient(), need, avail));
                            }
                            mergeMissing(missing, sink);
                        }
                        if (avail >= need) {
                            ++readyInputs;
                        }
                    }
                    if (maxCraft < 0) {
                        maxCraft = 0;
                    }
                } else if (unknown) {
                    readyInputs = inputs.size();
                }
                // 「能做」= 有厨具 + 工具凑得到 + 至少能开火一次；只有真未知（API 读不到）才放行
                boolean canCraft = unknown || (hasTool && toolsOk && maxCraft >= 1);
                candidates.add(new Choice(capability, recipe, recipeId, inputs, hasTool, readyInputs,
                        resultCount, craftTimes, overproduce, totalOutput, waste, maxCraft, canCraft,
                        missing, expanded));
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        // 「不过量」的那一组单独挑一次：有产出 1 份的配方时，绝不能因为「产出 3 份只要开一次火」
        // 就按 3 份做（1.20.1 实测：点 1 个馅饼，配方选了 ..._to_meat_pie_3，一次出 3 个）。
        // 过量配方只在「没有更贴合的配方」或「更贴合的那条连一次火都开不了」时才允许。
        Choice lean = null;
        for (Choice c : candidates) {
            if (!c.overproduce && (lean == null || better(c, lean))) {
                lean = c;
            }
        }
        Choice best = candidates.get(0);
        for (Choice c : candidates) {
            if (better(c, best)) {
                best = c;
            }
        }
        if (lean != null && lean.canCraft) {
            best = lean;
        }
        // 候选清单只在 debugPerformance 打开时打（Diag.flow 默认静默），玩家报「为什么做了 N 份」时
        // 凭这一行就能看出「小份配方到底在不在候选里、它能不能开火」，不必再猜。
        if (count <= 3) {
            StringBuilder sb = new StringBuilder();
            for (Choice c : candidates) {
                sb.append(c.recipeId.getPath()).append(" 产").append(c.resultCount)
                        .append(c.canCraft ? " 能做" : " 不能做")
                        .append(" max=").append(c.maxCraft)
                        .append(" 备=").append(c.readyInputs);
                if (!c.missing.isEmpty()) {
                    sb.append(" 缺[");
                    for (int i = 0; i < c.missing.size(); i++) {
                        Missing m = c.missing.get(i);
                        if (i > 0) sb.append(", ");
                        sb.append(m.displayName().getString())
                                .append(' ').append(m.have).append('/').append(m.need);
                    }
                    sb.append("]");
                }
                sb.append("; ");
            }
            Diag.flow("pick.cand",
                    "[选配方] {} 需 {} 份：候选 {} 条（结果匹配 {} 条）→ 选中 {}（产 {}）；{}",
                    output.getItem(), count, candidates.size(), seen, best.recipeId,
                    best.resultCount, sb);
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
        // 同分时优先「要展开的子配方更少」：多层树每次切厨具都会让 WorkBlockCache 失效、
        // 重新搜工作方块 + 寻路，能少切就少切。
        if (a.expanded != b.expanded) {
            return a.expanded < b.expanded;
        }
        return a.inputs.size() < b.inputs.size();
    }

    /** 该配方有几样输入是「够开火 1 次」的（只看这位厨师自己的库存）。 */
    private static int countReadyInputs(ServerLevel level, ICookCapability capability, Recipe<?> recipe,
                                        List<IngredientStack> inputs, int count, int resultCount,
                                        KitchenStock.CookStock stock, EntityMaid cook,
                                        StockQuery query) {
        int ready = 0;
        // 要按「真的能补齐 count 份」来算：只判 1 次开火的话，「零头 2 份、配方一次产 1」会被
        // 误判成能补齐 → 本轮先做整份、零头留给下一轮，最终少交付 1 份（比多做 1 份更糟）。
        int perCraft = Math.max(1, resultCount);
        int crafts = Math.max(1, (count + perCraft - 1) / perCraft);
        for (IngredientStack input : inputs) {
            try {
                int need = ingredientCount(capability, recipe, input, 1, level);
                if (need <= 0) {
                    ready++;
                    continue;
                }
                // 工具不随份数增长（1 把锅铲做几轮都够），只有真正消耗的材料才乘开火次数
                int require = isFixedInput(capability, recipe, input, resultCount, level) ? need : need * crafts;
                if (stock != null) {
                    java.util.Set<net.minecraft.world.item.Item> path =
                            new java.util.HashSet<net.minecraft.world.item.Item>();
                    int avail = capacityOf(level, input.getIngredient(), require, 1,
                            new int[]{NODE_BUDGET}, stock, cook, query, path, null);
                    if (avail >= require) {
                        ready++;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return ready;
    }

    /**
     * 「这位厨师还能拿到多少」的唯一出口：有 {@link StockQuery} 就交给它按容器扣占用，
     * 没有就退回{@link KitchenStock.CookStock#count}（不扣任何占用，与 0.3.0 行为一致）。
     */
    private static int availOf(ServerLevel level, EntityMaid cook, KitchenStock.CookStock stock,
                               Ingredient ingredient, int cap, StockQuery query) {
        if (stock == null) {
            return 0;
        }
        if (query != null) {
            return query.available(level, cook, stock, ingredient, cap);
        }
        return stock.count(level, cook, ingredient);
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
        /** 有几样输入会按书展开成子树（同分时优先少的，少切厨具）。 */
        final int expanded;

        Choice(ICookCapability capability, Recipe<?> recipe, ResourceLocation recipeId,
               List<IngredientStack> inputs, boolean hasTool, int readyInputs,
               int resultCount, int craftTimes, boolean overproduce, int totalOutput, int waste,
               int maxCraft, boolean canCraft, List<Missing> missing, int expanded) {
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
            this.expanded = expanded;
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
