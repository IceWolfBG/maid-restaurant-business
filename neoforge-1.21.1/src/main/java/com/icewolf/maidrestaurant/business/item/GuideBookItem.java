package com.icewolf.maidrestaurant.business.item;

import java.lang.reflect.Method;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

/**
 * 营业指南：把玩家送进帕秋莉手册的《经营指南》。
 *
 * <p>帕秋莉是<b>软依赖</b>：这里只用反射调 {@code PatchouliAPI.get().openBookGUI(player, book)}，
 * 没装帕秋莉时只发一条动作栏提示，不抛异常、不影响模组加载。
 */
public class GuideBookItem extends Item {
    private static final ResourceLocation BOOK =
            ResourceLocation.fromNamespaceAndPath("maid_restaurant_business", "business_guide");

    public GuideBookItem(Properties properties) {
        super(properties);
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);
        if (!level.isClientSide && player instanceof ServerPlayer serverPlayer) {
            openGuide(serverPlayer);
        }
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide);
    }

    /** 反射打开手册；找不到 API（没装帕秋莉）就提示一句。 */
    private static void openGuide(ServerPlayer player) {
        try {
            Class<?> apiClass = Class.forName("vazkii.patchouli.api.PatchouliAPI");
            Object api = apiClass.getMethod("get").invoke(null);
            Method open = null;
            for (Method m : api.getClass().getMethods()) {
                if (!"openBookGUI".equals(m.getName())) {
                    continue;
                }
                Class<?>[] params = m.getParameterTypes();
                if (params.length == 2 && params[0].isAssignableFrom(ServerPlayer.class)
                        && params[1].isAssignableFrom(ResourceLocation.class)) {
                    open = m;
                    break;
                }
            }
            if (open == null) {
                throw new NoSuchMethodException("openBookGUI(ServerPlayer, ResourceLocation)");
            }
            open.invoke(api, player, BOOK);
        } catch (Throwable t) {
            player.displayClientMessage(
                    Component.translatable("message.business.guide.need_patchouli")
                            .withStyle(ChatFormatting.GRAY),
                    true);
        }
    }
}
