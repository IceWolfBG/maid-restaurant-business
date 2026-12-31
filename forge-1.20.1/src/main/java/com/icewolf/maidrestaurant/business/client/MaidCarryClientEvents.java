package com.icewolf.maidrestaurant.business.client;

import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import net.minecraft.client.Minecraft;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/** 客户端端盘状态清理（退出世界 / 低频清理失效实体 id）。 */
@Mod.EventBusSubscriber(modid = MaidRestaurantBusiness.MOD_ID, value = Dist.CLIENT)
public final class MaidCarryClientEvents {
    private MaidCarryClientEvents() {}

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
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
