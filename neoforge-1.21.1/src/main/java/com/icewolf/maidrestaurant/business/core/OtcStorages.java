package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.TakeoutBoxBlockEntity;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.mastermarisa.maid_restaurant.api.IMaidStorage;
import com.mastermarisa.maid_restaurant.core.storage.StorageRegistry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.items.IItemHandler;

/**
 * 把 OTC 的两个容器接入女仆餐厅 0.5.x 的存储体系（{@link StorageRegistry}）。
 *
 * <p>为什么需要这两个适配器：
 * <ul>
 *   <li><b>操作台</b>：厨师做完菜后由 {@code MaidStoreDishTask} 写入「备餐区」。把出单操作台注册成
 *       存储后，派发器才能把备餐区动态指向它，菜才会<b>直接落在出单那台操作台</b>上（D12），
 *       侍者链也就能从台上取餐，不需要额外的搬运环节。</li>
 *   <li><b>冰箱</b>：旧版厨师的取料容器里包含 OTC 冰箱；0.5.x 本体只认注册过的存储，
 *       注册后「储存区含冰箱」才重新成立，预烹饪成品也能进冰箱（128/格）。</li>
 * </ul>
 *
 * <p>操作台槽位：0 号是<b>订单槽</b>，读写一律跳过；1–12 是成品输出槽。
 * 这条约束不是策略选择，而是 OTC 的数据结构（往 0 写会覆盖订单）。
 */
public final class OtcStorages {

    /** 操作台订单槽，任何读写都必须跳过。 */
    public static final int ORDER_SLOT = 0;

    private OtcStorages() {}

    /** 在 mod 初始化时调用一次。 */
    public static void register() {
        try {
            StorageRegistry.register(new CountertopStorage());
            StorageRegistry.register(new RefrigeratorStorage());
        } catch (Throwable t) {
            com.icewolf.maidrestaurant.business.MaidRestaurantBusiness.LOGGER
                    .error("注册 OTC 存储适配器失败（厨师将无法直接落菜/从冰箱取料）", t);
        }
    }

    private static ItemStack icon(String id) {
        try {
            var item = BuiltInRegistries.ITEM.get(ResourceLocation.tryParse(id));
            return item == null ? ItemStack.EMPTY : new ItemStack(item);
        } catch (Throwable t) {
            return ItemStack.EMPTY;
        }
    }

    // ==================== 操作台 ====================

    /** 只读写 1–12 号成品槽，0 号订单槽永不触碰。 */
    public static final class CountertopStorage implements IMaidStorage {
        public static final ResourceLocation ID =
                ResourceLocation.fromNamespaceAndPath("maid_restaurant_business", "otc_countertop");

        @Override
        public ResourceLocation getID() {
            return ID;
        }

        @Override
        public ItemStack getIcon() {
            return icon("ordertocook:countertop");
        }

        /** 1 高于 CommonStorage(5)：同一坐标同时是普通容器时优先走操作台语义。 */
        @Override
        public int getPriority() {
            return 1;
        }

        @Override
        public boolean isValid(Level level, BlockPos pos) {
            try {
                return level.getBlockEntity(pos) instanceof TakeoutBoxBlockEntity;
            } catch (Throwable t) {
                return false;
            }
        }

        @Override
        public int count(Level level, BlockPos pos, Ingredient ingredient) {
            try {
                if (!(level.getBlockEntity(pos) instanceof TakeoutBoxBlockEntity be)) return 0;
                NonNullList<ItemStack> items = be.getItems();
                int total = 0;
                for (int i = ORDER_SLOT + 1; i < items.size(); i++) {
                    ItemStack stack = items.get(i);
                    if (!stack.isEmpty() && ingredient.test(stack)) total += stack.getCount();
                }
                return total;
            } catch (Throwable t) {
                return 0;
            }
        }

        @Override
        public List<ItemStack> extract(Level level, BlockPos pos, Ingredient ingredient, int amount, boolean simulate) {
            List<ItemStack> out = new ArrayList<ItemStack>();
            if (amount <= 0) return out;
            try {
                if (!(level.getBlockEntity(pos) instanceof TakeoutBoxBlockEntity be)) return out;
                NonNullList<ItemStack> items = be.getItems();
                int remaining = amount;
                boolean changed = false;
                for (int i = ORDER_SLOT + 1; i < items.size() && remaining > 0; i++) {
                    ItemStack stack = items.get(i);
                    if (stack.isEmpty() || !ingredient.test(stack)) continue;
                    int take = Math.min(stack.getCount(), remaining);
                    ItemStack taken = stack.copy();
                    taken.setCount(take);
                    out.add(taken);
                    remaining -= take;
                    if (!simulate) {
                        ItemStack left = stack.copy();
                        left.setCount(stack.getCount() - take);
                        items.set(i, left.isEmpty() ? ItemStack.EMPTY : left);
                        changed = true;
                    }
                }
                if (changed) be.setChanged();
            } catch (Throwable t) {
                com.icewolf.maidrestaurant.business.MaidRestaurantBusiness.LOGGER
                        .warn("[OTC存储] 从操作台取物失败 pos={}", pos, t);
            }
            return out;
        }

        @Override
        public ItemStack insert(Level level, BlockPos pos, ItemStack stack, boolean simulate) {
            if (stack == null || stack.isEmpty()) return ItemStack.EMPTY;
            ItemStack remaining = stack.copy();
            try {
                if (!(level.getBlockEntity(pos) instanceof TakeoutBoxBlockEntity be)) return remaining;
                NonNullList<ItemStack> items = be.getItems();
                // 只塞空槽：不做跨 NBT 的堆叠合并，避免把两份不同的菜并成一份。
                for (int i = ORDER_SLOT + 1; i < items.size() && !remaining.isEmpty(); i++) {
                    if (!items.get(i).isEmpty()) continue;
                    int put = Math.min(remaining.getCount(), Math.max(1, remaining.getMaxStackSize()));
                    ItemStack placed = remaining.copy();
                    placed.setCount(put);
                    remaining.shrink(put);
                    if (!simulate) {
                        items.set(i, placed);
                    }
                }
                if (!simulate && remaining.getCount() != stack.getCount()) be.setChanged();
            } catch (Throwable t) {
                com.icewolf.maidrestaurant.business.MaidRestaurantBusiness.LOGGER
                        .warn("[OTC存储] 写入操作台失败 pos={}", pos, t);
            }
            return remaining;
        }
    }

    // ==================== 冰箱 ====================

    /**
     * OTC 冰箱没有实现 Container / capability，库存是私有的
     * {@code upperContainer/lowerContainer}（各实现 Container），因此全走
     * {@link CookingBridge#fridgeHandlers(Level, BlockPos)} 的反射通路。
     */
    public static final class RefrigeratorStorage implements IMaidStorage {
        public static final ResourceLocation ID =
                ResourceLocation.fromNamespaceAndPath("maid_restaurant_business", "otc_refrigerator");

        @Override
        public ResourceLocation getID() {
            return ID;
        }

        @Override
        public ItemStack getIcon() {
            return icon("ordertocook:refrigerator");
        }

        @Override
        public int getPriority() {
            return 2;
        }

        @Override
        public boolean isValid(Level level, BlockPos pos) {
            try {
                var be = level.getBlockEntity(pos);
                return be != null && be.getClass().getSimpleName().equals("RefrigeratorBlockEntity");
            } catch (Throwable t) {
                return false;
            }
        }

        @Override
        public int count(Level level, BlockPos pos, Ingredient ingredient) {
            IItemHandler[] handlers = CookingBridge.fridgeHandlers(level, pos);
            if (handlers == null) return 0;
            int total = 0;
            for (IItemHandler h : handlers) {
                if (h == null) continue;
                for (int i = 0; i < h.getSlots(); i++) {
                    ItemStack stack = h.getStackInSlot(i);
                    if (!stack.isEmpty() && ingredient.test(stack)) total += stack.getCount();
                }
            }
            return total;
        }

        @Override
        public List<ItemStack> extract(Level level, BlockPos pos, Ingredient ingredient, int amount, boolean simulate) {
            List<ItemStack> out = new ArrayList<ItemStack>();
            if (amount <= 0) return out;
            IItemHandler[] handlers = CookingBridge.fridgeHandlers(level, pos);
            if (handlers == null) return out;
            int remaining = amount;
            for (IItemHandler h : handlers) {
                if (h == null || remaining <= 0) continue;
                for (int i = 0; i < h.getSlots() && remaining > 0; i++) {
                    ItemStack stack = h.getStackInSlot(i);
                    if (stack.isEmpty() || !ingredient.test(stack)) continue;
                    int take = Math.min(stack.getCount(), remaining);
                    ItemStack extracted = h.extractItem(i, take, simulate);
                    if (extracted.isEmpty()) continue;
                    out.add(extracted);
                    remaining -= extracted.getCount();
                }
            }
            return out;
        }

        @Override
        public ItemStack insert(Level level, BlockPos pos, ItemStack stack, boolean simulate) {
            if (stack == null || stack.isEmpty()) return ItemStack.EMPTY;
            IItemHandler[] handlers = CookingBridge.fridgeHandlers(level, pos);
            if (handlers == null) return stack;
            ItemStack remaining = stack.copy();
            for (IItemHandler h : handlers) {
                if (h == null || remaining.isEmpty()) continue;
                remaining = net.neoforged.neoforge.items.ItemHandlerHelper.insertItemStacked(h, remaining, simulate);
            }
            return remaining;
        }
    }

    /** 供派发器使用：该坐标是不是本 mod 注册的操作台存储。 */
    public static boolean isCountertop(Level level, BlockPos pos) {
        try {
            IMaidStorage s = StorageRegistry.tryGetAt(level, pos);
            return s instanceof CountertopStorage;
        } catch (Throwable t) {
            return false;
        }
    }

    // ==================== 动态备餐区 ====================

    /**
     * 临时把厨师的「备餐区」替换成单点落点，让 {@code MaidStoreDishTask} 把做好的菜直接放到
     * 出单的那台操作台上（而不是玩家手划的备餐架）。
     *
     * <p>为什么要这么做：本体落菜只看 {@code ChefInformation.prepZone}，没有“给这次请求指定落点”
     * 的入口。所以派发器只能在厨师<b>认领了我们的请求期间</b>把 prepZone 顶掉，请求一结束就还原
     * （见 {@link #restoreServingZone}）。原值整份保存在内存快照里，不写回 NBT 也不污染玩家配置。
     *
     * <p>风险边界：如果服务器在“顶掉期间”被强行杀掉，prepZone 会以操作台的形式留在存档里。
     * 这不会导致错乱（操作台本来就是合法落点），玩家重新划一次备餐区即可。
     */
    private static final Map<java.util.UUID, ServingZone> SERVING_ZONES = new HashMap<java.util.UUID, ServingZone>();

    /** 一次“顶掉”的快照：原 ChefInformation + 当前落点 + 最后一次使用时刻。 */
    private static final class ServingZone {
        final com.mastermarisa.maid_restaurant.data.task_data.ChefInformation original;
        BlockPos landing;
        long lastUsed;

        ServingZone(com.mastermarisa.maid_restaurant.data.task_data.ChefInformation original) {
            this.original = original;
        }
    }

    /** 把厨师备餐区指向 landing；返回是否真的改写了（完全没有配置过 ChefInformation 时返回 false）。 */
    public static boolean applyServingZone(EntityMaid maid, BlockPos landing) {
        if (maid == null || landing == null) {
            return false;
        }
        try {
            long now = maid.level() == null ? 0L : maid.level().getGameTime();
            ServingZone zone = SERVING_ZONES.get(maid.getUUID());
            if (zone != null && landing.equals(zone.landing)) {
                zone.lastUsed = now;
                return true;
            }
            com.mastermarisa.maid_restaurant.data.task_data.ChefInformation info =
                    maid.getData(com.mastermarisa.maid_restaurant.init.ModTaskDataKeys.CHEF_INFO);
            if (info == null) {
                // 厨师还没划过工作区/储存区，本体根本不会做菜，不必也不该改动
                return false;
            }
            if (zone == null) {
                zone = new ServingZone(info);
                SERVING_ZONES.put(maid.getUUID(), zone);
            }
            var point = new com.mastermarisa.maid_restaurant.data.zone.PointsetZone();
            point.add(landing);
            var prep = new com.mastermarisa.maid_restaurant.data.zone.CombinedZoneWrapper(
                    java.util.Collections.singletonList(point));
            var replaced = new com.mastermarisa.maid_restaurant.data.task_data.ChefInformation(
                    info.getWorkZone(), info.getStorageZone(), prep);
            maid.setData(com.mastermarisa.maid_restaurant.init.ModTaskDataKeys.CHEF_INFO, replaced);
            zone.landing = landing;
            zone.lastUsed = now;
            return true;
        } catch (Throwable t) {
            com.icewolf.maidrestaurant.business.MaidRestaurantBusiness.LOGGER
                    .warn("[备餐区] 指向 {} 失败 maid={}", landing, maid.getUUID(), t);
            return false;
        }
    }

    /** 还原该厨师被顶掉的备餐区；没被顶过则无操作。 */
    public static void restoreServingZone(EntityMaid maid) {
        if (maid == null) {
            return;
        }
        ServingZone zone = SERVING_ZONES.remove(maid.getUUID());
        if (zone == null) {
            return;
        }
        try {
            maid.setData(com.mastermarisa.maid_restaurant.init.ModTaskDataKeys.CHEF_INFO, zone.original);
        } catch (Throwable t) {
            com.icewolf.maidrestaurant.business.MaidRestaurantBusiness.LOGGER
                    .warn("[备餐区] 还原失败 maid={}", maid.getUUID(), t);
        }
    }

    /** 该厨师当前是否处于“备餐区被顶掉”状态。 */
    public static boolean hasServingZone(EntityMaid maid) {
        return maid != null && SERVING_ZONES.containsKey(maid.getUUID());
    }

    /** 上次使用时刻（用于延迟还原，避免两道请求之间的空档反复重建）。 */
    public static long servingZoneLastUsed(EntityMaid maid) {
        ServingZone zone = maid == null ? null : SERVING_ZONES.get(maid.getUUID());
        return zone == null ? 0L : zone.lastUsed;
    }

    /** 服务器切换存档时丢弃快照（此时实体数据随存档重新加载，无需还原）。 */
    public static void clearServingZones() {
        SERVING_ZONES.clear();
    }
}
