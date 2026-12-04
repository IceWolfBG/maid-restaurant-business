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
 * <p>一本书就是本体 {@code CookingGuideItem} 的 {@code recipe_root} NBT，也就是一棵完整的
 * {@link RecipeNode}（{@code deserializeNBT} 会读 {@code children}，所以书里玩家展开的子配方
 * 是真实存在的）。
 *
 * <p><b>书管整条路线，和自动展开互斥</b>：
 * <ul>
 *   <li>成品在 27 格里有书 → <b>整棵树按书走</b>，玩家展开几层就是几层，不受
 *       {@code recipeMaxDepth}（那是自动展开的上限）约束；</li>
 *   <li>没有书 → 每一层都由 {@link AutoRecipes} 自动挑，受 {@code recipeMaxDepth} 约束。</li>
 * </ul>
 * 两者不混用：书里的某一层如果玩家没展开（节点 {@code step == null}），那它就是叶子，
 * 要现成料，系统不会替它自动补。
 */
public final class RecipeBooks {

    private static final ResourceLocation GUIDE_ID =
            ResourceLocation.fromNamespaceAndPath("maid_restaurant", "cooking_guide");

    /** boardPos.asLong() → 解析缓存。版本号由 BE 提供，变化即失效。 */
    private static final Map<Long, Cached> CACHE = new HashMap<Long, Cached>();

    /**
     * 一本书：玩家指定的那条完整路线。
     *
     * <p>{@link #root} 是缓存里共享的实例，本体执行时会往节点写 {@code progress}/{@code count},
     * 所以每次使用前必须 {@link #copyOf} 一份。
     */
    public static final class Book {
        public final int slot;
        /** 整棵树（含玩家在指南里展开的子配方）。只读，使用前请 copy。 */
        public final RecipeNode root;
        /** 根节点产物的物品集合，用于按成品匹配。 */
        public final Set<Item> outputItems;
        public final ResourceLocation capabilityId;
        public final ResourceLocation recipeId;
        /** 单次产出份数，从配方结果取，不读书自身的 count。 */
        public final int resultCount;

        Book(int slot, RecipeNode root, Set<Item> outputItems,
             ResourceLocation capabilityId, ResourceLocation recipeId, int resultCount) {
            this.slot = slot;
            this.root = root;
            this.outputItems = outputItems;
            this.capabilityId = capabilityId;
            this.recipeId = recipeId;
            this.resultCount = resultCount;
        }
    }

    /**
     * 书树的最大层数。
     *
     * <p>书是玩家在指南 GUI 里手动画的，正常深度远小于此；但 NBT 可以被外部工具伪造，
     * 递归拷贝与逐层设备校验都需要一个硬上限，否则一棵畸形树能直接打爆调用栈。
     */
    public static final int MAX_BOOK_DEPTH = 64;

    /** 深拷贝一棵书树：缓存实例会被本体写状态，多单共用会串味。超过 {@link #MAX_BOOK_DEPTH} 的层被截断。 */
    public static RecipeNode copyOf(RecipeNode source) {
        return copyOf(source, 0);
    }

    private static RecipeNode copyOf(RecipeNode source, int depth) {
        if (source == null || depth > MAX_BOOK_DEPTH) {
            return null;
        }
        RecipeNode copy = new RecipeNode(source.getIngredient(), source.getCount(), source.getStep());
        copy.setCount(source.getCount());
        for (RecipeNode child : source.getChildren()) {
            RecipeNode childCopy = copyOf(child, depth + 1);
            if (childCopy != null) {
                copy.addChild(childCopy);
            }
        }
        return copy;
    }

    private static final class Cached {
        final long version;
        /** 这份缓存属于哪个维度：BlockPos#asLong 不含维度，跨维度同坐标会撞同一个键。 */
        final String dim;
        final List<Book> books = new ArrayList<Book>();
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
            // 整棵树逐层校验：书里的每一层都会被执行，任何一层失效都会让女仆卡在半路
            return validateTree(root, level);
        }
        return null;
    }

    /** 递归校验书树的每一层（厨具存在、配方能解析）。返回 {@code null} 表示整棵树都可用。 */
    private static String validateTree(RecipeNode node, ServerLevel level) {
        if (node == null) {
            return null;
        }
        RecipeStep step = node.getStep();
        if (step != null) {
            if (step.capabilityID() == null || step.recipeId() == null) {
                return "这本书有一层的配方数据不完整，请重新制作";
            }
            if (MaidRestaurantCompat.capability(step.capabilityID()) == null) {
                return "这本书用到的厨具在当前存档里不存在（可能是缺少对应模组）";
            }
            if (recipeOf(level, step.recipeId()) == null) {
                return "这本书有一层对应的配方在当前存档里找不到，请重新制作";
            }
        }
        for (RecipeNode child : node.getChildren()) {
            String bad = validateTree(child, level);
            if (bad != null) {
                return bad;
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
        // 书里展开的子配方现在是<b>合法且生效</b>的：整棵树就是这条菜的最终路线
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
            Book book = parseBook(i, stack, level);
            if (book != null) {
                next.books.add(book);
            }
        }
        CACHE.put(key, next);
        return next;
    }

    private static Book parseBook(int slot, ItemStack stack, ServerLevel level) {
        try {
            CompoundTag rootTag = CookingGuideItem.getRecipeRoot(stack);
            RecipeNode root = RecipeNode.fromNBT(rootTag);
            RecipeStep step = root.getStep();
            if (step == null || step.capabilityID() == null || step.recipeId() == null) {
                return null;
            }
            ICookCapability capability = MaidRestaurantCompat.capability(step.capabilityID());
            Recipe<?> recipe = recipeOf(level, step.recipeId());
            if (capability == null || recipe == null) {
                return null;
            }
            // 老书只有根节点（玩家只选了一道菜、没在指南里往下展开）。本体 NodePlanner 要求
            // 「带 step 且 children 非空」才开火，所以这里按配方缓存补一层直接原料——
            // 这一层不是「自动展开」，而是配方自身的输入，补上才等价于「指定做法、原料要现成」。
            // 玩家真展开过（children 非空）就原样用他的树。
            if (root.getChildren().isEmpty()) {
                List<IngredientStack> direct = RecipeCacheBuilder.getIngredientStacks(step.recipeId());
                if (direct == null || direct.isEmpty()) {
                    return null;
                }
                for (IngredientStack ingredientStack : direct) {
                    RecipeNode child = new RecipeNode(ingredientStack.getIngredient(),
                            Math.max(1, ingredientStack.getCount()), null);
                    child.setCount(Math.max(1, ingredientStack.getCount()));
                    root.addChild(child);
                }
            }
            Set<Item> items = new HashSet<Item>();
            for (ItemStack s : root.getIngredient().getItems()) {
                if (!s.isEmpty()) {
                    items.add(s.getItem());
                }
            }
            if (items.isEmpty()) {
                return null;
            }
            ItemStack result = recipe.getResultItem(level.registryAccess());
            int resultCount = result == null || result.isEmpty() ? 1 : Math.max(1, result.getCount());
            // 整棵树原样保留：玩家在指南里展开的子配方就是最终路线，不再按「基础配方」截断
            return new Book(slot, root, Collections.unmodifiableSet(items),
                    step.capabilityID(), step.recipeId(), resultCount);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 当前排班表里有没有可用的食谱。 */
    public boolean isEmpty() {
        return data == null || data.books.isEmpty();
    }

    /**
     * 找一本指定了这道<b>成品</b>的书。
     *
     * <p>只按根产物匹配——书管的是整条路线，不再参与中间产物的选择。
     * 同一道菜放了多本时取第一本（玩家想换做法就把旧书拿走）。
     */
    public Book bookFor(Item item) {
        if (data == null || item == null) {
            return null;
        }
        for (Book book : data.books) {
            if (book.outputItems.contains(item)) {
                return book;
            }
        }
        return null;
    }
}
