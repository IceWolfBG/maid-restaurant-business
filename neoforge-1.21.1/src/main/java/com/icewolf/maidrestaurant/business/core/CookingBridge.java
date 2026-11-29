package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.wrapper.InvWrapper;

/**
 * 烹饪调度桥（0.3.0 P1 骨架版）
 *
 * <p>重置背景：0.2.x 的厨师链深度依赖女仆餐厅 0.2.x 的 {@code CookRequest / RequestManager /
 * CookRequestHandler / WorldCookRequestPool / StackPredicate / ICookTask}，这些类型在 0.5.x 已整体消失，
 * 改由 {@code CookingRequestBus / CookingRequest / RecipeNode / ICookCapability} 承载。语义差异过大，
 * 无法做等价替换，因此 P1 阶段先把旧厨师链整体摘除，只保留：
 * <ul>
 *   <li>外部（BusinessManager / RuntimeState）需要的 4 个入口，保证上层编译与 tick 链路不断；</li>
 *   <li>与旧请求体系无关、且已验证可用的「成品落点」工具（操作台 / 冰箱）。</li>
 * </ul>
 *
 * <p>新调度层（相位机、账本、取消闸门、OTC 事件驱动）将在 P2/P3 基于 0.5.x 公开 API 重写，
 * 届时直接复用本类的 {@link #depositMaidFoodToNearbyFridges} 等落点工具。
 *
 * <p><b>冰箱可写</b>：OTC 的 {@code RefrigeratorBlockEntity} 不实现 Container、也没有
 * ItemHandler capability，但内部持有 {@code private final RefrigeratorContainer upperContainer/lowerContainer}
 * （1.20.1 与 1.21.1 字段名一致，均实现 {@code Container}，堆叠上限 128、只收食物）。
 * 反射取这两个字段再包成 {@code InvWrapper} 即可写入——这是 0.2.x 已验证的通路，不是新增风险。
 */
public class CookingBridge {

    /** 冰箱位置扫描结果的短期缓存，避免操作台满时每轮都做一次 24 格球形扫描 */
    private static final class FridgeCache {
        long gameTime;
        final List<BlockPos> positions = new ArrayList<BlockPos>();
    }

    private static final Map<String, FridgeCache> fridgeScanCache = new ConcurrentHashMap<String, FridgeCache>();
    private static final Map<Class<?>, java.lang.reflect.Field[]> fridgeFieldCache = new ConcurrentHashMap<Class<?>, java.lang.reflect.Field[]>();

    private CookingBridge() {
    }

    // ==================== 外部入口（P1 空实现） ====================

    /**
     * 每 tick 的烹饪调度入口。P1 空实现：旧厨师链已摘除，新调度层待 P3 接入。
     */
    public static void tickCooking(ServerLevel level, BusinessManager manager) {
        // P3 第一步：把 OTC 订单缺的菜翻译成 CookingRequest 入池，交给本体厨师现做。
        CookingDispatcher.tick(level, manager);
    }

    /**
     * 服务器启动 / 切换存档时清空运行期缓存。
     */
    public static void clearRuntimeState() {
        fridgeScanCache.clear();
        CookingDispatcher.clearRuntimeState();
    }

    // ==================== 成品落点工具（保留，P3 复用） ====================

    /**
     * 返回操作台 24 格球形范围内、OTC 打包时能取到的冰箱位置（由近到远）。
     * 半径必须与 OTC {@code TakeoutBoxBlockEntity} 硬编码的 24 严格一致；
     * 结果按「维度 + 操作台」缓存 60 tick（冰箱是静态方块）。
     */
    public static List<BlockPos> nearbyFridgePositions(net.minecraft.world.level.Level level, BlockPos origin) {
        String key = level.dimension().location().toString() + "@" + origin.asLong();
        long now = level.getGameTime();
        FridgeCache cached = fridgeScanCache.get(key);
        if (cached != null && now - cached.gameTime < 60L) {
            return cached.positions;
        }
        List<BlockPos> positions = new ArrayList<BlockPos>();
        int radius = 24;
        int radiusSq = radius * radius;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = -radius; dy <= radius; ++dy) {
            for (int dx = -radius; dx <= radius; ++dx) {
                for (int dz = -radius; dz <= radius; ++dz) {
                    if (dx * dx + dy * dy + dz * dz > radiusSq) continue;
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    // 半径 24 的球体约 5.8 万格，绝大多数是空气/无 BE 方块：先挡掉再去查方块实体。
                    net.minecraft.world.level.block.state.BlockState state = level.getBlockState(cursor);
                    if (state.isAir() || !state.hasBlockEntity()) continue;
                    BlockEntity fbe = level.getBlockEntity(cursor);
                    if (fbe != null && fbe.getClass().getSimpleName().equals("RefrigeratorBlockEntity")) {
                        positions.add(cursor.immutable());
                    }
                }
            }
        }
        positions.sort(java.util.Comparator.comparingLong(p -> {
            long dx = p.getX() - origin.getX();
            long dy = p.getY() - origin.getY();
            long dz = p.getZ() - origin.getZ();
            return dx * dx + dy * dy + dz * dz;
        }));
        FridgeCache fresh = new FridgeCache();
        fresh.gameTime = now;
        fresh.positions.addAll(positions);
        fridgeScanCache.put(key, fresh);
        return positions;
    }

    /**
     * 反射拿到一台冰箱的 upper / lower 两个 Container，包成 IItemHandler（先 upper 后 lower）；
     * 反射字段按 Class 缓存，失败返回 null（不抛）。
     */
    public static IItemHandler[] fridgeHandlers(net.minecraft.world.level.Level level, BlockPos pos) {
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null || !be.getClass().getSimpleName().equals("RefrigeratorBlockEntity")) return null;
        java.lang.reflect.Field[] fields = fridgeFieldCache.computeIfAbsent(be.getClass(), clz -> {
            try {
                java.lang.reflect.Field upper = clz.getDeclaredField("upperContainer");
                java.lang.reflect.Field lower = clz.getDeclaredField("lowerContainer");
                upper.setAccessible(true);
                lower.setAccessible(true);
                return new java.lang.reflect.Field[]{upper, lower};
            } catch (Throwable t) {
                return null;
            }
        });
        if (fields == null) return null;
        try {
            List<IItemHandler> out = new ArrayList<IItemHandler>(2);
            for (java.lang.reflect.Field field : fields) {
                Object containerObj = field.get(be);
                if (containerObj instanceof net.minecraft.world.Container) {
                    out.add(new InvWrapper((net.minecraft.world.Container) containerObj));
                }
            }
            return out.toArray(new IItemHandler[0]);
        } catch (Throwable t) {
            return null;
        }
    }

    /** simulate：某物品栏是否还能收下至少 1 个 probe（不实际移动） */
    public static boolean handlerCanAccept(IItemHandler handler, ItemStack probe) {
        if (handler == null || probe == null || probe.isEmpty()) return false;
        for (int slot = 0; slot < handler.getSlots(); ++slot) {
            ItemStack leftover = handler.insertItem(slot, probe.copy(), true);
            if (leftover.isEmpty()) return true;
        }
        return false;
    }

    /**
     * 备菜前置可行性：操作台成品格，或其 24 格内任一冰箱，是否还能收下至少 1 个指定成品。
     * 都放不下时返回 false，调用方据此跳过、避免女仆跑到操作台空转。
     * 拿不到物品实例或检测异常时返回 true（不拦截，宁可多试也不误卡）。
     */
    public static boolean canDepositPrepFood(net.minecraft.world.level.Level level, BlockPos counterPos, String itemId) {
        try {
            ResourceLocation rl = ResourceLocation.tryParse(itemId);
            Item item = rl == null ? null : BuiltInRegistries.ITEM.get(rl);
            if (item == null) return true;
            ItemStack probe = new ItemStack(item, 1);
            BlockEntity be = level.getBlockEntity(counterPos);
            IItemHandler counterInv = be != null ? OrderBridge.getItemHandler(be) : null;
            if (handlerCanAccept(counterInv, probe)) return true;
            for (BlockPos fp : nearbyFridgePositions(level, counterPos)) {
                IItemHandler[] handlers = fridgeHandlers(level, fp);
                if (handlers == null) continue;
                for (IItemHandler handler : handlers) {
                    if (handlerCanAccept(handler, probe)) return true;
                }
            }
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * 备菜兜底：操作台成品格放不下时，把女仆背包里的成品转入操作台 24 格球形范围内、
     * OTC 打包时能取到的冰箱。女仆不额外寻路，仍在操作台旁操作。
     *
     * @return 实际转入冰箱的数量；没有冰箱 / 冰箱也满 / OTC 字段改名 时返回 0（成品留在女仆背包，不卡死）
     */
    public static int depositMaidFoodToNearbyFridges(net.minecraft.world.level.Level level, BlockPos origin, EntityMaid maid,
                                                     String itemId, int amount) {
        if (amount <= 0) {
            return 0;
        }
        int total = 0;
        try {
            for (BlockPos fp : nearbyFridgePositions(level, origin)) {
                if (total >= amount) break;
                IItemHandler[] handlers = fridgeHandlers(level, fp);
                if (handlers == null) continue;
                for (IItemHandler fridgeHandler : handlers) {
                    if (total >= amount) break;
                    try {
                        int moved = MaidUtils.transferFromMaid(maid, itemId, amount - total, fridgeHandler);
                        total += moved;
                    } catch (Throwable t) {
                        // 单台冰箱写入失败不影响其它落点
                    }
                }
            }
        } catch (Throwable t) {
            // 落点整体异常时降级为「留在女仆背包」，不打断调用方流程
        }
        return total;
    }
}
