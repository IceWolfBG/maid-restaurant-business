package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.OrderMachineBlockEntity;
import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import com.mastermarisa.maid_restaurant.data.restaurant.RestaurantKey;
import com.mastermarisa.maid_restaurant.item.ChefLicenseItem;
import com.mastermarisa.maid_restaurant.item.WaiterLicenseItem;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;

/**
 * 店名同步助手（重置方案 D4）。
 *
 * <p><b>触发</b>：手持厨师 / 侍者执照，Shift + 右键打单机。
 *
 * <p><b>行为</b>：读打单机的 {@code restaurantName}，写进手里的执照：
 * {@code RestaurantKey.set(执照, new RestaurantKey(当前玩家 UUID, 店名), 老板名)}。
 * 这样把执照交给女仆戴上后，执照店名就与打单机一致，归属白名单
 * （{@link RestaurantOwner#canServe}）自然放行，不用再手动改执照。
 *
 * <p><b>闸门</b>（对应方案 §2.3）：
 * <ol>
 *   <li>打单机未命名（空串）→ 不写执照，ActionBar 提示；</li>
 *   <li>owner 不匹配（D5 仅自营）：打单机登记的店主名非空、且与当前玩家不一致 → 拒绝并提示；</li>
 *   <li>店名<b>原字符串复制</b>，不做 trim / 全角空格折叠（与 {@link RestaurantOwner#normalize} 的派单口径不同，
 *       这里忠实保留玩家看到的店名）。</li>
 * </ol>
 *
 * <p>优先级 {@link EventPriority#HIGHEST}：抢在 OTC 打单机自身的右键处理（打开 GUI / 改名）之前，
 * 命中后取消事件，避免一次 Shift+右键既同步执照又弹出打单机界面。
 */
@EventBusSubscriber(modid = MaidRestaurantBusiness.MOD_ID, bus = EventBusSubscriber.Bus.GAME)
public final class LicenseSyncHandler {

    private LicenseSyncHandler() {}

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        Level level = event.getLevel();
        if (level == null || level.isClientSide) {
            return;
        }
        Player player = event.getEntity();
        if (!player.isShiftKeyDown()) {
            return;
        }
        ItemStack held = event.getItemStack();
        if (held.isEmpty() || !(held.getItem() instanceof ChefLicenseItem || held.getItem() instanceof WaiterLicenseItem)) {
            return;
        }
        BlockPos pos = event.getPos();
        if (!(level.getBlockEntity(pos) instanceof OrderMachineBlockEntity)) {
            return;
        }

        // ① 打单机未命名：不写执照
        String shopName = RestaurantOwner.machineNameRaw(level, pos);
        if (shopName == null || shopName.isEmpty()) {
            actionBar(player, "message.business.license.machine_unnamed", ChatFormatting.RED);
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.SUCCESS);
            return;
        }

        // ② owner 不匹配（D5 仅自营）：打单机有店主名且与当前玩家不一致 → 拒绝
        String machineOwner = RestaurantOwner.machineOwnerRaw(level, pos);
        String playerName = player.getName().getString();
        if (machineOwner != null && !machineOwner.isEmpty() && !machineOwner.equals(playerName)) {
            actionBar(player, "message.business.license.not_owner", ChatFormatting.RED, machineOwner);
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.SUCCESS);
            return;
        }

        // ③ 写执照：owner = 当前玩家 UUID，name = 打单机原始店名，老板名 = 当前玩家名
        try {
            RestaurantKey key = new RestaurantKey(player.getUUID(), shopName);
            if (held.getItem() instanceof ChefLicenseItem) {
                ChefLicenseItem.setRestaurantKey(held, key, playerName);
            } else {
                WaiterLicenseItem.setRestaurantKey(held, key, playerName);
            }
            // 让本轮派单立刻按新店名判定归属（缓存的旧店名会导致同步后仍拒绝）
            RestaurantOwner.invalidateMachineName(level, pos);
            actionBar(player, "message.business.license.synced", ChatFormatting.GOLD, shopName);
            MaidRestaurantBusiness.LOGGER.info("[店名同步] 玩家 {} 把打单机 {} 的店名 {} 写入{}执照",
                    playerName, pos, shopName,
                    held.getItem() instanceof ChefLicenseItem ? "厨师" : "侍者");
        } catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.warn("[店名同步] 写执照失败 pos={}", pos, t);
            actionBar(player, "message.business.license.failed", ChatFormatting.RED);
        }
        event.setCanceled(true);
        event.setCancellationResult(InteractionResult.SUCCESS);
    }

    private static void actionBar(Player player, String key, ChatFormatting color, Object... args) {
        player.displayClientMessage(Component.translatable(key, args).withStyle(color), true);
    }
}
