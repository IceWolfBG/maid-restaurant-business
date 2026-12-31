package com.icewolf.maidrestaurant.business.client;

import com.github.tartaricacid.touhoulittlemaid.client.renderer.entity.geckolayer.GeckoLayerMaidHeld;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.GeoLayerRenderer;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.IGeoEntityRenderer;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.world.entity.Mob;

/**
 * 端盘/接单时隐藏女仆手持物品：包装 TLM 内置 {@link GeckoLayerMaidHeld}，只在端盘状态跳过渲染，
 * 其余情况原样交给父类（主手/副手物品照常显示）。
 * TLM 把图层 copy 到 YSM 渲染器时也会复制本子类，隐藏逻辑一起带过去。
 */
final class MaidCarryHeldLayer<T extends Mob, R extends IGeoEntityRenderer<T>> extends GeckoLayerMaidHeld<T, R> {
    private final ItemInHandRenderer itemInHandRenderer;

    MaidCarryHeldLayer(R renderer, ItemInHandRenderer itemInHandRenderer) {
        super(renderer, itemInHandRenderer);
        this.itemInHandRenderer = itemInHandRenderer;
    }

    @Override
    public GeoLayerRenderer<T, R> copy(R renderer) {
        return new MaidCarryHeldLayer<>(renderer, itemInHandRenderer);
    }

    @Override
    public void render(PoseStack poseStack, MultiBufferSource buffer, int packedLight, T entity,
                       float limbSwing, float limbSwingAmount, float partialTicks, float ageInTicks,
                       float netHeadYaw, float headPitch) {
        if (entity instanceof EntityMaid maid
                && (MaidCarryClientState.isCarrying(maid) || MaidTakeOrderClientState.isOrdering(maid))) {
            return;
        }
        super.render(poseStack, buffer, packedLight, entity, limbSwing, limbSwingAmount,
                partialTicks, ageInTicks, netHeadYaw, headPitch);
    }
}
