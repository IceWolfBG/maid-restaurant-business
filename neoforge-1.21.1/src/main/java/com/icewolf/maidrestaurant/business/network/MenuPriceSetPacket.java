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
 * 客户端 → 服务端：设置店铺定价倍率（百分比整数，100 = ×1.0，范围 0.1–100 倍）。
 *
 * <p>权限：只有该打单机的店主能改；服务端二次校验，客户端隐藏按钮只是体验优化。</p>
 */
public class MenuPriceSetPacket implements CustomPacketPayload {
    public static final Type<MenuPriceSetPacket> TYPE =
            new Type<>(ResourceLocation.tryParse("maid_restaurant_business:menu_price_set"));

    public static final StreamCodec<RegistryFriendlyByteBuf, MenuPriceSetPacket> STREAM_CODEC =
            StreamCodec.of(
                    (buf, msg) -> buf.writeVarInt(msg.mult),
                    buf -> new MenuPriceSetPacket(buf.readVarInt())
            );

    private final int mult;

    public MenuPriceSetPacket(int mult) {
        this.mult = mult;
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
        // 店主在改这份菜单时，老菜单（没 ID）顺带补一个，保证它有自己的价目表
        String menuId = PlayerOrderManager.ensureMenuId(sender, PlayerOrderManager.heldMenu(sender));
        ShopConfig cfg = ShopConfig.get(level);
        String key = PlayerOrderManager.shopKey(level, ref.machine(), menuId);
        int mult = ShopConfig.clampMult(this.mult);
        cfg.setMult(key, mult);
        ShopConfig.Entry entry = cfg.ensure(key);
        sender.displayClientMessage(
                Component.translatable("message.business.shop.mult_set",
                        String.format(java.util.Locale.ROOT, "%.2f", mult / 100.0)).withStyle(ChatFormatting.GOLD), true);
        PacketDistributor.sendToPlayer(sender, new ShopConfigSyncPacket(entry.mult, entry.title, entry.bg, menuId, true));
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
