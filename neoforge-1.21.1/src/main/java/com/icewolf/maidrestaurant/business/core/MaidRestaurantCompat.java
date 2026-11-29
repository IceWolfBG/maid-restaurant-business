package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.mastermarisa.maid_restaurant.core.request.CookingRequestBus;
import com.mastermarisa.maid_restaurant.core.request.RequestBus;
import com.mastermarisa.maid_restaurant.core.request.RequestPool;
import com.mastermarisa.maid_restaurant.core.request.ServingRequestBus;
import com.mastermarisa.maid_restaurant.data.restaurant.RestaurantKey;
import com.mastermarisa.maid_restaurant.maid.behavior.TargetType;
import com.mastermarisa.maid_restaurant.uitls.BlockUsageUtil;
import com.mastermarisa.maid_restaurant.uitls.MemoryUtil;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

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
        for (RestaurantKey key : poolKeys(bus)) {
            try {
                bus.release(key, maid);
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean hasClaimed(RequestBus<?> bus, EntityMaid maid) {
        for (RestaurantKey key : poolKeys(bus)) {
            try {
                if (bus.getClaimed(key, maid) != null) return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /** {@code RequestBus.pools} 是 protected，无公开的 key 枚举入口，只能反射读取一次。 */
    @SuppressWarnings("unchecked")
    private static List<RestaurantKey> poolKeys(RequestBus<?> bus) {
        List<RestaurantKey> keys = new ArrayList<RestaurantKey>();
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
                    if (k instanceof RestaurantKey rk) keys.add(rk);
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

    /** 该女仆是否处于本体定义的某个烹饪相位（默认只看 EXECUTE_COOK_STEP = 真正下锅）。 */
    public static boolean isCookingPhase(EntityMaid maid) {
        if (maid == null) return false;
        try {
            return MemoryUtil.isTarget(maid, TargetType.EXECUTE_COOK_STEP);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 释放该女仆对所有方块的占用（等价于旧 {@code BlockUsageManager.removeUser}）。 */
    public static void releaseBlockUsage(EntityMaid maid) {
        if (maid == null) return;
        try {
            Field mapField = BlockUsageUtil.class.getDeclaredField("map");
            mapField.setAccessible(true);
            Object value = mapField.get(null);
            if (!(value instanceof Map<?, ?> map)) return;
            List<Object> keys = new ArrayList<Object>(map.keySet());
            for (Object k : keys) {
                if (k instanceof Long posLong) {
                    try {
                        BlockUsageUtil.remove(BlockPos.of(posLong), maid.getUUID());
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
