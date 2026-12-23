package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.OrderMachineBlockEntity;
import cn.breezeth.ordertocook.core.ModConstants;
import cn.breezeth.ordertocook.core.OrderGenerator;
import cn.breezeth.ordertocook.util.CoinUtils;
import com.icewolf.maidrestaurant.business.core.OtcCompat;
import com.icewolf.maidrestaurant.business.util.Diag;
import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;
import net.minecraftforge.items.wrapper.InvWrapper;

/**
 * 玩家之间通过下单了(OTC)相互下单买菜的核心逻辑。
 * 流程：菜单右键打单机读可售快照 → 右键方块标记送餐点(限绑定机24格) → 右键空气开GUI下单
 * → 下单即扣款归店、生成特殊订单 → 出餐台打包成特殊餐盘/外卖袋 → 女仆或玩家送到送餐点
 * → 持有者 Shift+右键拆包，成品进背包、溢出掉脚下。
 */
public final class PlayerOrderManager {
    // ===== 菜单 NBT 键 =====
    public static final String M_MACHINE = "MenuMachine";
    public static final String M_DIM = "MenuDim";
    public static final String M_FOODS = "MenuFoods";
    public static final String M_READ_TICK = "MenuReadTick";
    public static final String M_DELIVERY_POS = "MenuDeliveryPos";
    public static final String M_MENU_LEVEL = "MenuLevel";
    public static final String M_MENU_TITLE = "MenuTitle";
    public static final String M_MENU_BG = "MenuBg";
    /** 菜单 ID：同一台打单机下的每份菜单各一个，作为价目表的归属。 */
    public static final String M_MENU_ID = "MenuId";
    // ===== 订单 / 包裹 NBT 键 =====
    public static final String PLAYER_ORDER = "PlayerOrder";
    public static final String PLAYER_PACKAGE = "PlayerPackage";
    public static final String BUYER_UUID = "BuyerUuid";
    public static final String BUYER_NAME = "BuyerName";
    public static final String PLAYER_DELIVERY_POS = "PlayerDeliveryPos";
    public static final String UNPACKED = "PlayerUnpacked";
    /** 下单时快照的店铺定价倍率（百分比，100 = ×1.0）：店主中途改倍率不影响在途单。 */
    public static final String NBT_PRICE_MULT = "PriceMult";
    // ===== 堂食餐盘标记 =====
    /** 订单/餐盘标记为堂食（OTC 装盘分流用；送达时据此选 food_plate_display 而非外卖袋）。 */
    public static final String DINEIN_ORDER = "DineInOrder";
    /** 送达标记：只有女仆/玩家放到取餐点的餐盘才有；操作台上方未标记=店主可拿走。 */
    public static final String DINEIN_AT_POINT = "DineInAtPoint";
    /** 开盖标记：第一次右键只揭盖+结算，之后才按批取食（区别于 DINEIN_STEP，开盖时 step 仍为 0）。 */
    public static final String DINEIN_OPENED = "DineInOpened";
    /** 开盖即结算标记：已结算的堂食餐盘取剩余食物时不再重复打钱、也不被托管超时门控挡住。 */
    public static final String DINEIN_SETTLED = "DineInSettled";
    /** 取食进度：已发放的批次数（0=未开盖，1/2/3=已取第 N 批）。 */
    public static final String DINEIN_STEP = "DineInStep";
    /** 开盖时随机定一次的食物外观变体（1~10），决定 OTC 餐盘模型显示的种类。 */
    public static final String DINEIN_VARIANT = "DineInVariant";

    public static final int MAX_KINDS = 6;
    public static final int MAX_PER_KIND = 6;
    public static final int BIND_RADIUS = 24;

    // ===== 配送时限档位（决定到期时长与时限加价，百分比）=====
    // 普通 30min ×1.0 / 加急 15min ×1.5 / 特急 10min ×2.0
    public static final int TIME_TIER_COUNT = 3;
    public static final long[] TIME_TIER_TICKS = { 36000L, 18000L, 12000L };
    public static final int[] TIME_TIER_RATE = { 100, 150, 200 };
    // ===== 小费档位（纯打赏，不缩短时间，百分比）=====
    // 无 0 / 小赏 +10% / 中赏 +20% / 厚赏 +30%
    public static final int TIP_TIER_COUNT = 4;
    public static final int[] TIP_TIER_RATE = { 0, 10, 20, 30 };

    /** 规整档位下标到合法范围。 */
    public static int clampTimeTier(int t) {
        return t < 0 ? 0 : (t >= TIME_TIER_COUNT ? TIME_TIER_COUNT - 1 : t);
    }

    public static int clampTipTier(int t) {
        return t < 0 ? 0 : (t >= TIP_TIER_COUNT ? TIP_TIER_COUNT - 1 : t);
    }

    // ===== 店铺配置：定价倍率与店主判定 =====

    /** 菜单配置索引键：维度#打单机#菜单ID。同一台打单机可挂多份菜单，各有一份价目表。 */
    public static String shopKey(ServerLevel level, BlockPos machine, String menuId) {
        return ShopConfig.key(level.dimension().location().toString(), machine.asLong(), menuId);
    }

    /** 某份菜单的定价倍率（百分比整数，100 = ×1.0）。 */
    public static int shopMult(ServerLevel level, BlockPos machine, String menuId) {
        if (level == null || machine == null) return ShopConfig.MULT_DEFAULT;
        return ShopConfig.get(level).multOfMenu(
                level.dimension().location().toString(), machine.asLong(), menuId);
    }

    /** 菜单 NBT 里的菜单 ID（同店多份菜单各一个）；缺失返回空串。 */
    public static String menuIdOf(CompoundTag tag) {
        if (tag == null) return "";
        String id = tag.getString(M_MENU_ID);
        return id == null ? "" : id.trim();
    }

    /** 给菜单补一个菜单 ID（已有则原样返回），并强制同步手持栏。 */
    public static String ensureMenuId(ServerPlayer player, ItemStack menu) {
        if (menu == null || menu.isEmpty()) return "";
        CompoundTag tag = menu.getOrCreateTag();
        String id = tag.getString(M_MENU_ID);
        if (id != null && !id.isBlank()) return id;
        id = java.util.UUID.randomUUID().toString();
        tag.putString(M_MENU_ID, id);
        if (player != null) player.containerMenu.broadcastChanges();
        return id;
    }

    /** 手持菜单→（打单机坐标, 菜单ID）；未绑定或维度不符返回 {@code null}。 */
    public record MenuRef(BlockPos machine, String menuId) {}

    /**
     * 手持菜单的归属（网络包统一入口）。
     *
     * @param ensureId 是否在缺少菜单 ID 时补一个（仅限店主操作时使用，避免路人随手改菜单）
     */
    public static MenuRef heldMenuRef(ServerLevel level, ServerPlayer player, boolean ensureId) {
        ItemStack menu = heldMenu(player);
        if (menu.isEmpty() || !menu.hasTag()) return null;
        CompoundTag tag = menu.getTag();
        BlockPos machine = menuMachine(tag);
        if (machine == null) return null;
        String dim = tag.getString(M_DIM);
        if (!dim.equals(level.dimension().location().toString())) return null;
        String id = ensureId ? ensureMenuId(player, menu) : menuIdOf(tag);
        return new MenuRef(machine, id);
    }

    /** 玩家手持的饭店菜单（主手优先，其次副手）；都不是则返回空栈。 */
    public static ItemStack heldMenu(Player player) {
        if (player == null) return ItemStack.EMPTY;
        ItemStack main = player.getMainHandItem();
        if (main.getItem() instanceof com.icewolf.maidrestaurant.business.item.RestaurantMenuItem) return main;
        ItemStack off = player.getOffhandItem();
        if (off.getItem() instanceof com.icewolf.maidrestaurant.business.item.RestaurantMenuItem) return off;
        return ItemStack.EMPTY;
    }

    /** 菜单 NBT 里绑定的打单机坐标；未绑定返回 {@code null}。 */
    public static BlockPos menuMachine(CompoundTag tag) {
        if (tag == null || !tag.contains(M_MACHINE)) return null;
        return BlockPos.of(tag.getLong(M_MACHINE));
    }

    /** 「这台打单机是不是这位玩家的店」：店主名非空且与玩家名一致。 */
    public static boolean isShopOwner(ServerLevel level, BlockPos machine, Player player) {
        if (level == null || machine == null || player == null) return false;
        String owner = RestaurantOwner.machineOwnerRaw(level, machine);
        return owner != null && !owner.isBlank() && owner.equals(player.getGameProfile().getName());
    }

    /**
     * 按档位计算订单最终金额（客户端 GUI 与服务端共用，保证口径一致）。
     * 基础餐费复用 OTC 算价；店铺定价倍率先乘上去，再叠加时限档与小费档。
     * 最终 = round(实付单价 × 时限系数) + round(实付单价 × 小费比例)。
     *
     * @param mult 店铺定价倍率（百分比整数，100 = ×1.0），取值会被钳到 [0.1, 100]
     */
    public static int computeTotalPrice(CompoundTag foodList, int machineLevel, int mult, int timeTier, int tipTier,
                                        boolean dineIn) {
        int base = computeBasePrice(foodList, machineLevel, dineIn);
        if (base <= 0) return 0;
        int priced = pricedBase(base, mult);
        timeTier = clampTimeTier(timeTier);
        tipTier = clampTipTier(tipTier);
        int timePrice = (priced * TIME_TIER_RATE[timeTier] + 50) / 100;
        int tipPrice = (priced * TIP_TIER_RATE[tipTier] + 50) / 100;
        return timePrice + tipPrice;
    }

    /** 倍率后的实付单价：四舍五入，并兜底至少 1 金币（0.1 倍 × 便宜菜可能取整成 0）。 */
    public static int pricedBase(int base, int mult) {
        if (base <= 0) return 0;
        int m = ShopConfig.clampMult(mult);
        int v = (base * m + 50) / 100;
        return Math.max(1, v);
    }

    /** 按小费档位计算小费金额（基于倍率后的实付单价，四舍五入）；用于结算收款消息展示。 */
    public static int computeTipAmount(CompoundTag foodList, int machineLevel, int mult, int tipTier, boolean dineIn) {
        int base = computeBasePrice(foodList, machineLevel, dineIn);
        if (base <= 0) return 0;
        int priced = pricedBase(base, mult);
        tipTier = clampTipTier(tipTier);
        return (priced * TIP_TIER_RATE[tipTier] + 50) / 100;
    }

    /** 兼容旧调用口径（1 倍定价）。 */
    public static int computeTotalPrice(CompoundTag foodList, int machineLevel, int timeTier, int tipTier) {
        return computeTotalPrice(foodList, machineLevel, timeTier, tipTier, false);
    }

    /** 堂食/外带分流：堂食按 OTC 原价（Delivery=false，无 1.8 倍外带倍率）。1 倍定价的兼容口径。 */
    public static int computeTotalPrice(CompoundTag foodList, int machineLevel, int timeTier, int tipTier, boolean dineIn) {
        return computeTotalPrice(foodList, machineLevel, ShopConfig.MULT_DEFAULT, timeTier, tipTier, dineIn);
    }

    /** 按小费档位计算小费金额（基于基础餐费，四舍五入）；1 倍定价的兼容口径。 */
    public static int computeTipAmount(CompoundTag foodList, int machineLevel, int tipTier) {
        return computeTipAmount(foodList, machineLevel, ShopConfig.MULT_DEFAULT, tipTier, false);
    }

    public static int computeTipAmount(CompoundTag foodList, int machineLevel, int tipTier, boolean dineIn) {
        return computeTipAmount(foodList, machineLevel, ShopConfig.MULT_DEFAULT, tipTier, dineIn);
    }

    private PlayerOrderManager() {}

    // ===== 1. 右键打单机：读取可售食物快照 =====
    public static void bindMachine(ServerLevel level, Player player, InteractionHand hand, BlockPos machine) {
        if (!(level.getBlockEntity(machine) instanceof OrderMachineBlockEntity boundMachine)) {
            player.displayClientMessage(Component.translatable("message.business.menu.need_machine"), true);
            return;
        }
        // 绑定同时认领店主：OTC 的 restaurantOwner 为空时写入本人，
        // 让「先绑定的人」成为店老板，也只有老板能改店铺级设置（定价倍率/标题/背景）。
        if (player instanceof ServerPlayer sp) {
            boundMachine.setOwnerIfEmpty(sp);
        }
        List<Item> foods = OrderMachineBlockEntity.getMenuFoodsForMachine(level, machine);
        CompoundTag foodsTag = new CompoundTag();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Item food : foods) {
            var rl = BuiltInRegistries.ITEM.getKey(food);
            if (rl == null) continue;
            if (seen.add(rl.toString())) {
                foodsTag.putInt(rl.toString(), 1);
            }
        }
        ItemStack menu = player.getItemInHand(hand);
        CompoundTag tag = menu.getOrCreateTag();
        tag.putLong(M_MACHINE, machine.asLong());
        tag.putString(M_DIM, level.dimension().location().toString());
        tag.put(M_FOODS, foodsTag);
        tag.putLong(M_READ_TICK, level.getGameTime());
        tag.putInt(M_MENU_LEVEL, boundMachine.snapshotStats().level());
        // 菜单 ID：同一台打单机可以挂多份菜单，每份有自己的价目表
        if (player instanceof ServerPlayer sp) {
            ensureMenuId(sp, menu);
        }
        tag.remove(M_DELIVERY_POS);
        player.displayClientMessage(Component.translatable("message.business.menu.bound", foodsTag.size()), true);
    }

    // ===== 2. 右键方块：标记送餐点 =====
    public static boolean selectDeliveryPoint(ServerLevel level, Player player, InteractionHand hand,
                                              BlockPos clicked, Direction face) {
        ItemStack menu = player.getItemInHand(hand);
        CompoundTag tag = menu.getTag();
        if (tag == null || !tag.contains(M_MACHINE)) {
            player.displayClientMessage(Component.translatable("message.business.menu.need_bind"), true);
            return false;
        }
        BlockPos machine = BlockPos.of(tag.getLong(M_MACHINE));
        String dim = tag.getString(M_DIM);
        if (!dim.equals(level.dimension().location().toString())) {
            player.displayClientMessage(Component.translatable("message.business.menu.wrong_dim"), true);
            return false;
        }
        if (machine.distSqr(clicked) > BIND_RADIUS * BIND_RADIUS) {
            player.displayClientMessage(Component.translatable("message.business.menu.too_far"), true);
            return false;
        }

        BlockEntity be = level.getBlockEntity(clicked);
        BlockPos point;
        boolean container = false;
        if (be != null && be.getCapability(ForgeCapabilities.ITEM_HANDLER, face).isPresent()) {
            point = clicked;
            container = true;
        } else {
            point = clicked.relative(face);
            if (!isValidServePos(level, point)) {
                player.displayClientMessage(Component.translatable("message.business.menu.bad_point"), true);
                return false;
            }
        }

        CompoundTag dp = new CompoundTag();
        dp.putInt("x", point.getX());
        dp.putInt("y", point.getY());
        dp.putInt("z", point.getZ());
        dp.putString("dim", level.dimension().location().toString());
        dp.putBoolean("container", container);
        tag.put(M_DELIVERY_POS, dp);
        return true;
    }

    private static boolean isValidServePos(ServerLevel level, BlockPos pos) {
        if (!level.getBlockState(pos).canBeReplaced()) return false;
        BlockState below = level.getBlockState(pos.below());
        return below.isFaceSturdy(level, pos.below(), Direction.UP);
    }

    /**
     * 玩家手持餐盘右键放置的合法位置：清空可替换、且下方有支撑面（与送餐点口径一致）。
     * 公开给 {@code DineInPlateHandler} 用，避免玩家把餐盘贴墙/悬空乱放。
     */
    public static boolean isValidDineInPlacePos(ServerLevel level, BlockPos pos) {
        return level != null && pos != null && isValidServePos(level, pos);
    }

    public static boolean canOpenOrderMenu(ItemStack menu) {
        CompoundTag t = menu.getTag();
        return t != null && t.contains(M_MACHINE) && t.contains(M_FOODS) && t.contains(M_DELIVERY_POS);
    }

    // ===== 3. 提交下单（GUI 网络包 → 服务端） =====
    public static void submitOrder(ServerLevel level, ServerPlayer buyer, ItemStack menuStack,
                                   LinkedHashMap<String, Integer> selection, int timeTier, int tipTier) {
        submitOrder(level, buyer, menuStack, selection, timeTier, tipTier, false);
    }

    public static void submitOrder(ServerLevel level, ServerPlayer buyer, ItemStack menuStack,
                                   LinkedHashMap<String, Integer> selection, int timeTier, int tipTier, boolean dineIn) {
        timeTier = clampTimeTier(timeTier);
        tipTier = clampTipTier(tipTier);
        CompoundTag tag = menuStack.getTag();
        if (tag == null || !tag.contains(M_MACHINE) || !tag.contains(M_FOODS)) {
            fail(buyer, "message.business.order.need_bind");
            return;
        }
        if (!tag.contains(M_DELIVERY_POS)) {
            fail(buyer, "message.business.order.need_point");
            return;
        }
        CompoundTag snap = tag.getCompound(M_FOODS);

        CompoundTag foodList = new CompoundTag();
        int kinds = 0;
        for (Map.Entry<String, Integer> e : selection.entrySet()) {
            String id = e.getKey();
            int cnt = e.getValue();
            if (cnt <= 0) continue;
            if (!snap.contains(id)) {
                fail(buyer, "message.business.order.invalid_food");
                return;
            }
            if (cnt > MAX_PER_KIND) cnt = MAX_PER_KIND;
            foodList.putInt(id, cnt);
            kinds++;
        }
        if (kinds == 0) {
            fail(buyer, "message.business.order.empty");
            return;
        }
        if (kinds > MAX_KINDS) {
            fail(buyer, "message.business.order.too_many_kinds");
            return;
        }

        BlockPos machine = BlockPos.of(tag.getLong(M_MACHINE));
        String dim = tag.getString(M_DIM);
        if (!dim.equals(level.dimension().location().toString())) {
            fail(buyer, "message.business.menu.wrong_dim");
            return;
        }
        CompoundTag dp = tag.getCompound(M_DELIVERY_POS);

        OrderMachineBlockEntity mbe =
                level.getBlockEntity(machine) instanceof OrderMachineBlockEntity m ? m : null;
        int machineLevel = mbe != null ? mbe.snapshotStats().level() : 0;
        // 定价倍率按这份菜单从服务端记录取，客户端传来的数字一律不认（防伪造低倍菜单）
        int mult = shopMult(level, machine, menuIdOf(tag));

        int price = computeTotalPrice(foodList, machineLevel, mult, timeTier, tipTier, dineIn);
        int tipAmount = computeTipAmount(foodList, machineLevel, mult, tipTier, dineIn);
        if (price <= 0) {
            fail(buyer, "message.business.order.price_fail");
            return;
        }

        if (!CoinUtils.tryConsumeWithChange(buyer, price)) {
            buyer.displayClientMessage(
                    Component.translatable("message.business.order.not_enough_money", price).withStyle(ChatFormatting.RED),
                    false);
            return;
        }

        // 扣款后冻结于托管台账，买家拆包确认收货时才给店铺到账
        ItemStack order = createPlayerOrder(level, machine, mbe, foodList, buyer, dp, price, timeTier, dineIn, mult);
        CompoundTag onbt = order.getTag();
        if (onbt != null) {
            PlayerOrderEscrow.get(level.getServer()).createOrder(
                    onbt.getString(ModConstants.NBT_ORDER_ID),
                    price,
                    tipAmount,
                    buyer.getUUID(),
                    buyer.getName().getString(),
                    machine.asLong(),
                    level.dimension().location().toString(),
                    onbt.getLong(ModConstants.NBT_EXPIRY_TICK),
                    onbt.getInt(ModConstants.NBT_MACHINE_ID));
        }
        giveOrderToBuyer(level, buyer, order);

        buyer.displayClientMessage(
                Component.translatable("message.business.order.placed", price).withStyle(ChatFormatting.GREEN), false);
    }

    private static int computeBasePrice(CompoundTag foodList, int machineLevel) {
        return computeBasePrice(foodList, machineLevel, false);
    }

    private static int computeBasePrice(CompoundTag foodList, int machineLevel, boolean dineIn) {
        CompoundTag tmp = new CompoundTag();
        tmp.put(ModConstants.NBT_FOOD_LIST, foodList);
        tmp.putInt(ModConstants.NBT_TYPE, 0);
        // 堂食 Delivery=false → OTC recalcPrestige 不加外带倍率；外卖 true 保持旧口径
        tmp.putBoolean(ModConstants.NBT_DELIVERY, !dineIn);
        tmp.putBoolean(ModConstants.NBT_URGENT, false);
        tmp.putBoolean(ModConstants.NBT_IS_LONG_DISTANCE, false);
        return OrderGenerator.recalcPrestigeFromNbt(tmp, machineLevel);
    }

    // Only the server escrow determines the shop and the amount, never the buyer's package.
    static void creditOrder(MinecraftServer server, String orderId, PlayerOrderEscrow.Entry entry,
                            int amount, int tip) {
        ServerLevel shop = levelByDim(server, entry.machineDim);
        if (shop == null) {
            // Preserve the original dimension key even while the dimension is unavailable.
            ShopEarnings.get(server.overworld()).add(ShopEarnings.key(entry.machineDim, entry.machinePos), amount);
            return;
        }
        BlockPos machine = BlockPos.of(entry.machinePos);
        // 收银机入账成功：钱已进收银机账本，这里只补发店主到账提示，不能再走 creditShop 发币
        if (CashRegisterBridge.pay(shop, machine, entry.machineId, PlayerOrderEscrow.number(orderId), amount, tip))
            notifyOrderEarned(shop, machine, amount, tip, entry.buyerName);
        else
            creditShop(shop, machine, amount, tip, entry.buyerName);
    }

    /** 与「下单了」本体一致的订单完成提示（金色），有以小费时带上顾客名。 */
    public static MutableComponent orderEarnedMessage(int amount, String customerName, int tipAmount) {
        if (tipAmount > 0) {
            String customer = customerName == null || customerName.isBlank()
                    ? Component.translatable("keyword.ordertocook.customer").getString()
                    : customerName;
            return Component.translatable("message.ordertocook.order_completed_with_tip", amount, customer, tipAmount)
                    .withStyle(ChatFormatting.GOLD);
        }
        return Component.translatable("message.ordertocook.order_complete", amount)
                .withStyle(ChatFormatting.GOLD);
    }

    /** 给在线店主发到账提示（直接发币与收银机入账共用同一文案）。 */
    static void notifyOrderEarned(ServerLevel level, BlockPos machine, int amount, int tipAmount, String customerName) {
        if (amount <= 0) return;
        OrderMachineBlockEntity mbe =
                level.getBlockEntity(machine) instanceof OrderMachineBlockEntity m ? m : null;
        String ownerName = readOwnerName(mbe);
        if (ownerName == null || ownerName.isBlank()) return;
        ServerPlayer owner = level.getServer().getPlayerList().getPlayerByName(ownerName);
        if (owner == null) return;
        owner.displayClientMessage(orderEarnedMessage(amount, customerName, tipAmount), false);
    }

    /**
     * 给店铺到账：店主在线直接发放，否则按「维度#打单机坐标」计入 ShopEarnings 待领。
     */
    public static void creditShop(ServerLevel level, BlockPos machine, int amount, int tipAmount, String customerName) {
        if (amount <= 0) return;
        OrderMachineBlockEntity mbe =
                level.getBlockEntity(machine) instanceof OrderMachineBlockEntity m ? m : null;
        String ownerName = readOwnerName(mbe);
        if (ownerName != null && !ownerName.isBlank()) {
            ServerPlayer owner = level.getServer().getPlayerList().getPlayerByName(ownerName);
            if (owner != null) {
                CoinUtils.giveCoins(owner, amount);
                owner.displayClientMessage(orderEarnedMessage(amount, customerName, tipAmount), false);
                return;
            }
        }
        ShopEarnings.get(level)
                .add(ShopEarnings.key(level.dimension().location().toString(), machine.asLong()), amount);
    }

    private static ItemStack createPlayerOrder(ServerLevel level, BlockPos machine, OrderMachineBlockEntity mbe,
                                               CompoundTag foodList, ServerPlayer buyer, CompoundTag dp, int price, int timeTier,
                                               boolean dineIn, int mult) {
        ItemStack order = new ItemStack(OtcCompat.ORDER());
        CompoundTag nbt = new CompoundTag();
        nbt.put(ModConstants.NBT_FOOD_LIST, foodList);
        String orderId = cn.breezeth.ordertocook.core.OtcRuntimeIdState.get(level).allocateOrderId();
        nbt.putString(ModConstants.NBT_ORDER_ID, orderId);
        nbt.putInt(ModConstants.NBT_TYPE, 0);
        // 堂食 Delivery=false → PackagingBridge 走 PLATE 装盘；外卖 true 走 PACK
        nbt.putBoolean(ModConstants.NBT_DELIVERY, !dineIn);
        if (dineIn) nbt.putBoolean(DINEIN_ORDER, true);
        nbt.putBoolean(ModConstants.NBT_URGENT, false);
        nbt.putBoolean(ModConstants.NBT_IS_LONG_DISTANCE, false);
        nbt.putLong(ModConstants.NBT_EXPIRY_TICK, level.getGameTime() + TIME_TIER_TICKS[timeTier]);
        nbt.putInt(ModConstants.NBT_PRESTIGE, price);
        // 快照下单时的定价倍率：店主此后改倍率不影响这一单的展示与分账
        nbt.putInt(NBT_PRICE_MULT, ShopConfig.clampMult(mult));
        nbt.putString(ModConstants.NBT_CUSTOMER_NAME, buyer.getName().getString());
        nbt.putBoolean(PLAYER_ORDER, true);
        nbt.putBoolean(PLAYER_PACKAGE, true);
        nbt.putUUID(BUYER_UUID, buyer.getUUID());
        nbt.putString(BUYER_NAME, buyer.getName().getString());
        nbt.put(PLAYER_DELIVERY_POS, dp.copy());
        if (mbe != null) {
            nbt.putInt(ModConstants.NBT_MACHINE_ID, mbe.ensureMachineId(level));
            nbt.putLong(ModConstants.NBT_MACHINE_POS, machine.asLong());
            nbt.putString(ModConstants.NBT_MACHINE_DIM, level.dimension().location().toString());
        }
        order.setTag(nbt);
        order.setHoverName(buildOrderDisplayName(buyer.getName().getString(), foodList, timeTier));
        return order;
    }

    /**
     * 玩家订单显示名：按菜品种类数反推套餐档次（颜色对齐 OTC 稀有度），
     * 并按时限档位追加「加急 / 特急」后缀。买家名与"的"为白色，档次名带稀有度色。
     */
    public static net.minecraft.network.chat.MutableComponent buildOrderDisplayName(
            String buyerName, CompoundTag foodList, int timeTier) {
        int kinds = foodList != null ? foodList.getAllKeys().size() : 0;
        String tierKey;
        ChatFormatting tierColor;
        if (kinds <= 1) {
            tierKey = "order.business.name.tier0"; tierColor = ChatFormatting.WHITE;
        } else if (kinds == 2) {
            tierKey = "order.business.name.tier1"; tierColor = ChatFormatting.GREEN;
        } else if (kinds == 3) {
            tierKey = "order.business.name.tier2"; tierColor = ChatFormatting.BLUE;
        } else if (kinds == 4) {
            tierKey = "order.business.name.tier3"; tierColor = ChatFormatting.LIGHT_PURPLE;
        } else {
            tierKey = "order.business.name.tier4"; tierColor = ChatFormatting.RED;
        }

        net.minecraft.network.chat.MutableComponent builder = Component.literal(buyerName + "的")
                .append(Component.translatable(tierKey).withStyle(tierColor));
        if (timeTier == 1) {
            builder.append(Component.translatable("order.business.suffix.rush").withStyle(ChatFormatting.GOLD));
        } else if (timeTier == 2) {
            builder.append(Component.translatable("order.business.suffix.express").withStyle(ChatFormatting.RED));
        }
        return builder;
    }

    private static void giveOrderToBuyer(ServerLevel level, ServerPlayer buyer, ItemStack order) {
        ItemStack rem = ItemHandlerHelper.insertItemStacked(new InvWrapper(buyer.getInventory()), order, false);
        if (!rem.isEmpty()) {
            Block.popResource(level, buyer.blockPosition(), rem);
        }
    }

    // ===== 4. 送达：在送餐点放成包裹方块（容器则入容器） =====
    // 注意：香草纪元环境下 OTC 为 fabric 版，经信雅互联(Connector) 强制在 Forge 运行。运行时实际加载的
    // TakeoutBagBlock / TakeoutBagBlockEntity 与 maid 模组处于不同类加载器、且字段类型与 Forge 编译期不一致
    // （例如 ModBlocks.TAKEOUT_BAG 在 fabric 版是裸 Block 而非 RegistryObject，调用 .get() 会抛 NoSuchFieldError）。
    // 因此此处严禁直接引用 OTC 的 ModBlocks / TakeoutBagBlock / TakeoutBagBlockEntity / TakeoutBagItem 等类型，
    // 一律改为：从全局注册表按注册名取方块 + 反射写堆叠，确保跨 loader 安全（农场物语 Forge 版同样适用）。
    public static boolean placePackageAt(ServerLevel level, ItemStack pkg, BlockPos pos) {
        if (pkg.isEmpty()) return false;

        // 堂食订单(DINEIN_ORDER)/Delivery=false 一律当餐盘：堂食必须落成展示方块才能开盖取食，
        // 即使取餐点是容器也不塞箱子（塞进去就永远没有开盖动画），放不下就由调用方掉落处理。
        CompoundTag pkgTag = pkg.getTag();
        boolean dineIn = pkgTag != null && (pkgTag.getBoolean(DINEIN_ORDER)
                || (pkgTag.contains(ModConstants.NBT_DELIVERY) && !pkgTag.getBoolean(ModConstants.NBT_DELIVERY)));

        // 1. 送餐点本身是容器（如箱子）：直接入容器（使用 Forge 能力，跨 loader 安全）
        BlockEntity be = level.getBlockEntity(pos);
        if (!dineIn && be != null) {
            IItemHandler handler = be.getCapability(ForgeCapabilities.ITEM_HANDLER, null).orElse(null);
            if (handler != null) {
                ItemStack rem = ItemHandlerHelper.insertItemStacked(handler, pkg.copy(), false);
                if (rem.isEmpty()) {
                    pkg.shrink(1);
                    return true;
                }
            }
        }

        if (!level.getBlockState(pos).canBeReplaced()) return false;

        // 2. 判定是外卖袋还是餐盘：堂食一律餐盘，否则优先用打包标记，最后回退注册名
        boolean isBag = !dineIn && isPlayerPackageOrBag(pkg);

        Block block = getOtcBlock(pkg, isBag ? "takeout_bag" : "food_plate_display");
        if (block == null || block == Blocks.AIR) {
            Diag.flow("deliver.no_otc_block", "送达: 找不到对应 OTC 方块(是外卖袋={}), 无法在 {} 放置包裹", isBag, pos);
            return false;
        }
        BlockState bs = block.defaultBlockState();
        // 朝向属性跨 loader 安全：从 BlockState 动态取属性，不引用 OTC 类静态字段
        var facingProp = bs.getBlock().getStateDefinition().getProperty("facing");
        if (facingProp instanceof net.minecraft.world.level.block.state.properties.DirectionProperty dp) {
            bs = bs.setValue(dp, Direction.NORTH);
        }
        level.setBlock(pos, bs, Block.UPDATE_ALL);

        // 3. 写入堆叠：用反射调用 setBagStack/setPlateStack（与 getTakeoutBagStack/clearTakeoutBag 一致），
        //    避免 instanceof TakeoutBagBlockEntity（跨类加载器下类型判断不可靠）
        BlockEntity placed = level.getBlockEntity(pos);
        if (placed != null) {
            ItemStack toPlace = pkg.copy();
            if (!isBag) {
                // 堂食餐盘落位即打送达标记：右键开盖取食只认这个标记，操作台上方未标记的餐盘放行店主拿走
                CompoundTag pt = toPlace.getOrCreateTag();
                pt.putBoolean(DINEIN_AT_POINT, true);
                pt.putBoolean(PLAYER_PACKAGE, true);
            }
            if (setStackOnBlockEntityReflective(placed, toPlace)) {
                // 堂食餐盘落位 = 已装盘送达：托管推进到「已打包」，否则开盖会被 canUnpack
                // 当成未打包订单拒绝（表现为「订单已超时或已处理」）。
                if (!isBag) markPlatePacked(level, toPlace);
                pkg.shrink(1);
                return true;
            }
        }
        return false;
    }

    /** 堂食餐盘已生成（装盘或送达）：把托管从订单期推进到已打包，供开盖结算校验放行。 */
    private static void markPlatePacked(ServerLevel level, ItemStack plate) {
        if (level.getServer() == null || plate == null) return;
        CompoundTag t = plate.getTag();
        if (t == null) return;
        String oid = PlayerOrderEscrow.key(t, level);
        if (oid.isEmpty()) return;
        PlayerOrderEscrow.get(level.getServer()).markPacked(oid);
    }

    /** 跨 loader 安全：从全局注册表按注册名取 OTC 方块（namespace 与物品保持一致，默认 ordertocook）。 */
    private static Block getOtcBlock(ItemStack pkg, String path) {
        ResourceLocation itemRl = BuiltInRegistries.ITEM.getKey(pkg.getItem());
        String namespace = itemRl.getNamespace();
        if (namespace == null || namespace.isEmpty() || namespace.equals("minecraft")) {
            namespace = "ordertocook";
        }
        return BuiltInRegistries.BLOCK.get(new ResourceLocation(namespace, path));
    }

    /** 判定 pkg 是否为玩家外卖袋（玩家订单包裹一定是外卖袋）。优先 NBT 标记，回退注册名。 */
    private static boolean isPlayerPackageOrBag(ItemStack stack) {
        CompoundTag t = stack.getTag();
        if (t != null && (t.getBoolean(PLAYER_PACKAGE) || t.getBoolean(PLAYER_ORDER))) {
            return true;
        }
        String name = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        return name.contains("takeout") || name.contains("bag");
    }

    /** 跨 loader 安全：用反射把堆叠写入 OTC 方块实体（setBagStack / setPlateStack / 兼容别名）。 */
    public static boolean setStackOnBlockEntityReflective(BlockEntity be, ItemStack stack) {
        if (be == null) return false;
        try {
            for (java.lang.reflect.Method m : be.getClass().getMethods()) {
                String n = m.getName();
                if (n.equals("setBagStack") || n.equals("setTakeoutStack")
                        || n.equals("setItemStack") || n.equals("setPlateStack")) {
                    Class<?>[] params = m.getParameterTypes();
                    if (params.length == 1 && ItemStack.class.isAssignableFrom(params[0])) {
                        m.invoke(be, stack);
                        return true;
                    }
                }
            }
        } catch (Throwable t) {
            Diag.warnEvery("deliver.snapshot_write_fail", 600L, "送达: 反射写入包裹堆叠失败", t);
        }
        return false;
    }

    // ===== 5. 拆包：成品进背包、溢出掉脚下；成功后店铺才收款 =====
    public static void unpack(Level level, Player player, ItemStack pkg) {
        CompoundTag nbt = pkg.getTag();
        if (nbt == null || !nbt.getBoolean(PLAYER_PACKAGE)) return;
        if (nbt.getBoolean(UNPACKED)) return;

        MinecraftServer server = level.getServer();
        String orderId = PlayerOrderEscrow.key(nbt, level);
        boolean escrowed = server != null && !orderId.isEmpty();
        // 托管门控：已超时 / 已退款 / 已结算的包裹不可拆
        if (escrowed && !PlayerOrderEscrow.get(server).canUnpack(orderId, server.overworld().getGameTime())) {
            player.displayClientMessage(
                    Component.translatable("message.business.order.package_invalid").withStyle(ChatFormatting.RED),
                    false);
            return;
        }

        CompoundTag foodList = nbt.getCompound(ModConstants.NBT_FOOD_LIST);

        // 有交付快照就按真实物品发（品质/烟火气/酿造等级都在栈上）；没有则是旧存档或非冰箱来源，走重建。
        ListTag snapshot = nbt.getList(DeliverySnapshot.MRB_STACKS, Tag.TAG_COMPOUND);
        if (!snapshot.isEmpty()) {
            giveFromSnapshot(level, player, foodList, snapshot, null, null);
        } else {
            for (String key : foodList.getAllKeys()) {
                var rl = ResourceLocation.tryParse(key);
                if (rl == null || !BuiltInRegistries.ITEM.containsKey(rl)) continue;
                Item item = BuiltInRegistries.ITEM.get(rl);
                ItemStack give = new ItemStack(item, foodList.getInt(key));
                ItemStack rem = ItemHandlerHelper.insertItemStacked(new InvWrapper(player.getInventory()), give, false);
                if (!rem.isEmpty()) {
                    Block.popResource(level, player.blockPosition(), rem);
                }
            }
        }
        level.playSound(null, player.blockPosition(), SoundEvents.ITEM_PICKUP, SoundSource.PLAYERS, 0.4f, 1.2f);
        nbt.putBoolean(UNPACKED, true);
        pkg.shrink(1);

        // 确认收货：托管记录结算，全额给店铺到账
        if (escrowed) {
            PlayerOrderEscrow.Entry e = PlayerOrderEscrow.get(server).settle(orderId);
            if (e != null) {
                creditOrder(server, orderId, e, e.amount, e.tipAmount);
            }
        }
    }

    // ===== 堂食餐盘：结算与给食物（供 DineInPlateHandler 与餐盘拆包复用） =====

    /**
     * 堂食开盖结算：确认托管、全额给店铺到账，并在餐盘堆叠上打结算标记（幂等）。
     * 只有买家本人可开盖；返回 false 表示校验失败（非买家/托管不可结算），调用方应取消开盖。
     */
    public static boolean settleDineIn(Level level, Player player, ItemStack plate) {
        CompoundTag nbt = plate.getTag();
        if (nbt == null) return false;
        if (!nbt.hasUUID(BUYER_UUID) || !player.getUUID().equals(nbt.getUUID(BUYER_UUID))) return false;
        // 已结算过：直接放行取食，不重复打钱
        if (nbt.getBoolean(UNPACKED)) return false;
        if (nbt.getBoolean(DINEIN_SETTLED)) return true;
        MinecraftServer server = level.getServer();
        String orderId = PlayerOrderEscrow.key(nbt, level);
        if (server == null || orderId.isEmpty()) {
            // 无托管（如手动放置的餐盘）也允许开盖，但不打钱
            nbt.putBoolean(DINEIN_SETTLED, true);
            plate.setTag(nbt);
            return true;
        }
        PlayerOrderEscrow escrow = PlayerOrderEscrow.get(server);
        // 兜底：餐盘实物已经摆在取餐点，说明确实装好盘了。若装盘/送达环节漏了 markPacked，
        // 这里补推一次，避免开盖被 canUnpack 当成「未打包订单」直接拒绝。
        // 已超时退款被移出台账的订单不受影响：markPacked 找不到条目，仍会走下面的拒绝分支。
        escrow.markPacked(orderId);
        if (!escrow.canUnpack(orderId, server.overworld().getGameTime())) {
            Diag.flow("dine.open_rejected", "[堂食] 开盖被拒 orderId={} 托管={}", orderId, escrow.describe(orderId, server.overworld().getGameTime()));
            player.displayClientMessage(
                    Component.translatable("message.business.order.package_invalid").withStyle(ChatFormatting.RED), false);
            return false;
        }
        PlayerOrderEscrow.Entry e = escrow.settle(orderId);
        if (e != null) {
            creditOrder(server, orderId, e, e.amount, e.tipAmount);
        }
        nbt.putBoolean(DINEIN_SETTLED, true);
        plate.setTag(nbt); // 显式回写，不依赖 getPlateStack 返回活对象的实现细节
        return true;
    }

    /**
     * 按通用分批算法取本批应发的食物种类键（余数优先放前，每批把该种全部数量给玩家）。
     * B=min(K,3)，base=K/B，rem=K%B；step 从 1 开始（开盖后第一批为 1）。
     * 返回空数组表示已无批次（调用方应收脏盘）。
     */
    public static String[] dineInBatchKeys(CompoundTag foodList, int step) {
        java.util.List<String> keys = new java.util.ArrayList<>(foodList.getAllKeys());
        // CompoundTag 键序不保证稳定：排序后分批，保证同一订单每次右键批次内容一致
        java.util.Collections.sort(keys);
        if (keys.isEmpty()) return new String[0];
        int k = keys.size();
        int b = Math.min(k, 3);
        int base = k / b;
        int rem = k % b;
        if (step < 1 || step > b) return new String[0];
        int size = base + (step - 1 < rem ? 1 : 0);
        int start = 0;
        for (int i = 0; i < step - 1; i++) {
            start += base + (i < rem ? 1 : 0);
        }
        int end = Math.min(k, start + size);
        return keys.subList(start, end).toArray(new String[0]);
    }

    public static int dineInBatchCount(CompoundTag foodList) {
        int k = foodList != null ? foodList.getAllKeys().size() : 0;
        return k == 0 ? 0 : Math.min(k, 3);
    }

    /** 把指定种类键的食物堆发给玩家，溢出掉脚边。 */
    public static void giveDineInFoods(Level level, Player player, CompoundTag foodList, String[] keys) {
        giveDineInFoods(level, player, foodList, keys, null);
    }

    /**
     * 堂食分批发放：优先用餐盘上的交付快照（{@link DeliverySnapshot#MRB_STACKS}）还原真实物品。
     *
     * <p>{@code plateNbt} 非空时，发完会把「本批没发到的快照条目」写回餐盘，
     * 保证下一批不会重复发同一瓶酒（同一 id 可能有多条不同品质的栈）。
     */
    public static void giveDineInFoods(Level level, Player player, CompoundTag foodList, String[] keys,
                                       CompoundTag plateNbt) {
        if (keys.length == 0) return;
        ListTag snapshot = plateNbt == null
                ? null
                : plateNbt.getList(DeliverySnapshot.MRB_STACKS, Tag.TAG_COMPOUND);
        if (snapshot != null && !snapshot.isEmpty()) {
            java.util.Set<String> only = new java.util.HashSet<>();
            for (String key : keys) {
                only.add(key);
            }
            giveFromSnapshot(level, player, foodList, snapshot, only, plateNbt);
            level.playSound(null, player.blockPosition(), SoundEvents.ITEM_PICKUP, SoundSource.PLAYERS, 0.4f, 1.2f);
            return;
        }
        for (String key : keys) {
            var rl = ResourceLocation.tryParse(key);
            if (rl == null || !BuiltInRegistries.ITEM.containsKey(rl)) continue;
            ItemStack give = new ItemStack(BuiltInRegistries.ITEM.get(rl), Math.max(1, foodList.getInt(key)));
            ItemStack rem = ItemHandlerHelper.insertItemStacked(new InvWrapper(player.getInventory()), give, false);
            if (!rem.isEmpty()) Block.popResource(level, player.blockPosition(), rem);
        }
        level.playSound(null, player.blockPosition(), SoundEvents.ITEM_PICKUP, SoundSource.PLAYERS, 0.4f, 1.2f);
    }

    /**
     * 按交付快照发放食物：真实物品栈原样给玩家，烟火气按「当前时间 + 剩余」还原。
     *
     * <p>快照里的物品数量与订单 {@code FoodList} 逐 id 对齐：
     * <ul>
     *   <li>{@code onlyIds} 非空时只发这些 id（堂食分批用），其余条目写回 {@code carryBack} 留给下一批；</li>
     *   <li>订单要求多于快照的部分（改 NBT 作弊 / 旧包裹）按 id 重建补齐，避免少给；</li>
     *   <li>快照多于订单的部分不发放，留在 {@code carryBack} 里（正常不会出现）。</li>
     * </ul>
     */
    public static void giveFromSnapshot(Level level, Player player, CompoundTag foodList, ListTag snapshot,
                                        java.util.Set<String> onlyIds, CompoundTag carryBack) {
        Map<String, Integer> budget = new LinkedHashMap<>();
        for (String key : foodList.getAllKeys()) {
            if (onlyIds != null && !onlyIds.contains(key)) continue;
            int need = foodList.getInt(key);
            if (need > 0) {
                budget.put(key, need);
            }
        }
        ListTag left = new ListTag();
        for (int i = 0; i < snapshot.size(); i++) {
            CompoundTag entry = snapshot.getCompound(i);
            ItemStack stack = DeliverySnapshot.read(entry, level);
            if (stack.isEmpty()) continue;
            String id = DeliverySnapshot.itemId(stack);
            Integer allow = budget.get(id);
            if (allow == null || allow <= 0) {
                left.add(entry.copy()); // 不属于本批 / 这个 id 已发够，留给下一次
                continue;
            }
            int take = Math.min(stack.getCount(), allow);
            if (stack.getCount() > take) {
                ItemStack rest = stack.copy();
                rest.setCount(stack.getCount() - take);
                left.add(DeliverySnapshot.write(rest, level));
            }
            stack.setCount(take);
            budget.put(id, allow - take);
            DeliverySnapshot.restoreHeat(stack, level);
            giveTo(level, player, stack);
        }
        // 快照不足时按订单重建补齐（旧包裹、改过 NBT、或食材来源不是 OTC 冰箱）
        for (Map.Entry<String, Integer> e : budget.entrySet()) {
            if (e.getValue() <= 0) continue;
            ResourceLocation rl = ResourceLocation.tryParse(e.getKey());
            if (rl == null || !BuiltInRegistries.ITEM.containsKey(rl)) continue;
            giveTo(level, player, new ItemStack(BuiltInRegistries.ITEM.get(rl), e.getValue()));
        }
        if (carryBack != null) {
            if (left.isEmpty()) {
                carryBack.remove(DeliverySnapshot.MRB_STACKS);
            } else {
                carryBack.put(DeliverySnapshot.MRB_STACKS, left);
            }
        }
    }

    /** 给玩家一个栈，背包放不下就掉脚边。 */
    private static void giveTo(Level level, Player player, ItemStack stack) {
        if (stack.isEmpty()) return;
        ItemStack rem = ItemHandlerHelper.insertItemStacked(new InvWrapper(player.getInventory()), stack, false);
        if (!rem.isEmpty()) {
            Block.popResource(level, player.blockPosition(), rem);
        }
    }

    /**
     * 背包/掉落餐盘一步拆包：给全部食物 + 额外一个脏餐盘 + 结算（开盖已结算则跳过打钱）。
     * 用于手动开店 Q 键丢顾客、取餐点被占掉落两种情况。
     */
    public static void unpackDineInPlate(Level level, Player player, ItemStack plate) {
        if (!settleDineIn(level, player, plate)) return;
        CompoundTag nbt = plate.getTag();
        if (nbt == null) return;
        if (nbt.getBoolean(UNPACKED)) return;
        CompoundTag foodList = nbt.getCompound(ModConstants.NBT_FOOD_LIST);
        String[] all = foodList.getAllKeys().toArray(new String[0]);
        giveDineInFoods(level, player, foodList, all, nbt);

        // 额外给一个脏餐盘（跨 loader 安全：从注册表按注册名取物品）
        ResourceLocation dirtyId = new ResourceLocation("ordertocook", "dirty_plate");
        if (BuiltInRegistries.ITEM.containsKey(dirtyId)) {
            ItemStack rem = ItemHandlerHelper.insertItemStacked(
                    new InvWrapper(player.getInventory()), new ItemStack(BuiltInRegistries.ITEM.get(dirtyId)), false);
            if (!rem.isEmpty()) Block.popResource(level, player.blockPosition(), rem);
        }

        nbt.putBoolean(UNPACKED, true);
        plate.shrink(1);
    }

    /** 该堆叠是否为堂食餐盘物品（按注册名判定，跨 loader 安全）。 */
    public static boolean isDineInPlateItem(ItemStack stack) {
        if (stack.isEmpty()) return false;
        ResourceLocation rl = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return rl != null && "ordertocook".equals(rl.getNamespace()) && rl.getPath().contains("food_plate");
    }

    /**
     * 送餐点是否被上一单尚未取走、且仍有效的玩家包裹挡住。
     * 此时新包裹只是没地方放，既没超时也没消失，不能按送达失败作废托管。
     * 只读方块实体里的堆叠（反射 getBagStack/getPlateStack），跨 loader 安全，不改任何状态。
     */
    public static boolean isBlockedByUncollectedPackage(ServerLevel level, BlockPos pos) {
        ItemStack stored = readStoredPackageReflective(level.getBlockEntity(pos));
        if (stored.isEmpty()) return false;
        CompoundTag tag = stored.getTag();
        if (tag == null || !tag.getBoolean(PLAYER_PACKAGE) || tag.getBoolean(UNPACKED)) return false;
        MinecraftServer server = level.getServer();
        if (server == null) return true; // 托管状态无法确认时保守地不算失败
        String orderId = PlayerOrderEscrow.key(tag, level);
        return orderId.isEmpty() || PlayerOrderEscrow.get(server).canUnpack(orderId, server.overworld().getGameTime());
    }

    public static ItemStack readStoredPackageReflective(BlockEntity be) {
        if (be == null) return ItemStack.EMPTY;
        try {
            for (java.lang.reflect.Method m : be.getClass().getMethods()) {
                String n = m.getName();
                if (!n.equals("getBagStack") && !n.equals("getPlateStack")
                        && !n.equals("getTakeoutStack") && !n.equals("getItemStack")) continue;
                if (m.getParameterCount() == 0 && ItemStack.class.isAssignableFrom(m.getReturnType())) {
                    Object v = m.invoke(be);
                    return v instanceof ItemStack s ? s : ItemStack.EMPTY;
                }
            }
        } catch (Throwable t) {
            // 读取失败按「未被占用」处理，保持原有失败语义
        }
        return ItemStack.EMPTY;
    }

    /** 送达失败（容器满 / 找不到送餐点等）：半退结算，失效包裹掉落到世界。 */
    public static void handleDeliveryFailure(ServerLevel level, ItemStack pkg, Entity dropAt) {
        handleDeliveryFailure(level, pkg, dropAt, true);
    }

    /**
     * @param invalidate 是否作废托管。被上一单未取走的包裹挡位时传 false：
     *                   包裹仍是原来那一个、没超时也没消失，玩家拾起后可正常拆包结算。
     */
    public static void handleDeliveryFailure(ServerLevel level, ItemStack pkg, Entity dropAt, boolean invalidate) {
        if (pkg == null || pkg.isEmpty()) return;
        CompoundTag t = pkg.getTag();
        MinecraftServer server = level.getServer();
        String orderId = t != null ? PlayerOrderEscrow.key(t, level) : "";
        if (invalidate && server != null && !orderId.isEmpty()) {
            PlayerOrderEscrow.get(server).reportDeliveryFailure(server, orderId);
        }
        Block.popResource(level, dropAt.blockPosition(), pkg);
    }

    private static ServerLevel levelByDim(MinecraftServer server, String dim) {
        if (dim == null) return null;
        for (ServerLevel lvl : server.getAllLevels()) {
            if (lvl.dimension().location().toString().equals(dim)) return lvl;
        }
        return null;
    }

    private static String readOwnerName(OrderMachineBlockEntity mbe) {
        if (mbe == null) return null;
        try {
            Field f = findField(mbe.getClass(), "restaurantOwner");
            if (f != null) {
                Object v = f.get(mbe);
                return v instanceof String s ? s : null;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Field findField(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldError | NoSuchFieldException ignored) {}
        }
        return null;
    }

    private static void fail(ServerPlayer player, String key) {
        player.displayClientMessage(Component.translatable(key).withStyle(ChatFormatting.RED), false);
    }

    // ===== 店主右键打单机：自动领取离线期间的待领收益 =====
    @Mod.EventBusSubscriber(modid = "maid_restaurant_business")
    public static class EventHandlers {
        @SubscribeEvent
        public static void onLogin(net.minecraftforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent event) {
            if (event.getEntity() instanceof ServerPlayer sp && sp.getServer() != null) {
                PlayerRefunds.get(sp.getServer()).grantOnLogin(sp);
            }
        }

        @SubscribeEvent
        public static void onRightClickMachine(PlayerInteractEvent.RightClickBlock event) {
            Level level = event.getLevel();
            if (level.isClientSide || !(level instanceof ServerLevel sl)) return;
            BlockPos pos = event.getPos();
            if (!(sl.getBlockEntity(pos) instanceof OrderMachineBlockEntity mbe)) return;
            Player player = event.getEntity();
            String owner = readOwnerName(mbe);
            if (owner == null || !owner.equals(player.getName().getString())) return;
            String key = ShopEarnings.key(sl.dimension().location().toString(), pos.asLong());
            int amount = ShopEarnings.get(sl).take(key);
            if (amount == 0 && sl != sl.getServer().overworld())
                amount = ShopEarnings.get(sl.getServer().overworld()).take(key);
            if (amount > 0) {
                CoinUtils.giveCoins(player, amount);
                player.displayClientMessage(
                        Component.translatable("message.business.order.claim", amount).withStyle(ChatFormatting.GOLD),
                        false);
            }
        }
    }
}
