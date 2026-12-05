package com.icewolf.maidrestaurant.business.core;

import com.icewolf.maidrestaurant.business.item.GuideBookItem;
import com.icewolf.maidrestaurant.business.registry.ModItems;
import net.minecraft.ChatFormatting;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

/**
 * 开局送一本《经营指南》。
 *
 * <p>不做配方：玩家第一次进入存档时直接把书塞进背包（满了就掉在脚边），
 * 之后靠玩家身上的持久化标记 {@value #KEY} 保证一生只送一次。
 * 标记写在玩家持久化数据里，所以换维度、重登都不会重复发放，开新存档则重新发。
 */
public final class GuideGift {
    private static final String KEY = "mrb_guide_given";

    private GuideGift() {
    }

    /** 首次登录时发放；已发过就静默跳过。 */
    public static void giveIfNeeded(ServerPlayer player) {
        CompoundTag data = player.getPersistentData();
        if (data.getBoolean(KEY)) {
            return;
        }
        // 先落标记再发物品：即便发放过程抛异常，也不会每次登录都刷一本
        data.putBoolean(KEY, true);

        ItemStack book = new ItemStack(ModItems.GUIDE_BOOK.get());
        if (!player.getInventory().add(book)) {
            player.drop(book, false);
        }
        player.displayClientMessage(
                Component.translatable("message.business.guide.given").withStyle(ChatFormatting.GOLD),
                false);
    }

    /** 给命令/调试用：无条件发一本（不写标记）。 */
    public static void giveNow(ServerPlayer player) {
        ItemStack book = new ItemStack(ModItems.GUIDE_BOOK.get());
        if (!player.getInventory().add(book)) {
            player.drop(book, false);
        }
    }

    /** 便于将来做「书丢了再领一次」的入口。 */
    public static void resetFlag(ServerPlayer player) {
        player.getPersistentData().remove(KEY);
    }
}
