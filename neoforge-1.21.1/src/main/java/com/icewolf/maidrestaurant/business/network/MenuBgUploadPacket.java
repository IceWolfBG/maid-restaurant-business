package com.icewolf.maidrestaurant.business.network;

import com.icewolf.maidrestaurant.business.core.MenuBgManager;
import com.icewolf.maidrestaurant.business.core.MenuBgUploadHandler;
import java.util.List;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;

/** 客户端 → 服务端：上传一张背景图（分片）。收齐并通过校验后写入服务器图库并广播最新列表。 */
public class MenuBgUploadPacket implements CustomPacketPayload {
    public static final Type<MenuBgUploadPacket> TYPE =
            new Type<>(ResourceLocation.tryParse("maid_restaurant_business:menu_bg_upload"));

    public static final StreamCodec<RegistryFriendlyByteBuf, MenuBgUploadPacket> STREAM_CODEC =
            StreamCodec.of(MenuBgUploadPacket::write, MenuBgUploadPacket::read);

    private final String name;
    private final int index;
    private final boolean isLast;
    private final byte[] data;

    public MenuBgUploadPacket(String name, int index, boolean isLast, byte[] data) {
        this.name = name;
        this.index = index;
        this.isLast = isLast;
        this.data = data;
    }

    public static void write(RegistryFriendlyByteBuf buf, MenuBgUploadPacket msg) {
        buf.writeUtf(msg.name);
        buf.writeVarInt(msg.index);
        buf.writeBoolean(msg.isLast);
        buf.writeByteArray(msg.data);
    }

    public static MenuBgUploadPacket read(RegistryFriendlyByteBuf buf) {
        String name = buf.readUtf();
        int index = buf.readVarInt();
        boolean isLast = buf.readBoolean();
        byte[] data = buf.readByteArray();
        return new MenuBgUploadPacket(name, index, isLast, data);
    }

    public void handle(ServerPlayer sender) {
        if (sender == null) return;
        if (!MenuBgUploadHandler.canUpload(sender)) {
            if (this.index == 0) {
                sender.displayClientMessage(
                        Component.translatable("message.business.menu.bg_upload_denied"), false);
            }
            return;
        }
        if (MenuBgUploadHandler.handle(sender, this.name, this.index, this.isLast, this.data)) {
            List<String> names = MenuBgManager.listNames();
            MenuBgListPacket list = new MenuBgListPacket(names);
            for (ServerPlayer p : sender.getServer().getPlayerList().getPlayers()) {
                PacketDistributor.sendToPlayer(p, list);
            }
        }
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
