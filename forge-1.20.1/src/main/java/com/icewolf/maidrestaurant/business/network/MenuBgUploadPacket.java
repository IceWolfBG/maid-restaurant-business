package com.icewolf.maidrestaurant.business.network;

import com.icewolf.maidrestaurant.business.core.MenuBgManager;
import com.icewolf.maidrestaurant.business.core.MenuBgUploadHandler;
import java.util.List;
import java.util.function.Supplier;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.PacketDistributor;

/** 客户端 → 服务端：上传一张背景图（分片）。收齐并通过校验后写入服务器图库并广播最新列表。 */
public class MenuBgUploadPacket {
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

    public static void encode(MenuBgUploadPacket msg, FriendlyByteBuf buf) {
        buf.writeUtf(msg.name);
        buf.writeVarInt(msg.index);
        buf.writeBoolean(msg.isLast);
        buf.writeByteArray(msg.data);
    }

    public static MenuBgUploadPacket decode(FriendlyByteBuf buf) {
        String name = buf.readUtf();
        int index = buf.readVarInt();
        boolean isLast = buf.readBoolean();
        byte[] data = buf.readByteArray();
        return new MenuBgUploadPacket(name, index, isLast, data);
    }

    public static void handle(MenuBgUploadPacket msg, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            ServerPlayer sender = ctx.get().getSender();
            if (sender == null) return;
            if (!MenuBgUploadHandler.canUpload(sender)) {
                if (msg.index == 0) {
                    sender.displayClientMessage(
                            Component.translatable("message.business.menu.bg_upload_denied"), false);
                }
                return;
            }
            if (MenuBgUploadHandler.handle(sender, msg.name, msg.index, msg.isLast, msg.data)) {
                List<String> names = MenuBgManager.listNames();
                MenuBgListPacket list = new MenuBgListPacket(names);
                for (ServerPlayer p : sender.getServer().getPlayerList().getPlayers()) {
                    ModMessages.INSTANCE.send(PacketDistributor.PLAYER.with(() -> p), list);
                }
            }
        });
        ctx.get().setPacketHandled(true);
    }
}
