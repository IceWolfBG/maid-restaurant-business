package com.icewolf.maidrestaurant.business.core;

import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * 堂食餐盘「开盖取食」状态机（玩家订单专属）。
 *
 * 只对带 {@link PlayerOrderManager#DINEIN_AT_POINT} 送达标记的玩家餐盘方块生效：
 * 右键①=买家开盖（校验 BUYER_UUID、结算、定随机 variant、发第 1 批、phase1）；
 * 右键②/③=任何人取食，发下一批；末批把堆叠换成 dirty_plate、stage 推到 phase4，
 * 交回 DishwashingBridge 的现成洗碗闭环。OTC 普通顾客餐盘（无标记）完全放行原生逻辑。
 *
 * Connector 铁律：绝不引用 OTC 的 ModBlocks/FoodPlateBlock/FoodPlateBlockEntity 静态字段或 instanceof，
 * STAGE 属性用 getStateDefinition() 动态取，堆叠读写走 PlayerOrderManager 的反射方法。
 */
@Mod.EventBusSubscriber(modid = MaidRestaurantBusiness.MOD_ID)
public final class DineInPlateHandler {
    private static final int VARIANT_COUNT = 10;
    private static final int PHASE_LAST = 4; // 脏盘阶段

    private DineInPlateHandler() {}

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        Level level = event.getLevel();
        if (level.isClientSide) return;
        Player player = event.getEntity();

        // ① 手持玩家餐盘（非潜行）右键可放置处：落成餐盘展示方块，之后与侍者送达的餐盘走同一套开盖流程。
        //    放在开盖判定之前，但 tryPlacePlate 会主动避开已有餐盘方块（让位给下面的开盖）。
        if (tryPlacePlate(event, level, player)) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.SUCCESS);
            return;
        }

        BlockPos pos = event.getPos();
        BlockState state = level.getBlockState(pos);

        // 只认「餐盘展示方块」：用 stage 属性存在来识别，不 instanceof OTC 类
        IntegerProperty stageProp = stageProperty(state);
        if (stageProp == null) return;

        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return;
        ItemStack plate = PlayerOrderManager.readStoredPackageReflective(be);
        if (plate.isEmpty()) return;
        CompoundTag nbt = plate.getTag();
        if (nbt == null) return;
        // 玩家订单 + 送达标记才算；OTC 普通顾客餐盘放行原生（保留提前取走差评）
        if (!nbt.getBoolean(PlayerOrderManager.PLAYER_ORDER)) return;
        if (!nbt.getBoolean(PlayerOrderManager.DINEIN_AT_POINT)) return;

        // 潜行 + 手持包裹时让 PlayerPackageInteractHandler 处理拆包，避免抢先
        if (player.isShiftKeyDown() && isPlayerPackageInHand(event)) return;

        // 脏盘阶段：不再由本处理器接管，交给右键拿走脏盘（走原生）
        int stage = state.getValue(stageProp);
        if (isDirtyStage(stage)) return;

        event.setCanceled(true);
        event.setCancellationResult(InteractionResult.SUCCESS);

        CompoundTag foodList = nbt.getCompound(cn.breezeth.ordertocook.core.ModConstants.NBT_FOOD_LIST);

        int step = nbt.getInt(PlayerOrderManager.DINEIN_STEP);

        // 旧存档兼容：上一版「开盖即发第 1 批」的餐盘没有 DINEIN_OPENED 但 STEP>0，
        // 必须按已开盖处理，否则会重掷 variant、把 STEP 归零，导致已取过的食物再发一遍。
        boolean opened = nbt.getBoolean(PlayerOrderManager.DINEIN_OPENED) || step > 0;

        if (!opened) {
            // 开盖：仅买家。这一步只做「揭盖 + 结算 + 定外观」，不发任何食物。
            if (!nbt.hasUUID(PlayerOrderManager.BUYER_UUID)
                    || !player.getUUID().equals(nbt.getUUID(PlayerOrderManager.BUYER_UUID))) {
                player.displayClientMessage(
                        Component.translatable("message.business.dinein.only_buyer").withStyle(ChatFormatting.RED), true);
                return;
            }
            if (!PlayerOrderManager.settleDineIn(level, player, plate)) return;
            PlayerOrderManager.setStackOnBlockEntityReflective(be, plate);
            nbt = plate.getTag();
            if (nbt == null) return;
            // 随机定一次 variant（1~10），开盖画面定这里
            int variant = 1 + level.getRandom().nextInt(VARIANT_COUNT);
            nbt.putInt(PlayerOrderManager.DINEIN_VARIANT, variant);
            nbt.putBoolean(PlayerOrderManager.DINEIN_OPENED, true);
            nbt.putInt(PlayerOrderManager.DINEIN_STEP, 0); // 尚未取食
            plate.setTag(nbt);
            setStage(level, posOf(be), state, stageProp, stageFor(variant, 1));
            // 必须写回：DINEIN_OPENED 落库后下次右键才会走「取食」而不是又走开盖
            PlayerOrderManager.setStackOnBlockEntityReflective(be, plate);
            return;
        }

        // 后续取食：任何人可操作。step = 已发批次数，本次发第 step+1 批
        int variant = Math.max(1, Math.min(VARIANT_COUNT, nbt.getInt(PlayerOrderManager.DINEIN_VARIANT)));
        giveBatchAndMaybeFinish(level, player, be, plate, state, stageProp, foodList, step + 1, nbt, variant);
    }

    /**
     * 发第 batch 批食物并推进状态。batch 从 1 开始；发完写 DINEIN_STEP=batch。
     * 末批（batch>=total）堆叠换 dirty_plate + phase4；中间批按 batch+1 推进吃食阶段（1=满盘,2,3=递减）。
     */
    private static void giveBatchAndMaybeFinish(Level level, Player player, BlockEntity be, ItemStack plate,
                                                BlockState state, IntegerProperty stageProp,
                                                CompoundTag foodList, int batch, CompoundTag nbt, int variant) {
        PlayerOrderManager.giveDineInFoods(level, player, foodList, PlayerOrderManager.dineInBatchKeys(foodList, batch), nbt);
        int total = PlayerOrderManager.dineInBatchCount(foodList);
        nbt.putInt(PlayerOrderManager.DINEIN_STEP, batch);
        if (batch >= total) {
            // 末批：堆叠换脏盘 + phase4，交给洗碗闭环
            net.minecraft.resources.ResourceLocation dirtyId =
                    new net.minecraft.resources.ResourceLocation("ordertocook", "dirty_plate");
            ItemStack dirty = net.minecraft.core.registries.BuiltInRegistries.ITEM.containsKey(dirtyId)
                    ? new ItemStack(net.minecraft.core.registries.BuiltInRegistries.ITEM.get(dirtyId))
                    : ItemStack.EMPTY;
            if (!dirty.isEmpty()) {
                PlayerOrderManager.setStackOnBlockEntityReflective(be, dirty);
            }
            setStage(level, posOf(be), state, stageProp, stageFor(variant, PHASE_LAST));
        } else {
            // 开盖已占 phase1；每取一批往后推一格，最多到 phase3（末批直接跳 phase4）
            setStage(level, posOf(be), state, stageProp, stageFor(variant, Math.min(batch + 1, 3)));
            PlayerOrderManager.setStackOnBlockEntityReflective(be, plate);
        }
    }

    private static BlockPos posOf(BlockEntity be) { return be.getBlockPos(); }

    /**
     * 手持堂食餐盘（非潜行）右键方块 → 在目标位置落成餐盘展示方块。
     *
     * <p>为什么放在事件层而不是 Mixin：香草纪元走 Connector 时 Forge 的 Mixin 不会注入 Fabric 版 OTC 的
     * {@code FoodPlateItem}，只有 Forge 事件路径可靠。
     *
     * <p>三类「不抢」的边界：点在已有餐盘方块上（让位开盖）、点容器/机器（正常开界面）、
     * 实心方块非顶面（门/按钮/拉杆的侧面右键）。
     */
    private static boolean tryPlacePlate(PlayerInteractEvent.RightClickBlock event, Level level, Player player) {
        ItemStack stack = event.getItemStack();
        if (stack.isEmpty()) return false;
        CompoundTag tag = stack.getTag();
        if (tag == null || !tag.getBoolean(PlayerOrderManager.PLAYER_PACKAGE)) return false;
        if (!PlayerOrderManager.isDineInPlateItem(stack)) return false;
        if (player.isShiftKeyDown()) return false; // 潜行留给拆包
        if (!(level instanceof net.minecraft.server.level.ServerLevel sl)) return false;

        BlockPos clicked = event.getPos();
        if (stageProperty(sl.getBlockState(clicked)) != null) return false;
        if (sl.getBlockEntity(clicked) != null) return false;
        if (!sl.getBlockState(clicked).canBeReplaced() && event.getFace() != net.minecraft.core.Direction.UP) {
            return false;
        }

        BlockPos intended = sl.getBlockState(clicked).canBeReplaced()
                ? clicked : clicked.relative(event.getFace());
        if (!PlayerOrderManager.isValidDineInPlacePos(sl, intended)) return false;
        return PlayerOrderManager.placePackageAt(sl, stack, intended);
    }

    private static boolean isPlayerPackageInHand(PlayerInteractEvent.RightClickBlock event) {
        ItemStack held = event.getItemStack();
        CompoundTag t = held.getTag();
        return held.getCount() > 0 && t != null && t.getBoolean(PlayerOrderManager.PLAYER_PACKAGE);
    }

    /** 动态取 stage 属性：存在即为餐盘展示方块，跨 loader 安全。 */
    private static IntegerProperty stageProperty(BlockState state) {
        var p = state.getBlock().getStateDefinition().getProperty("stage");
        return p instanceof IntegerProperty ip ? ip : null;
    }

    private static int stageFor(int variant, int phase) {
        return (variant - 1) * 4 + Math.max(1, Math.min(4, phase));
    }

    private static boolean isDirtyStage(int stage) {
        return stage > 0 && ((stage - 1) % 4) == 3;
    }

    private static void setStage(Level level, BlockPos pos, BlockState state, IntegerProperty prop, int value) {
        BlockState cur = level.getBlockState(pos);
        if (cur.hasProperty(prop) && cur.getValue(prop) != value) {
            level.setBlock(pos, cur.setValue(prop, value), 3);
        }
    }
}
