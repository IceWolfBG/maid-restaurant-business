package com.icewolf.maidrestaurant.business.network;

import com.icewolf.maidrestaurant.business.core.PlayerOrderManager;
import com.icewolf.maidrestaurant.business.core.ShopConfig;
import com.icewolf.maidrestaurant.business.util.ItemStackUtils;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * 客户端 → 服务端：请求当前手持菜单所绑定店铺的配置（定价倍率 / 点单名称 / 背景）。
 *
 * <p>打开点单界面时发一次。服务端回 {@link ShopConfigSyncPacket}。
 * 首次请求会建一条店铺配置记录；若请求者正是店主，顺带把菜单 NBT 里的老标题/背景迁进来。</p>
 */
public class ShopConfigRequestPacket implements CustomPacketPayload {
    public static final Type<ShopConfigRequestPacket> TYPE =
            new Type<>(ResourceLocation.tryParse("maid_restaurant_business:shop_config_req"));

    public static final StreamCodec<RegistryFriendlyByteBuf, ShopConfigRequestPacket> STREAM_CODEC =
            StreamCodec.of((buf, msg) -> {}, buf -> new ShopConfigRequestPacket());

    public ShopConfigRequestPacket() {}

    public void handle(ServerPlayer sender) {
        if (sender == null) return;
        ServerLevel level = (ServerLevel) sender.level();
        PlayerOrderManager.MenuRef ref = PlayerOrderManager.heldMenuRef(level, sender, false);
        if (ref == null) return;

        boolean canEdit = PlayerOrderManager.isShopOwner(level, ref.machine(), sender);
        // 店主打开时给老菜单补 ID：同一台打单机可以挂多份菜单，各有一份价目表
        String menuId = canEdit
                ? PlayerOrderManager.ensureMenuId(sender, PlayerOrderManager.heldMenu(sender))
                : ref.menuId();

        ShopConfig cfg = ShopConfig.get(level);
        String key = PlayerOrderManager.shopKey(level, ref.machine(), menuId);

        ShopConfig.Entry entry = cfg.entryFor(
                level.dimension().location().toString(), ref.machine().asLong(), menuId);
        if (entry == null) {
            entry = cfg.ensure(key);
            // 老存档迁移：只有店主的那份菜单 NBT 才算数，避免路人拿自己的显示偏好覆盖店铺配置
            if (canEdit) {
                ItemStack menu = PlayerOrderManager.heldMenu(sender);
                CompoundTag tag = ItemStackUtils.getTag(menu);
                if (tag != null) {
                    String title = tag.getString(PlayerOrderManager.M_MENU_TITLE);
                    String bg = tag.getString(PlayerOrderManager.M_MENU_BG);
                    if (!title.isEmpty()) cfg.setTitle(key, title);
                    if (!bg.isEmpty()) cfg.setBg(key, bg);
                }
                entry = cfg.entry(key);
            }
        }
        int mult = entry == null ? ShopConfig.MULT_DEFAULT : ShopConfig.clampMult(entry.mult);
        String title = entry == null ? "" : entry.title;
        String bg = entry == null ? "" : entry.bg;
        PacketDistributor.sendToPlayer(sender, new ShopConfigSyncPacket(mult, title, bg, menuId, canEdit));
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
