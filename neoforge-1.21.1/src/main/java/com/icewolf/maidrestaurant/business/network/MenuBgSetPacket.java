package com.icewolf.maidrestaurant.business.network;

import com.icewolf.maidrestaurant.business.core.MenuBgConstants;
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
 * 客户端 → 服务端：设置该店铺的点单背景图文件名（空串表示恢复默认）。
 *
 * <p>店铺级配置：写入 {@link ShopConfig}，所有买家用同一份；只有店主能改。
 * 只存文件名引用，图片文件仍在服务端图库目录。</p>
 */
public class MenuBgSetPacket implements CustomPacketPayload {
    public static final Type<MenuBgSetPacket> TYPE =
            new Type<>(ResourceLocation.tryParse("maid_restaurant_business:menu_bg_set"));

    public static final StreamCodec<RegistryFriendlyByteBuf, MenuBgSetPacket> STREAM_CODEC =
            StreamCodec.of(MenuBgSetPacket::write, MenuBgSetPacket::read);

    private final String name;

    public MenuBgSetPacket(String name) {
        this.name = name == null ? "" : name;
    }

    public static void write(RegistryFriendlyByteBuf buf, MenuBgSetPacket msg) {
        buf.writeUtf(msg.name);
    }

    public static MenuBgSetPacket read(RegistryFriendlyByteBuf buf) {
        return new MenuBgSetPacket(buf.readUtf());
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
        String value = this.name.trim();
        if (!value.isEmpty() && !MenuBgConstants.isSafeName(value)) {
            value = "";
        }
        // 店主在改这份菜单时，老菜单（没 ID）顺带补一个，保证它有自己的价目表
        String menuId = PlayerOrderManager.ensureMenuId(sender, PlayerOrderManager.heldMenu(sender));
        ShopConfig cfg = ShopConfig.get(level);
        String key = PlayerOrderManager.shopKey(level, ref.machine(), menuId);
        cfg.setBg(key, value);
        ShopConfig.Entry entry = cfg.ensure(key);
        PacketDistributor.sendToPlayer(sender, new ShopConfigSyncPacket(entry.mult, entry.title, entry.bg, menuId, true));
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
