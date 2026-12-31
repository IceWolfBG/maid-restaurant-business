package com.icewolf.maidrestaurant.business.client;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;

/**
 * 客户端端盘状态缓存（由 {@code MaidCarrySyncPacket} 写入）。
 * 按实体 id 记录正在端盘配送的女仆；另缓存每个模型是否小身形（由渲染层按实际头顶高度判定一次）。
 */
public final class MaidCarryClientState {
    private static final Set<Integer> CARRYING = ConcurrentHashMap.newKeySet();
    private static final Map<String, Boolean> SMALL_MODEL = new ConcurrentHashMap<>();
    private static final Map<String, Float> HEAD_TOP_WORLD = new ConcurrentHashMap<>();

    private MaidCarryClientState() {}

    public static void set(int entityId, boolean carrying) {
        if (carrying) {
            CARRYING.add(entityId);
        } else {
            CARRYING.remove(entityId);
        }
    }

    public static boolean isCarrying(Entity entity) {
        return entity != null && CARRYING.contains(entity.getId());
    }

    public static void clearAll() {
        CARRYING.clear();
        HEAD_TOP_WORLD.clear();
    }

    /** 清理已不存在 / 已不是女仆的实体 id，避免实体 id 复用造成误显示。 */
    public static void prune(Level level) {
        if (level == null) {
            clearAll();
            return;
        }
        CARRYING.removeIf(id -> !(level.getEntity(id) instanceof EntityMaid));
    }

    public static void cacheSmallModel(String modelId, boolean small) {
        if (modelId != null && !modelId.isEmpty()) {
            SMALL_MODEL.put(modelId, small);
        }
    }

    /** 返回 null 表示该模型还没有量过头顶高度。 */
    public static Boolean getSmallModel(String modelId) {
        return modelId == null ? null : SMALL_MODEL.get(modelId);
    }

    /** 缓存模型头部最高点的世界高度（方块）。 */
    public static void cacheHeadTopWorldY(String modelId, float worldY) {
        if (modelId != null && !modelId.isEmpty() && worldY > 0F) {
            HEAD_TOP_WORLD.put(modelId, worldY);
        }
    }

    /** 返回 null 表示该模型还没有量过头顶高度。 */
    public static Float getHeadTopWorldY(String modelId) {
        return modelId == null ? null : HEAD_TOP_WORLD.get(modelId);
    }
}
