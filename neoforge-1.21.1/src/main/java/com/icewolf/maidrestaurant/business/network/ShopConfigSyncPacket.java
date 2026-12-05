package com.icewolf.maidrestaurant.business.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * 服务端 → 客户端：下发店铺配置。
 *
 * <p>{@code mult} 是定价倍率（百分比整数，100 = ×1.0）；{@code canEdit} 表示接收者是不是店主，
 * 客户端只拿它决定「设置」按钮显示与否，真正的写权限在服务端各设置包里二次校验。</p>
 */
public class ShopConfigSyncPacket implements CustomPacketPayload {
    public static final Type<ShopConfigSyncPacket> TYPE =
            new Type<>(ResourceLocation.tryParse("maid_restaurant_business:shop_config_sync"));

    public static final StreamCodec<RegistryFriendlyByteBuf, ShopConfigSyncPacket> STREAM_CODEC =
            StreamCodec.of(ShopConfigSyncPacket::write, ShopConfigSyncPacket::read);

    private final int mult;
    private final String title;
    private final String bg;
    private final String menuId;
    private final boolean canEdit;

    public ShopConfigSyncPacket(int mult, String title, String bg, String menuId, boolean canEdit) {
        this.mult = mult;
        this.title = title == null ? "" : title;
        this.bg = bg == null ? "" : bg;
        this.menuId = menuId == null ? "" : menuId;
        this.canEdit = canEdit;
    }

    public static void write(RegistryFriendlyByteBuf buf, ShopConfigSyncPacket msg) {
        buf.writeVarInt(msg.mult);
        buf.writeUtf(msg.title);
        buf.writeUtf(msg.bg);
        buf.writeUtf(msg.menuId);
        buf.writeBoolean(msg.canEdit);
    }

    public static ShopConfigSyncPacket read(RegistryFriendlyByteBuf buf) {
        return new ShopConfigSyncPacket(buf.readVarInt(), buf.readUtf(), buf.readUtf(), buf.readUtf(), buf.readBoolean());
    }

    public void handleClient() {
        try {
            if (net.minecraft.client.Minecraft.getInstance().screen
                    instanceof com.icewolf.maidrestaurant.business.client.screen.RestaurantOrderScreen screen) {
                screen.acceptShopConfig(this.mult, this.title, this.bg, this.menuId, this.canEdit);
            }
        } catch (Throwable ignored) {
            // 客户端未加载界面时丢弃即可
        }
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
