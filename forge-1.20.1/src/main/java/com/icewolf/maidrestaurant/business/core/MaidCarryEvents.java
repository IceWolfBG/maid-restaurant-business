package com.icewolf.maidrestaurant.business.core;

import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/** 服务端：玩家开始追踪女仆实体时补发端盘状态，避免半路加入的玩家看不到动画。 */
@Mod.EventBusSubscriber(modid = MaidRestaurantBusiness.MOD_ID)
public final class MaidCarryEvents {
    private MaidCarryEvents() {}

    @SubscribeEvent
    public static void onStartTracking(PlayerEvent.StartTracking event) {
        if (event.getEntity() instanceof ServerPlayer sp && event.getTarget() instanceof EntityMaid maid) {
            MaidCarryState.syncTo(sp, maid);
            MaidTakeOrderState.syncTo(sp, maid);
        }
    }
}
