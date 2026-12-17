package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.mastermarisa.maid_restaurant.api.ICookCapability;
import com.mastermarisa.maid_restaurant.api.IMaidStorage;
import com.mastermarisa.maid_restaurant.core.request.CookingRequestBus;
import com.mastermarisa.maid_restaurant.core.cook.CookCapabilityRegistry;
import com.mastermarisa.maid_restaurant.core.storage.MaidStorageRegistry;
import com.mastermarisa.maid_restaurant.data.zone.ZoneSlot;
import com.mastermarisa.maid_restaurant.data.zone.ZoneStorage;
import com.mastermarisa.maid_restaurant.maid.ChefScheduler;
import com.mastermarisa.maid_restaurant.core.request.RequestBus;
import com.mastermarisa.maid_restaurant.core.request.RequestPool;
import com.mastermarisa.maid_restaurant.core.request.ServingRequestBus;
import com.mastermarisa.maid_restaurant.data.restaurant.RestaurantKey;
import com.mastermarisa.maid_restaurant.data.task_data.ChefInformation;
import com.mastermarisa.maid_restaurant.data.zone.AbstractZone;
import com.mastermarisa.maid_restaurant.init.ModTaskDataKeys;
import com.mastermarisa.maid_restaurant.utils.BlockUsageUtil;
import com.mastermarisa.maid_restaurant.utils.MemoryUtil;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

/**
 * 女仆餐厅 0.5.x 兼容层。
 *
 * <p>0.5.x 把旧的 {@code RequestManager / ServeRequest / CookRequest / BehaviorUtils /
 * BlockUsageManager / MaidStateManager / CheckRateManager} 整体删除，替换为：
 * <ul>
 *   <li>{@code ServingRequestBus / CookingRequestBus}（按 {@link RestaurantKey} 分池的 SavedData）；</li>
 *   <li>{@code MemoryUtil}（TARGET_POS / TARGET_TYPE 相位读写）；</li>
 *   <li>{@code BlockUsageUtil}（方块占用）。</li>
 * </ul>
 *
 * <p>本类把这些调用收敛到一处，供 {@link MaidUtils#resetMaidState} 与忙碌判定使用。
 * 任何一处失败都只记日志、不抛异常——清理流程本身绝不能把女仆卡死。
 */
public final class MaidRestaurantCompat {

    private static Field poolsField;

    private MaidRestaurantCompat() {
    }

    // ==================== 请求清理 ====================

    /**
     * 释放该女仆在送餐 / 烹饪两条请求总线上认领的全部请求。
     *
     * <p>这是「女仆任务结束后仍被残留请求拉回旧目标」的根治点：0.5.x 的
     * waiter/chef 行为每 tick 从总线取 claim 的请求并重设 WALK_TARGET，
     * 只清原版记忆而不释放认领，女仆会被立刻拉走。
     */
    public static void releaseRequests(ServerLevel level, EntityMaid maid) {
        if (level == null || maid == null) return;
        try {
            releaseAll(ServingRequestBus.getInstance(level), maid);
        } catch (Throwable ignored) {
        }
        try {
            releaseAll(CookingRequestBus.getInstance(level), maid);
        } catch (Throwable ignored) {
        }
    }

    /** 该女仆当前是否还持有任何已认领的请求（用于忙碌判定）。 */
    public static boolean hasRequests(ServerLevel level, EntityMaid maid) {
        if (level == null || maid == null) return false;
        try {
            if (hasClaimed(ServingRequestBus.getInstance(level), maid)) return true;
        } catch (Throwable ignored) {
        }
        try {
            if (hasClaimed(CookingRequestBus.getInstance(level), maid)) return true;
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void releaseAll(RequestBus<?> bus, EntityMaid maid) {
        for (UUID key : poolKeys(bus)) {
            try {
                bus.release(key, maid);
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean hasClaimed(RequestBus<?> bus, EntityMaid maid) {
        for (UUID key : poolKeys(bus)) {
            try {
                if (bus.getClaimed(key, maid) != null) return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /** {@code RequestBus.pools} 是 protected，无公开的 key 枚举入口，只能反射读取一次。 */
    @SuppressWarnings("unchecked")
    private static List<UUID> poolKeys(RequestBus<?> bus) {
        List<UUID> keys = new ArrayList<UUID>();
        try {
            Field f = poolsField;
            if (f == null) {
                f = RequestBus.class.getDeclaredField("pools");
                f.setAccessible(true);
                poolsField = f;
            }
            Object value = f.get(bus);
            if (value instanceof Map<?, ?> map) {
                for (Object k : new ArrayList<Object>(map.keySet())) {
                    if (k instanceof UUID uuid) keys.add(uuid);
                }
            }
        } catch (Throwable ignored) {
        }
        return keys;
    }

    // ==================== 区分「营业中账本里的请求」与「本体/别人发的请求」 ====================

    /** {@code RequestPool.Entry.owner} 私有字段缓存（按字段名 owner 找，不能取第一个 UUID 字段=id）。 */
    private static final Map<Class<?>, Field> OWNER_FIELDS = new HashMap<Class<?>, Field>();

    private static Field ownerField(Class<?> type) {
        if (OWNER_FIELDS.containsKey(type)) {
            return OWNER_FIELDS.get(type);
        }
        Field found = null;
        for (Field field : type.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
            if (field.getType() != UUID.class) continue;
            if ("owner".equals(field.getName())) {
                try {
                    field.setAccessible(true);
                    found = field;
                } catch (Throwable ignored) {
                }
                break;
            }
        }
        if (found == null) {
            for (Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                if (field.getType() != UUID.class) continue;
                if ("id".equals(field.getName())) continue;
                try {
                    field.setAccessible(true);
                    found = field;
                    break;
                } catch (Throwable ignored) {
                }
            }
        }
        OWNER_FIELDS.put(type, found);
        return found;
    }

    /** 该女仆在两条本体总线上是否认领了「不是营业中账本里发出去」的请求（本体/别的附属发的）。 */
    public static boolean hasForeignClaims(ServerLevel level, EntityMaid maid) {
        if (level == null || maid == null) return false;
        UUID id = maid.getUUID();
        try {
            if (hasForeignClaim(ServingRequestBus.getInstance(level), id, java.util.Collections.emptySet())) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            return hasForeignClaim(CookingRequestBus.getInstance(level), id, businessRequestIds(level));
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 只释放该女仆在烹饪总线上属于营业中账本（{@link CookingLedger}）的 claim，不动别的请求。 */
    public static void releaseBusinessClaims(ServerLevel level, EntityMaid maid) {
        if (level == null || maid == null) return;
        try {
            RequestBus<?> bus = CookingRequestBus.getInstance(level);
            UUID id = maid.getUUID();
            java.util.Set<UUID> ours = businessRequestIds(level);
            boolean changed = false;
            for (UUID key : poolKeys(bus)) {
                Object pool = poolOf(bus, key);
                if (pool == null) continue;
                for (Object row : rowsOf(pool)) {
                    if (row == null) continue;
                    Field owner = ownerField(row.getClass());
                    if (owner == null) continue;
                    try {
                        if (!id.equals(owner.get(row))) continue;
                        UUID rid = entryId(row);
                        if (rid != null && ours.contains(rid)) {
                            owner.set(row, null);
                            changed = true;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (changed) {
                bus.setDirty();
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean hasForeignClaim(RequestBus<?> bus, UUID maidId, java.util.Set<UUID> ourIds) {
        for (UUID key : poolKeys(bus)) {
            Object pool = poolOf(bus, key);
            if (pool == null) continue;
            for (Object row : rowsOf(pool)) {
                if (row == null) continue;
                Field owner = ownerField(row.getClass());
                if (owner == null) continue;
                try {
                    if (!maidId.equals(owner.get(row))) continue;
                    UUID rid = entryId(row);
                    if (rid == null || !ourIds.contains(rid)) {
                        return true;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return false;
    }

    private static java.util.Set<UUID> businessRequestIds(ServerLevel level) {
        java.util.Set<UUID> ids = new java.util.HashSet<UUID>();
        try {
            for (CookingLedger.Rec rec : CookingLedger.get(level).snapshot()) {
                if (rec.id != null) ids.add(rec.id);
            }
        } catch (Throwable ignored) {
        }
        return ids;
    }

    private static Object poolOf(RequestBus<?> bus, UUID key) {
        try {
            Method m = method(RequestBus.class, "pool", UUID.class);
            return m == null ? null : m.invoke(bus, key);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static List<?> rowsOf(Object pool) {
        try {
            Method m = method(pool.getClass(), "getEntries");
            Object rows = m == null ? null : m.invoke(pool);
            return rows instanceof List<?> list ? list : java.util.Collections.emptyList();
        } catch (Throwable ignored) {
            return java.util.Collections.emptyList();
        }
    }

    private static UUID entryId(Object row) {
        try {
            Method m = row.getClass().getMethod("getId");
            Object v = m.invoke(row);
            return v instanceof UUID uuid ? uuid : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ==================== 大脑记忆 / 占块 ====================

    /** 等价于旧版 {@code BehaviorUtils.eraseTargetPos}：清掉 TARGET_POS / TARGET_TYPE。 */
    public static void eraseTarget(EntityMaid maid) {
        if (maid == null) return;
        try {
            MemoryUtil.removeTarget(maid);
        } catch (Throwable ignored) {
        }
    }

    // ==================== 反射工具（仅保留跨 loader / 非公开字段需要的反射） ====================


    private static final Map<String, Method> METHOD_CACHE = new HashMap<String, Method>();

    private static Method method(Class<?> owner, String name, Class<?>... params) {
        if (owner == null) {
            return null;
        }
        StringBuilder keyBuf = new StringBuilder(owner.getName()).append('#').append(name).append('(');
        for (Class<?> p : params) {
            keyBuf.append(p == null ? "null" : p.getName()).append(',');
        }
        String key = keyBuf.append(')').toString();
        Method cached = METHOD_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        try {
            Method m = owner.getMethod(name, params);
            m.setAccessible(true);
            METHOD_CACHE.put(key, m);
            return m;
        } catch (Throwable ignored) {
            METHOD_CACHE.put(key, null);
            return null;
        }
    }

    /** 厨师执照物品（0.5.6 起固定在 {@code ChefScheduler#getChefLicense}）。 */
    public static ItemStack chefLicense(EntityMaid maid) {
        if (maid == null) {
            return ItemStack.EMPTY;
        }
        try {
            ItemStack stack = ChefScheduler.getChefLicense(maid);
            return stack == null ? ItemStack.EMPTY : stack;
        } catch (Throwable ignored) {
            return ItemStack.EMPTY;
        }
    }

    public static AbstractZone workZone(EntityMaid maid) {
        if (maid == null) {
            return null;
        }
        try {
            return ChefScheduler.getWorkZone(maid);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static AbstractZone storageZone(EntityMaid maid) {
        if (maid == null) {
            return null;
        }
        try {
            return ChefScheduler.getStorageZone(maid);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // -------- 厨具能力 / 女仆存储注册表（0.5.6 起为 CookCapabilityRegistry / MaidStorageRegistry） --------

    public static ICookCapability capability(ResourceLocation id) {
        if (id == null) {
            return null;
        }
        try {
            return CookCapabilityRegistry.get(id);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static Collection<ICookCapability> allCapabilities() {
        try {
            return CookCapabilityRegistry.getAll();
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    public static boolean registerStorage(IMaidStorage storage) {
        if (storage == null) {
            return false;
        }
        try {
            MaidStorageRegistry.register(storage);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static IMaidStorage storageAt(Level level, BlockPos pos) {
        if (level == null || pos == null) {
            return null;
        }
        try {
            return MaidStorageRegistry.tryGetAt(level, pos);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // -------- ChefInformation 区域读写 --------

    /** 取 ChefInformation 当前的备餐区（没配置过返回 null）。 */
    public static Object prepZoneOf(ChefInformation info) {
        return info == null ? null : info.getPrepZone();
    }

    /** 用指定的备餐区克隆一份 ChefInformation（保留 work/storage 不变）。 */
    public static ChefInformation withPrep(ChefInformation info, Object prep) {
        if (info == null) {
            return null;
        }
        return new ChefInformation(info.getWorkZone(), info.getStorageZone(),
                prep instanceof AbstractZone zone ? zone : null);
    }

    /**
     * 从执照 NBT 同步工作区 / 储存区到 ChefInformation。
     *
     * <p>0.5.4a 的选区改到执照上，但本体只在「饰品装上」时把 {@code ZoneStorage} 拷进
     * {@code ChefInformation}；执照装备期间重新选区，女仆缓存的区域不会更新，本体取料/落菜
     * 仍走旧区域。这里在每次盘点/派单前按执照校正一次。
     *
     * <p>只有执照上至少选了一个区才同步：从 0.5.3 升上来的旧执照没有 {@code zones} NBT，
     * 不能拿三个 null 把旧存档的 maid 数据清空。
     */
    public static void syncZonesFromLicense(EntityMaid maid) {
        if (maid == null) {
            return;
        }
        try {
            ItemStack license = chefLicense(maid);
            if (license.isEmpty()) {
                return;
            }
            AbstractZone work = ZoneStorage.get(license, ZoneSlot.WORK);
            AbstractZone storage = ZoneStorage.get(license, ZoneSlot.STORAGE);
            AbstractZone prep = ZoneStorage.get(license, ZoneSlot.PREP);
            ChefInformation info = maid.getData(ModTaskDataKeys.CHEF_INFO);
            AbstractZone currentWork = info == null ? null : info.getWorkZone();
            AbstractZone currentStorage = info == null ? null : info.getStorageZone();
            AbstractZone currentPrep = info == null ? null : info.getPrepZone();
            boolean overridden = OtcStorages.hasServingZone(maid);
            // 上次退出/崩溃时临时备餐区可能被写进了存档：内存里已无顶替记录、但当前 prep 还是
            // 我们的 OrderedPointZone → 属于残留，按执照上的原备餐区还原；正常顶替期间保留当前值。
            boolean stale = !overridden && OtcStorages.isServingZoneObject(currentPrep);
            boolean hasLicenseZones = work != null || storage != null || prep != null;
            if (!hasLicenseZones && !stale) {
                return;
            }
            AbstractZone effectiveWork = hasLicenseZones ? work : currentWork;
            AbstractZone effectiveStorage = hasLicenseZones ? storage : currentStorage;
            AbstractZone effectivePrep = overridden ? currentPrep : prep;
            if (Objects.equals(effectiveWork, currentWork)
                    && Objects.equals(effectiveStorage, currentStorage)
                    && Objects.equals(effectivePrep, currentPrep)) {
                return;
            }
            maid.setData(ModTaskDataKeys.CHEF_INFO,
                    new ChefInformation(effectiveWork, effectiveStorage, effectivePrep));
        } catch (Throwable ignored) {
        }
    }

    /**
     * 构造一份「落点优先、冰箱兜底」的备餐区：按加入顺序遍历，先试操作台、满了再试冰箱。
     *
     * <p>本体 {@code PointsetZone} 用 {@code ConcurrentSkipListSet}，遍历顺序按坐标排序，
     * 会把冰箱排在操作台前面；所以用自带的有序点集 {@link OrderedPointZone}。
     */
    public static Object orderedZone(List<BlockPos> ordered) {
        if (ordered == null || ordered.isEmpty()) {
            return null;
        }
        OrderedPointZone zone = new OrderedPointZone();
        for (BlockPos pos : ordered) {
            if (pos != null) {
                zone.add(pos);
            }
        }
        // 写档时 REGISTRY.serialize 会按类查 key，没注册就直接抛——这里兜一次底
        registerOrderedZone();
        return zone;
    }

    /**
     * 把 {@link OrderedPointZone} 登记进本体的区域注册表——不注册的话
     * {@code ChefInformation.serializeNBT} 会直接抛 {@code IllegalArgumentException}（写档即崩）。
     */
    public static void registerOrderedZone() {
        try {
            AbstractZone.REGISTRY.register(
                    new ResourceLocation("maid_restaurant_business", "serving_point_zone"),
                    OrderedPointZone.class, OrderedPointZone::fromNBT);
        } catch (Throwable ignored) {
        }
    }

    // ==================== 烹饪请求入队 ====================

    /** 把一条烹饪请求投进总线（0.5.6 的 {@code enqueue(restaurant, request, createdAt)}）。 */
    public static boolean enqueueCooking(ServerLevel level, UUID restaurant, Object request) {
        if (restaurant == null || request == null
                || !(request instanceof com.mastermarisa.maid_restaurant.core.request.CookingRequest cooking)) {
            return false;
        }
        try {
            CookingRequestBus.getInstance(level)
                    .enqueue(restaurant, cooking, level == null ? 0L : level.getGameTime());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 有序点集区域：按加入顺序遍历（先操作台、满了再冰箱）。
     *
     * <p>本体没有这种类型——{@code PointsetZone} 用的是 {@code ConcurrentSkipListSet}，遍历顺序按
     * 坐标排序，落在「出单台」之前/之后的冰箱会被先写；所以 0.5.4a 上必须自带一个保持插入序的实现。
     */
    public static final class OrderedPointZone extends AbstractZone {

        private static final String TAG_POINTS = "points";

        private final List<BlockPos> points = new ArrayList<BlockPos>();

        public void add(BlockPos pos) {
            if (pos != null && !this.points.contains(pos)) {
                this.points.add(pos.immutable());
            }
        }

        public void remove(BlockPos pos) {
            this.points.remove(pos);
        }

        @Override
        public boolean contains(BlockPos pos) {
            return this.points.contains(pos);
        }

        @Override
        public java.util.Iterator<BlockPos> iterator() {
            return this.points.iterator();
        }

        @Override
        public int size() {
            return this.points.size();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            return o instanceof OrderedPointZone other && this.points.equals(other.points);
        }

        @Override
        public int hashCode() {
            return this.points.hashCode();
        }

        @Override
        public net.minecraft.nbt.CompoundTag serializeNBT() {
            net.minecraft.nbt.CompoundTag tag = new net.minecraft.nbt.CompoundTag();
            long[] raw = new long[this.points.size()];
            for (int i = 0; i < raw.length; i++) {
                raw[i] = this.points.get(i).asLong();
            }
            tag.putLongArray(TAG_POINTS, raw);
            return tag;
        }

        @Override
        public void deserializeNBT(net.minecraft.nbt.CompoundTag tag) {
            this.points.clear();
            for (long value : tag.getLongArray(TAG_POINTS)) {
                this.points.add(BlockPos.of(value));
            }
        }

        public static OrderedPointZone fromNBT(net.minecraft.nbt.CompoundTag tag) {
            OrderedPointZone zone = new OrderedPointZone();
            zone.deserializeNBT(tag);
            return zone;
        }
    }

    /**
     * 释放该女仆对所有方块的占用（等价于旧 {@code BlockUsageManager.removeUser}）。
     *
     * <p><b>不能按字段名取表</b>：本体的占用表字段名跨版本是不一样的——
     * 1.20.1（0.5.3）是 {@code private static final ConcurrentHashMap&lt;Long, UUID&gt; OCCUPIED}，
     * 1.21.1 是 {@code map}，而且值类型也不同（{@code UUID} ↔ {@code PooledStringHashSet}）。
     * 早期实现写死 {@code getDeclaredField("map")}，在 1.20.1 上抛 {@code NoSuchFieldException}
     * 被 {@code catch} 吞掉 → <b>静默空转</b>，占用永远释放不掉。
     *
     * <p>后果很硬：本体 {@code MaidApproachWorkBlockTask.getCachedPos}、{@code searchWorkBlock}、
     * {@code onReached} 三处都判 {@code BlockUsageUtil.isUsed(pos)}，残留一条占用就让那口锅
     * <b>连她自己都再用不了</b>。
     *
     * <p>所以这里改成「按类型找静态 Map 字段 + 对每个坐标调公开的 {@code remove(pos, uuid)}」：
     * {@code remove} 对不属于自己的坐标是空操作，全量扫一遍既安全又跟字段名无关。
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static void releaseBlockUsage(EntityMaid maid) {
        if (maid == null) return;
        UUID id = maid.getUUID();
        for (Field field : BlockUsageUtil.class.getDeclaredFields()) {
            if (!java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
            if (!Map.class.isAssignableFrom(field.getType())) continue;
            try {
                field.setAccessible(true);
                Object value = field.get(null);
                if (!(value instanceof Map map) || map.isEmpty()) continue;

                // 0.5.4a：Map<ResourceKey<Level>, Map<Long, UUID>>（按维度分表）
                // 0.5.3：Map<Long, UUID>（扁平表）
                boolean nested = false;
                for (Object v : new ArrayList<Object>(map.values())) {
                    if (v instanceof Map) {
                        nested = true;
                        break;
                    }
                }
                if (nested) {
                    for (Object v : new ArrayList<Object>(map.values())) {
                        if (!(v instanceof Map inner)) continue;
                        for (Object k : new ArrayList<Object>(inner.keySet())) {
                            if (id.equals(inner.get(k))) {
                                inner.remove(k);
                            }
                        }
                    }
                } else {
                    for (Object k : new ArrayList<Object>(map.keySet())) {
                        if (id.equals(map.get(k))) {
                            map.remove(k);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
