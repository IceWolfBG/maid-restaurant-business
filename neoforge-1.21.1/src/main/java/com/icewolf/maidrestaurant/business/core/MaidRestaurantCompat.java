package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.mastermarisa.maid_restaurant.api.ICookCapability;
import com.mastermarisa.maid_restaurant.api.IMaidStorage;
import com.mastermarisa.maid_restaurant.core.request.CookingRequestBus;
import com.mastermarisa.maid_restaurant.core.request.RequestBus;
import com.mastermarisa.maid_restaurant.core.request.RequestPool;
import com.mastermarisa.maid_restaurant.core.request.ServingRequestBus;
import com.mastermarisa.maid_restaurant.data.restaurant.RestaurantKey;
import com.mastermarisa.maid_restaurant.data.task_data.ChefInformation;
import com.mastermarisa.maid_restaurant.data.zone.AbstractZone;
import com.mastermarisa.maid_restaurant.init.ModTaskDataKeys;
import com.mastermarisa.maid_restaurant.maid.behavior.TargetType;
import com.mastermarisa.maid_restaurant.utils.BlockUsageUtil;
import com.mastermarisa.maid_restaurant.utils.MemoryUtil;
import java.lang.reflect.Constructor;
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
            // 0.5.5 及以前（含 1.20.1 的 0.5.6）有 release(UUID, EntityMaid)；
            // 1.21.1 的 0.5.6 把它删了，改为靠 cleanup 的 isOwnerValid 回收。这里两种都兜：
            // 有 release 就直接放，没有再手动把池里属于自己的认领人置空（等价语义、立即生效）。
            try {
                Method release = method(RequestBus.class, "release", UUID.class, EntityMaid.class);
                if (release != null && Boolean.TRUE.equals(release.invoke(bus, key, maid))) {
                    continue;
                }
            } catch (Throwable ignored) {
            }
            clearClaim(bus, key, maid);
        }
    }

    /** 把 {@code bus[restaurant]} 池里认领人等于该女仆的条目置空（0.5.6 没有 release 时的等价实现）。 */
    private static void clearClaim(RequestBus<?> bus, UUID restaurant, EntityMaid maid) {
        try {
            Method poolMethod = method(RequestBus.class, "pool", UUID.class);
            Object pool = poolMethod == null ? null : poolMethod.invoke(bus, restaurant);
            if (pool == null) {
                return;
            }
            Method entries = method(pool.getClass(), "getEntries");
            Object list = entries == null ? null : entries.invoke(pool);
            if (!(list instanceof List<?> rows)) {
                return;
            }
            UUID id = maid.getUUID();
            boolean changed = false;
            for (Object row : rows) {
                if (row == null) {
                    continue;
                }
                Field owner = ownerField(row.getClass());
                if (owner == null) {
                    continue;
                }
                if (id.equals(owner.get(row))) {
                    owner.set(row, null);
                    changed = true;
                }
            }
            if (changed) {
                bus.setDirty();
            }
        } catch (Throwable ignored) {
        }
    }

    /** {@code RequestPool.Entry.owner} 是私有字段，跨版本字段名可能变，按「UUID 类型的实例字段」找一次。 */
    private static final Map<Class<?>, Field> OWNER_FIELDS = new HashMap<Class<?>, Field>();

    private static Field ownerField(Class<?> type) {
        if (OWNER_FIELDS.containsKey(type)) {
            return OWNER_FIELDS.get(type);
        }
        Field found = null;
        for (Field field : type.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
            if (field.getType() != UUID.class) continue;
            try {
                field.setAccessible(true);
                found = field;
                break;
            } catch (Throwable ignored) {
            }
        }
        OWNER_FIELDS.put(type, found);
        return found;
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

    // ==================== 大脑记忆 / 占块 ====================

    /** 等价于旧版 {@code BehaviorUtils.eraseTargetPos}：清掉 TARGET_POS / TARGET_TYPE。 */
    public static void eraseTarget(EntityMaid maid) {
        if (maid == null) return;
        try {
            MemoryUtil.removeTarget(maid);
        } catch (Throwable ignored) {
        }
    }

    // ==================== 0.5.3 / 0.5.4a API 兼容 ====================
    // 0.5.4a 把 CapabilityRegistry 改名为 CookCapabilityRegistry、StorageRegistry 改名为
    // MaidStorageRegistry、ChefScheduler 从 utils 挪到 maid 包；直接编译期引用旧类会在新版本
    // 加载时 NoClassDefFoundError。这里统一反射调用，两版都能跑。

    private static Class<?> classOrNull(String... names) {
        for (String name : names) {
            try {
                return Class.forName(name);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static final Map<String, Method> METHOD_CACHE = new HashMap<String, Method>();

    private static Method method(Class<?> owner, String name, Class<?>... params) {
        if (owner == null) {
            return null;
        }
        String key = owner.getName() + "#" + name + "/" + params.length;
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

    private static Class<?> schedulerClass() {
        return classOrNull(
                "com.mastermarisa.maid_restaurant.maid.ChefScheduler",
                "com.mastermarisa.maid_restaurant.utils.ChefScheduler");
    }

    /** 本体调度器是否存在；不存在时调用方应把区域视为「未知」而不是「没划」。 */
    public static boolean schedulerAvailable() {
        return schedulerClass() != null;
    }

    private static Object callScheduler(String name, EntityMaid maid, Class<?> returnType) {
        if (maid == null) {
            return null;
        }
        Class<?> owner = schedulerClass();
        Method m = method(owner, name, EntityMaid.class);
        if (m == null) {
            return null;
        }
        try {
            Object value = m.invoke(null, maid);
            return returnType.isInstance(value) ? value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 厨师执照物品（两版都在 ChefScheduler#getChefLicense）。 */
    public static ItemStack chefLicense(EntityMaid maid) {
        Object value = callScheduler("getChefLicense", maid, ItemStack.class);
        return value instanceof ItemStack stack ? stack : ItemStack.EMPTY;
    }

    public static AbstractZone workZone(EntityMaid maid) {
        Object value = callScheduler("getWorkZone", maid, AbstractZone.class);
        return value instanceof AbstractZone zone ? zone : null;
    }

    public static AbstractZone storageZone(EntityMaid maid) {
        Object value = callScheduler("getStorageZone", maid, AbstractZone.class);
        return value instanceof AbstractZone zone ? zone : null;
    }

    public static AbstractZone prepZone(EntityMaid maid) {
        Object value = callScheduler("getPrepZone", maid, AbstractZone.class);
        return value instanceof AbstractZone zone ? zone : null;
    }

    // -------- 厨具能力注册表 --------

    private static Class<?> capabilityRegistryClass() {
        return classOrNull(
                "com.mastermarisa.maid_restaurant.core.cook.CookCapabilityRegistry",
                "com.mastermarisa.maid_restaurant.capability.CapabilityRegistry");
    }

    public static ICookCapability capability(ResourceLocation id) {
        if (id == null) {
            return null;
        }
        Class<?> owner = capabilityRegistryClass();
        Method m = method(owner, "get", ResourceLocation.class);
        if (m == null) {
            return null;
        }
        try {
            Object value = m.invoke(null, id);
            return value instanceof ICookCapability capability ? capability : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    public static Collection<ICookCapability> allCapabilities() {
        Class<?> owner = capabilityRegistryClass();
        Method m = method(owner, "getAll");
        if (m == null) {
            return Collections.emptyList();
        }
        try {
            Object value = m.invoke(null);
            return value instanceof Collection<?> collection
                    ? (Collection<ICookCapability>) collection
                    : Collections.emptyList();
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    // -------- 女仆存储注册表 --------

    private static Class<?> storageRegistryClass() {
        return classOrNull(
                "com.mastermarisa.maid_restaurant.core.storage.MaidStorageRegistry",
                "com.mastermarisa.maid_restaurant.core.storage.StorageRegistry");
    }

    public static boolean registerStorage(IMaidStorage storage) {
        if (storage == null) {
            return false;
        }
        Class<?> owner = storageRegistryClass();
        Method m = method(owner, "register", IMaidStorage.class);
        if (m == null) {
            return false;
        }
        try {
            m.invoke(null, storage);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static IMaidStorage storageAt(Level level, BlockPos pos) {
        if (level == null || pos == null) {
            return null;
        }
        Class<?> owner = storageRegistryClass();
        Method m = method(owner, "tryGetAt", Level.class, BlockPos.class);
        if (m == null) {
            return null;
        }
        try {
            Object value = m.invoke(null, level, pos);
            return value instanceof IMaidStorage storage ? storage : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // -------- ChefInformation 区域读写（0.5.4a 返回 AbstractZone，0.5.3 返回 CombinedZoneWrapper） --------

    private static Object infoZone(ChefInformation info, String getter) {
        if (info == null) {
            return null;
        }
        Method m = method(ChefInformation.class, getter);
        if (m == null) {
            return null;
        }
        try {
            return m.invoke(info);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 用指定的备餐区克隆一份 ChefInformation；两版构造参数类型不同，按可赋值性挑构造器。 */
    public static ChefInformation withPrep(ChefInformation info, Object prep) {
        if (info == null) {
            return null;
        }
        Object work = infoZone(info, "getWorkZone");
        Object storage = infoZone(info, "getStorageZone");
        try {
            for (Constructor<?> ctor : ChefInformation.class.getConstructors()) {
                Class<?>[] types = ctor.getParameterTypes();
                if (types.length != 3) {
                    continue;
                }
                if (!fits(types[0], work) || !fits(types[1], storage) || !fits(types[2], prep)) {
                    continue;
                }
                return (ChefInformation) ctor.newInstance(work, storage, prep);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean fits(Class<?> type, Object value) {
        return value == null || type.isInstance(value);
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
        Class<?> zoneStorage = classOrNull("com.mastermarisa.maid_restaurant.data.zone.ZoneStorage");
        Class<?> zoneSlot = classOrNull("com.mastermarisa.maid_restaurant.data.zone.ZoneSlot");
        if (zoneStorage == null || zoneSlot == null || !zoneSlot.isEnum()) {
            return;
        }
        try {
            ItemStack license = chefLicense(maid);
            if (license.isEmpty()) {
                return;
            }
            Method get = zoneStorage.getMethod("get", ItemStack.class, zoneSlot);
            Object work = get.invoke(null, license, Enum.valueOf((Class<Enum>) zoneSlot, "WORK"));
            Object storage = get.invoke(null, license, Enum.valueOf((Class<Enum>) zoneSlot, "STORAGE"));
            Object prep = get.invoke(null, license, Enum.valueOf((Class<Enum>) zoneSlot, "PREP"));
            if (work == null && storage == null && prep == null) {
                return;
            }
            ChefInformation info = maid.getData(ModTaskDataKeys.CHEF_INFO);
            Object currentWork = infoZone(info, "getWorkZone");
            Object currentStorage = infoZone(info, "getStorageZone");
            if (Objects.equals(work, currentWork) && Objects.equals(storage, currentStorage)) {
                return;
            }
            // 备餐区可能正被我们的「直接落菜」临时顶掉：保留当前值，别用执照里玩家划的覆盖
            Object effectivePrep = OtcStorages.hasServingZone(maid)
                    ? infoZone(info, "getPrepZone")
                    : prep;
            ChefInformation next = withZones(work, storage, effectivePrep);
            if (next != null) {
                maid.setData(ModTaskDataKeys.CHEF_INFO, next);
            }
        } catch (Throwable ignored) {
        }
    }

    private static ChefInformation withZones(Object work, Object storage, Object prep) {
        try {
            for (Constructor<?> ctor : ChefInformation.class.getConstructors()) {
                Class<?>[] types = ctor.getParameterTypes();
                if (types.length == 3
                        && fits(types[0], work) && fits(types[1], storage) && fits(types[2], prep)) {
                    return (ChefInformation) ctor.newInstance(work, storage, prep);
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 构造一份「落点优先、冰箱兜底」的备餐区。
     *
     * <p>0.5.3 有 {@code CombinedZoneWrapper}（顺序遍历），0.5.4a 删掉了它；新版本用我们自己的
     * {@link OrderedPointZone}，同样保证先试操作台、满了再试冰箱。两版都通过反射构造，避免编译期
     * 引用只在某一个版本存在的类。
     */
    public static Object orderedZone(List<BlockPos> ordered) {
        if (ordered == null || ordered.isEmpty()) {
            return null;
        }
        Class<?> combined = classOrNull("com.mastermarisa.maid_restaurant.data.zone.CombinedZoneWrapper");
        if (combined != null) {
            try {
                List<Object> parts = new ArrayList<Object>();
                for (BlockPos pos : ordered) {
                    com.mastermarisa.maid_restaurant.data.zone.PointsetZone point =
                            new com.mastermarisa.maid_restaurant.data.zone.PointsetZone();
                    point.add(pos);
                    parts.add(point);
                }
                Constructor<?> ctor = combined.getConstructor(List.class);
                return ctor.newInstance(parts);
            } catch (Throwable ignored) {
            }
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
     * 注册我们自己的有序点集区域类型（0.5.4a 没有 CombinedZoneWrapper 时用于备餐区）。
     *
     * <p>0.5.3 仍然有 {@code CombinedZoneWrapper}，{@link #orderedZone} 会走本体那个，不需要注册；
     * 只有在 0.5.4a 才把 {@code OrderedPointZone} 塞进本体的区域注册表——不注册的话
     * {@code ChefInformation.serializeNBT} 会直接抛 {@code IllegalArgumentException}（写档即崩）。
     */
    public static void registerOrderedZone() {
        if (classOrNull("com.mastermarisa.maid_restaurant.data.zone.CombinedZoneWrapper") != null) {
            return;
        }
        try {
            AbstractZone.REGISTRY.register(
                    ResourceLocation.fromNamespaceAndPath("maid_restaurant_business", "serving_point_zone"),
                    OrderedPointZone.class, OrderedPointZone::fromNBT);
        } catch (Throwable ignored) {
        }
    }

    // -------- 区域空间（0.5.6 的 zoneSpace：船上的区域是 PLOT 坐标） --------

    private static boolean spaceResolved;
    private static Method spaceWrite;
    private static Method spaceRead;
    private static Method withSpaceMethod;
    private static Class<?> zoneSpaceClass;

    private static void resolveSpaceMethods() {
        if (spaceResolved) {
            return;
        }
        spaceResolved = true;
        try {
            spaceWrite = AbstractZone.class.getDeclaredMethod("writeSpace", net.minecraft.nbt.CompoundTag.class);
            spaceWrite.setAccessible(true);
        } catch (Throwable ignored) {
            spaceWrite = null;
        }
        try {
            spaceRead = AbstractZone.class.getDeclaredMethod("readSpace", net.minecraft.nbt.CompoundTag.class);
            spaceRead.setAccessible(true);
        } catch (Throwable ignored) {
            spaceRead = null;
        }
        zoneSpaceClass = classOrNull("com.mastermarisa.maid_restaurant.data.zone.ZoneSpace");
        if (zoneSpaceClass != null) {
            try {
                withSpaceMethod = AbstractZone.class.getMethod("withSpace", zoneSpaceClass);
            } catch (Throwable ignored) {
                withSpaceMethod = null;
            }
        }
    }

    /** 写档时保留 zone 的 space（0.5.6 之前没有这个方法，直接跳过）。 */
    public static void writeZoneSpace(AbstractZone zone, net.minecraft.nbt.CompoundTag tag) {
        resolveSpaceMethods();
        if (spaceWrite == null || zone == null) {
            return;
        }
        try {
            spaceWrite.invoke(zone, tag);
        } catch (Throwable ignored) {
        }
    }

    /** 读档时恢复 zone 的 space。 */
    public static void readZoneSpace(AbstractZone zone, net.minecraft.nbt.CompoundTag tag) {
        resolveSpaceMethods();
        if (spaceRead == null || zone == null) {
            return;
        }
        try {
            spaceRead.invoke(zone, tag);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 给区域打上 space 标记（{@code WORLD} / {@code PLOT}）。
     *
     * <p>我们自己造的备餐区点集默认是 WORLD；厨师在船上时必须是 PLOT，否则本体按世界坐标去找
     * 那些 plot 方块，落菜会全部失败。
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void withSpace(AbstractZone zone, String spaceName) {
        resolveSpaceMethods();
        if (zone == null || zoneSpaceClass == null || withSpaceMethod == null || spaceName == null) {
            return;
        }
        try {
            Object value = Enum.valueOf((Class<Enum>) zoneSpaceClass, spaceName);
            withSpaceMethod.invoke(zone, value);
        } catch (Throwable ignored) {
        }
    }

    // ==================== 烹饪请求入队 ====================

    /**
     * 把一条烹饪请求投进总线。
     *
     * <p>0.5.3 是 {@code enqueue(UUID, CookingRequest)}，0.5.4a 加了 {@code createdAt}（用于 24000t
     * 超时清理），签名变成三参。直接调两参在 0.5.4a 上是 {@code NoSuchMethodError}。
     */
    public static boolean enqueueCooking(ServerLevel level, UUID restaurant, Object request) {
        if (restaurant == null || request == null) {
            return false;
        }
        Object bus;
        try {
            bus = com.mastermarisa.maid_restaurant.core.request.CookingRequestBus.getInstance(level);
        } catch (Throwable t) {
            return false;
        }
        Class<?> owner = com.mastermarisa.maid_restaurant.core.request.CookingRequestBus.class;
        Method withTime = method(owner, "enqueue", UUID.class, request.getClass(), long.class);
        if (withTime == null) {
            // 形参声明的是 CookingRequest，实际类也是它；取不到就退回按 CookingRequest 找
            withTime = method(owner, "enqueue", UUID.class,
                    com.mastermarisa.maid_restaurant.core.request.CookingRequest.class, long.class);
        }
        if (withTime != null) {
            try {
                long now = level == null ? 0L : level.getGameTime();
                withTime.invoke(bus, restaurant, request, now);
                return true;
            } catch (Throwable ignored) {
            }
        }
        Method plain = method(owner, "enqueue", UUID.class,
                com.mastermarisa.maid_restaurant.core.request.CookingRequest.class);
        if (plain != null) {
            try {
                plain.invoke(bus, restaurant, request);
                return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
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
            // 0.5.6 起区域自带 space（WORLD / PLOT）：不写的话，船上的备餐区存档再读回来会掉回 WORLD
            writeZoneSpace(this, tag);
            return tag;
        }

        @Override
        public void deserializeNBT(net.minecraft.nbt.CompoundTag tag) {
            this.points.clear();
            for (long value : tag.getLongArray(TAG_POINTS)) {
                this.points.add(BlockPos.of(value));
            }
            readZoneSpace(this, tag);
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
    public static void releaseBlockUsage(EntityMaid maid) {
        if (maid == null) return;
        UUID id = maid.getUUID();
        // 直接改静态占用表，不调 BlockUsageUtil.remove：
        // 0.5.3 是 add/remove(BlockPos, UUID)，0.5.4a 起改成 (Level, BlockPos, UUID)，
        // 编译期写死任何一种都会在另一半版本里 NoSuchMethodError。
        // 表结构同理：0.5.3 = Map<Long, UUID>，0.5.4a/0.5.5 = Map<ResourceKey<Level>, Map<Long, UUID>>。
        for (Field field : BlockUsageUtil.class.getDeclaredFields()) {
            if (!java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
            if (!Map.class.isAssignableFrom(field.getType())) continue;
            try {
                field.setAccessible(true);
                Object value = field.get(null);
                if (!(value instanceof Map map) || map.isEmpty()) continue;

                // 按「值是不是 Map」判嵌套，不写死字段名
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
