package com.icewolf.maidrestaurant.business.core;

import com.icewolf.maidrestaurant.business.util.ItemStackUtils;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * 玩家订单的交付快照：把 OTC 打包/装盘时「即将被消耗」的真实物品栈记下来，随包裹/餐盘一起走。
 *
 * <p>为什么需要它：OTC 的订单只记 {@code FoodList}（物品注册名 -&gt; 份数）。打包时
 * {@code TakeoutBoxBlockEntity.consumeFoodList} 按物品 id 从冰箱扣料，扣完就只剩数量；
 * 我们的拆包逻辑若按 id 重建 {@code new ItemStack}，物品上的 NBT 全部丢失——森罗厨房的
 * 品质（{@code kaleidoscope_cookery:quality}）、酒馆的酿造等级（{@code BrewLevel}）、
 * 烟火的烟火气（{@code HotUntil}）、调味、自定义名、附魔都会没。
 *
 * <p>快照只读、不改冰箱。顺序严格复刻 OTC：半径 24 内的 OTC 冰箱按 {@code dy -> dx -> dz} 排序，
 * 每台先 upper 槽 0..n、再 lower 槽 0..n。这样记下来的就是真正会被扣掉的那几个栈。
 * 扫描按已加载区块的方块实体表进行，避免逐格 5.8 万次查找。
 *
 * <p>烟火气是绝对时间戳（{@code HotUntil}），装进包裹后到玩家拆包之间会自然过期，
 * 所以快照时把它冻结成剩余 tick（{@link #MRB_HEAT_LEFT}），拆包时按「当前时间 + 剩余」还原，
 * 相当于给外卖保温。
 */
public final class DeliverySnapshot {

    /** 包裹/餐盘 NBT 里的快照字段：ListTag，每条是一个完整的 ItemStack。 */
    public static final String MRB_STACKS = "MRB_Stacks";
    /** 快照栈内的自定义字段：烟火气剩余 tick（拆包时还原成 HotUntil）。 */
    public static final String MRB_HEAT_LEFT = "MRB_HeatLeft";
    /** 森罗烟火的热食时间戳键（与 grilling 的 FoodState 一致）。 */
    private static final String HOT_UNTIL = "HotUntil";

    /** 与 OTC 的 IngredientSourceCompatApi 扫描半径一致。 */
    private static final int RADIUS = 24;
    /** 快照条数上限：超过就放弃快照走旧逻辑，避免异常订单把包裹 NBT 撑爆。 */
    private static final int MAX_STACKS = 256;

    private static final String FRIDGE_CLASS_NAME = "RefrigeratorBlockEntity";
    private static final String COUNTER_CLASS_NAME = "TakeoutBoxBlockEntity";

    private static volatile Field upperField;
    private static volatile Field lowerField;
    private static volatile boolean fridgeResolved;

    private DeliverySnapshot() {
    }

    /**
     * 按 OTC 的扣料顺序模拟一遍，返回即将被消耗的物品栈。
     *
     * @param level    服务端世界（拿 gameTime 与方块实体）
     * @param origin   操作台坐标（OTC 的扫描原点）
     * @param foodList 订单上的 FoodList（id -&gt; 份数）
     * @return ListTag；找不到任何 OTC 冰箱时返回空表（调用方回退旧逻辑）
     */
    public static ListTag capture(ServerLevel level, BlockPos origin, CompoundTag foodList) {
        ListTag out = new ListTag();
        if (level == null || origin == null || foodList == null || foodList.isEmpty()) {
            return out;
        }
        Map<String, Integer> remaining = new HashMap<>();
        for (String id : foodList.getAllKeys()) {
            int need = foodList.getInt(id);
            if (need > 0) {
                remaining.put(id, need);
            }
        }
        if (remaining.isEmpty()) {
            return out;
        }

        // 先按 OTC 的坐标顺序把半径内所有冰箱的槽位串起来（只扫一遍坐标）。
        List<List<ItemStack>> slots = collectFridgeSlots(level, origin);
        // OTC 在半径扫描之后还会从操作台自身的槽 1..12 扣，顺序也要接在后面。
        appendCounterSlots(slots, level, origin);
        if (slots.isEmpty()) {
            return out;
        }

        long now = level.getGameTime();
        for (List<ItemStack> list : slots) {
            if (remaining.isEmpty()) {
                break;
            }
            for (int i = 0; i < list.size() && !remaining.isEmpty(); i++) {
                ItemStack stack = list.get(i);
                if (stack.isEmpty()) {
                    continue;
                }
                String id = itemId(stack);
                Integer left = remaining.get(id);
                if (left == null || left <= 0) {
                    continue;
                }
                int take = Math.min(stack.getCount(), left);
                ItemStack proto = stack.copy();
                proto.setCount(take);
                freezeHeat(proto, now);
                out.add(write(proto, level));
                remaining.put(id, left - take);
            }
        }
        return out.size() > MAX_STACKS ? new ListTag() : out;
    }

    /**
     * 半径 24 内所有 OTC 冰箱的槽位，顺序与 OTC 的扣料顺序一致。
     *
     * <p>不再逐格 {@code getBlockEntity}（约 5.8 万次），改为只遍历与半径相交的已加载区块，
     * 直接读区块的方块实体表筛出冰箱，再按 OTC 的 {@code dy -> dx -> dz} 升序排序；
     * 坐标平移不改变排序，因此等价于按 y -> x -> z 升序。未加载区块用 {@code getChunkNow}
     * 跳过，绝不因快照扫描触发区块加载；少数落在未加载区块的库存会在拆包时按物品 id 补齐。</p>
     */
    private static List<List<ItemStack>> collectFridgeSlots(ServerLevel level, BlockPos origin) {
        List<List<ItemStack>> slots = new ArrayList<>();
        int r2 = RADIUS * RADIUS;
        int minCX = (origin.getX() - RADIUS) >> 4;
        int maxCX = (origin.getX() + RADIUS) >> 4;
        int minCZ = (origin.getZ() - RADIUS) >> 4;
        int maxCZ = (origin.getZ() + RADIUS) >> 4;
        List<BlockPos> fridges = new ArrayList<>();
        for (int cx = minCX; cx <= maxCX; cx++) {
            for (int cz = minCZ; cz <= maxCZ; cz++) {
                net.minecraft.world.level.chunk.LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) {
                    continue;
                }
                for (BlockEntity be : chunk.getBlockEntities().values()) {
                    if (be == null || be.isRemoved()) {
                        continue;
                    }
                    if (be.getClass().getName().indexOf(FRIDGE_CLASS_NAME) < 0) {
                        continue;
                    }
                    BlockPos pos = be.getBlockPos();
                    int dx = pos.getX() - origin.getX();
                    int dy = pos.getY() - origin.getY();
                    int dz = pos.getZ() - origin.getZ();
                    if (dx * dx + dy * dy + dz * dz > r2) {
                        continue;
                    }
                    fridges.add(pos.immutable());
                }
            }
        }
        // 与 OTC IngredientSourceCompatApi 的 dy -> dx -> dz 三重循环顺序一致
        fridges.sort((a, b) -> {
            int c = Integer.compare(a.getY(), b.getY());
            if (c != 0) return c;
            c = Integer.compare(a.getX(), b.getX());
            if (c != 0) return c;
            return Integer.compare(a.getZ(), b.getZ());
        });
        for (BlockPos pos : fridges) {
            BlockEntity be = level.getBlockEntity(pos);
            if (be != null) {
                appendFridgeSlots(slots, be);
            }
        }
        return slots;
    }

    /** 如果是 OTC 冰箱，把 upper、lower 两个库存依次追加进去（upper 先，与 consumeItem 一致）。 */
    private static void appendFridgeSlots(List<List<ItemStack>> out, BlockEntity be) {
        if (be.getClass().getName().indexOf(FRIDGE_CLASS_NAME) < 0) {
            return;
        }
        resolveFridgeFields(be.getClass());
        appendList(out, upperField, be);
        appendList(out, lowerField, be);
    }

    @SuppressWarnings("unchecked")
    private static void appendList(List<List<ItemStack>> out, Field field, BlockEntity be) {
        if (field == null) {
            return;
        }
        try {
            Object value = field.get(be);
            if (value instanceof List) {
                out.add((List<ItemStack>) value);
            }
        } catch (Throwable ignored) {
            // 反射读不到就当这台冰箱不存在，走旧逻辑
        }
    }

    /** 操作台自身的槽 1..12（OTC 在半径扫描之后从这里扣，槽 0 是订单）。 */
    private static void appendCounterSlots(List<List<ItemStack>> out, ServerLevel level, BlockPos origin) {
        BlockEntity be = level.getBlockEntity(origin);
        if (be == null || be.getClass().getName().indexOf(COUNTER_CLASS_NAME) < 0) {
            return;
        }
        List<ItemStack> items = counterItems(be);
        if (items == null || items.size() <= 1) {
            return;
        }
        out.add(items.subList(1, items.size()));
    }

    @SuppressWarnings("unchecked")
    private static List<ItemStack> counterItems(BlockEntity be) {
        try {
            java.lang.reflect.Method m = be.getClass().getMethod("getItems");
            Object value = m.invoke(be);
            if (value instanceof List) {
                return (List<ItemStack>) value;
            }
        } catch (Throwable ignored) {
            // 退回读字段
        }
        try {
            Field f = be.getClass().getDeclaredField("inventory");
            f.setAccessible(true);
            Object value = f.get(be);
            if (value instanceof List) {
                return (List<ItemStack>) value;
            }
        } catch (Throwable ignored) {
            // 读不到就当操作台没有存货
        }
        return null;
    }

    private static void resolveFridgeFields(Class<?> type) {
        if (fridgeResolved) {
            return;
        }
        synchronized (DeliverySnapshot.class) {
            if (fridgeResolved) {
                return;
            }
            upperField = findField(type, "upperInventory");
            lowerField = findField(type, "lowerInventory");
            fridgeResolved = true;
        }
    }

    private static Field findField(Class<?> type, String name) {
        try {
            Field f = type.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 把烟火气的绝对时间戳冻结成剩余 tick，避免包裹在途过期。 */
    public static void freezeHeat(ItemStack stack, long now) {
        CompoundTag tag = ItemStackUtils.getTag(stack);
        if (tag == null || !tag.contains(HOT_UNTIL)) {
            return;
        }
        long left = tag.getLong(HOT_UNTIL) - now;
        tag.remove(HOT_UNTIL);
        if (left > 0) {
            tag.putLong(MRB_HEAT_LEFT, left);
        }
        ItemStackUtils.setTag(stack, tag.isEmpty() ? null : tag);
    }

    /** 拆包时把剩余 tick 还原成「当前时间 + 剩余」，相当于保温。 */
    public static void restoreHeat(ItemStack stack, Level level) {
        CompoundTag tag = ItemStackUtils.getTag(stack);
        if (tag == null || !tag.contains(MRB_HEAT_LEFT)) {
            return;
        }
        long left = tag.getLong(MRB_HEAT_LEFT);
        tag.remove(MRB_HEAT_LEFT);
        if (left > 0) {
            tag.putLong(HOT_UNTIL, level.getGameTime() + left);
        }
        ItemStackUtils.setTag(stack, tag.isEmpty() ? null : tag);
    }

    /** 整栈序列化：1.21.1 用组件化存档，连同 id、数量、custom_data 一起保存。 */
    public static CompoundTag write(ItemStack stack, Level level) {
        Tag saved = stack.save(level.registryAccess());
        return saved instanceof CompoundTag compound ? compound : new CompoundTag();
    }

    public static ItemStack read(CompoundTag tag, Level level) {
        if (tag == null || tag.isEmpty()) {
            return ItemStack.EMPTY;
        }
        return ItemStack.parse(level.registryAccess(), tag).orElse(ItemStack.EMPTY);
    }

    public static String itemId(ItemStack stack) {
        if (stack.isEmpty()) {
            return "";
        }
        var rl = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return rl == null ? "" : rl.toString();
    }

    /** 兼容别名：调用方按需判断快照字段是否存在。 */
    public static boolean hasSnapshot(CompoundTag nbt) {
        return nbt != null && nbt.contains(MRB_STACKS) && nbt.getTagType(MRB_STACKS) == Tag.TAG_LIST;
    }
}
