package com.icewolf.maidrestaurant.business.network;

import java.util.function.Supplier;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkEvent;

/**
 * 服务端 → 客户端：下发店铺配置。
 *
 * <p>{@code mult} 是定价倍率（百分比整数，100 = ×1.0）；{@code canEdit} 表示接收者是不是店主，
 * 客户端只拿它决定「设置」按钮显示与否，真正的写权限在服务端各设置包里二次校验。</p>
 */
public class ShopConfigSyncPacket {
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

    public int mult() { return mult; }
    public String title() { return title; }
    public String bg() { return bg; }
    public String menuId() { return menuId; }
    public boolean canEdit() { return canEdit; }

    public static void encode(ShopConfigSyncPacket msg, FriendlyByteBuf buf) {
        buf.writeVarInt(msg.mult);
        buf.writeUtf(msg.title);
        buf.writeUtf(msg.bg);
        buf.writeUtf(msg.menuId);
        buf.writeBoolean(msg.canEdit);
    }

    public static ShopConfigSyncPacket decode(FriendlyByteBuf buf) {
        return new ShopConfigSyncPacket(buf.readVarInt(), buf.readUtf(), buf.readUtf(), buf.readUtf(), buf.readBoolean());
    }

    public static void handle(ShopConfigSyncPacket msg, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            try {
                if (net.minecraft.client.Minecraft.getInstance().screen
                        instanceof com.icewolf.maidrestaurant.business.client.screen.RestaurantOrderScreen screen) {
                    screen.acceptShopConfig(msg.mult, msg.title, msg.bg, msg.menuId, msg.canEdit);
                }
            } catch (Throwable ignored) {
                // 客户端未加载界面时丢弃即可
            }
        });
        ctx.get().setPacketHandled(true);
    }
}
