package com.icewolf.maidrestaurant.business.client.render;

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
 * 方块选区描边（厚边框），与 1.21.1 侧同名类保持一致，对齐女仆餐厅本体 0.5.6 的
 * {@code HeldItemOverlayRenderer} 画法。
 *
 * <p>1.20.1 没有 sable / 物理结构层，坐标恒为世界坐标，因此这里不做位姿换算；
 * 分区绘制与粗细参数与 1.21.1 完全相同，保证两边的观感一致。
 */
public final class SelectionOutlineRenderer {

    private static final ResourceLocation WHITE =
            new ResourceLocation("minecraft", "textures/misc/white.png");

    private SelectionOutlineRenderer() {
    }

    /** 取本帧共用的 buffer，交由 LevelRenderer 统一提交（不手动 endBatch，避免光影投射）。 */
    public static VertexConsumer buffer(Minecraft mc) {
        return mc.renderBuffers().bufferSource().getBuffer(RenderType.entitySolid(WHITE));
    }

    /** 给一个方块描边。{@code partialTick} 在 1.20.1 无用途，保留以保证两线签名一致。 */
    public static void outline(PoseStack poseStack, VertexConsumer consumer, Vec3 cameraOffset,
                               BlockPos pos, float partialTick, float thickness, float[] color) {
        outline(poseStack, consumer, cameraOffset, pos, Vec3.atCenterOf(pos), partialTick, thickness, color);
    }

    /**
     * 同上，但框的中心由调用方给出——换方块时中心是插值结果，于是框会从旧位置滑过去。
     */
    public static void outline(PoseStack poseStack, VertexConsumer consumer, Vec3 cameraOffset,
                               BlockPos pos, Vec3 localCenter, float partialTick,
                               float thickness, float[] color) {
        if (pos == null || localCenter == null) {
            return;
        }
        AABB cube = new AABB(
                localCenter.x - 0.5, localCenter.y - 0.5, localCenter.z - 0.5,
                localCenter.x + 0.5, localCenter.y + 0.5, localCenter.z + 0.5);
        renderThickAABB(poseStack, consumer, cube.move(cameraOffset), thickness, color);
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
        quad(pose, consumer, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1, 0, -1, 0, color);
        quad(pose, consumer, x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0, 0, 1, 0, color);
        quad(pose, consumer, x0, y0, z0, x0, y1, z0, x1, y1, z0, x1, y0, z0, 0, 0, -1, color);
        quad(pose, consumer, x1, y0, z1, x1, y1, z1, x0, y1, z1, x0, y0, z1, 0, 0, 1, color);
        quad(pose, consumer, x0, y0, z1, x0, y1, z1, x0, y1, z0, x0, y0, z0, -1, 0, 0, color);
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
        consumer.vertex(pose.pose(), (float) x, (float) y, (float) z)
                .color(color[0], color[1], color[2], color[3])
                .uv(u, v)
                .overlayCoords(OverlayTexture.NO_OVERLAY)
                .uv2(LightTexture.FULL_BRIGHT)
                .normal(pose.normal(), nx, ny, nz)
                .endVertex();
    }
}
