package com.icewolf.maidrestaurant.business.network;

import com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity;
import com.icewolf.maidrestaurant.business.menu.RecipeManageMenu;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkHooks;

/**
 * 排班表界面点「配方管理」→ 服务端在此（服务端线程）打开配方页。
 *
 * <p>必须在服务端打开：客户端只发请求，避免两端各自构造 Menu 造成槽位状态分歧。
 */
public class OpenRecipeMenuPacket {

    private final BlockPos pos;

    public OpenRecipeMenuPacket(BlockPos pos) {
        this.pos = pos;
    }

    public static void encode(OpenRecipeMenuPacket msg, FriendlyByteBuf buf) {
        buf.writeBlockPos(msg.pos);
    }

    public static OpenRecipeMenuPacket decode(FriendlyByteBuf buf) {
        return new OpenRecipeMenuPacket(buf.readBlockPos());
    }

    public static void handle(OpenRecipeMenuPacket msg, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            ServerPlayer sender = ctx.get().getSender();
            if (sender == null || msg.pos == null) {
                return;
            }
            BlockEntity be = sender.level().getBlockEntity(msg.pos);
            if (!(be instanceof ScheduleBoardBlockEntity board)) {
                return;
            }
            if (msg.pos.distToCenterSqr(sender.getX(), sender.getY(), sender.getZ()) > 64.0D) {
                return; // 防远程打开
            }
            NetworkHooks.openScreen(sender,
                    new SimpleMenuProvider((id, inv, p) ->
                            new RecipeManageMenu(id, inv, board), Component.translatable("screen.business.recipe.title")),
                    buf -> buf.writeBlockPos(msg.pos));
        });
        ctx.get().setPacketHandled(true);
    }
}
