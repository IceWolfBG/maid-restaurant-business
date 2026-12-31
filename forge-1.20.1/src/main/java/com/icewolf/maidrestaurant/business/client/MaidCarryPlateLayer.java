package com.icewolf.maidrestaurant.business.client;

import com.github.tartaricacid.touhoulittlemaid.api.entity.IMaid;
import com.github.tartaricacid.touhoulittlemaid.client.resource.pojo.MaidModelInfo;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.GeoLayerRenderer;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.IGeoEntity;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.IGeoEntityRenderer;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.animated.ILocationModel;
import com.icewolf.maidrestaurant.business.core.OtcCompat;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import org.joml.Vector3f;

/**
 * 女仆端盘渲染层（仅 Gecko 模型）：配送取到餐盘后把 OTC 餐盘模型挂到双手中点（胸前）或小身形头顶。
 *
 * <p>泛型用 {@link IGeoEntityRenderer} 而不是 GeckoEntityMaidRenderer：装了 YSM 时
 * TLM 会把图层 {@code copy(ysmRenderer)} 到 YSM 自己的女仆渲染器上，
 * 若这里写死 GeckoEntityMaidRenderer 会在编译器生成的桥接方法里强转失败，
 * 导致女仆渲染器整体创建失败。通过 TLM 官方 {@code ILittleMaid.addAdditionGeckoMaidLayer} 注册。</p>
 */
final class MaidCarryPlateLayer extends GeoLayerRenderer<Mob, IGeoEntityRenderer<Mob>> {

    MaidCarryPlateLayer(IGeoEntityRenderer<Mob> renderer) {
        super(renderer);
    }

    @Override
    public GeoLayerRenderer<Mob, IGeoEntityRenderer<Mob>> copy(IGeoEntityRenderer<Mob> renderer) {
        return new MaidCarryPlateLayer(renderer);
    }

    @Override
    public void render(PoseStack poseStack, MultiBufferSource buffer, int packedLight, Mob entity,
                       float limbSwing, float limbSwingAmount, float partialTicks, float ageInTicks,
                       float netHeadYaw, float headPitch) {
        try {
            renderCarryPlate(poseStack, buffer, packedLight, entity, limbSwing, limbSwingAmount);
        } catch (Throwable ignored) {
            // 第三方/YSM 模型数据不完整时静默跳过，绝不影响女仆本体渲染
        }
    }

    private void renderCarryPlate(PoseStack poseStack, MultiBufferSource buffer, int packedLight, Mob entity,
                                  float limbSwing, float limbSwingAmount) {
        if (!(entity instanceof EntityMaid maid)) return;
        if (!MaidCarryClientState.isCarrying(maid)) return;

        ItemStack plate = plateStack();
        if (plate.isEmpty()) return;
        ILocationModel model = getLocationModel(entity);
        if (model == null) return;

        IGeoEntity geoEntity = getGeoEntity(entity);
        MaidModelInfo info = geoEntity != null ? geoEntity.getMaidInfo() : null;
        String modelId = null;
        try {
            IMaid iMaid = IMaid.convert(maid);
            if (iMaid != null) modelId = iMaid.getModelId();
        } catch (Throwable ignored) {
        }

        float entityScale = 1F;
        if (info != null) {
            float s = info.getRenderEntityScale();
            if (s > 0.05F && s <= 4F) entityScale = s;
        }

        Vector3f head = MaidCarryGeometry.localTranslation(poseStack, model.headBones());
        boolean small = false;
        if (head != null) {
            small = head.y * entityScale < MaidCarryGeometry.SMALL_BODY_HEIGHT;
            MaidCarryClientState.cacheSmallModel(modelId, small);
        }

        Vector3f anchor;
        if (small) {
            // 小身形：盘底贴在模型实际最高头顶（按 Head 子树方块顶点量，不同体型各自贴合）
            if (head == null) return;
            Float cachedTop = modelId == null ? null : MaidCarryClientState.getHeadTopWorldY(modelId);
            float topWorld;
            if (cachedTop != null) {
                topWorld = cachedTop;
            } else {
                float topModel = MaidCarryGeometry.headTopModelY(model);
                if (topModel > 0F) {
                    topWorld = topModel * entityScale;
                    MaidCarryClientState.cacheHeadTopWorldY(modelId, topWorld);
                } else {
                    topWorld = MaidCarryGeometry.HEAD_PLATE_WORLD_Y;
                }
            }
            anchor = new Vector3f(head.x,
                    (topWorld + MaidCarryGeometry.HEAD_PLATE_GAP) / entityScale,
                    head.z);
        } else {
            // 普通身形：双手中点为盘心，盘底略高于手（手托在盘底两侧）
            Vector3f left = MaidCarryGeometry.localTranslation(poseStack, model.leftHandBones());
            Vector3f right = MaidCarryGeometry.localTranslation(poseStack, model.rightHandBones());
            if (left != null && right != null) {
                anchor = new Vector3f(
                        (left.x + right.x) * 0.5F,
                        (left.y + right.y) * 0.5F + MaidCarryGeometry.FRONT_UP_OFFSET,
                        (left.z + right.z) * 0.5F + MaidCarryGeometry.FRONT_BACK_OFFSET);
            } else if (head != null) {
                // 模型缺手部定位点：放在胸口前方（模型正面朝 -Z）
                anchor = new Vector3f(head.x,
                        head.y * 0.72F + MaidCarryGeometry.FRONT_UP_OFFSET,
                        head.z - 0.5F);
            } else {
                anchor = new Vector3f(0F, 1.5F, 0.5F);
            }
        }

        // 走路时轻微上下起伏，让盘子跟着步伐有端着的动态
        float bob = (float) Math.sin(limbSwing * 0.6662F) * limbSwingAmount * 0.012F;

        /*
         * 实体缩放（renderEarly 的 scale(width,height,width)）此时仍作用在 poseStack 上：
         * 锚点是模型空间坐标，乘 entityScale 后才是世界位置；普通体型按 70% 世界缩放（约 0.53 格宽）
         * 避免挡住上半身，小体型用 100% 原样大小（约 0.75 格宽）压住耳朵。
         */
        final float plateWorldScale = small
                ? MaidCarryGeometry.SMALL_PLATE_WORLD_SCALE
                : MaidCarryGeometry.PLATE_WORLD_SCALE;
        final float plateScale = plateWorldScale / entityScale;
        poseStack.pushPose();
        poseStack.translate(anchor.x, anchor.y + bob, anchor.z);
        poseStack.scale(plateScale, plateScale, plateScale);
        // ItemRenderer 渲染方块模型时会自带 (-0.5,-0.5,-0.5) 居中平移；补偿 y 让盘底落在锚点上
        poseStack.translate(0F, 0.5F, 0F);
        Minecraft mc = Minecraft.getInstance();
        mc.getItemRenderer().renderStatic(plate, ItemDisplayContext.NONE,
                packedLight, OverlayTexture.NO_OVERLAY, poseStack, buffer, mc.level, 0);
        poseStack.popPose();
    }

    private static ItemStack plateStack() {
        try {
            var item = OtcCompat.FOOD_PLATE();
            return item == null ? ItemStack.EMPTY : new ItemStack(item);
        } catch (Throwable ignored) {
            return ItemStack.EMPTY;
        }
    }
}
