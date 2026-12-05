package com.icewolf.maidrestaurant.business.core;

import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import com.icewolf.maidrestaurant.business.util.ItemStackUtils;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;

/**
 * 堂食餐盘「开盖取食」状态机（玩家订单专属，Neo 1.21.1）。
 *
 * Connector 铁律：不引用 OTC 静态字段/instanceof，STAGE 属性动态取，堆叠读写走反射。
 */
@EventBusSubscriber(modid = MaidRestaurantBusiness.MOD_ID, bus = EventBusSubscriber.Bus.GAME)
public final class DineInPlateHandler {
    private static final int VARIANT_COUNT = 10;
    private static final int PHASE_LAST = 4;

    private DineInPlateHandler() {}

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        Level level = levelOf(event);
        if (level == null || level.isClientSide()) return;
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

        IntegerProperty stageProp = stageProperty(state);
        if (stageProp == null) return;

        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return;
        ItemStack plate = PlayerOrderManager.readStoredPackageReflective(be);
        if (plate.isEmpty()) return;
        CompoundTag nbt = ItemStackUtils.getTag(plate);
        if (nbt == null) return;
        if (!nbt.getBoolean(PlayerOrderManager.PLAYER_ORDER)) return;
        if (!nbt.getBoolean(PlayerOrderManager.DINEIN_AT_POINT)) return;

        if (player.isShiftKeyDown()) {
            ItemStack held = event.getItemStack();
            CompoundTag ht = ItemStackUtils.getTag(held);
            if (!held.isEmpty() && ht != null && ht.getBoolean(PlayerOrderManager.PLAYER_PACKAGE)) return;
        }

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
            nbt = ItemStackUtils.getTag(plate);
            if (nbt == null) return;
            int variant = 1 + level.getRandom().nextInt(VARIANT_COUNT);
            nbt.putInt(PlayerOrderManager.DINEIN_VARIANT, variant);
            nbt.putBoolean(PlayerOrderManager.DINEIN_OPENED, true);
            nbt.putInt(PlayerOrderManager.DINEIN_STEP, 0); // 尚未取食
            ItemStackUtils.setTag(plate, nbt);
            setStage(level, be.getBlockPos(), stageProp, stageFor(variant, 1));
            // 必须写回：DINEIN_OPENED 落库后下次右键才会走「取食」而不是又走开盖
            PlayerOrderManager.setStackOnBlockEntityReflective(be, plate);
            return;
        }

        int variant = Math.max(1, Math.min(VARIANT_COUNT, nbt.getInt(PlayerOrderManager.DINEIN_VARIANT)));
        giveBatchAndMaybeFinish(level, player, be, plate, stageProp, foodList, step + 1, nbt, variant);
    }

    private static void giveBatchAndMaybeFinish(Level level, Player player, BlockEntity be, ItemStack plate,
                                                IntegerProperty stageProp, CompoundTag foodList,
                                                int batch, CompoundTag nbt, int variant) {
        PlayerOrderManager.giveDineInFoods(level, player, foodList, PlayerOrderManager.dineInBatchKeys(foodList, batch), nbt);
        int total = PlayerOrderManager.dineInBatchCount(foodList);
        BlockPos pos = be.getBlockPos();
        nbt.putInt(PlayerOrderManager.DINEIN_STEP, batch);
        if (batch >= total) {
            ItemStackUtils.setTag(plate, nbt);
            ResourceLocation dirtyId = ResourceLocation.fromNamespaceAndPath("ordertocook", "dirty_plate");
            ItemStack dirty = BuiltInRegistries.ITEM.containsKey(dirtyId)
                    ? new ItemStack(BuiltInRegistries.ITEM.get(dirtyId)) : ItemStack.EMPTY;
            if (!dirty.isEmpty()) PlayerOrderManager.setStackOnBlockEntityReflective(be, dirty);
            setStage(level, pos, stageProp, stageFor(variant, PHASE_LAST));
        } else {
            ItemStackUtils.setTag(plate, nbt);
            // 开盖已占 phase1；每取一批往后推一格，最多到 phase3（末批直接跳 phase4）
            setStage(level, pos, stageProp, stageFor(variant, Math.min(batch + 1, 3)));
            PlayerOrderManager.setStackOnBlockEntityReflective(be, plate);
        }
    }

    private static Level levelOf(PlayerInteractEvent.RightClickBlock event) {
        try {
            return event.getLevel();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 手持堂食餐盘（非潜行）右键方块 → 在目标位置落成餐盘展示方块。
     *
     * <p>为什么放在事件层：香草纪元走 Connector 时 Forge 的 Mixin 不会注入 Fabric 版 OTC 的
     * {@code FoodPlateItem}，只有事件路径可靠。
     *
     * <p>三类「不抢」的边界：点在已有餐盘方块上（让位开盖）、点容器/机器（正常开界面）、
     * 实心方块非顶面（门/按钮/拉杆的侧面右键）。
     */
    private static boolean tryPlacePlate(PlayerInteractEvent.RightClickBlock event, Level level, Player player) {
        ItemStack stack = event.getItemStack();
        if (stack.isEmpty()) return false;
        CompoundTag tag = ItemStackUtils.getTag(stack);
        if (tag == null || !tag.getBoolean(PlayerOrderManager.PLAYER_PACKAGE)) return false;
        if (!PlayerOrderManager.isDineInPlateItem(stack)) return false;
        if (player.isShiftKeyDown()) return false; // 潜行留给拆包
        if (!(level instanceof net.minecraft.server.level.ServerLevel sl)) return false;

        BlockPos clicked = event.getPos();
        if (stageProperty(sl.getBlockState(clicked)) != null) return false;
        if (sl.getBlockEntity(clicked) != null) return false;
        if (!sl.getBlockState(clicked).canBeReplaced()
                && event.getFace() != net.minecraft.core.Direction.UP) {
            return false;
        }

        BlockPos intended = sl.getBlockState(clicked).canBeReplaced()
                ? clicked : clicked.relative(event.getFace());
        if (!PlayerOrderManager.isValidDineInPlacePos(sl, intended)) return false;
        return PlayerOrderManager.placePackageAt(sl, stack, intended);
    }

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

    private static void setStage(Level level, BlockPos pos, IntegerProperty prop, int value) {
        BlockState cur = level.getBlockState(pos);
        if (cur.hasProperty(prop) && cur.getValue(prop) != value) {
            level.setBlock(pos, cur.setValue(prop, value), 3);
        }
    }
}
