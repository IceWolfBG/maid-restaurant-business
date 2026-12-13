package com.icewolf.maidrestaurant.business.client.render;

import net.minecraft.world.phys.Vec3;

/**
 * 逐帧向目标插值的坐标缓存，对齐女仆餐厅本体 {@code client/render/Vec3CacheHolder}。
 *
 * <p>用于「选区框在换方块时滑过去」的效果：每帧只向目标推进一段固定比例，
 * 而不是直接跳过去。距离过远（换维度、传送、菜单刚拿出来）时直接吸附，
 * 否则会看到框从上一个位置飞越半个世界。
 */
public final class LerpVec {

    private Vec3 cache;

    /** 逐帧插值；第一帧或距离超过 {@code snapDistance} 时直接吸附。 */
    public Vec3 lerpTo(Vec3 target, double t, double snapDistance) {
        if (cache == null || cache.distanceToSqr(target) > snapDistance * snapDistance) {
            cache = target;
        } else {
            cache = new Vec3(
                    cache.x + (target.x - cache.x) * t,
                    cache.y + (target.y - cache.y) * t,
                    cache.z + (target.z - cache.z) * t);
        }
        return cache;
    }

    /** 清空，下次调用重新吸附。 */
    public void reset() {
        cache = null;
    }
}
