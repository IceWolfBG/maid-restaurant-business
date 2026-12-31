package com.icewolf.maidrestaurant.business.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;

/**
 * 接单动画的临时小道具（点菜板、羽毛笔）纯顶点渲染。
 *
 * <p>它们不是注册物品，没有物品模型与 ItemStack；几何按 Blockbench 工程设计稿（128x128 贴图，
 * 各面按模型比例分配 UV 区域，不被拉伸）直接画成带贴图的盒子，不经过 {@code ItemRenderer}。
 * 正面与背面都贴“设计面”，侧面用同色纯块，避免因模型朝向不同看到空白背面。</p>
 */
final class TinyPropRenderer {
    private static final ResourceLocation PAD_TEX = new ResourceLocation(
            "maid_restaurant_business", "textures/entity/order_pad.png");
    private static final ResourceLocation QUILL_TEX = new ResourceLocation(
            "maid_restaurant_business", "textures/entity/quill.png");

    private static final Direction[] FACES = {
            Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP, Direction.DOWN
    };
    /** 每个面的顶点顺序（位: 4=x1, 2=y1, 1=z1） */
    private static final int[][] CORNERS = {
            {6, 4, 0, 2}, {3, 1, 5, 7}, {7, 5, 4, 6}, {2, 0, 1, 3}, {2, 3, 7, 6}, {1, 0, 4, 5}
    };

    /** 模型像素（0..16）→ 1 格 */
    private static final float PX = 1F / 16F;
    /** 贴图像素（0..128）→ 0..1 */
    private static final float UV = 1F / 128F;

    // ===== 贴图区域（与 order_prop_design/gen.py 一致） =====
    private static final float[] PAD_WOOD = {0, 0, 64, 94};
    private static final float[] PAD_PAPER = {64, 0, 120, 82};
    private static final float[] PAD_CLIP = {0, 96, 60, 128};
    private static final float[] PAD_PLATE = {60, 96, 108, 116};
    private static final float[] PAD_CLIP_EDGE = {108, 96, 124, 112};
    private static final float[] PAD_WOOD_EDGE = {108, 112, 124, 128};
    private static final float[] PAD_UNDER = {60, 116, 108, 128};

    private static final float[] Q_NIB = {80, 0, 96, 16};
    private static final float[] Q_SHAFT = {64, 0, 80, 64};
    private static final float[] Q_VANE_EDGE = {96, 0, 128, 32};

    private TinyPropRenderer() {
    }

    static void renderPad(PoseStack pose, MultiBufferSource buffer, int light) {
        VertexConsumer vc = buffer.getBuffer(RenderType.entityCutoutNoCull(PAD_TEX));
        // 木板 / 纸叠 / 纸张 / 夹身 / 夹顶帽 / 金属压板
        box(pose, vc, light, 2.8F, 0.4F, 7.0F, 13.2F, 15.6F, 8.3F, PAD_WOOD, PAD_WOOD_EDGE);
        box(pose, vc, light, 3.65F, 1.45F, 8.3F, 12.35F, 14.15F, 8.42F, PAD_UNDER, PAD_UNDER);
        box(pose, vc, light, 3.75F, 1.55F, 8.42F, 12.25F, 14.05F, 8.66F, PAD_PAPER, PAD_UNDER);
        box(pose, vc, light, 5.9F, 13.35F, 8.5F, 10.1F, 15.5F, 8.8F, PAD_CLIP, PAD_CLIP_EDGE);
        box(pose, vc, light, 6.4F, 15.5F, 8.5F, 9.6F, 15.9F, 8.8F, PAD_CLIP_EDGE, PAD_CLIP_EDGE);
        box(pose, vc, light, 7.0F, 14.55F, 8.8F, 9.0F, 15.35F, 8.93F, PAD_PLATE, PAD_CLIP_EDGE);
    }

    static void renderQuill(PoseStack pose, MultiBufferSource buffer, int light) {
        VertexConsumer vc = buffer.getBuffer(RenderType.entityCutoutNoCull(QUILL_TEX));
        // 笔尖 / 笔箍 / 羽杆
        box(pose, vc, light, 7.74F, 0.5F, 7.82F, 8.26F, 1.35F, 8.18F, Q_NIB, Q_NIB);
        box(pose, vc, light, 7.5F, 1.35F, 7.75F, 8.5F, 2.25F, 8.25F, Q_NIB, Q_NIB);
        box(pose, vc, light, 7.65F, 2.25F, 7.82F, 8.35F, 7.2F, 8.18F, Q_SHAFT, Q_SHAFT);
        // 阶梯式羽片：6 段由下到上，宽度变化形成羽形
        vane(pose, vc, light, 6.7F, 4.6F, 9.4F, 7.2F);
        vane(pose, vc, light, 6.1F, 7.2F, 9.9F, 9.8F);
        vane(pose, vc, light, 5.8F, 9.8F, 10.1F, 12.2F);
        vane(pose, vc, light, 6.0F, 12.2F, 10.2F, 14.1F);
        vane(pose, vc, light, 6.9F, 14.1F, 10.1F, 15.5F);
        vane(pose, vc, light, 8.1F, 15.5F, 9.9F, 16.1F);
    }

    /** 羽片一段：按宽度/高度映射到羽片贴图区域（0..64, 0..64 内），侧面用羽片边色。 */
    private static void vane(PoseStack pose, VertexConsumer vc, int light,
                             float x0, float y0, float x1, float y1) {
        float u0 = Math.max(0F, 32F + (x0 - 8F) / 2.2F * 32F);
        float u1 = Math.min(64F, 32F + (x1 - 8F) / 2.2F * 32F);
        float v0 = Math.max(0F, (16.1F - y1) / 11.5F * 64F);
        float v1 = Math.min(64F, (16.1F - y0) / 11.5F * 64F);
        float[] face = {u0, v0, u1, v1};
        box(pose, vc, light, x0, y0, 7.65F, x1, y1, 8.35F, face, Q_VANE_EDGE);
    }

    /**
     * 画一个六面带贴图的盒子。坐标为模型像素（0..16，原点在模型角落），uv 为贴图像素（0..128）；
     * 内部已平移到模型中心并按 1/16 缩放成 1 格大小，调用方只需再乘世界缩放与姿态旋转。
     * 正面（南北）用设计面贴图，其余四面用纯色/边色区域。
     */
    private static void box(PoseStack pose, VertexConsumer vc, int light,
                            float x0, float y0, float z0, float x1, float y1, float z1,
                            float[] faceUv, float[] edgeUv) {
        PoseStack.Pose p = pose.last();
        // 纸面在 +Z 侧朝向女仆（她低头看纸书写），顾客一侧看到的是木板背面
        float ax0 = (x0 - 8F) * PX;
        float ay0 = (y0 - 8F) * PX;
        float az0 = (z0 - 8F) * PX;
        float ax1 = (x1 - 8F) * PX;
        float ay1 = (y1 - 8F) * PX;
        float az1 = (z1 - 8F) * PX;
        for (int f = 0; f < 6; f++) {
            // f: 0=NORTH 1=SOUTH 2=EAST 3=WEST 4=UP 5=DOWN；南北两面都贴设计面
            float[] uv = (f == 0 || f == 1) ? faceUv : edgeUv;
            float u0 = uv[0] * UV;
            float v0 = uv[1] * UV;
            float u1 = uv[2] * UV;
            float v1 = uv[3] * UV;
            Direction n = FACES[f];
            int[] c = CORNERS[f];
            for (int j = 0; j < 4; j++) {
                int ci = c[j];
                float x = (ci & 4) == 0 ? ax0 : ax1;
                float y = (ci & 2) == 0 ? ay0 : ay1;
                float z = (ci & 1) == 0 ? az0 : az1;
                float u = j >= 2 ? u1 : u0;
                float v = (j == 1 || j == 2) ? v1 : v0;
                vc.vertex(p.pose(), x, y, z)
                        .color(255, 255, 255, 255)
                        .uv(u, v)
                        .overlayCoords(OverlayTexture.NO_OVERLAY)
                        .uv2(light)
                        .normal(p.normal(), n.getStepX(), n.getStepY(), n.getStepZ())
                        .endVertex();
            }
        }
    }
}
