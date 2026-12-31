package com.icewolf.maidrestaurant.business.client;

import com.github.tartaricacid.touhoulittlemaid.client.animation.HardcodedAnimationManger;
import com.github.tartaricacid.touhoulittlemaid.client.renderer.entity.GeckoEntityMaidRenderer;
import com.github.tartaricacid.touhoulittlemaid.client.renderer.entity.geckolayer.GeckoLayerMaidHeld;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.GeoLayerRenderer;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.IGeoEntityRenderer;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.world.entity.Mob;

/** 仅客户端会调用的注册实现（由扩展入口反射转发，避免专用服务端提前加载客户端渲染类）。 */
public final class MaidCarryClientHooks {
    private MaidCarryClientHooks() {}

    public static void registerAnimation(HardcodedAnimationManger manager) {
        manager.addMaidAnimation(new MaidCarryPoseAnimation());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void registerLayer(GeckoEntityMaidRenderer<? extends Mob> renderer,
                                     EntityRendererProvider.Context context) {
        // 把 TLM 内置的手持物渲染层换成「端盘/接单时跳过」的子类，别的手持物渲染逻辑保持不变
        try {
            ItemInHandRenderer inHand = context != null
                    ? context.getItemInHandRenderer()
                    : Minecraft.getInstance().getEntityRenderDispatcher().getItemInHandRenderer();
            if (inHand != null) {
                List<GeoLayerRenderer> layers = renderer.getLayerRenderers();
                for (int i = 0; i < layers.size(); i++) {
                    GeoLayerRenderer layer = layers.get(i);
                    if (layer instanceof GeckoLayerMaidHeld && !(layer instanceof MaidCarryHeldLayer)) {
                        layers.set(i, new MaidCarryHeldLayer((IGeoEntityRenderer) renderer, inHand));
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        IGeoEntityRenderer<Mob> geoRenderer = (IGeoEntityRenderer<Mob>) (IGeoEntityRenderer<?>) renderer;
        renderer.addGeoLayerRenderer(new MaidCarryPlateLayer(geoRenderer));
        renderer.addGeoLayerRenderer(new MaidTakeOrderLayer(geoRenderer));
    }
}
