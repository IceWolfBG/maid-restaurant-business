package com.icewolf.maidrestaurant.business.core;

import net.minecraft.nbt.CompoundTag;

/** A missing identifier never authorizes taking the first item in a maid's inventory. */
final class OrderIdentity {
    private OrderIdentity() {}

    static boolean matches(String expected, CompoundTag tag) {
        return expected != null && !expected.isBlank() && tag != null && expected.equals(tag.getString("OrderId"));
    }

    static boolean cargo(String expected, CompoundTag tag, boolean playerPackage) {
        return matches(expected, tag) && tag.getBoolean(PlayerOrderManager.PLAYER_PACKAGE) == playerPackage;
    }

    // Same precedence and expiry boundary as OTC TakeoutBagItem.isExpired.
    static boolean liveDineIn(CompoundTag tag, long gameTime, long nowMillis) {
        if (tag == null || tag.contains("delivery_pos")) return false;
        if (tag.contains("ExpiryTick")) return gameTime < tag.getLong("ExpiryTick");
        return tag.contains("ExpiryTime") && nowMillis < tag.getLong("ExpiryTime");
    }
}
