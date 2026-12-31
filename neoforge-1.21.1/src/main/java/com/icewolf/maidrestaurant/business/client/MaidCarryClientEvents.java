package com.icewolf.maidrestaurant.business.client;

import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;

/** 客户端端盘状态清理（退出世界 / 低频清理失效实体 id）。 */
@EventBusSubscriber(modid = MaidRestaurantBusiness.MOD_ID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.GAME)
public final class MaidCarryClientEvents {
    private MaidCarryClientEvents() {}

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        MaidTakeOrderClientState.tickClient();
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            MaidCarryClientState.clearAll();
            MaidTakeOrderClientState.clearAll();
            return;
        }
        if ((mc.level.getGameTime() & 31L) == 0L) {
            MaidCarryClientState.prune(mc.level);
            MaidTakeOrderClientState.prune(mc.level);
        }
    }
}
