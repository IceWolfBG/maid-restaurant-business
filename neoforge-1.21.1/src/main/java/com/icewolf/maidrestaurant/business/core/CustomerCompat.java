package com.icewolf.maidrestaurant.business.core;

import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import com.icewolf.maidrestaurant.business.util.Diag;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;

/**
 * 顾客兼容工具类
 * 支持 CustomerEntity（普通顾客）和车万女仆实体（当启用了车万女仆顾客兼容时）
 * 通过命令标签（otc_npc, otc_order:xxx）来识别顾客
 */
public class CustomerCompat {

    private static final String TAG_NPC = "otc_npc";
    private static final String TAG_WALKIN = "otc_walkin";
    private static final String TAG_ORDER_PREFIX = "otc_order:";
    private static final String TAG_TOUHOU_COMPLETION_ORDER_PREFIX = "otc_touhou_completion_order:";

    // 反射 Method 缓存：送餐阶段每 tick 对范围内大量生物调用，避免每次 getMethod + 抛异常的开销
    private static final Map<String, Method> METHOD_CACHE = new ConcurrentHashMap<>();
    private static final Set<String> METHOD_MISSING = ConcurrentHashMap.newKeySet();
    // "找不到顾客"日志节流：同一订单/顾客只在第一次未找到时 WARN，避免送餐阶段每 tick 刷屏
    private static final Set<String> WARNED_MISSING_BY_ORDER = ConcurrentHashMap.newKeySet();

    /** 按"具体类#方法名"缓存无参反射方法；确认不存在的方法也记录，避免反复抛 NoSuchMethodException。 */
    private static Method resolveMethod(Class<?> clazz, String name) {
        if (clazz == null || name == null) return null;
        String key = clazz.getName() + "#" + name;
        Method cached = METHOD_CACHE.get(key);
        if (cached != null) return cached;
        if (METHOD_MISSING.contains(key)) return null;
        try {
            Method m = clazz.getMethod(name);
            METHOD_CACHE.put(key, m);
            return m;
        } catch (NoSuchMethodException e) {
            METHOD_MISSING.add(key);
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 检查实体是否有指定的订单标签
     * 支持普通顾客（otc_order:xxx）和车万女仆顾客（otc_touhou_completion_order:xxx）
     */
    public static boolean hasOrderTag(Entity entity, String orderId) {
        if (entity == null) return false;
        String orderTag = TAG_ORDER_PREFIX + orderId;
        String touhouOrderTag = TAG_TOUHOU_COMPLETION_ORDER_PREFIX + orderId;
        if (hasCommandTag(entity, orderTag) || hasCommandTag(entity, touhouOrderTag)) return true;
        // 检查坐骑
        Entity vehicle = entity.getVehicle();
        if (vehicle != null && (hasCommandTag(vehicle, orderTag) || hasCommandTag(vehicle, touhouOrderTag))) return true;
        // 检查乘客（直接遍历乘客；旧代码 entity.hasPassenger(entity) 恒为 false，导致该分支永不执行）
        for (Entity passenger : entity.getPassengers()) {
            if (hasCommandTag(passenger, orderTag) || hasCommandTag(passenger, touhouOrderTag)) return true;
        }
        return false;
    }

    /**
     * 通过反射检查实体是否有指定的命令标签
     * 兼容 Forge/NeoForge（getTags）和 Fabric（getCommandTags）
     */
    public static boolean hasCommandTag(Entity entity, String tag) {
        if (entity == null) return false;
        // 先尝试 getTags()（Forge/NeoForge版本）
        try {
            if (entity.getTags().contains(tag)) return true;
        } catch (Exception e) {
            // 忽略
        }
        // 再尝试 getCommandTags()（Fabric版本，通过反射，结果已缓存）
        try {
            Method method = resolveMethod(entity.getClass(), "getCommandTags");
            if (method != null) {
                Object result = method.invoke(entity);
                if (result instanceof java.util.Collection) {
                    if (((java.util.Collection<?>) result).contains(tag)) return true;
                }
            }
        } catch (Exception e) {
            // 方法不存在，忽略
        }
        return false;
    }

    /**
     * 获取顾客ID
     * 对于 CustomerEntity，使用 getCustomerId()
     * 对于车万女仆，尝试从NBT或其他方式获取
     */
    public static String getCustomerId(LivingEntity customer) {
        if (customer == null) return "";
        // 尝试调用 getCustomerId() 方法
        try {
            Method method = resolveMethod(customer.getClass(), "getCustomerId");
            if (method != null) {
                Object result = method.invoke(customer);
                if (result instanceof String) {
                    return (String) result;
                }
            }
        } catch (Exception e) {
            // 方法不存在，忽略
        }
        // 回退：使用实体的UUID字符串
        return customer.getStringUUID();
    }

    /**
     * 判断顾客是否坐在椅子上
     * 对于 CustomerEntity，使用 isChairCustomer()
     * 对于其他实体，检查坐骑是否是 SeatEntity 或椅子
     */
    public static boolean isChairCustomer(LivingEntity customer) {
        if (customer == null) return false;
        // 尝试调用 isChairCustomer() 方法
        try {
            Method method = resolveMethod(customer.getClass(), "isChairCustomer");
            if (method != null) {
                Object result = method.invoke(customer);
                if (result instanceof Boolean) {
                    return (Boolean) result;
                }
            }
        } catch (Exception e) {
            // 方法不存在，忽略
        }
        // 回退：检查坐骑
        Entity vehicle = customer.getVehicle();
        return vehicle != null;
    }

    /**
     * 判断顾客是否正在吃东西
     * 对于 CustomerEntity，使用 isEatingActionActive()
     * 对于其他实体，检查是否正在使用物品
     */
    public static boolean isEatingActionActive(LivingEntity customer) {
        if (customer == null) return false;
        // 尝试调用 isEatingActionActive() 方法
        try {
            Method method = resolveMethod(customer.getClass(), "isEatingActionActive");
            if (method != null) {
                Object result = method.invoke(customer);
                if (result instanceof Boolean) {
                    return (Boolean) result;
                }
            }
        } catch (Exception e) {
            // 方法不存在，忽略
        }
        // 回退：检查是否正在使用物品
        return customer.isUsingItem();
    }

    /**
     * 该实体是不是 OTC 管理的顾客。
     *
     * <p>只认 OTC 自己打的标签（{@code otc_npc} 普通/车万女仆顾客、{@code otc_walkin} 走进来的顾客），
     * 与 OTC 内部 {@code OrderNpcManager} 的筛选口径一致。
     */
    public static boolean isOtcCustomer(Entity entity) {
        return hasCommandTag(entity, TAG_NPC) || hasCommandTag(entity, TAG_WALKIN);
    }

    /** 同一订单/顾客只告警一次；集合超过 512 条就整体清掉，避免长期运行无限增长。 */
    private static boolean shouldWarnMissing(String key) {
        if (WARNED_MISSING_BY_ORDER.size() > 512) {
            WARNED_MISSING_BY_ORDER.clear();
        }
        return WARNED_MISSING_BY_ORDER.add(key);
    }

    /** 诊断用：把范围内所有 OTC 顾客的名字、是否坐着、标签列出来（最多 5 个）。 */
    private static String describeNearbyNpcs(Level level, BlockPos center, double range) {
        try {
            List<LivingEntity> npcs = level.getEntitiesOfClass(LivingEntity.class,
                    SpaceUtil.worldBox(level, center, range), c -> c.isAlive() && isOtcCustomer(c));
            if (npcs.isEmpty()) return "无";
            StringBuilder sb = new StringBuilder();
            int shown = 0;
            for (LivingEntity c : npcs) {
                if (shown >= 5) {
                    sb.append(" …共").append(npcs.size()).append("个");
                    break;
                }
                if (shown > 0) sb.append(' ');
                sb.append('[').append(c.getName().getString())
                        .append(" chair=").append(isChairCustomer(c))
                        .append(" tags=").append(c.getTags()).append(']');
                shown++;
            }
            return sb.toString();
        } catch (Throwable t) {
            return "读取失败:" + t;
        }
    }

    /**
     * 查找指定订单ID的顾客。
     *
     * <p><b>判定口径必须与 OTC 官方 {@code OrderNpcManager.isNpcForOrder} 一致：只看订单标签
     * （实体本体 / 坐骑 / 乘客上的 {@code otc_order:<id>}），不要求顾客正坐着。</b>
     *
     * <p>历史坑（0.3.2 之前"配送时找不到顾客"）：旧实现多加了 {@code isChairCustomer(c)} 过滤。
     * 普通顾客 {@code CustomerEntity#isChairCustomer()} 是 {@code getVehicle() instanceof SeatEntity}，
     * 而车万女仆顾客的坐姿是 {@code setInSittingPose}——OTC 会让她吃东西时下座
     * （{@code standMaidOnChairForEating}），也可能压根没骑 SeatEntity。这时 vehicle 为 null，
     * 我们判定"没有顾客"，但 OTC 侧订单、餐盘、顾客全都在，于是表现为
     * "能自动接单、能做菜，女仆端着盘子走到一半说找不到顾客"。
     *
     * <p>椅子顾客仍然优先返回（同一订单理论上只有一个，这里只是防御）。
     */
    public static LivingEntity findCustomerByOrderId(Level level, BlockPos center, String orderId, double range) {
        if (level == null || center == null || orderId == null || orderId.isEmpty()) return null;
        AABB area = SpaceUtil.worldBox(level, center, range);

        List<LivingEntity> customers = level.getEntitiesOfClass(LivingEntity.class, area,
            c -> c.isAlive() && hasOrderTag(c, orderId));
        if (customers.isEmpty()) {
            // 没有找到匹配订单的顾客时返回 null，绝不能回退为"任意一个顾客"，
            // 否则会把订单 A 的餐错误配送给顾客 B 并错误结算。
            if (shouldWarnMissing(orderId)) {
                // "顾客吃完离场后女仆才端到"属正常分支，所以 1 分钟最多一条 WARN；
                // 但必须是 WARN —— 之前用 flow，默认静默等于零线索。
                Diag.warnEvery("customer.missing_order", 1200L,
                        "[找不到顾客] 订单 {} 在 {} 周围{}格内没有匹配顾客；附近 otc 顾客: {}",
                        orderId, center, (int) range, describeNearbyNpcs(level, center, range));
            }
            return null;
        }
        // 找到了，清除该订单的未找到标记
        WARNED_MISSING_BY_ORDER.remove(orderId);
        for (LivingEntity c : customers) {
            if (isChairCustomer(c)) return c;
        }
        return customers.get(0);
    }

    /**
     * 查找指定顾客的顾客。
     *
     * <p>{@code customerId} 优先按<b>实体 UUID</b> 匹配（送餐发起时写入的就是它，跨顾客类型都稳定），
     * 再退回按 OTC 的 {@code getCustomerId()} 匹配（兼容旧版本写在存档里的 id）。
     * 候选集同样放宽到"所有活着的 OTC 顾客"，不再要求坐着——原因见
     * {@link #findCustomerByOrderId}。
     */
    public static LivingEntity findCustomerById(Level level, BlockPos center, String customerId, double range) {
        if (level == null || center == null) return null;
        AABB area = SpaceUtil.worldBox(level, center, range);
        // 候选集不做任何标签/姿态过滤：UUID 是唯一身份，按它找绝不会认错人。
        List<LivingEntity> all = level.getEntitiesOfClass(LivingEntity.class, area, LivingEntity::isAlive);
        if (customerId != null && !customerId.isEmpty()) {
            for (LivingEntity c : all) {
                if (customerId.equals(c.getUUID().toString())) {
                    return c;
                }
            }
            // 兼容旧存档：那时写的是 OTC 的 customer.id，只有 OTC 顾客才认得出
            LivingEntity fallback = null;
            for (LivingEntity c : all) {
                if (!isOtcCustomer(c)) continue;
                if (customerId.equals(getCustomerId(c))) {
                    if (isChairCustomer(c)) return c;
                    if (fallback == null) fallback = c;
                }
            }
            if (fallback != null) return fallback;
            // 没有找到匹配ID的顾客时返回 null，不回退为第一个顾客，避免送错人
            if (shouldWarnMissing(customerId)) {
                Diag.warnEvery("customer.missing_id", 1200L,
                        "[找不到顾客] 顾客 {} 在 {} 周围{}格内没有匹配实体；附近 otc 顾客: {}",
                        customerId, center, (int) range, describeNearbyNpcs(level, center, range));
            }
            return null;
        }
        for (LivingEntity c : all) {
            if (isOtcCustomer(c) && isChairCustomer(c)) return c;
        }
        for (LivingEntity c : all) {
            if (isOtcCustomer(c)) return c;
        }
        return null;
    }
}

