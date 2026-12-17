package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.TakeoutBoxBlockEntity;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.mastermarisa.maid_restaurant.api.IMaidStorage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.items.IItemHandler;

/**
 * 把 OTC 的两个容器接入女仆餐厅 0.5.x 的存储体系（0.5.3 {@code StorageRegistry} /
 * 0.5.4a {@code MaidStorageRegistry}，统一走 {@link MaidRestaurantCompat#registerStorage}）。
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
            MaidRestaurantCompat.registerStorage(new CountertopStorage());
            MaidRestaurantCompat.registerStorage(new RefrigeratorStorage());
            // 0.5.4a 删了 CombinedZoneWrapper，备餐区要换成我们自己的有序点集类型；
            // 这里先把类型登记进本体的区域注册表，否则写档时 serialize 找不到 key
            MaidRestaurantCompat.registerOrderedZone();
        } catch (Throwable t) {
            com.icewolf.maidrestaurant.business.MaidRestaurantBusiness.LOGGER
                    .error("注册 OTC 存储适配器失败（厨师将无法直接落菜/从冰箱取料）", t);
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

        /**
         * 0.5.6 起 {@code extract(...,boolean)} 换成 {@code beginExtract} + {@code Extraction} 状态机。
         * 操作台是<b>同步即时</b>抽取（和本体自带的水果篮 / 桌子一致），所以这里直接扣物、
         * 返回 {@code completed}，本体的 tick 一次就是 DONE；取不到返回 {@code failed()}。
         */
        @Override
        public IMaidStorage.Extraction beginExtract(Level level, BlockPos pos, Ingredient ingredient, int amount) {
            List<ItemStack> out = new ArrayList<ItemStack>();
            if (amount <= 0) return IMaidStorage.Extraction.failed();
            try {
                if (!(level.getBlockEntity(pos) instanceof TakeoutBoxBlockEntity be)) {
                    return IMaidStorage.Extraction.failed();
                }
                NonNullList<ItemStack> items = be.getItems();
                int remaining = amount;
                for (int i = ORDER_SLOT + 1; i < items.size() && remaining > 0; i++) {
                    ItemStack stack = items.get(i);
                    if (stack.isEmpty() || !ingredient.test(stack)) continue;
                    int take = Math.min(stack.getCount(), remaining);
                    ItemStack taken = stack.copy();
                    taken.setCount(take);
                    out.add(taken);
                    remaining -= take;
                    ItemStack left = stack.copy();
                    left.setCount(stack.getCount() - take);
                    items.set(i, left.isEmpty() ? ItemStack.EMPTY : left);
                }
                if (!out.isEmpty()) be.setChanged();
            } catch (Throwable t) {
                com.icewolf.maidrestaurant.business.MaidRestaurantBusiness.LOGGER
                        .warn("[OTC存储] 从操作台取物失败 pos={}", pos, t);
            }
            return out.isEmpty()
                    ? IMaidStorage.Extraction.failed()
                    : IMaidStorage.Extraction.completed(out);
        }

        @Override
        public ItemStack insert(Level level, BlockPos pos, ItemStack stack, boolean simulate) {
            if (stack == null || stack.isEmpty()) return ItemStack.EMPTY;
            ItemStack remaining = stack.copy();
            try {
                if (!(level.getBlockEntity(pos) instanceof TakeoutBoxBlockEntity be)) return remaining;
                NonNullList<ItemStack> items = be.getItems();
                // 先合并进同类未满堆叠：能堆叠的食物（3 份一次落台）必须叠成一格，
                // 否则 12 个输出槽会各放 1 个，玩家看到的就是「没堆叠」。
                // 判据是「同物品 + 同数据组件」，NBT 不同的菜不会被并到一起。
                for (int i = ORDER_SLOT + 1; i < items.size() && !remaining.isEmpty(); i++) {
                    ItemStack existing = items.get(i);
                    if (existing.isEmpty() || !ItemStack.isSameItemSameComponents(existing, remaining)) continue;
                    int limit = Math.min(existing.getMaxStackSize(), remaining.getMaxStackSize());
                    int space = limit - existing.getCount();
                    if (space <= 0) continue;
                    int put = Math.min(space, remaining.getCount());
                    remaining.shrink(put);
                    if (!simulate) {
                        ItemStack merged = existing.copy();
                        merged.setCount(existing.getCount() + put);
                        items.set(i, merged);
                    }
                }
                // 剩下的再塞空槽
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
        public IMaidStorage.Extraction beginExtract(Level level, BlockPos pos, Ingredient ingredient, int amount) {
            List<ItemStack> out = new ArrayList<ItemStack>();
            if (amount <= 0) return IMaidStorage.Extraction.failed();
            IItemHandler[] handlers = CookingBridge.fridgeHandlers(level, pos);
            if (handlers == null) return IMaidStorage.Extraction.failed();
            int remaining = amount;
            for (IItemHandler h : handlers) {
                if (h == null || remaining <= 0) continue;
                for (int i = 0; i < h.getSlots() && remaining > 0; i++) {
                    ItemStack stack = h.getStackInSlot(i);
                    if (stack.isEmpty() || !ingredient.test(stack)) continue;
                    int take = Math.min(stack.getCount(), remaining);
                    ItemStack extracted = h.extractItem(i, take, false);
                    if (extracted.isEmpty()) continue;
                    out.add(extracted);
                    remaining -= extracted.getCount();
                }
            }
            return out.isEmpty()
                    ? IMaidStorage.Extraction.failed()
                    : IMaidStorage.Extraction.completed(out);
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

    // ==================== 动态备餐区 ====================

    /**
     * 临时把厨师的「备餐区」替换成单点落点，让 {@code MaidStoreDishTask} 把做好的菜直接放到
     * 出单的那台操作台上（而不是玩家手划的备餐架）。
     *
     * <p>为什么要这么做：本体落菜只看 {@code ChefInformation.prepZone}，没有“给这次请求指定落点”
     * 的入口。所以派发器只能在厨师<b>认领了我们的请求期间</b>把 prepZone 顶掉，请求一结束就还原
     * （见 {@link #restoreServingZone}）。原备餐区保存在内存快照里；只有厨师「此刻只认领了我们的请求」
     * 时才会顶替，请求一结束立刻还原，避免把本体自己的烹饪任务引到操作台。
     *
     * <p>风险边界：如果服务器在“顶掉期间”被强行杀掉/直接退出，prepZone 会以操作台的形式留在存档里。
     * 下次加载后由 {@link #hasStaleServingZone} 识别残留并按执照还原（见 syncZonesFromLicense 与亏底扫描）。
     */
    private static final Map<java.util.UUID, ServingZone> SERVING_ZONES = new HashMap<java.util.UUID, ServingZone>();

    /** 一次“顶掉”的快照：原始备餐区 + 当前落点 + 溢出落点 + 最后一次使用时刻。 */
    private static final class ServingZone {
        final com.mastermarisa.maid_restaurant.data.task_data.ChefInformation original;
        /** 顶替前玩家原本的备餐区（可能为 null）；还原只回写这一项，不整份覆盖 work/storage。 */
        final Object originalPrep;
        /** 当前写进 ChefInformation 的有序点集（用来识别「现在这份还是不是我们顶的」）。 */
        Object appliedPrep;
        BlockPos landing;
        List<BlockPos> overflow = java.util.Collections.emptyList();
        long lastUsed;

        ServingZone(com.mastermarisa.maid_restaurant.data.task_data.ChefInformation original, Object originalPrep) {
            this.original = original;
            this.originalPrep = originalPrep;
        }
    }

    /** 每台打单机最多带几台冰箱当溢出落点。 */
    private static final int MAX_OVERFLOW = 2;

    /**
     * 操作台塞满之后的溢出落点：落点周边最近的几台 OTC 冰箱。
     *
     * <p>为什么用「落点 24 格」这个口径：派发前置校验 {@code CookingBridge.canDepositPrepFood}
     * 判的就是「操作台或其 24 格内的冰箱能否收下成品」。两处用同一范围，才不会出现
     * 「校验说能放、落菜时却找不到地方」或者反过来派单直接跳过。
     *
     * <p>为什么不直接把整片储存区塞进备餐区：本体落菜只遍历 {@code prepZone}，
     * 储存区可能有几百个箱子，全塞进去会让每次落菜都遍历一遍；冰箱本身就是备餐的自然延伸。
     */
    public static List<BlockPos> overflowTargets(Level level, BlockPos landing) {
        if (landing == null) {
            return java.util.Collections.emptyList();
        }
        try {
            List<BlockPos> nearby = CookingBridge.nearbyFridgePositions(level, landing);
            if (nearby == null || nearby.isEmpty()) {
                return java.util.Collections.emptyList();
            }
            List<BlockPos> out = new ArrayList<BlockPos>(MAX_OVERFLOW);
            for (BlockPos p : nearby) {
                if (p == null || p.equals(landing)) continue;
                out.add(p);
                if (out.size() >= MAX_OVERFLOW) break;
            }
            return out;
        } catch (Throwable t) {
            return java.util.Collections.emptyList();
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
            com.mastermarisa.maid_restaurant.data.task_data.ChefInformation info =
                    maid.getData(com.mastermarisa.maid_restaurant.init.ModTaskDataKeys.CHEF_INFO);
            if (info == null) {
                // 厨师还没划过工作区/储存区，本体根本不会做菜，不必也不该改动
                return false;
            }
            Object currentPrep = MaidRestaurantCompat.prepZoneOf(info);
            if (zone != null && landing.equals(zone.landing) && isServingZoneObject(currentPrep)) {
                zone.lastUsed = now;
                return true;
            }
            List<BlockPos> overflow = overflowTargets(maid.level(), landing);
            // 顺序即优先级：出单台在最前，溢出的冰箱在后。0.5.3 走本体 CombinedZoneWrapper，
            // 0.5.4a 走我们自己的 OrderedPointZone（PointsetZone 是按坐标排序的 Set，会打乱优先级）
            List<BlockPos> ordered = new ArrayList<BlockPos>(1 + overflow.size());
            ordered.add(landing);
            for (BlockPos p : overflow) {
                if (p != null && !p.equals(landing)) {
                    ordered.add(p);
                }
            }
            Object prep = MaidRestaurantCompat.orderedZone(ordered);
            if (prep == null) {
                return false;
            }
            // 落点在船上时，备餐区必须标记成 PLOT（plot 坐标），否则本体会按世界坐标去找这些方块
            if (prep instanceof com.mastermarisa.maid_restaurant.data.zone.AbstractZone prepZone) {
                MaidRestaurantCompat.withSpace(prepZone, servingZoneSpaceName(maid, landing));
            }
            com.mastermarisa.maid_restaurant.data.task_data.ChefInformation replaced =
                    MaidRestaurantCompat.withPrep(info, prep);
            if (replaced == null) {
                return false;
            }
            if (zone == null) {
                zone = new ServingZone(info, currentPrep);
                SERVING_ZONES.put(maid.getUUID(), zone);
            }
            maid.setData(com.mastermarisa.maid_restaurant.init.ModTaskDataKeys.CHEF_INFO, replaced);
            zone.appliedPrep = prep;
            zone.landing = landing;
            zone.overflow = overflow;
            zone.lastUsed = now;
            return true;
        } catch (Throwable t) {
            com.icewolf.maidrestaurant.business.MaidRestaurantBusiness.LOGGER
                    .warn("[备餐区] 指向 {} 失败 maid={}", landing, maid.getUUID(), t);
            return false;
        }
    }

    /**
     * 备餐区该标记成哪个 space：落点与厨师同船 → {@code PLOT}，否则 {@code WORLD}。
     *
     * <p>跨空间（厨师在船下、落点在船上）本就不支持，返回 WORLD 让本体按原逻辑失败即可。
     */
    private static String servingZoneSpaceName(EntityMaid maid, BlockPos landing) {
        try {
            com.mastermarisa.maid_restaurant.core.ship.SpaceContext space =
                    com.mastermarisa.maid_restaurant.core.ship.SpaceSupport.of(maid);
            if (space != null && space.onShip()
                    && space.accepts(landing, com.mastermarisa.maid_restaurant.data.zone.ZoneSpace.PLOT)) {
                return "PLOT";
            }
        } catch (Throwable ignored) {
        }
        return "WORLD";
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
            com.mastermarisa.maid_restaurant.data.task_data.ChefInformation info =
                    maid.getData(com.mastermarisa.maid_restaurant.init.ModTaskDataKeys.CHEF_INFO);
            if (info == null) {
                return;
            }
            Object currentPrep = MaidRestaurantCompat.prepZoneOf(info);
            // 当前备餐区已经不是我们顶的那份（玩家/本体改过了）就不覆盖，只丢掉快照
            if (!isServingZoneObject(currentPrep) && currentPrep != zone.appliedPrep) {
                return;
            }
            // 只还原备餐区，work/storage 保留最新值（override 期间可能被执照校正过）
            com.mastermarisa.maid_restaurant.data.task_data.ChefInformation next =
                    MaidRestaurantCompat.withPrep(info, zone.originalPrep);
            if (next != null) {
                maid.setData(com.mastermarisa.maid_restaurant.init.ModTaskDataKeys.CHEF_INFO, next);
            }
        } catch (Throwable t) {
            com.icewolf.maidrestaurant.business.MaidRestaurantBusiness.LOGGER
                    .warn("[备餐区] 还原失败 maid={}", maid.getUUID(), t);
        }
    }

    /** 传进来的区域对象是不是我们临时生成的备餐区（{@link MaidRestaurantCompat.OrderedPointZone}）。 */
    public static boolean isServingZoneObject(Object prep) {
        return prep instanceof MaidRestaurantCompat.OrderedPointZone;
    }

    /**
     * 该女仆的 ChefInformation 里是否残留着「上次退出/崩溃时没来得及还原」的临时备餐区：
     * 内存里没有顶替记录，但当前 prepZone 还是我们的有序点集。残留会让本体任务一直往操作台落菜。
     */
    public static boolean hasStaleServingZone(EntityMaid maid) {
        if (maid == null || SERVING_ZONES.containsKey(maid.getUUID())) {
            return false;
        }
        try {
            com.mastermarisa.maid_restaurant.data.task_data.ChefInformation info =
                    maid.getData(com.mastermarisa.maid_restaurant.init.ModTaskDataKeys.CHEF_INFO);
            return info != null && isServingZoneObject(MaidRestaurantCompat.prepZoneOf(info));
        } catch (Throwable t) {
            return false;
        }
    }

    /** 该厨师当前是否处于“备餐区被顶掉”状态。 */
    public static boolean hasServingZone(EntityMaid maid) {
        return maid != null && SERVING_ZONES.containsKey(maid.getUUID());
    }

    /** 服务器切换存档时丢弃快照（此时实体数据随存档重新加载，无需还原）。 */
    public static void clearServingZones() {
        SERVING_ZONES.clear();
    }
}
