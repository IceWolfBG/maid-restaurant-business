package com.icewolf.maidrestaurant.business.network;

import com.icewolf.maidrestaurant.business.core.PlayerOrderManager;
import com.icewolf.maidrestaurant.business.core.ShopConfig;
import net.minecraft.ChatFormatting;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * 点单界面设置 → 服务端：设置该店铺的点单名称（空名称表示恢复默认）。
 *
 * <p>店铺级配置：写入 {@link ShopConfig}，所有买家用同一份；只有店主能改。</p>
 */
public class MenuRenamePacket implements CustomPacketPayload {
    public static final Type<MenuRenamePacket> TYPE =
            new Type<>(ResourceLocation.tryParse("maid_restaurant_business:menu_rename"));

    public static final StreamCodec<RegistryFriendlyByteBuf, MenuRenamePacket> STREAM_CODEC =
            StreamCodec.of(
                    (buf, msg) -> buf.writeUtf(msg.title),
                    buf -> new MenuRenamePacket(buf.readUtf())
            );

    private static final int MAX_LEN = 32;
    private final String title;

    public MenuRenamePacket(String title) {
        this.title = title == null ? "" : title.trim();
    }

    public void handle(ServerPlayer sender) {
        if (sender == null) return;
        ServerLevel level = (ServerLevel) sender.level();
        PlayerOrderManager.MenuRef ref = PlayerOrderManager.heldMenuRef(level, sender, false);
        if (ref == null) {
            sender.displayClientMessage(
                    Component.translatable("message.business.shop.need_bind").withStyle(ChatFormatting.RED), true);
            return;
        }
        if (!PlayerOrderManager.isShopOwner(level, ref.machine(), sender)) {
            sender.displayClientMessage(
                    Component.translatable("message.business.shop.not_owner").withStyle(ChatFormatting.RED), true);
            return;
        }
        String value = this.title.length() > MAX_LEN ? this.title.substring(0, MAX_LEN) : this.title;
        // 店主在改这份菜单时，老菜单（没 ID）顺带补一个，保证它有自己的价目表
        String menuId = PlayerOrderManager.ensureMenuId(sender, PlayerOrderManager.heldMenu(sender));
        ShopConfig cfg = ShopConfig.get(level);
        String key = PlayerOrderManager.shopKey(level, ref.machine(), menuId);
        cfg.setTitle(key, value);
        ShopConfig.Entry entry = cfg.ensure(key);
        PacketDistributor.sendToPlayer(sender, new ShopConfigSyncPacket(entry.mult, entry.title, entry.bg, menuId, true));
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
