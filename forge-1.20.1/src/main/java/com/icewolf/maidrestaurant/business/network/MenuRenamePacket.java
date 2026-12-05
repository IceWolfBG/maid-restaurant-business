package com.icewolf.maidrestaurant.business.network;

import com.icewolf.maidrestaurant.business.core.PlayerOrderManager;
import com.icewolf.maidrestaurant.business.core.ShopConfig;
import java.util.function.Supplier;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.PacketDistributor;

/**
 * 点单界面设置 → 服务端：设置该店铺的点单名称（空名称表示恢复默认）。
 *
 * <p>店铺级配置：写入 {@link ShopConfig}，所有买家用同一份；只有店主能改。</p>
 */
public class MenuRenamePacket {
    private static final int MAX_LEN = 32;
    private final String title;

    public MenuRenamePacket(String title) {
        this.title = title == null ? "" : title.trim();
    }

    public static void encode(MenuRenamePacket msg, FriendlyByteBuf buf) {
        buf.writeUtf(msg.title);
    }

    public static MenuRenamePacket decode(FriendlyByteBuf buf) {
        return new MenuRenamePacket(buf.readUtf());
    }

    public static void handle(MenuRenamePacket msg, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            ServerPlayer sender = ctx.get().getSender();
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
            String value = msg.title.length() > MAX_LEN ? msg.title.substring(0, MAX_LEN) : msg.title;
            // 店主在改这份菜单时，老菜单（没 ID）顺带补一个，保证它有自己的价目表
            String menuId = PlayerOrderManager.ensureMenuId(sender, PlayerOrderManager.heldMenu(sender));
            ShopConfig cfg = ShopConfig.get(level);
            String key = PlayerOrderManager.shopKey(level, ref.machine(), menuId);
            cfg.setTitle(key, value);
            ShopConfig.Entry entry = cfg.ensure(key);
            ModMessages.INSTANCE.send(PacketDistributor.PLAYER.with(() -> sender),
                    new ShopConfigSyncPacket(entry.mult, entry.title, entry.bg, menuId, true));
        });
        ctx.get().setPacketHandled(true);
    }
}
