package com.icewolf.maidrestaurant.business.core;

import com.mastermarisa.maid_restaurant.api.ICookCapability;
import com.mastermarisa.maid_restaurant.core.recipe.IngredientStack;
import com.mastermarisa.maid_restaurant.core.recipe.RecipeCacheBuilder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeManager;

/**
 * 「没放书时」的自动配方选择：这道原料，哪条配方能做、且这位厨师真有那台厨具。
 *
 * <p>和 {@link RecipeBooks} 的分工是互斥的：
 * <ul>
 *   <li>成品在 27 格里有书 → 整棵树按书走（{@link RecipeBooks#bookFor}），这里完全不参与；</li>
 *   <li>没有书 → 每一层都问这里要一条配方。</li>
 * </ul>
 *
 * <p><b>为什么不用 {@code RecipeCacheBuilder.MATCHED_RECIPE_MAP} 直接查</b>：它的 key 是
 * {@link Ingredient} 实例，而 {@code Ingredient} 的相等性按「物品列表 + tag 集合」比较，
 * 每次新建一个 {@code Ingredient.of(item)} 去 {@code get} 大概率查不中；遍历整个 map 又是
 * 每次建树 O(原料种类数)（几千条）。所以这里建一张 {@code Item -> 候选} 的索引，一次建好反复用。
 *
 * <p><b>索引必须用 {@link RecipeCacheBuilder#getIngredientStacks}</b>，不能用
 * {@link ICookCapability#getRequiredIngredients}：后者返回的是新建实例，本体
 * {@code RecipeNode.getCachedIngredient()} 走 {@code findStack} 匹配缓存实例，
 * 拿新实例会匹配失败 → {@code required()} 返回 0 → 本体静默少放料。
 */
public final class AutoRecipes {

    private AutoRecipes() {
    }

    /** 一条候选配方。 */
    public static final class Candidate {
        public final ResourceLocation capabilityId;
        public final ResourceLocation recipeId;
        public final ICookCapability capability;
        public final Recipe<?> recipe;
        /** 必须是配方缓存里的原始实例，见类注释。 */
        public final List<IngredientStack> inputs;
        /** 单次产出份数。 */
        public final int resultCount;
        /** 产物物品（正文里用来做环检测）。 */
        public final Item outputItem;
        /** 配方命名空间（建索引时算好，排序时不必反复查注册表）。 */
        public final String namespace;

        Candidate(ResourceLocation capabilityId, ResourceLocation recipeId,
                  ICookCapability capability, Recipe<?> recipe,
                  List<IngredientStack> inputs, int resultCount, Item outputItem) {
            this.capabilityId = capabilityId;
            this.recipeId = recipeId;
            this.capability = capability;
            this.recipe = recipe;
            this.inputs = inputs;
            this.resultCount = resultCount;
            this.outputItem = outputItem;
            this.namespace = recipeId.getNamespace() == null ? "" : recipeId.getNamespace();
        }
    }

    /** 产物物品 → 能产出它的配方。同一物品可能有多条（不同厨具/不同做法）。 */
    private static final Map<Item, List<Candidate>> INDEX = new HashMap<Item, List<Candidate>>();

    /** 索引对应的 RecipeManager 实例。配方 reload 会换实例，借此判定是否要重建。 */
    private static Object indexOwner;
    private static int indexSize = -1;

    /**
     * 按需重建索引。配方 reload 后 {@code RecipeManager} 会换新实例，顺便再看一眼
     * {@code MATCHED_RECIPE_MAP} 的规模，双保险。
     */
    public static void ensureIndex(ServerLevel level) {
        if (level == null) {
            return;
        }
        RecipeManager manager;
        try {
            manager = level.getRecipeManager();
        } catch (Throwable t) {
            return;
        }
        if (manager == null) {
            return;
        }
        int size = -1;
        try {
            size = RecipeCacheBuilder.MATCHED_RECIPE_MAP.size();
        } catch (Throwable ignored) {
        }
        if (manager == indexOwner && size == indexSize && !INDEX.isEmpty()) {
            return;
        }
        // 先在局部表里建好再整体替换：中途抛异常时索引保持为空/旧值，
        // 下一次 pick 还会重试。若先置 indexOwner，一次失败就会让整店永远不展开。
        Map<Item, List<Candidate>> built = new HashMap<Item, List<Candidate>>();
        for (ICookCapability capability : MaidRestaurantCompat.allCapabilities()) {
            List<net.minecraft.world.item.crafting.RecipeHolder<?>> recipes;
            try {
                recipes = RecipeCacheBuilder.getAllRecipesFor(manager, capability.getRecipeType());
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
                Candidate candidate = candidateOf(level, capability, recipe, holder.id());
                if (candidate == null) {
                    continue;
                }
                ItemStack result;
                try {
                    result = recipe.getResultItem(level.registryAccess());
                } catch (Throwable t) {
                    continue;
                }
                if (result == null || result.isEmpty()) {
                    continue;
                }
                List<Candidate> list = built.get(result.getItem());
                if (list == null) {
                    list = new ArrayList<Candidate>();
                    built.put(result.getItem(), list);
                }
                list.add(candidate);
            }
        }
        // 预排序：保证同一产物的候选顺序每次一致（先按 recipeId 字典序）
        for (List<Candidate> list : built.values()) {
            list.sort((a, b) -> a.recipeId.toString().compareTo(b.recipeId.toString()));
        }
        INDEX.clear();
        INDEX.putAll(built);
        indexOwner = manager;
        indexSize = size;
    }

    private static Candidate candidateOf(ServerLevel level, ICookCapability capability, Recipe<?> recipe,
                                         ResourceLocation recipeId) {
        try {
            ResourceLocation capabilityId = capability.getID();
            if (recipeId == null || capabilityId == null) {
                return null;
            }
            List<IngredientStack> inputs = RecipeCacheBuilder.getIngredientStacks(recipeId);
            if (inputs == null || inputs.isEmpty()) {
                // 缓存里没有 → 展开出来本体也匹配不上，宁可当叶子（要现成料）
                return null;
            }
            ItemStack result = recipe.getResultItem(level.registryAccess());
            if (result == null || result.isEmpty()) {
                return null;
            }
            int resultCount = Math.max(1, result.getCount());
            return new Candidate(capabilityId, recipeId, capability, recipe,
                    java.util.Collections.unmodifiableList(new ArrayList<IngredientStack>(inputs)),
                    resultCount, result.getItem());
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 给一个叶子原料挑一条配方。
     *
     * <p>硬条件只有两条：<b>这位厨师的工作区里真有那台设备</b>、<b>不构成环</b>。
     * <b>刻意不查库存</b>——建树阶段查料会让本体的「先 fetch 现成」永远拿不到机会，
     * 玩家囤的半成品就白囤了。
     *
     * <p>排序规则（全部是确定性的，保证同一存档每次结果一致）：
     * <ol>
     *   <li>配方与目标物品<b>同命名空间</b>优先：烘焙坊的面包优先用烘焙坊的烤箱，不会跑到别的模组的锅上；</li>
     *   <li>单次产出份数多的优先（同样的需求，开火次数更少）；</li>
     *   <li>{@code recipeId} 字典序（兜底，避免同分时结果飘）。</li>
     * </ol>
     *
     * @param path 递归路径上已出现过的产物，用于阻断 A→B→A
     */
    public static Candidate pick(ServerLevel level, Ingredient leaf, int need,
                                 KitchenStock.CookStock stock, Set<Item> path) {
        List<Candidate> list = candidates(level, leaf, need, stock, path);
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * 同一原料的<b>全部</b>候选，已按 {@link #better} 的偏好排好序（第一条即 {@link #pick} 的结果）。
     *
     * <p>为什么要暴露整张表：光看「要几份」挑一条会在<b>同一种中间产物有多条做法</b>时自相矛盾——
     * 1.20.1 实测，要 1 个裹馅面食时按「不过量」挑了『一次产 1、用森罗面粉』那条（玩家只有农夫乐事
     * 面团 → 判做不了），要 3 个时却挑了『一次产 3、用农夫乐事面团』那条（能做）。结果同一个馅饼订单，
     * 需求 1 份判「缺料」、需求 3 份判「能做」，最后选了产 3 的锅配方，白多做 2 个成品。
     * 调用方拿整表后可以按「这条现在真的做得出来」再挑一次，估算与建树才会一致。
     */
    public static List<Candidate> candidates(ServerLevel level, Ingredient leaf, int need,
                                             KitchenStock.CookStock stock, Set<Item> path) {
        try {
            return candidatesInternal(level, leaf, need, stock, path);
        } catch (Throwable t) {
            // 选配方失败绝不能打挂派单：退化为「这一层不展开」，交给本体判缺料
            return new ArrayList<Candidate>();
        }
    }

    private static List<Candidate> candidatesInternal(ServerLevel level, Ingredient leaf, int need,
                                                      KitchenStock.CookStock stock, Set<Item> path) {
        List<Candidate> out = new ArrayList<Candidate>();
        if (leaf == null || leaf.isEmpty()) {
            return out;
        }
        ensureIndex(level);
        if (INDEX.isEmpty()) {
            return out;
        }
        ItemStack[] stacks;
        try {
            stacks = leaf.getItems();
        } catch (Throwable t) {
            return out;
        }
        if (stacks == null || stacks.length == 0) {
            return out;
        }
        String sortNamespace = namespaceOf(stacks[0].getItem());
        for (ItemStack stack : stacks) {
            if (stack == null || stack.isEmpty()) {
                continue;
            }
            Item item = stack.getItem();
            if (path != null && path.contains(item)) {
                continue; // 环：这一支已经做过它了
            }
            List<Candidate> list = INDEX.get(item);
            if (list == null) {
                continue;
            }
            for (Candidate candidate : list) {
                if (!hasTool(stock, candidate.capabilityId)) {
                    continue;
                }
                boolean dup = false;
                for (Candidate seen : out) {
                    if (seen.recipeId.equals(candidate.recipeId)) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    out.add(candidate);
                }
            }
        }
        if (out.size() > 1) {
            out.sort((a, b) -> better(a, b, sortNamespace, need) ? -1 : (better(b, a, sortNamespace, need) ? 1 : 0));
        }
        return out;
    }

    /** 这位厨师的工作区里有没有这种厨具。{@code stock} 为 null 或未知时放行（同 {@code CookStock} 的口径）。 */
    private static boolean hasTool(KitchenStock.CookStock stock, ResourceLocation capabilityId) {
        if (stock == null) {
            return true;
        }
        try {
            return stock.hasCapability(capabilityId);
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * 与根节点的 {@code CookingTreeBuilder.better()} 同口径，只是去掉了「查库存」那两档
     * （建树时不能查料，否则本体的逐节点 {@code fetch} 拿不到机会）。
     *
     * <ol>
     *   <li><b>不过量</b>：单次产出超过这一层需要的份数 → 排后。这是最关键的一档：
     *       要 1 份米饭时，产出 9 份的配方必须让位于产出 1 份的，否则白烧 8 份料。</li>
     *   <li><b>开火次数少</b>：{@code ceil(need / resultCount)}；</li>
     *   <li><b>浪费少</b>：{@code craftTimes * resultCount - need}，次数打平时比真正多出来的；</li>
     *   <li><b>同命名空间优先</b>：烘焙坊的面包优先用烘焙坊的烤箱，不会串到别的模组的锅上；</li>
     *   <li>{@code recipeId} 字典序兜底，保证同存档每次结果一致。</li>
     * </ol>
     */
    private static boolean better(Candidate a, Candidate b, String targetNamespace, int need) {
        int want = Math.max(1, need);
        boolean overA = a.resultCount > want;
        boolean overB = b.resultCount > want;
        if (overA != overB) {
            return !overA;
        }
        int craftA = (want + a.resultCount - 1) / a.resultCount;
        int craftB = (want + b.resultCount - 1) / b.resultCount;
        if (craftA != craftB) {
            return craftA < craftB;
        }
        int wasteA = craftA * a.resultCount - want;
        int wasteB = craftB * b.resultCount - want;
        if (wasteA != wasteB) {
            return wasteA < wasteB;
        }
        boolean sameA = a.namespace.equals(targetNamespace);
        boolean sameB = b.namespace.equals(targetNamespace);
        if (sameA != sameB) {
            return sameA;
        }
        return a.recipeId.toString().compareTo(b.recipeId.toString()) < 0;
    }

    /** 物品的命名空间；取不到返回空串（与任何配方都不相等）。 */
    private static String namespaceOf(Item item) {
        try {
            ResourceLocation itemId = BuiltInRegistries.ITEM.getKey(item);
            return itemId == null ? "" : itemId.getNamespace();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 配方 reload 后强制重建（正常流程靠 {@link #ensureIndex} 自动发现，这里留给诊断命令）。 */
    public static void invalidate() {
        INDEX.clear();
        indexOwner = null;
        indexSize = -1;
    }
}
