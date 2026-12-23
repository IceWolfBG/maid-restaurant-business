package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.OrderMachineBlockEntity;
import cn.breezeth.ordertocook.core.ModConstants;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.util.Diag;
import java.lang.reflect.Method;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;

/** Optional OtcPlus training. Never infer a restaurant by proximity. */
public final class MaidTraining {
    private static final Method LEVEL = resolve();
    private static final ThreadLocal<Object> TARGET = new ThreadLocal<>();

    private static Method resolve() {
        try {
            return Class.forName("com.icewolf.otcplus.review.MaidUpgrades", false, MaidTraining.class.getClassLoader())
                    .getMethod("level", ServerLevel.class, int.class, String.class);
        } catch (ReflectiveOperationException | LinkageError ignored) {
            return null; // Earlier versions still support payments and dispatch.
        }
    }

    private static int level(ServerLevel world, int shop, String key) {
        if (LEVEL == null || shop <= 0) return 0;
        try {
            return Math.max(0, Math.min(5, (int) LEVEL.invoke(null, world, shop, key)));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Diag.warnEvery("training.read", 1200L, "OtcPlus 女仆经营读取失败 {}", e.toString());
            return 0;
        }
    }

    private static int machine(ServerLevel world, BlockPos pos) {
        return pos != null && world.hasChunkAt(pos) && world.getBlockEntity(pos) instanceof OrderMachineBlockEntity m
                ? m.getMachineId() : 0;
    }

    private static int shop(ServerLevel world, CompoundTag order, BlockPos fallback) {
        String dim = order.getString(ModConstants.NBT_MACHINE_DIM);
        if (!dim.isEmpty() && !dim.equals(world.dimension().location().toString())) return 0;
        int id = order.getInt(ModConstants.NBT_MACHINE_ID);
        if (id > 0) return id;
        return machine(world, order.contains(ModConstants.NBT_MACHINE_POS)
                ? BlockPos.of(order.getLong(ModConstants.NBT_MACHINE_POS)) : fallback);
    }

    // Synchronous calls only. A nested action must not inherit the outer customer's or counter's benefit.
    public static boolean active(Object target) { return target != null && TARGET.get() == target; }

    static boolean during(Object target, java.util.function.BooleanSupplier action) {
        if (LEVEL == null) return action.getAsBoolean();
        Object previous = TARGET.get();
        TARGET.set(target);
        try {
            return action.getAsBoolean();
        } finally {
            if (previous == null) TARGET.remove();
            else TARGET.set(previous);
        }
    }

    static float speed(EntityMaid maid, float base) {
        if (LEVEL == null || !(maid.level() instanceof ServerLevel world)) return base;
        TaskManager.TaskInfo task = TaskManager.getInstance().currentTask(maid.getUUID());
        if (task == null) return base;
        if (task.steps < 0) task.steps = level(world, machine(world, task.machinePos), "maidSteps");
        return workSpeed(base, task.steps);
    }

    static float workSpeed(float base, int rank) {
        return base * (1 + rank * 0.05f);
    }

    static double tip(ServerLevel world, EntityMaid maid, CompoundTag order, double chance) {
        if (LEVEL == null || order == null) return chance;
        TaskManager.TaskInfo task = TaskManager.getInstance().currentTask(maid.getUUID());
        int id = shop(world, order, task == null ? null : task.machinePos);
        return tipChance(chance, level(world, id, "maidGratuity"));
    }

    static double tipChance(double base, int rank) {
        return Math.min(1.0, base + rank * 0.03);
    }

    static boolean saveLeather(ServerLevel world, CompoundTag order) {
        if (LEVEL == null) return false;
        int rank = level(world, shop(world, order, null), "maidSaving");
        return rank > 0 && saves(rank, world.getRandom().nextInt(100));
    }

    static boolean saves(int rank, int roll) {
        return roll < rank * 5;
    }

    private MaidTraining() {}
}
