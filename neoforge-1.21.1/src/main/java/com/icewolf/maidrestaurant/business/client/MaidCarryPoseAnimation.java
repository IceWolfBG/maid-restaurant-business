package com.icewolf.maidrestaurant.business.client;

import com.github.tartaricacid.touhoulittlemaid.api.animation.ICustomAnimation;
import com.github.tartaricacid.touhoulittlemaid.api.entity.IMaid;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.animated.AnimatedGeoBone;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.animated.AnimatedGeoModel;
import com.icewolf.maidrestaurant.business.core.MaidTakeOrderState.Phase;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Mob;

/**
 * 侍者动作姿势：接单动画（掏出 → 等单循环 → 记单选写 → 收尾）与配送端盘。
 * <ul>
 *   <li>接单：每个阶段/进度由 {@link MaidTakeOrderTimeline} 统一给出，左右手与头部/身体一起动。</li>
 *   <li>普通身形端盘：双臂前伸到胸前托住盘底；模型正面朝 -Z，向前抬臂的 X 旋转是正角度。</li>
 *   <li>小身形顶盘：双臂向两侧上方举起、前臂打直，像用手扶稳头顶的餐盘。</li>
 * </ul>
 * 通过 TLM 官方 {@code ILittleMaid.addHardcodeAnimation} 注册，不写 Mixin、不改原动画。
 */
final class MaidCarryPoseAnimation implements ICustomAnimation<Mob> {

    @Override
    public void setGeckoRotationAngles(Mob entity, AnimatedGeoModel model,
                                       float limbSwing, float limbSwingAmount, float ageInTicks,
                                       float netHeadYaw, float headPitch) {
        if (!(entity instanceof EntityMaid maid) || model == null) return;

        Phase phase = MaidTakeOrderClientState.phase(maid);
        if (phase != null) {
            applyTakeOrderPose(maid, model, phase);
            return;
        }
        if (!MaidCarryClientState.isCarrying(maid)) return;

        String modelId = null;
        try {
            IMaid iMaid = IMaid.convert(maid);
            if (iMaid != null) modelId = iMaid.getModelId();
        } catch (Throwable ignored) {
        }
        Boolean small = MaidCarryClientState.getSmallModel(modelId);
        // 量过之前先不摆臂（渲染层第一帧会量好并缓存）
        if (small == null) return;

        AnimatedGeoBone leftArm = model.leftArm();
        AnimatedGeoBone rightArm = model.rightArm();
        AnimatedGeoBone leftFore = model.bones().get("LeftForeArm");
        AnimatedGeoBone rightFore = model.bones().get("RightForeArm");
        if (leftArm == null && rightArm == null) return;

        if (small) {
            // 小体型：双臂举起扶住头顶的餐盘，前臂打直
            setRot(leftArm, 0F, 0F, -130F);
            setRot(rightArm, 0F, 0F, 130F);
            setRot(leftFore, 0F, 0F, 0F);
            setRot(rightFore, 0F, 0F, 0F);
            return;
        }
        // 普通体型：上臂前抬 + 小外展，前臂基本伸直略内收；手肘自然下垂，双手前伸托在盘底两侧
        setRot(leftArm, 45F, 0F, -20F);
        setRot(rightArm, 45F, 0F, 20F);
        setRot(leftFore, 10F, 10F, 0F);
        setRot(rightFore, 10F, -10F, 0F);
    }

    /** 接单动画姿态：左手托板、右手持笔；随时间线阶段做掏出、呼吸、写字、点头与收尾。 */
    private static void applyTakeOrderPose(EntityMaid maid, AnimatedGeoModel model, Phase phase) {
        float partial = 0F;
        try {
            partial = Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(false);
        } catch (Throwable ignored) {
        }
        float t = MaidTakeOrderClientState.phaseProgress(maid, partial);
        int tier = MaidTakeOrderClientState.TIER_NORMAL;
        try {
            IMaid iMaid = IMaid.convert(maid);
            if (iMaid != null) {
                tier = MaidTakeOrderClientState.getTier(iMaid.getModelId());
            }
        } catch (Throwable ignored) {
        }
        MaidTakeOrderTimeline.Pose p = MaidTakeOrderTimeline.pose(phase, t, tier);

        setRot(model.leftArm(), p.laX, p.laY, p.laZ);
        setRot(model.bones().get("LeftForeArm"), p.lfX, p.lfY, p.lfZ);
        setRot(model.rightArm(), p.raX, p.raY, p.raZ);
        setRot(model.bones().get("RightForeArm"), p.rfX, p.rfY, p.rfZ);
        try {
            AnimatedGeoBone head = model.bones().get("Head");
            if (head != null) {
                setRot(head, p.headX, p.headY, p.headZ);
            }
            if (p.bodyX != 0F || p.bodyY != 0F) {
                AnimatedGeoBone body = model.bones().get("Body");
                if (body == null) body = model.bones().get("UpperBody");
                if (body != null) {
                    setRot(body, p.bodyX, p.bodyY, 0F);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void setRot(AnimatedGeoBone bone, float xDeg, float yDeg, float zDeg) {
        if (bone == null) return;
        bone.setRotationX((float) Math.toRadians(xDeg));
        bone.setRotationY((float) Math.toRadians(yDeg));
        bone.setRotationZ((float) Math.toRadians(zDeg));
    }
}
