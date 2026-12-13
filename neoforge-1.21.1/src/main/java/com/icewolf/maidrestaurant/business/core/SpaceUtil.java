package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.mastermarisa.maid_restaurant.core.ship.SpaceContext;
import com.mastermarisa.maid_restaurant.core.ship.SpaceSupport;
import com.mastermarisa.maid_restaurant.core.ship.SpaceTracker;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.behavior.BlockPosTracker;
import net.minecraft.world.entity.ai.behavior.PositionTracker;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * 物理结构（sable / 航空学等）上的坐标换算。
 *
 * <p><b>为什么需要这一层</b>：船上的方块（打单机、操作台、冰箱、餐桌…）存在 sable 的
 * <i>plot</i> 里，我们拿到的 {@link BlockPos} 是 <b>逻辑坐标</b>（plot 坐标，跟随船移动），
 * 而女仆/顾客/玩家的 {@code position()} 是 <b>世界坐标</b>（船当前摆在哪）。两者在世界内是同一
 * 套数，一上船就差了整片区块——直接用 {@code maid.distanceToSqr(pos)} 会恒判「太远」，
 * 直接把逻辑坐标写进 {@code WALK_TARGET} 会让女仆朝虚空的 plot 区走。
 *
 * <p><b>约定</b>：本项目内所有持久化、比较、扫描用的 {@link BlockPos} 一律是逻辑坐标；
 * 只有三处需要经过本类换算——① 实体与逻辑坐标的距离/朝向；② 写 {@code WALK_TARGET}；
 * ③ 把物品/特效放到世界里。世界内（无 sable）时 {@link SpaceSupport} 会退回
 * {@code WorldSpaceContext}，所有换算都是恒等，行为与改造前完全一致。
 */
public final class SpaceUtil {

    private SpaceUtil() {}

    /** 实体是否站在物理结构（船）上。 */
    public static boolean onShip(Entity entity) {
        if (entity == null) {
            return false;
        }
        try {
            SpaceContext space = SpaceSupport.of(entity);
            return space != null && space.onShip();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 实体在「目标逻辑坐标所在空间」中的位置；世界内即实体自身坐标。 */
    public static Vec3 posIn(Entity entity, BlockPos logical) {
        if (entity == null || logical == null) {
            return Vec3.ZERO;
        }
        try {
            SpaceContext space = SpaceSupport.of(entity);
            if (space != null) {
                return space.positionIn(logical);
            }
        } catch (Throwable ignored) {
        }
        return entity.position();
    }

    /**
     * 实体到逻辑坐标的平方距离（y 以方块底面为准，沿用本项目原来的口径）。
     *
     * <p><b>为什么统一换算到世界坐标再比</b>：实体坐标一定在世界里，方块坐标可能是 plot。
     * 走 {@code SpaceSupport.of(entity).positionIn()} 要求「实体被 sable 跟踪」——女仆是，
     * 但 OTC 的顾客这类模组实体不一定被跟踪，那时 {@code onShip()} 为 false，
     * {@code positionIn} 会原样返回世界坐标，而目标还是 plot 坐标，距离就全错了。
     * 反过来把<b>目标</b>换算到世界，只依赖 {@link #worldPos(Level, BlockPos)}，与实体是谁无关。
     */
    public static double distSqr(Entity entity, BlockPos logical) {
        if (entity == null || logical == null) {
            return Double.MAX_VALUE;
        }
        Level level = entity.level();
        if (shipUnsupported(level, logical)) {
            return Double.MAX_VALUE;
        }
        BlockPos w = worldPos(level, logical);
        double dx = entity.getX() - (w.getX() + 0.5);
        double dy = entity.getY() - w.getY();
        double dz = entity.getZ() - (w.getZ() + 0.5);
        return dx * dx + dy * dy + dz * dz;
    }

    /** 只算水平距离的平方。 */
    public static double distSqrHorizontal(Entity entity, BlockPos logical) {
        if (entity == null || logical == null) {
            return Double.MAX_VALUE;
        }
        Level level = entity.level();
        if (shipUnsupported(level, logical)) {
            return Double.MAX_VALUE;
        }
        BlockPos w = worldPos(level, logical);
        double dx = entity.getX() - (w.getX() + 0.5);
        double dz = entity.getZ() - (w.getZ() + 0.5);
        return dx * dx + dz * dz;
    }

    /** 该实体是否与这个逻辑坐标处在同一个物理结构里（世界内恒 true）。 */
    public static boolean sameSpace(Entity entity, BlockPos logical) {
        if (entity == null || logical == null) {
            return false;
        }
        try {
            SpaceContext space = SpaceSupport.of(entity);
            if (space == null || !space.onShip()) {
                return true;
            }
            return space.accepts(logical, com.mastermarisa.maid_restaurant.data.zone.ZoneSpace.PLOT);
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** 逻辑坐标 → 世界坐标（取方块中心）。给掉落、粒子、需要世界位置的原版 API 用。 */
    public static Vec3 worldCenter(Entity entity, BlockPos logical) {
        if (logical == null) {
            return Vec3.ZERO;
        }
        try {
            if (entity != null) {
                BlockPos world = SpaceSupport.of(entity).toWorld(logical);
                return new Vec3(world.getX() + 0.5, world.getY() + 0.5, world.getZ() + 0.5);
            }
        } catch (Throwable ignored) {
        }
        return new Vec3(logical.getX() + 0.5, logical.getY() + 0.5, logical.getZ() + 0.5);
    }

    /**
     * 实体自己所在的<b>逻辑坐标</b>（船上 = plot 坐标，世界内 = 自身方块坐标）。
     *
     * <p>需要以「女仆脚下」为中心去找方块（扫区块、找操作台）时用它：
     * {@code maid.blockPosition()} 是世界坐标，在船上会指向船体投影而不是 plot 区。
     */
    public static BlockPos logicPos(Entity entity) {
        if (entity == null) {
            return null;
        }
        try {
            SpaceContext space = SpaceSupport.of(entity);
            if (space != null && space.onShip()) {
                return space.blockPosIn(com.mastermarisa.maid_restaurant.data.zone.ZoneSpace.PLOT);
            }
        } catch (Throwable ignored) {
        }
        return entity.blockPosition();
    }

    /** 逻辑坐标 → 世界坐标的方块位置。 */
    public static BlockPos worldPos(Entity entity, BlockPos logical) {
        if (logical == null) {
            return null;
        }
        try {
            if (entity != null) {
                return SpaceSupport.of(entity).toWorld(logical);
            }
        } catch (Throwable ignored) {
        }
        return logical;
    }

    /**
     * 逻辑坐标 → 世界坐标，<b>不需要实体</b>（扫描实体、掉落物品时用）。
     *
     * <p>世界内原样返回，零开销；在物理结构上交给 OTC 的
     * {@code PhysicalRestaurantCompatApi}——它遍历已注册的 {@code PhysicalRestaurantCompat}，
     * 取第一个真正做过投影的结果。<b>官方 {@code ordertocook-compat} 与第三方
     * {@code otcsablecompat} 注册的是同一个口子</b>，所以这里天然对两者都生效，
     * 不存在「官方要适配、非官方要另写一套」。
     *
     * <p>没有装任何 compat 时不自行投影。OTC 的送餐点、顾客、打单机去重全靠这个投影，
     * 缺了它整条船上的餐厅对 OTC 而言本就不成立，我们再替它补一遍坐标只会掩盖问题。
     * 此时本类整体退化为「不可达」：距离返回 {@link Double#MAX_VALUE}、扫描框为空，
     * 调度什么都选不中，自动化**安静地不启动**，并在日志与聊天栏各留一条说明。
     */
    public static BlockPos worldPos(Level level, BlockPos logical) {
        if (logical == null || !onShip(level, logical)) {
            return logical;
        }
        if (shipUnsupported(level, logical)) {
            return logical;
        }
        try {
            BlockPos world = cn.breezeth.ordertocook.api.PhysicalRestaurantCompatApi
                    .toWorldPosition(level, logical);
            if (world != null && !world.equals(logical)) {
                return world;
            }
        } catch (Throwable ignored) {
        }
        // 装了 compat 但这一格已不在结构里（刚被拆走），原样返回交给调用方判断
        return logical;
    }

    /** 这个逻辑坐标是否位于物理结构（船）上。 */
    public static boolean onShip(Level level, BlockPos logical) {
        if (logical == null) {
            return false;
        }
        try {
            return SpaceSupport.detectSpace(level, logical)
                    == com.mastermarisa.maid_restaurant.data.zone.ZoneSpace.PLOT;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 是否已注册可用的 OTC 物理结构兼容。
     *
     * <p>兼容插件在自身的模组构造器里调 {@code PhysicalRestaurantCompatApi.register}，
     * 早于任何方块 tick，所以一旦为 true 就可以永久缓存。
     */
    public static boolean shipCompatReady() {
        if (compatReady) {
            return true;
        }
        try {
            if (cn.breezeth.ordertocook.api.PhysicalRestaurantCompatApi.hasAvailableCompat()) {
                compatReady = true;
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 方块在船上、但没有任何兼容插件——也就是说 OTC 自己都换算不了这艘船上的坐标。
     *
     * <p>调用方据此把「距离 / 扫描」一律按不可达处理：与其算出一堆错坐标去派单，
     * 不如什么都不做，让玩家去补装兼容。
     */
    public static boolean shipUnsupported(Level level, BlockPos logical) {
        if (!onShip(level, logical) || shipCompatReady()) {
            return false;
        }
        warnShipUnsupported();
        return true;
    }

    private static volatile boolean compatReady;
    private static volatile boolean shipWarned;

    private static void warnShipUnsupported() {
        if (shipWarned) {
            return;
        }
        shipWarned = true;
        com.icewolf.maidrestaurant.business.MaidRestaurantBusiness.LOGGER.warn(
                "[营业中] 打单机位于物理结构（sable / 机械动力：航空学）上，但未安装 OTC 的 Sable 兼容"
                        + "（ordertocook-compat 或 otcsablecompat），船上自动化不会启动。");
    }

    /**
     * 以逻辑坐标为中心的世界 AABB（用于 {@code getEntitiesOfClass} 扫女仆/顾客）。
     *
     * <p>船上但无兼容插件时返回空框：宁可不派单，也不拿 plot 坐标去世界里瞎扫。
     */
    public static net.minecraft.world.phys.AABB worldBox(Level level, BlockPos logicalCenter, double range) {
        if (shipUnsupported(level, logicalCenter)) {
            return EMPTY_BOX;
        }
        return new net.minecraft.world.phys.AABB(worldPos(level, logicalCenter)).inflate(range);
    }

    /** 空框：放在世界之下，任何实体都不可能命中。 */
    private static final net.minecraft.world.phys.AABB EMPTY_BOX =
            new net.minecraft.world.phys.AABB(0.0, -2048.0, 0.0, 0.0, -2048.0, 0.0);

    /** 水平/垂直半径不等时的世界 AABB（对应手写 {@code new AABB(minX..maxZ)} 的老写法）。 */
    public static net.minecraft.world.phys.AABB worldBox(Level level, BlockPos logicalCenter,
                                                          double rangeH, double rangeV) {
        if (shipUnsupported(level, logicalCenter)) {
            return EMPTY_BOX;
        }
        BlockPos c = worldPos(level, logicalCenter);
        return new net.minecraft.world.phys.AABB(
                c.getX() - rangeH, c.getY() - rangeV, c.getZ() - rangeH,
                c.getX() + rangeH, c.getY() + rangeV, c.getZ() + rangeH);
    }

    /**
     * 给逻辑坐标包一个 {@link PositionTracker}，供 {@code WALK_TARGET} / {@code LOOK_TARGET} 使用。
     *
     * <p>女仆用本体的 {@link SpaceTracker}：它 {@code currentPosition()} 返回换算后的世界坐标
     * （女仆朝真实位置走），{@code currentBlockPosition()} 仍返回逻辑坐标（便于我们反查目标）。
     */
    public static PositionTracker trackerOf(Entity entity, BlockPos logical) {
        if (entity instanceof EntityMaid maid) {
            try {
                return new SpaceTracker(maid, logical);
            } catch (Throwable ignored) {
            }
        }
        return new BlockPosTracker(logical);
    }

    /** 把女仆的走路目标设成这个逻辑坐标（替代裸 {@code new WalkTarget(pos, ...)}）。 */
    public static void setWalkTarget(EntityMaid maid, BlockPos logical, float speed, int closeDistance) {
        if (maid == null || logical == null) {
            return;
        }
        maid.getBrain().setMemory(MemoryModuleType.WALK_TARGET,
                new WalkTarget(trackerOf(maid, logical), speed, closeDistance));
    }

    /** 把物品丢在世界里的「逻辑坐标对应的世界位置」，而不是丢在 plot 区。 */
    public static void drop(Level level, Entity context, BlockPos logical, ItemStack stack) {
        if (level == null || stack == null || stack.isEmpty()) {
            return;
        }
        Vec3 at = worldCenter(context, logical);
        net.minecraft.world.Containers.dropItemStack(level, at.x, at.y, at.z, stack);
    }
}
