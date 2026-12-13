package com.icewolf.maidrestaurant.business.client.render;

import com.mastermarisa.maid_restaurant.core.ship.RenderPose;
import com.mastermarisa.maid_restaurant.core.ship.SpaceSupport;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * 方块选区描边（厚边框），对齐女仆餐厅本体 0.5.6 的 {@code HeldItemOverlayRenderer} 写法。
 *
 * <p><b>为什么不再画悬浮物品</b>：旧实现把物品贴在「方块中心 + 1 格」的世界坐标上，
 * 而物理结构（sable / 航空学）上的方块是 plot 坐标，物品会被画到远离船体的虚空中——
 * 表现为「船上选送餐点什么都看不见」。本体新版的做法是画边框，并且用
 * {@link SpaceSupport#renderPose} 取到「局部 → 世界」的位姿（含旋转与缩放），
 * 边框因此能和船体一起转、一起缩放。这里照抄这条思路。
 *
 * <p>世界内 {@code renderPose} 返回 null，退化为平直的 AABB，行为与改造前一致。
 */
public final class SelectionOutlineRenderer {

    /** 纯白贴图：描边只用颜色，不需要图案。 */
    private static final ResourceLocation WHITE =
            ResourceLocation.fromNamespaceAndPath("minecraft", "textures/misc/white.png");

    private SelectionOutlineRenderer() {
    }

    /** 取本帧共用的 buffer，交由 LevelRenderer 统一提交（不手动 endBatch，避免光影投射）。 */
    public static VertexConsumer buffer(Minecraft mc) {
        return mc.renderBuffers().bufferSource().getBuffer(RenderType.entitySolid(WHITE));
    }

    /**
     * 给一个方块描边。
     *
     * @param cameraOffset {@code event.getCamera().getPosition().reverse()}
     * @param pos          方块坐标；物理结构上是 plot 坐标，由 renderPose 负责换算
     * @param thickness    边框粗细，本体用 0.075
     */
    public static void outline(PoseStack poseStack, VertexConsumer consumer, Vec3 cameraOffset,
                               BlockPos pos, float partialTick, float thickness, float[] color) {
        outline(poseStack, consumer, cameraOffset, pos, Vec3.atCenterOf(pos), partialTick, thickness, color);
    }

    /**
     * 同上，但框的中心由调用方给出——换方块时中心是插值结果，方块位置仍是当前准星所在，
     * 这样位姿取的是「新方块」的朝向，而框会从旧位置滑过去。
     */
    public static void outline(PoseStack poseStack, VertexConsumer consumer, Vec3 cameraOffset,
                               BlockPos pos, Vec3 localCenter, float partialTick,
                               float thickness, float[] color) {
        if (pos == null || localCenter == null) {
            return;
        }
        RenderPose pose = null;
        try {
            pose = SpaceSupport.renderPose(pos, partialTick);
        } catch (Throwable ignored) {
            // 没装 sable 或取位姿失败：按世界坐标画
        }
        AABB cube = new AABB(
                localCenter.x - 0.5, localCenter.y - 0.5, localCenter.z - 0.5,
                localCenter.x + 0.5, localCenter.y + 0.5, localCenter.z + 0.5);
        draw(poseStack, consumer, cameraOffset, pose, cube, thickness, color);
    }

    private static void draw(PoseStack poseStack, VertexConsumer consumer, Vec3 cameraOffset,
                             RenderPose pose, AABB box, float thickness, float[] color) {
        if (pose == null) {
            renderThickAABB(poseStack, consumer, box.move(cameraOffset), thickness, color);
            return;
        }
        // 局部空间画、再整体搬到世界：中心参与旋转，尺寸按结构缩放
        Vec3 localCenter = box.getCenter();
        Vec3 worldCenter = pose.toWorld(localCenter);
        AABB centered = new AABB(
                box.minX - localCenter.x, box.minY - localCenter.y, box.minZ - localCenter.z,
                box.maxX - localCenter.x, box.maxY - localCenter.y, box.maxZ - localCenter.z);
        poseStack.pushPose();
        poseStack.translate(worldCenter.x + cameraOffset.x,
                worldCenter.y + cameraOffset.y,
                worldCenter.z + cameraOffset.z);
        poseStack.mulPose(pose.rotation());
        float scale = pose.scale();
        if (scale != 1.0F) {
            poseStack.scale(scale, scale, scale);
        }
        renderThickAABB(poseStack, consumer, centered, thickness, color);
        poseStack.popPose();
    }

    /** 12 条棱各画一根细长方体，拼出厚边框。 */
    private static void renderThickAABB(PoseStack poseStack, VertexConsumer consumer,
                                        AABB box, float thickness, float[] color) {
        float t = thickness / 2.0F;
        double minX = box.minX, minY = box.minY, minZ = box.minZ;
        double maxX = box.maxX, maxY = box.maxY, maxZ = box.maxZ;

        for (int i = 0; i < 2; i++) {
            double y = i == 0 ? minY : maxY;
            for (int j = 0; j < 2; j++) {
                double z = j == 0 ? minZ : maxZ;
                solidBox(poseStack, consumer, minX - t, y - t, z - t, maxX + t, y + t, z + t, color);
            }
        }
        for (int i = 0; i < 2; i++) {
            double x = i == 0 ? minX : maxX;
            for (int j = 0; j < 2; j++) {
                double z = j == 0 ? minZ : maxZ;
                solidBox(poseStack, consumer, x - t, minY - t, z - t, x + t, maxY + t, z + t, color);
            }
        }
        for (int i = 0; i < 2; i++) {
            double x = i == 0 ? minX : maxX;
            for (int j = 0; j < 2; j++) {
                double y = j == 0 ? minY : maxY;
                solidBox(poseStack, consumer, x - t, y - t, minZ - t, x + t, y + t, maxZ + t, color);
            }
        }
    }

    private static void solidBox(PoseStack poseStack, VertexConsumer consumer,
                                 double x0, double y0, double z0,
                                 double x1, double y1, double z1, float[] color) {
        PoseStack.Pose pose = poseStack.last();
        // 下
        quad(pose, consumer, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1, 0, -1, 0, color);
        // 上
        quad(pose, consumer, x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0, 0, 1, 0, color);
        // 北
        quad(pose, consumer, x0, y0, z0, x0, y1, z0, x1, y1, z0, x1, y0, z0, 0, 0, -1, color);
        // 南
        quad(pose, consumer, x1, y0, z1, x1, y1, z1, x0, y1, z1, x0, y0, z1, 0, 0, 1, color);
        // 西
        quad(pose, consumer, x0, y0, z1, x0, y1, z1, x0, y1, z0, x0, y0, z0, -1, 0, 0, color);
        // 东
        quad(pose, consumer, x1, y0, z0, x1, y1, z0, x1, y1, z1, x1, y0, z1, 1, 0, 0, color);
    }

    private static void quad(PoseStack.Pose pose, VertexConsumer consumer,
                             double x0, double y0, double z0,
                             double x1, double y1, double z1,
                             double x2, double y2, double z2,
                             double x3, double y3, double z3,
                             float nx, float ny, float nz, float[] color) {
        vertex(pose, consumer, x0, y0, z0, 0, 0, nx, ny, nz, color);
        vertex(pose, consumer, x1, y1, z1, 0, 1, nx, ny, nz, color);
        vertex(pose, consumer, x2, y2, z2, 1, 1, nx, ny, nz, color);
        vertex(pose, consumer, x3, y3, z3, 1, 0, nx, ny, nz, color);
    }

    private static void vertex(PoseStack.Pose pose, VertexConsumer consumer,
                               double x, double y, double z, float u, float v,
                               float nx, float ny, float nz, float[] color) {
        consumer.addVertex(pose, (float) x, (float) y, (float) z)
                .setColor(color[0], color[1], color[2], color[3])
                .setUv(u, v)
                .setOverlay(OverlayTexture.NO_OVERLAY)
                .setLight(LightTexture.FULL_BRIGHT)
                .setNormal(pose, nx, ny, nz);
    }
}
