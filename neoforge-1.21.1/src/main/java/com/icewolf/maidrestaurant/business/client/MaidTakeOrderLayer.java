package com.icewolf.maidrestaurant.business.client;

import com.github.tartaricacid.touhoulittlemaid.api.entity.IMaid;
import com.github.tartaricacid.touhoulittlemaid.client.resource.pojo.MaidModelInfo;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.GeoLayerRenderer;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.IGeoEntity;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.IGeoEntityRenderer;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.animated.ILocationModel;
import com.icewolf.maidrestaurant.business.core.MaidTakeOrderState.Phase;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.world.entity.Mob;
import org.joml.Vector3f;

/**
 * 接单动画渲染层：左手点菜板、右手羽毛笔。
 *
 * <p>状态由服务端 {@code MaidTakeOrderSyncPacket} 按阶段同步，动画进度取自
 * {@link MaidTakeOrderClientState}（game tick 驱动，暂停即冻结）。点菜板与羽毛笔是纯渲染的临时道具
 * （{@link TinyPropRenderer}，不是注册物品）。按模型头部世界高度分三档：
 * 普通体型（原参数不动）、小酒狐等偏小体型（长臂内收 + 道具 0.9）、迷你酒狐（短臂前伸 + 道具 0.8 并前移到头前可见）。</p>
 */
final class MaidTakeOrderLayer extends GeoLayerRenderer<Mob, IGeoEntityRenderer<Mob>> {
    /** 点菜板世界缩放（普通体型）。 */
    private static final float PAD_WORLD_SCALE = 0.45F;
    /** 羽毛笔世界缩放（普通体型）。 */
    private static final float QUILL_WORLD_SCALE = 0.32F;
    /** 头部世界高度低于此值视为迷你档、低于 LITTLE_HEAD_MAX 视为偏小档。 */
    private static final float MINI_HEAD_MAX = 0.78F;
    private static final float LITTLE_HEAD_MAX = 1.13F;

    MaidTakeOrderLayer(IGeoEntityRenderer<Mob> renderer) {
        super(renderer);
    }

    @Override
    public GeoLayerRenderer<Mob, IGeoEntityRenderer<Mob>> copy(IGeoEntityRenderer<Mob> renderer) {
        return new MaidTakeOrderLayer(renderer);
    }

    @Override
    public void render(PoseStack poseStack, MultiBufferSource buffer, int packedLight, Mob entity,
                       float limbSwing, float limbSwingAmount, float partialTicks, float ageInTicks,
                       float netHeadYaw, float headPitch) {
        try {
            renderTakeOrder(poseStack, buffer, packedLight, entity, partialTicks);
        } catch (Throwable ignored) {
            // 第三方/YSM 模型数据不完整时静默跳过，绝不影响女仆本体渲染
        }
    }

    private void renderTakeOrder(PoseStack poseStack, MultiBufferSource buffer, int packedLight,
                                 Mob entity, float partialTicks) {
        if (!(entity instanceof EntityMaid maid)) return;
        Phase phase = MaidTakeOrderClientState.phase(maid);

        // ---- 体型档位（按头部定位点的世界高度，量一次按模型 id 缓存） ----
        // 不播放时也把未缓存的模型量一次：姿态层（比图层先执行）读到缓存后，小酒狐/迷你酒狐
        // 从动画第一帧起就用对应档位的姿势；已缓存且未在播动画时直接返回，避免空闲女仆每帧做多余计算。
        String modelId = null;
        try {
            IMaid iMaid = IMaid.convert(maid);
            if (iMaid != null) modelId = iMaid.getModelId();
        } catch (Throwable ignored) {
        }
        boolean tierCached = modelId != null && MaidTakeOrderClientState.hasTier(modelId);
        if (phase == null && (modelId == null || tierCached)) return;

        ILocationModel model = getLocationModel(entity);
        if (model == null) return;

        IGeoEntity geo = getGeoEntity(entity);
        MaidModelInfo info = geo != null ? geo.getMaidInfo() : null;
        float entityScale = 1F;
        if (info != null) {
            float s = info.getRenderEntityScale();
            if (s > 0.05F && s <= 4F) entityScale = s;
        }
        float inv = 1F / entityScale;

        int tier;
        if (tierCached) {
            tier = MaidTakeOrderClientState.getTier(modelId);
        } else {
            tier = MaidTakeOrderClientState.TIER_NORMAL;
            Vector3f head = MaidCarryGeometry.localTranslation(poseStack, model.headBones());
            if (head != null) {
                float headWorld = head.y * entityScale;
                if (headWorld < MINI_HEAD_MAX) {
                    tier = MaidTakeOrderClientState.TIER_MINI;
                } else if (headWorld < LITTLE_HEAD_MAX) {
                    tier = MaidTakeOrderClientState.TIER_LITTLE;
                }
                MaidTakeOrderClientState.cacheTier(modelId, tier);
            }
        }
        if (phase == null) return; // 仅来预热体型档位

        Vector3f left = MaidCarryGeometry.localTranslation(poseStack, model.leftHandBones());
        if (left == null) return;
        Vector3f right = MaidCarryGeometry.localTranslation(poseStack, model.rightHandBones());

        // 每档的道具比例 / 板锚偏移 / 笔锚偏移（锚在双手中点、右手定位点；乘 k=inv*fit 换算到模型空间）
        float fit;
        float padOffX, padOffY, padOffZ;
        float qOffX, qOffY, qOffZ;
        float quillTiltX;
        float quillTiltZ;
        float padTiltX;
        if (tier == MaidTakeOrderClientState.TIER_LITTLE) {
            // 小酒狐：袖子宽大，笔贴右手、加大左倾（ZP -50°）让笔尖真正落到板面纸区（x≈0.10 处），羽杆伸向右上方不埋袖
            fit = 0.90F;
            padOffX = -0.020F; padOffY = -0.005F; padOffZ = -0.042F;
            qOffX = -0.020F; qOffY = 0.020F; qOffZ = -0.020F;
            quillTiltX = -15F;
            quillTiltZ = -50F;
            padTiltX = -28F;
        } else if (tier == MaidTakeOrderClientState.TIER_MINI) {
            // 迷你酒狐：手臂已抬高到胸口前，板放在手前（中心约 y=0.50、z=-0.31）正好挡住下半张脸，笔贴右手
            fit = 0.80F;
            padOffX = 0.000F; padOffY = -0.075F; padOffZ = -0.061F;
            qOffX = -0.062F; qOffY = 0.084F; qOffZ = -0.047F;
            quillTiltX = 8F;
            quillTiltZ = -22F;
            padTiltX = -14F;
        } else {
            fit = 1.0F;
            padOffX = -0.020F; padOffY = -0.005F; padOffZ = -0.042F;
            qOffX = -0.020F; qOffY = 0.000F; qOffZ = 0.035F;
            quillTiltX = 8F;
            quillTiltZ = -22F;
            padTiltX = -28F;
        }
        float k = inv * fit;

        float t = MaidTakeOrderClientState.phaseProgress(maid, partialTicks);
        MaidTakeOrderTimeline.Props pr = MaidTakeOrderTimeline.props(phase, t);

        // 点菜板锚在双手中点
        float midX = left.x;
        float midY = left.y;
        float midZ = left.z;
        if (right != null) {
            midX = (left.x + right.x) * 0.5F;
            midY = (left.y + right.y) * 0.5F;
            midZ = (left.z + right.z) * 0.5F;
        }

        // ---- 点菜板：纸面朝女仆（+Z），板顶朝顾客侧倾 ----
        if (pr.padScale > 0.02F) {
            poseStack.pushPose();
            poseStack.translate(
                    midX + (padOffX + pr.padDx) * k,
                    midY + (padOffY + pr.padDy) * k,
                    midZ + (padOffZ + pr.padDz) * k);
            float s = PAD_WORLD_SCALE * pr.padScale * k;
            poseStack.scale(s, s, s);
            poseStack.mulPose(Axis.XP.rotationDegrees(padTiltX));
            poseStack.mulPose(Axis.YP.rotationDegrees(6F + pr.padYaw));
            poseStack.mulPose(Axis.ZP.rotationDegrees(pr.padRoll));
            TinyPropRenderer.renderPad(poseStack, buffer, packedLight);
            poseStack.popPose();
        }

        // ---- 羽毛笔：紧贴右手，笔尖落向纸面（女仆侧 +Z），笔杆右倾 ----
        if (right != null && pr.quillScale > 0.02F) {
            poseStack.pushPose();
            poseStack.translate(
                    right.x + (qOffX + pr.quillDx) * k,
                    right.y + (qOffY + pr.quillDy) * k,
                    right.z + (qOffZ + pr.quillDz) * k);
            float s = QUILL_WORLD_SCALE * pr.quillScale * k;
            poseStack.scale(s, s, s);
            poseStack.mulPose(Axis.ZP.rotationDegrees(quillTiltZ + pr.quillRoll));
            poseStack.mulPose(Axis.XP.rotationDegrees(quillTiltX));
            TinyPropRenderer.renderQuill(poseStack, buffer, packedLight);
            poseStack.popPose();
        }
    }
}
