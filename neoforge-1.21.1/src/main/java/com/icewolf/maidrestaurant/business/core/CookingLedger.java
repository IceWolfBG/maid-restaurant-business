package com.icewolf.maidrestaurant.business.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;

/**
 * 烹饪请求账本（<b>随存档持久化</b>）。
 *
 * <p>为什么必须落盘：本体的 {@code CookingRequestBus} 是 {@link SavedData}，请求会跟着存档一起保存。
 * 而账本此前放在静态 Map 里——退出重进后账本空了、池里的请求还在，于是同一张订单被<b>再派一遍</b>，
 * 场上任务量翻倍。现在账本与请求同步落盘，重进后继续按「已派份数」扣缺口，不会重复派发。
 *
 * <p>每条记录对应一条我们发出去的 {@code CookingRequest}：来源（操作台 / 挂单夹）、落点（操作台自身 /
 * 冰箱）、菜品注册名、份数、创建与过期 tick。请求从池里消失（做完 / 被撤销）后记录随之删除。
 *
 * <p>只做数据容器，不参与任何游戏判定。
 */
public final class CookingLedger extends SavedData {
    private static final String NAME = "maid_restaurant_business_cooking_ledger";

    private final Map<String, Rec> recs = new LinkedHashMap<String, Rec>();

    /** 一条已派发记录。 */
    public static final class Rec {
        public final UUID id;
        /** 维度 id（{@code minecraft:overworld}）。 */
        public final String dim;
        /** 派发它的打单机坐标。 */
        public final long machine;
        /** 订单来源：操作台 / 挂单夹坐标。 */
        public final long source;
        /** 成品落点：操作台自身 / 冰箱坐标。0 表示未指定。 */
        public final long landing;
        /** 菜品注册名（与订单 FoodList 的键一致）。 */
        public final String item;
        /** 本条请求要求做的份数。 */
        public final int count;
        /** 派发时的 gameTime。 */
        public final long created;
        /** 订单过期 tick（0 = 未知）。 */
        public final long expiry;
        /** 这条请求定向派给哪位厨师（UUID，null = 未绑定 / 旧记录）。 */
        public final UUID owner;
        /**
         * 订单 id（订单物品 NBT 里的 {@code NBT_ORDER_ID}）。
         *
         * <p>订单会被玩家/女仆在本机站点之间<b>搬运</b>（挂单夹 → 操作台），{@code source} 跟着变，
         * 但订单本身没变。在途量必须按订单算，否则「搬完位置」就查不到在途、同一道菜再派一遍。
         * 旧记录没有这个字段，为 {@code ""}（回退按 source 汇总）。
         */
        public final String orderId;

        public Rec(UUID id, String dim, long machine, long source, long landing,
                   String item, int count, long created, long expiry) {
            this(id, dim, machine, source, landing, item, count, created, expiry, null, "");
        }

        public Rec(UUID id, String dim, long machine, long source, long landing,
                   String item, int count, long created, long expiry, UUID owner) {
            this(id, dim, machine, source, landing, item, count, created, expiry, owner, "");
        }

        public Rec(UUID id, String dim, long machine, long source, long landing,
                   String item, int count, long created, long expiry, UUID owner, String orderId) {
            this.id = id;
            this.dim = dim;
            this.machine = machine;
            this.source = source;
            this.landing = landing;
            this.item = item;
            this.count = count;
            this.created = created;
            this.expiry = expiry;
            this.owner = owner;
            this.orderId = orderId == null ? "" : orderId;
        }

        /** 同一张订单被搬到本机另一个站点（挂单夹 ↔ 操作台）时换掉来源坐标，其余不变。 */
        public Rec relocated(long newSource) {
            return new Rec(id, dim, machine, newSource, landing, item, count, created, expiry, owner, orderId);
        }
    }

    public static CookingLedger get(ServerLevel level) {
        ServerLevel storage = level;
        if (level.getServer() != null) {
            // 统一放主世界：一个存档只有一份账本，跨维度坐标靠 dim 字段区分
            storage = level.getServer().overworld();
        }
        return storage.getDataStorage().computeIfAbsent(
                new SavedData.Factory<>(CookingLedger::new, CookingLedger::load, null), NAME);
    }

    /** 只读视图（不要在遍历中直接 remove，需要删除时先复制一份）。 */
    public Collection<Rec> view() {
        return Collections.unmodifiableCollection(recs.values());
    }

    public List<Rec> snapshot() {
        return new ArrayList<Rec>(recs.values());
    }

    public boolean isEmpty() {
        return recs.isEmpty();
    }

    public int size() {
        return recs.size();
    }

    public Rec get(UUID id) {
        return recs.get(id.toString());
    }

    public void put(Rec rec) {
        recs.put(rec.id.toString(), rec);
        setDirty();
    }

    public boolean remove(UUID id) {
        if (recs.remove(id.toString()) != null) {
            setDirty();
            return true;
        }
        return false;
    }

    private static CookingLedger load(CompoundTag tag, HolderLookup.Provider provider) {
        CookingLedger data = new CookingLedger();
        ListTag list = tag.getList("recs", 10);
        for (int i = 0; i < list.size(); ++i) {
            CompoundTag c = list.getCompound(i);
            try {
                UUID id = c.getUUID("id");
                UUID owner = c.contains("owner") ? c.getUUID("owner") : null;
                String orderId = c.contains("orderId") ? c.getString("orderId") : "";
                Rec rec = new Rec(id, c.getString("dim"), c.getLong("machine"), c.getLong("source"),
                        c.getLong("landing"), c.getString("item"), c.getInt("count"),
                        c.getLong("created"), c.getLong("expiry"), owner, orderId);
                data.recs.put(id.toString(), rec);
            } catch (Throwable ignored) {
                // 单条坏数据不影响整本账
            }
        }
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider provider) {
        ListTag list = new ListTag();
        for (Rec rec : recs.values()) {
            CompoundTag c = new CompoundTag();
            c.putUUID("id", rec.id);
            c.putString("dim", rec.dim);
            c.putLong("machine", rec.machine);
            c.putLong("source", rec.source);
            c.putLong("landing", rec.landing);
            c.putString("item", rec.item);
            c.putInt("count", rec.count);
            c.putLong("created", rec.created);
            c.putLong("expiry", rec.expiry);
            if (rec.owner != null) {
                c.putUUID("owner", rec.owner);
            }
            if (rec.orderId != null && !rec.orderId.isEmpty()) {
                c.putString("orderId", rec.orderId);
            }
            list.add(c);
        }
        tag.put("recs", list);
        return tag;
    }
}
