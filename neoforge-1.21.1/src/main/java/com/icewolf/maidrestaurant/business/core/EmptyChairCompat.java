package com.icewolf.maidrestaurant.business.core;

import com.icewolf.maidrestaurant.business.util.Diag;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

/**
 * OTC 空椅查询兼容层。
 *
 * <p>厨师从打单机抽单那一刻会给订单刷顾客（对齐 OTC {@code OrderSlot#onTake}），
 * 没有空椅时顾客无处落座，做好的菜就没有交付对象。这里直接复用 OTC 自己的
 * {@code OrderNpcManager.findEmptyChair} 判定（到店顾客刷新的同款判定），
 * 不自己扫椅子，避免两边口径不一致。</p>
 *
 * <p>该方法在 OTC 中是包私有；Forge / NeoForge / Connector(Fabric) 三个 jar
 * 方法名都保留明文且参数个数一致（Fabric 版参数类型是 intermediary 名，运行时
 * 由 Connector 重映射），因此按「方法名 + static + 参数个数」匹配，返回值只判
 * 是否为 {@code null}，不做类型强转。</p>
 *
 * <p>{@code findEmptyChair} 只读方块与实体 AABB（半径 24、垂直 ±8），代价较高，
 * 故按机器做 200tick（10s）缓存，对齐 OTC 自身 hasChairAround 的缓存节奏。
 * OTC 未安装或反射失败时返回 {@code true}（不拦），避免锁死自动接单。</p>
 */
public final class EmptyChairCompat {

    private static final String OTC_NPC_MANAGER = "cn.breezeth.ordertocook.core.OrderNpcManager";
    private static final String FIND_EMPTY_CHAIR = "findEmptyChair";
    private static final long CACHE_TICKS = 200L;

    // key = dim@machineLong
    private static final Map<String, Boolean> CACHE = new HashMap<>();
    private static final Map<String, Long> CACHE_TICK = new HashMap<>();
    private static volatile Method cachedMethod;
    private static volatile boolean probed;

    private EmptyChairCompat() {
    }

    /** 服务器启动时清空（与 OrderFetchBridge.clearRuntimeState 一起调用）。 */
    public static void clearRuntimeState() {
        CACHE.clear();
        CACHE_TICK.clear();
        cachedMethod = null;
        probed = false;
    }

    /** 有空椅（或无法判定）返回 true；明确无空椅返回 false。 */
    public static boolean hasEmptyChair(ServerLevel level, BlockPos machine) {
        if (level == null || machine == null || level.isClientSide) {
            return true;
        }
        String key = level.dimension().location() + "@" + machine.asLong();
        long now = level.getGameTime();
        Boolean cached = CACHE.get(key);
        Long last = CACHE_TICK.get(key);
        if (cached != null && last != null && now - last < CACHE_TICKS) {
            return cached;
        }
        boolean result = query(level, machine);
        CACHE.put(key, result);
        CACHE_TICK.put(key, now);
        return result;
    }

    private static boolean query(ServerLevel level, BlockPos machine) {
        if (!probed) {
            probe();
        }
        Method m = cachedMethod;
        if (m == null) {
            // OTC 未安装 / 没有该方法：永久跳过，不拦自动接单，也不再重复反射
            return true;
        }
        try {
            // 只判 null，不转型：Connector(Fabric) 下返回类型可能是 intermediary 名
            return m.invoke(null, level, machine) != null;
        } catch (Throwable t) {
            Diag.warnEvery("fetch.empty_chair.reflect", CACHE_TICKS,
                    "OTC 空椅判定失败，本次不拦: {}", t.toString());
            return true;
        }
    }

    /** 一次性探测 OTC 的 findEmptyChair；找不到就记下「没有」，之后不再反射。 */
    private static void probe() {
        probed = true;
        try {
            Class<?> cls = Class.forName(OTC_NPC_MANAGER);
            for (Method candidate : cls.getDeclaredMethods()) {
                if (FIND_EMPTY_CHAIR.equals(candidate.getName())
                        && Modifier.isStatic(candidate.getModifiers())
                        && candidate.getParameterCount() == 2) {
                    candidate.setAccessible(true);
                    cachedMethod = candidate;
                    return;
                }
            }
            Diag.info("fetch.empty_chair.method", "OTC 无 findEmptyChair，空椅检查跳过");
        } catch (ClassNotFoundException | NoClassDefFoundError e) {
            Diag.info("fetch.empty_chair.absent", "OTC 未安装，空椅检查跳过");
        } catch (Throwable t) {
            Diag.warn("fetch.empty_chair.probe", "OTC 空椅方法探测失败，空椅检查跳过: {}", t.toString());
        }
    }
}
