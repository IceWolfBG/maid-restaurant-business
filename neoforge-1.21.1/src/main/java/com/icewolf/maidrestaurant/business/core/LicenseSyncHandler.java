package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.OrderMachineBlockEntity;
import com.icewolf.maidrestaurant.business.util.Diag;
import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import com.icewolf.maidrestaurant.business.config.PerformanceConfig;
import com.mastermarisa.maid_restaurant.data.restaurant.RestaurantKey;
import com.mastermarisa.maid_restaurant.data.restaurant.RestaurantRegistry;
import com.mastermarisa.maid_restaurant.item.ChefLicenseItem;
import com.mastermarisa.maid_restaurant.item.WaiterLicenseItem;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;

/**
 * 店名同步助手（重置方案 D4，已适配女仆餐厅 0.5.3）。
 *
 * <p><b>触发</b>：手持厨师 / 侍者执照，Shift + 右键打单机。
 *
 * <p><b>0.5.3 变更</b>：本体把执照店名收进了 {@code RestaurantRegistry}（SavedData）——
 * 执照上的 {@link RestaurantKey#uuid()} 必须是注册表里真实存在的餐厅 UUID，
 * 且 {@code ChefLicenseItem / WaiterLicenseItem} 上的 {@code getRestaurantKey / setRestaurantKey}
 * 已被删除，只能走 {@link RestaurantKey#get(ItemStack)} / {@link RestaurantKey#set}。
 * 所以这里不能再用「玩家 UUID 当餐厅 UUID」，必须先
 * {@link RestaurantRegistry#findOrCreate} 拿到（或创建）正式条目，再写执照；
 * 这样与本体 GUI 里选中同名餐厅的效果完全一致，玩家在 GUI 里也能看到这条。
 *
 * <p><b>闸门</b>（对应方案 §2.3）：
 * <ol>
 *   <li>打单机未命名（空串）→ 不写执照，ActionBar 提示；</li>
 *   <li>owner 不匹配（D5 仅自营）：打单机登记的店主名非空、且与当前玩家不一致 → 拒绝并提示；</li>
 *   <li>注册表拒绝（空名 / 超长 / 重名 / 超过每玩家 16 家）→ 直接转成本体的失败提示；</li>
 *   <li>店名<b>原字符串复制</b>，不做 trim / 全角空格折叠（与 {@link RestaurantOwner#normalize} 的派单口径不同，
 *       这里忠实保留玩家看到的店名；注册表内部只 trim 首尾）。</li>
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

        // ③ 在注册表里找到（或新建）同名餐厅，再写执照
        try {
            MinecraftServer server = level.getServer();
            if (server == null) {
                actionBar(player, "message.business.license.failed", ChatFormatting.RED);
                return;
            }
            RestaurantRegistry registry = RestaurantRegistry.get(server);
            RestaurantRegistry.Result result = registry.findOrCreate(player.getUUID(), shopName);
            if (!result.isSuccess() || result.entry() == null) {
                // 直接用本体的本地化失败原因（空名 / 超长 / 重名 / 数量上限）
                player.displayClientMessage(RestaurantRegistry.failMessage(result.fail()), true);
                event.setCanceled(true);
                event.setCancellationResult(InteractionResult.SUCCESS);
                return;
            }
            RestaurantRegistry.Entry entry = result.entry();
            RestaurantKey.set(held, entry.asKey(), player.getUUID(), playerName);
            // 让本轮派单立刻按新店名判定归属（缓存的旧店名会导致同步后仍拒绝）
            RestaurantOwner.invalidateMachineName(level, pos);
            RestaurantOwner.invalidateLicenses();
            actionBar(player, "message.business.license.synced", ChatFormatting.GOLD, shopName);
            // 成功提示玩家已经在 ActionBar 看到了，常规日志不再重复记；排查时开 debugPerformance
            if (PerformanceConfig.debugPerformance) {
                MaidRestaurantBusiness.LOGGER.debug("[店名同步] 玩家 {} 把打单机 {} 的店名 {} 写入{}执照（餐厅 {}）",
                        playerName, pos, shopName,
                        held.getItem() instanceof ChefLicenseItem ? "厨师" : "侍者", entry.uuid());
            }
        } catch (Throwable t) {
            Diag.warn("license.write_fail", "[店名同步] 写执照失败 pos={}", pos, t);
            actionBar(player, "message.business.license.failed", ChatFormatting.RED);
        }
        event.setCanceled(true);
        event.setCancellationResult(InteractionResult.SUCCESS);
    }

    private static void actionBar(Player player, String key, ChatFormatting color, Object... args) {
        player.displayClientMessage(Component.translatable(key, args).withStyle(color), true);
    }
}
