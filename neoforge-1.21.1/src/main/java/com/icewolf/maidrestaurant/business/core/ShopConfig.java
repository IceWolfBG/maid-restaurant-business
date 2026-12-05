package com.icewolf.maidrestaurant.business.core;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;

/**
 * 菜单级配置：定价倍率、点单名称、背景图名。
 *
 * <p>为什么按「维度#打单机#菜单ID」存而不写菜单物品 NBT：菜单物品是买家自己持的那一份，
 * 客户端可伪造。定价必须服务端权威，否则玩家改一份 0.1 倍菜单就能白嫁。
 * 为什么按菜单而不是按打单机：一家店可以挂多份菜单（例如堂食一份、外卖一份），
 * 每份菜单就是一张独立的价目表。</p>
 *
 * <p>倍率用整数百分比表示：{@code 100 = ×1.0}、{@code 10 = ×0.1}、{@code 10000 = ×100}。
 * 无记录时按 {@link #MULT_DEFAULT}，旧存档行为不变。</p>
 */
public class ShopConfig extends SavedData {
    private static final String NAME = "maid_restaurant_business_shop_config";

    /** ×1.0 */
    public static final int MULT_DEFAULT = 100;
    /** ×0.1 */
    public static final int MULT_MIN = 10;
    /** ×100 */
    public static final int MULT_MAX = 10000;

    private final Map<String, Entry> shops = new HashMap<>();

    /** 一份菜单的配置。缺省值即「未配置」：1 倍、无自定义名、无自定义背景。 */
    public static final class Entry {
        public int mult = MULT_DEFAULT;
        public String title = "";
        public String bg = "";
    }

    public static ShopConfig get(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(
                new SavedData.Factory<>(ShopConfig::new, ShopConfig::load, null), NAME);
    }

    /** 单份菜单的索引键：维度#打单机坐标#菜单ID。 */
    public static String key(String dim, long machinePos, String menuId) {
        return dim + "#" + machinePos + "#" + (menuId == null ? "" : menuId);
    }

    /** 旧版（按打单机）的索引键，仅用于一次性迁移。 */
    public static String legacyKey(String dim, long machinePos) {
        return dim + "#" + machinePos;
    }

    public static int clampMult(int mult) {
        if (mult < MULT_MIN) return MULT_MIN;
        if (mult > MULT_MAX) return MULT_MAX;
        return mult;
    }

    /** 按完整键读配置；未配置返回 {@code null}（与“已配置但全默认”区分）。 */
    public Entry entry(String key) {
        return shops.get(key);
    }

    /**
     * 取某份菜单的配置；不存在时先尝试从旧版「按打单机」记录迁移一份副本。
     *
     * <p>迁移写的是副本，所以同一台打单机下的多份菜单不会共用同一个 Entry 对象。</p>
     */
    public Entry entryFor(String dim, long machinePos, String menuId) {
        String k = key(dim, machinePos, menuId);
        Entry e = shops.get(k);
        if (e != null) return e;
        Entry legacy = shops.get(legacyKey(dim, machinePos));
        if (legacy != null) {
            Entry copy = new Entry();
            copy.mult = legacy.mult;
            copy.title = legacy.title;
            copy.bg = legacy.bg;
            shops.put(k, copy);
            setDirty();
            return copy;
        }
        return null;
    }

    /** 取或建一条配置记录。 */
    public Entry ensure(String key) {
        Entry e = shops.get(key);
        if (e == null) {
            e = new Entry();
            shops.put(key, e);
            setDirty();
        }
        return e;
    }

    /** 某份菜单的倍率（未配置按 1 倍）。 */
    public int multOfMenu(String dim, long machinePos, String menuId) {
        Entry e = entryFor(dim, machinePos, menuId);
        return e == null ? MULT_DEFAULT : clampMult(e.mult);
    }

    public void setMult(String key, int mult) {
        ensure(key).mult = clampMult(mult);
        setDirty();
    }

    public void setTitle(String key, String title) {
        ensure(key).title = title == null ? "" : title;
        setDirty();
    }

    public void setBg(String key, String bg) {
        ensure(key).bg = bg == null ? "" : bg;
        setDirty();
    }

    private static ShopConfig load(CompoundTag tag, net.minecraft.core.HolderLookup.Provider provider) {
        ShopConfig data = new ShopConfig();
        CompoundTag shopsTag = tag.getCompound("shops");
        for (String k : shopsTag.getAllKeys()) {
            CompoundTag one = shopsTag.getCompound(k);
            Entry e = new Entry();
            e.mult = one.contains("mult") ? clampMult(one.getInt("mult")) : MULT_DEFAULT;
            e.title = one.getString("title");
            e.bg = one.getString("bg");
            data.shops.put(k, e);
        }
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag tag, net.minecraft.core.HolderLookup.Provider provider) {
        CompoundTag shopsTag = new CompoundTag();
        for (Map.Entry<String, Entry> e : shops.entrySet()) {
            CompoundTag one = new CompoundTag();
            one.putInt("mult", e.getValue().mult);
            one.putString("title", e.getValue().title);
            one.putString("bg", e.getValue().bg);
            shopsTag.put(e.getKey(), one);
        }
        tag.put("shops", shopsTag);
        return tag;
    }
}
