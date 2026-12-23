package com.icewolf.maidrestaurant.business.core;

import net.minecraft.nbt.CompoundTag;

/** Smaller scores go first. No writes to the order or to OtcPlus. */
final class ServicePriority {
    static final int CONFIG = 0, FIFO = 1, PROFIT = 2, MOOD = 3, SMART = 4;

    static long sequence(String id) {
        if (!id.startsWith("dd")) return Long.MAX_VALUE;
        try { return Long.parseLong(id, 2, id.length(), 10); }
        catch (NumberFormatException ignored) { return Long.MAX_VALUE; }
    }

    static double score(int mode, CompoundTag tag, long now, double satisfaction, double progress) {
        if (tag == null || tag.getString("OrderId").isBlank()) return Double.POSITIVE_INFINITY;
        if (mode == FIFO) return sequence(tag.getString("OrderId"));
        if (mode == PROFIT) return -(double)tag.getInt("Prestige");
        long left = tag.contains("ExpiryTick") ? tag.getLong("ExpiryTick") - now : Long.MAX_VALUE;
        if (left <= 0) return Double.POSITIVE_INFINITY;
        double deadline = Math.min(100, left / 60.0); // 0..100 over the final five minutes
        boolean rated = Double.isFinite(satisfaction);
        if (mode == MOOD) return rated ? satisfaction : 100 + deadline;
        // Unrated takeout and player parcels have a deadline, not a fictional guest rating.
        double risk = rated ? .65 * satisfaction + .35 * deadline : deadline;
        return risk - Math.min(1, Math.max(0, progress)) * 10 - (left <= 1200 ? 40 : 0);
    }

    static int effective(int requested, boolean compatible) {
        if (requested < CONFIG || requested > SMART || (!compatible && requested >= MOOD)) return CONFIG;
        return requested;
    }

    private ServicePriority() {}
}
