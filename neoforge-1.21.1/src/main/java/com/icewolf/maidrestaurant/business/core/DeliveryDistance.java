package com.icewolf.maidrestaurant.business.core;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

/** OTC delivery_pos is already in world coordinates. Only project the origin, once at dispatch. */
public final class DeliveryDistance {
    private DeliveryDistance() {}

    private static BlockPos origin(Level level, BlockPos logical) {
        return cn.breezeth.ordertocook.api.PhysicalRestaurantCompatApi.toWorldPosition(level, logical);
    }

    public static int station(Level level, BlockPos logical, int x, int z) {
        BlockPos start = origin(level, logical);
        long dx = (long) x - start.getX(), dz = (long) z - start.getZ();
        return (int) Math.min(Integer.MAX_VALUE, Math.abs(dx) + Math.abs(dz));
    }

    static int machine(Level level, BlockPos logical, int x, int z) {
        BlockPos start = origin(level, logical);
        return (int) Math.min(Integer.MAX_VALUE,
                Math.round(Math.hypot((double) x - start.getX(), (double) z - start.getZ())));
    }
}
