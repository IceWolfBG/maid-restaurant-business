package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import com.icewolf.maidrestaurant.business.config.PerformanceConfig;
import com.icewolf.maidrestaurant.business.util.LogThrottle;
import com.mastermarisa.maid_restaurant.data.restaurant.RestaurantKey;
import com.mastermarisa.maid_restaurant.item.ChefLicenseItem;
import com.mastermarisa.maid_restaurant.item.WaiterLicenseItem;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * 餐厅归属判定（店名校验）。
 *
 * <p>背景：营业中的派单一直是“就近找空闲女仆”，完全没看店名。结果是<b>任何</b>侍者/厨师都会去服务
 * <b>任何</b>打单机——即使侍者执照上的店名和打单机登记的店名完全不是一家。
 *
 * <p>两边的店名载体：
 * <ul>
 *   <li>女仆侧：女仆餐厅 0.5.x 的 {@code ChefLicenseItem / WaiterLicenseItem}（饰品栏），
 *       内部存 {@link RestaurantKey}(owner UUID, name)，公开静态方法 {@code getRestaurantKey(stack)}。
 *       读取方式与本体 {@code ChefScheduler.getChefLicense} 完全一致：{@code maid.getMaidBauble()}。</li>
 *   <li>打单机侧：下单了 {@code OrderMachineBlockEntity} 的私有字段 {@code restaurantName / restaurantOwner}
 *       （放置时由 {@code applyRestaurantDataFromItemNbt} 写入，玩家可用 {@code tryRename} 改名）。</li>
 * </ul>
 *
 * <p><b>判定策略是“不满足就拒绝”（白名单）</b>：
 * <ol>
 *   <li>女仆没有执照 / 执照没写店名 → <b>拒绝</b>；</li>
 *   <li>打单机没登记店名（旧存档、未命名）→ <b>拒绝</b>；</li>
 *   <li>店名必须<b>完全一致</b>；店主显示名两边都有值时也要一致；</li>
 *   <li>任何一步读取异常 → <b>拒绝</b>（读不到就等于证明不了归属）。</li>
 * </ol>
 *
 * <p>也就是说：只有“执照店名 == 打单机店名”的女仆才会被派单，不再有自由分配
 * 兜底。健康证/公示栏那套手动绑定已在 0.3.0 移除，归属完全由执照决定。
 */
public final class RestaurantOwner {

    /** 打单机店名字段（反射缓存，避免每次派单都做 getDeclaredField） */
    private static final Map<Class<?>, Field[]> MACHINE_FIELDS = new ConcurrentHashMap<Class<?>, Field[]>();

    /** 已提示过“店名不一致”的女仆+打单机组合，避免每 10tick 刷屏 */
    private static final Map<String, Long> LAST_REJECT_LOG = new ConcurrentHashMap<String, Long>();

    /** 执照读取缓存：女仆 UUID -> 快照（避免同一次派单对每个候选女仆重复扫饰品栏） */
    private static final Map<UUID, License> LICENSE_CACHE = new ConcurrentHashMap<UUID, License>();
    /** 执照缓存时长：玩家刚给女仆装上执照时，最多 2 秒生效（原来 200tick 太迟钝）。 */
    private static final long LICENSE_CACHE_TICKS = 40L;

    /** 打单机店名缓存：同一轮派单里几十个候选女仆会重复读同一台机器。 */
    private static final Map<String, MachineName> MACHINE_NAME_CACHE = new ConcurrentHashMap<String, MachineName>();
    private static final long MACHINE_NAME_CACHE_TICKS = 20L;

    private static final long REJECT_LOG_INTERVAL = 200L;
    /** 上一次拒绝原因：同一「女仆@打单机」只有原因变化时才再记一条，避免周期性刷屏。 */
    private static final Map<String, String> LAST_REJECT_DETAIL = new ConcurrentHashMap<String, String>();

    private RestaurantOwner() {
    }

    /** 女仆执照信息快照；没有执照或未命名时 {@link License#key} 为 null。 */
    public static final class License {
        public final RestaurantKey key;
        /** 其中<b>厨师执照</b>的餐厅标识（侍者执照不算）；没有厨师执照时为 null。 */
        public final RestaurantKey chefKey;
        public final String ownerName;
        final long tick;

        License(RestaurantKey key, RestaurantKey chefKey, String ownerName, long tick) {
            this.key = key;
            this.chefKey = chefKey;
            this.ownerName = ownerName;
            this.tick = tick;
        }
    }

    /** 读取（带短缓存）女仆执照；无执照返回一个 key=null 的快照。 */
    public static License licenseOf(Level level, EntityMaid maid) {
        if (maid == null) {
            return new License(null, null, null, 0L);
        }
        long now = level == null ? 0L : level.getGameTime();
        License cached = LICENSE_CACHE.get(maid.getUUID());
        if (cached != null && now - cached.tick < LICENSE_CACHE_TICKS) {
            return cached;
        }
        License fresh = scanLicense(maid, now);
        LICENSE_CACHE.put(maid.getUUID(), fresh);
        return fresh;
    }

    private static License scanLicense(EntityMaid maid, long now) {
        try {
            var bauble = maid.getMaidBauble();
            if (bauble == null) {
                return new License(null, null, null, now);
            }
            RestaurantKey first = null;
            RestaurantKey chef = null;
            String ownerName = null;
            for (int i = 0; i < bauble.getSlots(); ++i) {
                ItemStack stack = bauble.getStackInSlot(i);
                if (stack.isEmpty()) {
                    continue;
                }
                RestaurantKey key = null;
                boolean isChef = false;
                try {
                    if (stack.getItem() instanceof ChefLicenseItem) {
                        key = RestaurantKey.get(stack);
                        isChef = true;
                    } else if (stack.getItem() instanceof WaiterLicenseItem) {
                        key = RestaurantKey.get(stack);
                    }
                } catch (Throwable ignored) {
                    continue;
                }
                if (key == null || key.isEmpty()) {
                    continue;
                }
                if (ownerName == null) {
                    try {
                        ownerName = RestaurantKey.getOwnerName(stack);
                    } catch (Throwable ignored) {
                    }
                }
                if (isChef && chef == null) {
                    chef = key;
                }
                if (first == null) {
                    first = key;
                }
            }
            if (first != null) {
                return new License(first, chef, ownerName, now);
            }
        } catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.warn("[餐厅归属] 读取女仆执照失败 maid={}", maid.getUUID(), t);
        }
        return new License(null, null, null, now);
    }

    /**
     * 该女仆<b>厨师执照</b>上的餐厅标识；没有厨师执照时为 null。
     * <p>烹饪请求池只认厨师执照：侍者执照上的同名店不能拿来当烹饪池键。
     */
    public static RestaurantKey chefKeyOf(Level level, EntityMaid maid) {
        License license = licenseOf(level, maid);
        return license == null ? null : license.chefKey;
    }

    /**
     * 女仆执照上的餐厅标识；没有执照或未命名时返回 null。
     * <p>不带 level 时直接扫描（不清缓存，也不读缓存），因为缓存需要世界 tick 做时效判定。
     */
    public static RestaurantKey licenseKey(EntityMaid maid) {
        if (maid == null) {
            return null;
        }
        try {
            License license = scanLicense(maid, 0L);
            LICENSE_CACHE.put(maid.getUUID(), license);
            return license.key;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 打单机登记的店名；不是打单机 / 未登记返回 null。 */
    public static String machineName(Level level, BlockPos machinePos) {
        MachineName snap = machineNameSnapshot(level, machinePos);
        return snap == null ? null : snap.name;
    }

    /** 打单机登记的店主名；拿不到返回 null。 */
    public static String machineOwnerName(Level level, BlockPos machinePos) {
        MachineName snap = machineNameSnapshot(level, machinePos);
        return snap == null ? null : snap.owner;
    }

    /**
     * 打单机店名的<b>原始字符串</b>（不 trim、不做全角空格折叠），专供执照店名同步（D4）使用。
     *
     * <p>与 {@link #machineName} 的区别：这里刻意绕过 {@link #normalize} 和短缓存——方案要求
     * 「原字符串复制不归一化」，且玩家刚用命名牌改完店名就要同步执照，不能读到 20 tick 内的旧值。
     */
    public static String machineNameRaw(Level level, BlockPos machinePos) {
        return readMachineString(level, machinePos, "restaurantName");
    }

    /** 打单机店主名的原始字符串（同样绕过缓存，供店名同步 D4 的 owner 校验）。 */
    public static String machineOwnerRaw(Level level, BlockPos machinePos) {
        return readMachineString(level, machinePos, "restaurantOwner");
    }

    /** 写执照前让本轮店名缓存失效，避免同步后紧接着的派单仍用旧店名判定归属。 */
    public static void invalidateMachineName(Level level, BlockPos machinePos) {
        if (level == null || machinePos == null) {
            return;
        }
        MACHINE_NAME_CACHE.remove(level.dimension().location() + "@" + machinePos.asLong());
    }

    /**
     * 写执照后清女仆执照缓存：缓存只有 40tick，但玩家「同步完马上看派单」时会更跟手。
     * 写执照是极低频操作，直接全清最省事。
     */
    public static void invalidateLicenses() {
        LICENSE_CACHE.clear();
    }

    private static MachineName machineNameSnapshot(Level level, BlockPos machinePos) {
        if (level == null || machinePos == null) {
            return null;
        }
        String key = level.dimension().location() + "@" + machinePos.asLong();
        long now = level.getGameTime();
        MachineName cached = MACHINE_NAME_CACHE.get(key);
        if (cached != null && now - cached.tick < MACHINE_NAME_CACHE_TICKS) {
            return cached;
        }
        MachineName fresh = new MachineName();
        fresh.name = readMachineString(level, machinePos, "restaurantName");
        fresh.owner = readMachineString(level, machinePos, "restaurantOwner");
        fresh.tick = now;
        MACHINE_NAME_CACHE.put(key, fresh);
        return fresh;
    }

    private static String readMachineString(Level level, BlockPos machinePos, String fieldName) {
        if (level == null || machinePos == null) {
            return null;
        }
        try {
            BlockEntity be = level.getBlockEntity(machinePos);
            if (be == null || !be.getClass().getSimpleName().equals("OrderMachineBlockEntity")) {
                return null;
            }
            Field[] fields = machineFields(be.getClass());
            if (fields == null) {
                return null;
            }
            for (Field field : fields) {
                if (!field.getName().equals(fieldName)) {
                    continue;
                }
                Object value = field.get(be);
                if (value instanceof String) {
                    String text = (String) value;
                    return text.isEmpty() ? null : text;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Field[] machineFields(Class<?> clazz) {
        return MACHINE_FIELDS.computeIfAbsent(clazz, c -> {
            try {
                Field name = c.getDeclaredField("restaurantName");
                Field owner = c.getDeclaredField("restaurantOwner");
                name.setAccessible(true);
                owner.setAccessible(true);
                return new Field[]{name, owner};
            } catch (Throwable t) {
                return null;
            }
        });
    }

    /** 店名归一化：去首尾空白，全角空格转半角。 */
    public static String normalize(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim().replace('\u3000', ' ');
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 该女仆是否被允许为这台打单机工作。
     *
     * <p>白名单语义：执照店名缺失、打单机店名缺失、读取异常、店名/店主不一致，全部返回 false。
     * 只有“两边店名完全一致”才放行。
     */
    public static boolean canServe(Level level, EntityMaid maid, BlockPos machinePos) {
        String verdict = scopeVerdict(level, maid, machinePos);
        if (verdict == null) {
            return true;
        }
        rejectLog(level, maid, machinePos, verdict);
        return false;
    }

    /**
     * 诊断用：返回拒绝原因（放行返回 null）。
     * 与 {@link #canServe} 同一判定口径，直接复用，避免两边逻辑漂移。
     */
    public static String scopeVerdict(Level level, EntityMaid maid, BlockPos machinePos) {
        if (maid == null) {
            return "没有女仆";
        }
        if (machinePos == null) {
            return "没有打单机坐标";
        }
        try {
            License license = licenseOf(level, maid);
            if (license == null || license.key == null) {
                return "女仆没有厨师/侍者执照，或执照没写店名";
            }
            String maidName = normalize(license.key.name());
            if (maidName == null) {
                return "执照店名为空";
            }
            String shopName = normalize(machineName(level, machinePos));
            if (shopName == null) {
                return "打单机没有登记店名（或该位置不是打单机/读取失败）";
            }
            if (!maidName.equals(shopName)) {
                return "店名不一致：执照=" + maidName + " 打单机=" + shopName;
            }
            String maidOwner = normalize(license.ownerName);
            String shopOwner = normalize(machineOwnerName(level, machinePos));
            if (maidOwner != null && shopOwner != null && !maidOwner.equals(shopOwner)) {
                return "店主不一致：执照=" + maidOwner + " 打单机=" + shopOwner;
            }
            return null;
        } catch (Throwable t) {
            return "判定异常：" + t.getClass().getSimpleName();
        }
    }

    private static void rejectLog(Level level, EntityMaid maid, BlockPos machinePos, String detail) {
        try {
            long now = level == null ? 0L : level.getGameTime();
            String key = maid.getUUID() + "@" + machinePos.asLong();
            Long last = LAST_REJECT_LOG.get(key);
            if (last != null && now - last < REJECT_LOG_INTERVAL) {
                return;
            }
            LAST_REJECT_LOG.put(key, now);
            // 只有「原因变了」才再记一条：女仆没装执照时这条判定每轮都会跑，按时间打就是刷屏。
            String previous = LAST_REJECT_DETAIL.put(key, detail);
            if (detail.equals(previous)) {
                return;
            }
            if (PerformanceConfig.debugPerformance && LogThrottle.allow("restaurant_scope:" + key, now)) {
                MaidRestaurantBusiness.LOGGER.debug("[餐厅归属] 拒绝派单 maid={} machine={} 原因={}",
                        maid.getName().getString(), machinePos, detail);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 服务器切换存档时清运行期缓存。 */
    public static void clearRuntimeState() {
        LAST_REJECT_LOG.clear();
        LAST_REJECT_DETAIL.clear();
        MACHINE_FIELDS.clear();
        LICENSE_CACHE.clear();
        MACHINE_NAME_CACHE.clear();
    }

    /** 打单机店名/店主名快照（缓存用，null 表示未登记）。 */
    private static final class MachineName {
        String name;
        String owner;
        long tick;
    }
}
