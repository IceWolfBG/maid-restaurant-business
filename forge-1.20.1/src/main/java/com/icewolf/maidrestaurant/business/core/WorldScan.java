package com.icewolf.maidrestaurant.business.core;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * 方块扫描共用的小工具：把「每一格都要重复算」的类型判定与属性查表按 {@link Block} 缓存。
 *
 * <p>营业中每 10 tick 要在打单机周围做几万格的立方扫描。历史实现每格都做
 * {@code state.getBlock().getClass().getName().contains(...)}（每次分配一个新 String）
 * 与 {@code state.getProperties().stream().filter(...)}（每次建一个 Stream 对象），
 * 是这些扫描里最贵的两部分。方块实例是单例，同一 Block 的判定结果恒定，因此缓存一次即可。
 *
 * <p>只做「读」的加速，不改变任何判定口径：{@link #kind} 与原 {@code contains} 判据逐条对齐，
 * {@link #intProperty} 与原 {@code stream().filter(getName().equals(...))} 结果一致。
 */
public final class WorldScan {

    /** 与本模组无关的方块。 */
    public static final int KIND_OTHER = 0;
    /** OTC 食物盘（含脏盘）。 */
    public static final int KIND_FOOD_PLATE = 1;
    /** 盘子架。 */
    public static final int KIND_PLATE_SHELF = 2;
    /** OTC 包装货架（补货用，带 {@code papers} 属性；PlateShelfBlock 不算）。 */
    public static final int KIND_SHELF = 3;

    /** Block → 分类。 */
    private static final Map<Block, Integer> KIND = new ConcurrentHashMap<Block, Integer>();
    /** 属性名 → (Block → 属性)，属性不存在时存哨兵。 */
    private static final Map<String, Map<Block, Property<?>>> PROPERTIES =
            new ConcurrentHashMap<String, Map<Block, Property<?>>>();

    /** 属性不存在的哨兵：{@code ConcurrentHashMap} 不收 null，用一个永不匹配的属性占位。 */
    private static final Property<?> ABSENT = BooleanProperty.create("mrb_scan_absent");

    private WorldScan() {
    }

    /**
     * 方块分类（只认类名，不加载类、不反射）。
     *
     * <p>判定顺序与原实现一致：先 FoodPlate，再 PlateShelf；货架按 {@code getSimpleName().equals("ShelfBlock")}
     * 判定（{@code PlateShelfBlock} 的简单名不匹配），与历史实现逐字一致。
     */
    public static int kind(Block block) {
        Integer cached = KIND.get(block);
        if (cached != null) {
            return cached.intValue();
        }
        int value = KIND_OTHER;
        Class<?> clazz = block.getClass();
        String className = clazz.getName();
        if (className.contains("FoodPlateBlock")) {
            value = KIND_FOOD_PLATE;
        } else if (className.contains("PlateShelf")) {
            value = KIND_PLATE_SHELF;
        } else if ("ShelfBlock".equals(clazz.getSimpleName())) {
            // 用 getSimpleName 而不是 endsWith(".ShelfBlock")：内部类的完整名是 Outer$ShelfBlock
            value = KIND_SHELF;
        }
        KIND.put(block, Integer.valueOf(value));
        return value;
    }

    /**
     * 取方块状态的某个整数属性（例如盘子架的 {@code plates}、货架的 {@code papers}）。
     *
     * @return 没有该属性、或该属性不是整数时返回 {@code null}
     */
    public static IntegerProperty intProperty(BlockState state, String name) {
        Map<Block, Property<?>> byBlock = PROPERTIES.get(name);
        if (byBlock == null) {
            Map<Block, Property<?>> fresh = new ConcurrentHashMap<Block, Property<?>>();
            Map<Block, Property<?>> raced = PROPERTIES.putIfAbsent(name, fresh);
            byBlock = raced != null ? raced : fresh;
        }
        Block block = state.getBlock();
        Property<?> cached = byBlock.get(block);
        if (cached == null) {
            cached = ABSENT;
            for (Property<?> property : state.getProperties()) {
                if (property.getName().equals(name)) {
                    cached = property;
                    break;
                }
            }
            byBlock.put(block, cached);
        }
        return cached instanceof IntegerProperty ? (IntegerProperty) cached : null;
    }

    /** 服务端启动时清空缓存（方块注册表在单个 JVM 内稳定，清空只影响下一次扫描回填）。 */
    public static void clearRuntimeState() {
        KIND.clear();
        PROPERTIES.clear();
    }
}
