package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.core.ModConstants;
import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import com.icewolf.maidrestaurant.business.util.Diag;
import com.icewolf.maidrestaurant.business.util.ItemStackUtils;
import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerContainerEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * 玩家在操作台界面手动点击「打包 / 装盘」时的交付快照补写。
 *
 * <p>女仆打包走 {@link PackagingBridge#executePack}，会先调用 {@link DeliverySnapshot#capture}
 * 并把真实物品栈与玩家包裹标记写进产物；玩家手动打包走 OTC 的 {@code TakeoutBoxScreenHandler}
 * 按钮 → {@code TakeoutBoxBlockEntity.tryPackOrder / tryPlateOrder}，绕过了 MRB 的这条路径：
 * <ul>
 *   <li>装盘（堂食）：OTC 把整份订单 NBT 复制给餐盘，但订单上从来没有快照，拆包/开盖只能按物品 id 重建，
 *       森罗品质、烟火气、酿造等级等全部丢失；</li>
 *   <li>打包（外卖）：OTC 只把白名单字段抄给外卖袋，连 FoodList、PlayerOrder、PlayerPackage、送餐点都丢了，
 *       后续既认不出是玩家订单，也没有快照。</li>
 * </ul>
 *
 * <p>修复思路（不写 Mixin，Connector 下同样生效）：
 * <ol>
 *   <li>玩家打开操作台界面且槽 0 是玩家订单时，内存里跟踪一份该订单的完整 NBT + 每 tick 重新只读模拟的
 *       {@code MRB_Stacks}（不改订单本身，避免干扰女仆打包/客户端同步）；</li>
 *   <li>界面关闭（{@code PlayerContainerEvent.Close}，OTC 在放置产物后才关界面）或玩家已不在操作台界面
 *       （每 tick 轮询兜底）时，检查操作台上方的产物（方块实体，或被占位时掉出的物品实体），
 *       若其 OrderId 与记录一致且还缺快照/玩家包裹标记，就把记录的订单 NBT 合并进去并推进托管为「已打包」。</li>
 * </ol>
 * 只对 {@code PlayerOrder} 订单生效，普通 OTC 订单与女仆打包产物（已带快照）完全不受影响。
 */
@EventBusSubscriber(modid = MaidRestaurantBusiness.MOD_ID, bus = EventBusSubscriber.Bus.GAME)
public final class PlayerOrderPackHandler {

    /** 仍停留在操作台界面、槽 0 是玩家订单的玩家 → 最新订单快照记录。 */
    private static final Map<UUID, Pending> pending = new HashMap<>();
    /** 操作台界面类的判定缓存。 */
    private static final Map<Class<?>, Boolean> COUNTER_MENU_CACHE = new ConcurrentHashMap<>();

    private PlayerOrderPackHandler() {}

    /** 服务器启动/停服时清空在途记录（见 {@link RuntimeState}）。 */
    public static void clearRuntimeState() {
        pending.clear();
    }

    @SubscribeEvent
    public static void onContainerClose(PlayerContainerEvent.Close event) {
        if (!(event.getEntity() instanceof ServerPlayer player)) return;
        Pending record = pending.remove(player.getUUID());
        if (record == null) return;
        try {
            finalizePending(player.getServer(), record);
        } catch (Throwable t) {
            Diag.warnEvery("player.pack.close", 1200L, "玩家手动打包: 关闭界面时补写失败", t);
        }
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post event) {
        tick(event.getServer());
    }

    private static void tick(MinecraftServer server) {
        if (server == null) return;
        // 离线玩家的未处理记录：先尝试补写（极端情况下打包后立刻掉线），再清掉
        if (!pending.isEmpty()) {
            Iterator<Map.Entry<UUID, Pending>> it = pending.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, Pending> entry = it.next();
                if (server.getPlayerList().getPlayer(entry.getKey()) == null) {
                    try {
                        finalizePending(server, entry.getValue());
                    } catch (Throwable ignored) {
                    }
                    it.remove();
                }
            }
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            try {
                pollPlayer(server, player);
            } catch (Throwable t) {
                Diag.warnEvery("player.pack.poll", 1200L, "玩家手动打包: 轮询操作台失败", t);
            }
        }
    }

    /** 每 tick 检查玩家当前界面：仍在操作台且槽 0 是玩家订单就刷新快照；离开界面则收尾补写。 */
    private static void pollPlayer(MinecraftServer server, ServerPlayer player) {
        AbstractContainerMenu menu = player.containerMenu;
        Pending record = pending.get(player.getUUID());
        if (isCountertopMenu(menu)) {
            BlockEntity be = findCounterBe(menu);
            if (be != null && be.getLevel() instanceof ServerLevel level) {
                ItemStack orderStack = menu.getSlot(0).getItem();
                CompoundTag tag = ItemStackUtils.getTag(orderStack);
                if (!orderStack.isEmpty() && tag != null
                        && tag.getBoolean(PlayerOrderManager.PLAYER_ORDER)
                        && tag.contains(ModConstants.NBT_FOOD_LIST)) {
                    String orderId = tag.getString(ModConstants.NBT_ORDER_ID);
                    if (!orderId.isEmpty()) {
                        BlockPos pos = be.getBlockPos();
                        if (record == null || !record.matches(level, pos, orderId)) {
                            record = new Pending(level.dimension(), pos, orderId);
                            pending.put(player.getUUID(), record);
                        }
                        record.refresh(level, tag);
                        return;
                    }
                }
            }
        }
        if (record != null) {
            pending.remove(player.getUUID());
            finalizePending(server, record);
        }
    }

    /**
     * 界面已收起：检查操作台上方的产物是否就是这张玩家订单，若是则补写完整订单 NBT + 快照。
     *
     * <p>OTC 手动打包在关闭界面前已经把外卖袋/餐盘放到了操作台上方（被方块挡住时外卖袋会掉成物品实体）；
     * 女仆打包产物在打包时已经由 {@link PackagingBridge} 写好快照并推进托管，这里会直接跳过。
     */
    private static void finalizePending(MinecraftServer server, Pending record) {
        if (server == null || record == null) return;
        ServerLevel level = server.getLevel(record.dim);
        if (level == null) return;
        BlockPos outPos = record.counterPos.above();

        BlockEntity be = level.getBlockEntity(outPos);
        if (be != null && stampOutput(server, level, record, be)) {
            return;
        }
        // 上方被占时 OTC 把外卖袋掉成物品实体（位置在操作台上方附近），一并兜住
        AABB box = new AABB(outPos).inflate(1.0);
        List<ItemEntity> drops = level.getEntitiesOfClass(ItemEntity.class, box, entity -> {
            ItemStack stack = entity.getItem();
            CompoundTag tag = ItemStackUtils.getTag(stack);
            return tag != null && record.orderId.equals(tag.getString(ModConstants.NBT_ORDER_ID));
        });
        for (ItemEntity drop : drops) {
            ItemStack stack = drop.getItem();
            if (stamp(server, level, record, stack)) {
                drop.setItem(stack);
                break;
            }
        }
    }

    /** 方块实体（外卖袋 / 餐盘）里的产物补写；返回是否写入。 */
    private static boolean stampOutput(MinecraftServer server, ServerLevel level, Pending record, BlockEntity be) {
        ItemStack stored = PlayerOrderManager.readStoredPackageReflective(be);
        if (stored.isEmpty()) return false;
        if (!stamp(server, level, record, stored)) return false;
        if (!PlayerOrderManager.setStackOnBlockEntityReflective(be, stored)) {
            Diag.warnEvery("player.pack.write", 1200L, "玩家手动打包: 产物堆叠写回失败，位置 {}", be.getBlockPos());
            return false;
        }
        return true;
    }

    /**
     * 把记录中的完整订单 NBT + 快照合并进产物堆叠；已经完整的产物（女仆打包 / 已补写过）直接跳过。
     */
    private static boolean stamp(MinecraftServer server, ServerLevel level, Pending record, ItemStack stack) {
        CompoundTag tag = ItemStackUtils.getTag(stack);
        if (tag == null) return false;
        if (!record.orderId.equals(tag.getString(ModConstants.NBT_ORDER_ID))) return false;
        // 已经带快照 + 玩家包裹标记 + FoodList：女仆打包产物或已补写，不覆盖（保留可能更新鲜的快照）
        if (DeliverySnapshot.hasSnapshot(tag)
                && tag.getBoolean(PlayerOrderManager.PLAYER_PACKAGE)
                && tag.contains(ModConstants.NBT_FOOD_LIST)) {
            return false;
        }
        CompoundTag merged = tag.copy();
        for (String key : record.orderNbt.getAllKeys()) {
            merged.put(key, record.orderNbt.get(key).copy());
        }
        merged.putBoolean(PlayerOrderManager.PLAYER_ORDER, true);
        merged.putBoolean(PlayerOrderManager.PLAYER_PACKAGE, true);
        ItemStackUtils.setTag(stack, merged);
        // 手动打包也要推进托管到「已打包」，否则拆包/开盖会被 canUnpack 当成未打包订单拒绝
        String escrowKey = PlayerOrderEscrow.key(merged, level);
        if (!escrowKey.isEmpty()) {
            PlayerOrderEscrow.get(server).markPacked(escrowKey);
        }
        Diag.flow("player.pack.stamp", "玩家手动打包: 已为订单 {} 补写交付快照与玩家包裹标记", record.orderId);
        return true;
    }

    /** 当前界面是否为 OTC 操作台界面（类名或字段类型含 TakeoutBox）。 */
    private static boolean isCountertopMenu(AbstractContainerMenu menu) {
        if (menu == null) return false;
        Class<?> type = menu.getClass();
        Boolean cached = COUNTER_MENU_CACHE.get(type);
        if (cached != null) return cached;
        boolean counter = type.getName().contains("TakeoutBox");
        if (!counter) {
            outer:
            for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (f.getType().getName().contains("TakeoutBox")) {
                        counter = true;
                        break outer;
                    }
                }
            }
        }
        COUNTER_MENU_CACHE.put(type, counter);
        return counter;
    }

    /** 从操作台界面里取出对应方块实体（反射字段，兼容各加载器的 OTC 界面实现）。 */
    private static BlockEntity findCounterBe(AbstractContainerMenu menu) {
        for (Class<?> c = menu.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                try {
                    f.setAccessible(true);
                    Object value = f.get(menu);
                    if (value instanceof BlockEntity be && be.getClass().getName().contains("TakeoutBox")) {
                        return be;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    /** 一名玩家当前在操作台界面上持有的玩家订单最新快照。 */
    private static final class Pending {
        final ResourceKey<Level> dim;
        final BlockPos counterPos;
        final String orderId;
        /** 订单完整 NBT + 最新 MRB_Stacks 快照（内存副本，不写回订单）。 */
        CompoundTag orderNbt;

        Pending(ResourceKey<Level> dim, BlockPos counterPos, String orderId) {
            this.dim = dim;
            this.counterPos = counterPos.immutable();
            this.orderId = orderId;
        }

        boolean matches(ServerLevel level, BlockPos pos, String id) {
            return level.dimension().equals(dim) && counterPos.equals(pos) && orderId.equals(id);
        }

        /** 只读模拟 OTC 即将扣掉的真实物品栈，更新内存里的订单 NBT 副本。 */
        void refresh(ServerLevel level, CompoundTag orderTag) {
            CompoundTag foodList = orderTag.getCompound(ModConstants.NBT_FOOD_LIST);
            ListTag snapshot = DeliverySnapshot.capture(level, counterPos, foodList);
            CompoundTag copy = orderTag.copy();
            if (snapshot.isEmpty()) {
                copy.remove(DeliverySnapshot.MRB_STACKS);
            } else {
                copy.put(DeliverySnapshot.MRB_STACKS, snapshot);
            }
            copy.putBoolean(PlayerOrderManager.PLAYER_ORDER, true);
            copy.putBoolean(PlayerOrderManager.PLAYER_PACKAGE, true);
            this.orderNbt = copy;
        }
    }
}
