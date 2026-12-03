package com.icewolf.maidrestaurant.business.core;

import com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity;
import com.mastermarisa.maid_restaurant.api.ICookCapability;
import com.mastermarisa.maid_restaurant.core.recipe.IngredientStack;
import com.mastermarisa.maid_restaurant.core.recipe.RecipeCacheBuilder;
import com.mastermarisa.maid_restaurant.core.tree.RecipeNode;
import com.mastermarisa.maid_restaurant.core.tree.RecipeStep;
import com.mastermarisa.maid_restaurant.item.CookingGuideItem;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.level.Level;

/**
 * 排班表 27 格「烹饪指南」的解析 / 校验 / 缓存 / 查找。
 *
 * <p>一本书就是本体 {@code CookingGuideItem} 的 {@code recipe_root} NBT，即一棵
 * {@link RecipeNode}。我们只接受<b>基础配方</b>：根节点带 {@link RecipeStep}，
 * 直接子节点全部是叶子。玩家在书里展开的更深层在 GUI 入口就被拒绝。
 *
 * <p>展开时只用这本书的「第一层」：根节点的 step + 用配方缓存重建的直接子节点。
 * 更深层由我们自己在 27 格里继续找书，形成多层树。
 */
public final class RecipeBooks {

    /**
     * 展开深度的旧常量，仅为兼容保留；实际判定走
     * {@link com.icewolf.maidrestaurant.business.config.GameplayConfig#getRecipeMaxDepth()}。
     * 从成品的直接子节点算第 1 层，默认最多展开到第 6 层。
     */
    public static final int MAX_DEPTH = 6;

    private static final ResourceLocation GUIDE_ID =
            ResourceLocation.fromNamespaceAndPath("maid_restaurant", "cooking_guide");

    /** boardPos.asLong() → 解析缓存。版本号由 BE 提供，变化即失效。 */
    private static final Map<Long, Cached> CACHE = new HashMap<Long, Cached>();

    /** 一本书解析出来的可用配方（第一层）。 */
    public static final class Expansion {
        public final int slot;
        /** 书根节点的产物 Ingredient（第一个候选物品的显示/索引用）。 */
        public final Ingredient output;
        /** 根节点产物的物品集合，用于叶子 Ingredient 的 test。 */
        public final Set<Item> outputItems;
        public final ResourceLocation capabilityId;
        public final ResourceLocation recipeId;
        public final ICookCapability capability;
        public final Recipe<?> recipe;
        /** 必须来自 {@link RecipeCacheBuilder#getIngredientStacks} 的原始实例。 */
        public final List<IngredientStack> inputs;
        /** 单次产出份数，从配方结果取，不读书自身的 count。 */
        public final int resultCount;

        Expansion(int slot, Ingredient output, Set<Item> outputItems,
                  ResourceLocation capabilityId, ResourceLocation recipeId,
                  ICookCapability capability, Recipe<?> recipe,
                  List<IngredientStack> inputs, int resultCount) {
            this.slot = slot;
            this.output = output;
            this.outputItems = outputItems;
            this.capabilityId = capabilityId;
            this.recipeId = recipeId;
            this.capability = capability;
            this.recipe = recipe;
            this.inputs = inputs;
            this.resultCount = resultCount;
        }
    }

    private static final class Cached {
        final long version;
        /** 这份缓存属于哪个维度：BlockPos#asLong 不含维度，跨维度同坐标会撞同一个键。 */
        final String dim;
        final List<Expansion> all = new ArrayList<Expansion>();
        final long stamp;

        Cached(long version, String dim, long stamp) {
            this.version = version;
            this.dim = dim;
            this.stamp = stamp;
        }
    }

    // ---------------- GUI 入口校验 ----------------

    /**
     * 校验一本书能否放进 27 格。返回 {@code null} 表示合法，否则返回给玩家看的拒绝原因。
     *
     * <p>文案必须自解释：玩家不一定知道「配方制」是什么，看到提示就要明白该怎么做。
     */
    public static String validate(ItemStack stack, ServerLevel level) {
        String quick = quickValidate(stack);
        if (quick != null) {
            return quick;
        }
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        RecipeNode root;
        try {
            root = RecipeNode.fromNBT(CookingGuideItem.getRecipeRoot(stack));
        } catch (Throwable t) {
            return "这本书的配方数据已损坏，请重新制作";
        }
        RecipeStep step = root == null ? null : root.getStep();
        if (step == null || step.capabilityID() == null || step.recipeId() == null) {
            return "这本书没有配方，请先在烹饪指南里选一道菜";
        }
        if (level != null) {
            ICookCapability capability = MaidRestaurantCompat.capability(step.capabilityID());
            if (capability == null) {
                return "这本书用的厨具在当前存档里不存在（可能是缺少对应模组）";
            }
            if (recipeOf(level, step.recipeId()) == null) {
                return "这本书对应的配方在当前存档里找不到，请重新制作";
            }
        }
        return null;
    }

    /**
     * 只看 NBT 的校验，<b>客户端也能用</b>（不需要 ServerLevel）。
     *
     * <p>客户端必须做同一套判断：否则客户端以为放得进去、服务端拒绝，槽位不会自动回正，
     * 玩家会看到一本“进去了但其实没进去”的书。厨具/配方是否存在这类依赖世界的检查留在
     * {@link #validate(ItemStack, ServerLevel)} 里做（只有服务端有权威）。
     */
    public static String quickValidate(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null; // 空格子不算错误
        }
        if (!stack.is(guideItem())) {
            return "这里只能放烹饪指南（女仆餐厅的食谱书）";
        }
        // 用本体自己的读法，避免我们抄一份 NBT 键名（将来他们改了我们也跟着对）
        CompoundTag rootTag = CookingGuideItem.getRecipeRoot(stack);
        if (rootTag.isEmpty() || !rootTag.contains("ingredient") || !rootTag.contains("count")
                || rootTag.getInt("count") <= 0) {
            return "这本书还没有记录配方，请先用烹饪指南选一道菜并保存";
        }
        RecipeNode root;
        try {
            root = RecipeNode.fromNBT(rootTag);
        } catch (Throwable t) {
            return "这本书的配方数据已损坏，请重新制作";
        }
        if (root == null || root.getIngredient() == null || root.getIngredient().isEmpty()) {
            return "这本书没有记载产物，请重新制作";
        }
        RecipeStep step = root.getStep();
        if (step == null || step.capabilityID() == null || step.recipeId() == null) {
            return "这本书没有配方，请先在烹饪指南里选一道菜";
        }
        for (RecipeNode child : root.getChildren()) {
            if (child != null && child.getStep() != null) {
                return "这本书里还有展开的子配方。本系统只认最基础的配方（一道菜 + 它的直接原料），"
                        + "子配方请不要在书里展开——放到排班表后由系统按需展开。请先在烹饪指南里把子配方收掉";
            }
        }
        return null;
    }

    /** 通过物品注册名取指南，避免直接字段引用在跨类加载器场景下的类型漂移。 */
    private static Item guideItem() {
        return net.minecraft.core.registries.BuiltInRegistries.ITEM.get(GUIDE_ID);
    }

    private static Recipe<?> recipeOf(ServerLevel level, ResourceLocation id) {
        if (id == null) {
            return null;
        }
        try {
            return level.getRecipeManager().byKey(id)
                    .map(net.minecraft.world.item.crafting.RecipeHolder::value).orElse(null);
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------- 缓存与查找 ----------------

    public static void invalidate(BlockPos pos) {
        if (pos != null) {
            CACHE.remove(pos.asLong());
        }
    }

    /** 取这块排班表的配方库（按 BE 的 recipeVersion 失效）。 */
    public static RecipeBooks cached(ScheduleBoardBlockEntity board, ServerLevel level) {
        if (board == null) {
            return null;
        }
        return new RecipeBooks(parse(board, level));
    }

    private final Cached data;

    private RecipeBooks(Cached data) {
        this.data = data;
    }

    private static Cached parse(ScheduleBoardBlockEntity board, ServerLevel level) {
        long key = board.getBlockPos().asLong();
        long version = board.getRecipeVersion();
        String dim = level.dimension().location().toString();
        Cached hit = CACHE.get(key);
        if (hit != null && hit.version == version && dim.equals(hit.dim)
                && level.getGameTime() - hit.stamp < 1200L) {
            return hit;
        }
        Cached next = new Cached(version, dim, level.getGameTime());
        for (int i = 0; i < ScheduleBoardBlockEntity.RECIPE_SLOTS; i++) {
            ItemStack stack = board.getRecipeBook(i);
            if (stack.isEmpty() || validate(stack, level) != null) {
                continue;
            }
            Expansion ex = parseBook(i, stack, level);
            if (ex != null) {
                next.all.add(ex);
            }
        }
        CACHE.put(key, next);
        return next;
    }

    private static Expansion parseBook(int slot, ItemStack stack, ServerLevel level) {
        try {
            CompoundTag rootTag = CookingGuideItem.getRecipeRoot(stack);
            RecipeNode root = RecipeNode.fromNBT(rootTag);
            RecipeStep step = root.getStep();
            ICookCapability capability = MaidRestaurantCompat.capability(step.capabilityID());
            Recipe<?> recipe = recipeOf(level, step.recipeId());
            if (capability == null || recipe == null) {
                return null;
            }
            List<IngredientStack> inputs = RecipeCacheBuilder.getIngredientStacks(step.recipeId());
            if (inputs == null || inputs.isEmpty()) {
                // 配方缓存里没有这条配方时<b>不做展开</b>：退回 getRequiredIngredients 会得到
                // 非缓存实例，本体 getCachedIngredient() 的 findStack 匹配不上 → required() 返回 0
                // → 静默少放料。宁可不展开（等同没放这本书），也不要做出一道假菜。
                return null;
            }
            Set<Item> items = new HashSet<Item>();
            for (ItemStack s : root.getIngredient().getItems()) {
                if (!s.isEmpty()) {
                    items.add(s.getItem());
                }
            }
            ItemStack result = recipe.getResultItem(level.registryAccess());
            int resultCount = result == null || result.isEmpty() ? 1 : Math.max(1, result.getCount());
            return new Expansion(slot, root.getIngredient(), Collections.unmodifiableSet(items),
                    step.capabilityID(), step.recipeId(), capability, recipe,
                    Collections.unmodifiableList(new ArrayList<IngredientStack>(inputs)), resultCount);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 当前排班表里有没有可用的食谱。 */
    public boolean isEmpty() {
        return data == null || data.all.isEmpty();
    }

    /**
     * 找一本能把 {@code leaf} 这个原料做出来的书。
     *
     * <p>逐格扫描，跳过「配方失效 / 厨具不满足」的，返回第一个真正可用的 —— 不能首格命中即止，
     * 否则玩家放了两本同产物不同做法的书时会废掉一本。
     */
    public Expansion find(ServerLevel level, Ingredient leaf, KitchenStock.CookStock stock) {
        if (data == null || leaf == null || leaf.isEmpty() || level == null) {
            return null;
        }
        Set<Item> wanted = new HashSet<Item>();
        for (ItemStack s : leaf.getItems()) {
            if (!s.isEmpty()) {
                wanted.add(s.getItem());
            }
        }
        if (wanted.isEmpty()) {
            return null;
        }
        for (Expansion ex : data.all) {
            boolean matches = false;
            for (Item item : ex.outputItems) {
                if (wanted.contains(item)) {
                    matches = true;
                    break;
                }
            }
            if (!matches) {
                continue;
            }
            if (ex.recipe == null || ex.capability == null) {
                continue;
            }
            if (stock != null && !stock.unknown() && !stock.hasCapability(ex.capabilityId)) {
                continue;
            }
            return ex;
        }
        return null;
    }
}
