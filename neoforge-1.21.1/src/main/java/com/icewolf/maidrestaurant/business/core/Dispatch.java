package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.TakeoutBoxBlockEntity;
import java.util.*;
import java.util.function.ToDoubleFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.entity.LivingEntity;

/** Per-board policy. Only orders offered for new work are sorted. */
public final class Dispatch {
    private Dispatch() {}
    public static boolean hasReviews() { return ReviewAccess.available(); }
    public static int effective(int preference) {
        return ServicePriority.effective(preference, hasReviews());
    }
    static int mode(ServerLevel level, BlockPos machine) {
        var board = MaidUtils.getNearbyScheduleBoard(level, machine);
        return board == null ? 0 : board.getDispatchMode();
    }

    static <T> void rank(List<T> work, ToDoubleFunction<T> score) {
        if (work.size() < 2) return;
        // Never read NBT, inventory or optional mod data inside a comparator.
        Map<T, Double> values = new HashMap<>();
        for (T t : work) values.put(t, score.applyAsDouble(t));
        work.sort(Comparator.comparingDouble(values::get));
    }

    static double score(ServerLevel level, int mode, CompoundTag tag, double progress) {
        double mood = Double.NaN;
        if (mode >= ServicePriority.MOOD && tag != null && !tag.getBoolean("Delivery")
                && !tag.getBoolean(PlayerOrderManager.PLAYER_ORDER)) {
            mood = ReviewAccess.mood(level, tag.getString("OrderId"));
        }
        return ServicePriority.score(mode, tag, level.getGameTime(), mood, progress);
    }

    static double guest(ServerLevel level, int mode, LivingEntity npc) {
        if (mode == ServicePriority.FIFO) return -npc.tickCount;
        if (mode < ServicePriority.MOOD) return 0;
        double value = ReviewAccess.mood(level, npc.getUUID());
        return Double.isFinite(value) ? value : 101;
    }

    private static CompoundTag tag(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return null;
        return com.icewolf.maidrestaurant.business.util.ItemStackUtils.getTag(stack);
    }

    private static CompoundTag ticket(ServerLevel level, BlockPos pos) {
        if (!(level.getBlockEntity(pos) instanceof TakeoutBoxBlockEntity box)) return null;
        var items = box.getItems();
        return items == null || items.isEmpty() ? null : tag(items.get(OtcStorages.ORDER_SLOT));
    }

    static void kitchen(ServerLevel level, BlockPos machine, List<BlockPos> counters, Map<String,Integer> fridge) {
        if (counters.size() < 2) return;
        int mode = mode(level, machine);
        if (mode == 0) return;
        rank(counters, pos -> {
            CompoundTag order = ticket(level, pos);
            int needed = 0, ready = 0;
            if (mode == ServicePriority.SMART && order != null) {
                var food = order.getCompound("FoodList");
                var local = OrderBridge.foodInCounter(level, pos);
                for (String key : food.getAllKeys()) {
                    int amount = Math.max(0, food.getInt(key));
                    needed += amount;
                    ready += Math.min(amount, local.getOrDefault(key, 0) + fridge.getOrDefault(key, 0));
                }
            }
            return score(level, mode, order, needed > 0 ? (double)ready / needed : 0);
        });
    }

    // Keep each restaurant's original turns, including when several shops share a dimension.
    static List<BlockPos> ordered(ServerLevel level, Map<BlockPos,BlockPos> owners,
                                  List<BlockPos> work, boolean packed) {
        if (work.size() < 2) return work;
        Map<BlockPos,List<Integer>> positions = new HashMap<>();
        for (int i = 0; i < work.size(); i++) {
            BlockPos machine = owners.get(work.get(i));
            if (machine != null) positions.computeIfAbsent(machine, k -> new ArrayList<>()).add(i);
        }
        for (var group : positions.entrySet()) {
            var indexes = group.getValue();
            if (indexes.size() < 2) continue;
            int mode = mode(level, group.getKey());
            if (mode == 0) continue;
            List<BlockPos> shop = new ArrayList<>();
            for (int index : indexes) shop.add(work.get(index));
            rank(shop, pos -> {
                CompoundTag order = packed
                        ? tag(DeliveryBridge.getTakeoutBagStack(level.getBlockEntity(pos.above())))
                        : ticket(level, pos);
                return score(level, mode, order, 1);
            });
            for (int i = 0; i < indexes.size(); i++) work.set(indexes.get(i), shop.get(i));
        }
        return work;
    }
}
