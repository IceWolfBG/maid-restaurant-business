package com.icewolf.maidrestaurant.business.network;

import com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity;
import com.icewolf.maidrestaurant.business.menu.RecipeManageMenu;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * 排班表界面点「配方管理」→ 服务端在此（服务端线程）打开配方页。
 *
 * <p>必须在服务端打开：客户端只发请求，避免两端各自构造 Menu 造成槽位状态分歧。
 */
public class OpenRecipeMenuPacket implements CustomPacketPayload {

    public static final Type<OpenRecipeMenuPacket> TYPE =
            new Type<>(ResourceLocation.tryParse("maid_restaurant_business:open_recipe_menu"));

    public static final StreamCodec<RegistryFriendlyByteBuf, OpenRecipeMenuPacket> STREAM_CODEC =
            StreamCodec.of(
                    (buf, msg) -> buf.writeBlockPos(msg.pos),
                    buf -> new OpenRecipeMenuPacket(buf.readBlockPos())
            );

    private final BlockPos pos;

    public OpenRecipeMenuPacket(BlockPos pos) {
        this.pos = pos;
    }

    public void handle(ServerPlayer sender) {
        if (sender == null || this.pos == null) {
            return;
        }
        BlockEntity be = sender.level().getBlockEntity(this.pos);
        if (!(be instanceof ScheduleBoardBlockEntity board)) {
            return;
        }
        if (this.pos.distToCenterSqr(sender.getX(), sender.getY(), sender.getZ()) > 64.0D) {
            return; // 防远程打开
        }
        // 客户端的 MenuType 只有两参工厂，需要在客户端侧记住坐标（见 RecipeManageMenu#setPendingBlockPos）
        sender.openMenu(new SimpleMenuProvider((id, inv, p) ->
                new RecipeManageMenu(id, inv, board), Component.translatable("screen.business.recipe.title")));
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
