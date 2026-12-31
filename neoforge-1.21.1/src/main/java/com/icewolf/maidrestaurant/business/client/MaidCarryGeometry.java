package com.icewolf.maidrestaurant.business.client;

import com.github.tartaricacid.touhoulittlemaid.geckolib3.core.processor.ILocationBone;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.animated.AnimatedGeoBone;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.geo.animated.ILocationModel;
import com.github.tartaricacid.touhoulittlemaid.geckolib3.util.RenderUtils;
import com.mojang.blaze3d.vertex.PoseStack;
import java.util.List;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/** 端盘动画的几何/视觉常量与定位工具。模型空间单位会被女仆实体缩放（renderEntityScale）再次缩放。 */
final class MaidCarryGeometry {
    /**
     * 实际世界高度阈值（方块）：头定位点高度 × 模型实体缩放低于此值视为小身形，餐盘顶在头上。
     * 默认普通酒狐约 1.29 格、小酒狐约 0.96 格，按实测可继续微调。
     */
    static final float SMALL_BODY_HEIGHT = 1.10F;

    /** 动态量不出头顶时的兜底世界高度（方块）。 */
    static final float HEAD_PLATE_WORLD_Y = 1.42F;
    /** 小身形顶盘：盘底与模型最高头顶之间的间隙（世界格）。 */
    static final float HEAD_PLATE_GAP = 0.02F;

    /** 端盘：盘底相对双手定位点的高度偏移（模型空间；约一掌厚，让手托在盘底两侧下方）。 */
    static final float FRONT_UP_OFFSET = 0.10F;
    /** 端盘：盘底相对双手定位点的前后偏移（模型空间；负值向模型前方 -Z 移，避免盘后缘穿进身体）。 */
    static final float FRONT_BACK_OFFSET = -0.10F;
    /** 普通体型餐盘相对 OTC 原样大小的世界缩放：原样 0.75 格宽会挡住上半身，70% 后约 0.53 格宽。 */
    static final float PLATE_WORLD_SCALE = 0.70F;
    /** 小体型（顶盘）用 OTC 原样大小：大盘子正好压住小酒狐/迷你酒狐的耳朵，更有萌感。 */
    static final float SMALL_PLATE_WORLD_SCALE = 1.0F;

    private MaidCarryGeometry() {}

    /**
     * 取某组定位骨骼在当前姿态下相对实体局部空间的偏移（模型空间，不含 renderEntityScale）。
     *
     * <p>注意：{@link RenderUtils#prepMatrixForLocator} 的返回值是「有骨骼缩放全为 0」的告警标记，
     * 不是成功与否；正常模型返回 false，不能用它判断是否找到定位点。列表为空时返回 null。</p>
     */
    static Vector3f localTranslation(PoseStack poseStack, List<? extends ILocationBone> bones) {
        if (bones == null || bones.isEmpty()) return null;
        Matrix4f base = new Matrix4f(poseStack.last().pose());
        poseStack.pushPose();
        RenderUtils.prepMatrixForLocator(poseStack, bones);
        Matrix4f cur = new Matrix4f(poseStack.last().pose());
        poseStack.popPose();
        Matrix4f local = base.invert().mul(cur);
        return local.getTranslation(new Vector3f());
    }

    /**
     * 量出模型头部实际最高点（模型空间 y，单位为方块，不含 renderEntityScale）。
     *
     * <p>取 Head 骨骼自身及头发等子骨骼的方块顶点（{@code GeoMesh} 里已除以 16 的模型坐标）中的最大 y。
     * 排除耳朵（ear）与表情特效（expression）子树：盘子应贴在头发/头壳顶，耳朵稍微嵌进盘底即可，
     * 与实测小酒狐 1.42 格正好吻合；不依赖固定世界高度，迷你酒狐等矮模型各自贴合。取不到时返回 -1。</p>
     */
    static float headTopModelY(ILocationModel model) {
        try {
            List<? extends ILocationBone> chain = model.headBones();
            if (chain == null || chain.isEmpty()) return -1F;
            ILocationBone last = chain.get(chain.size() - 1);
            if (!(last instanceof AnimatedGeoBone head)) return -1F;
            float[] max = { -Float.MAX_VALUE };
            collectHeadMaxY(head, max, 0);
            return max[0] > 0.05F && max[0] < 64F ? max[0] : -1F;
        } catch (Throwable ignored) {
            return -1F;
        }
    }

    private static void collectHeadMaxY(AnimatedGeoBone bone, float[] max, int depth) {
        if (bone == null || depth > 64) return;
        try {
            var mesh = bone.geoBone().cubes();
            if (mesh != null) {
                int count = mesh.getCubeCount();
                for (int i = 0; i < count; i++) {
                    Vector3f p = mesh.position(i);
                    if (p == null) continue;
                    Vector3f dx = mesh.dx(i);
                    Vector3f dy = mesh.dy(i);
                    Vector3f dz = mesh.dz(i);
                    for (int corner = 0; corner < 8; corner++) {
                        float y = p.y;
                        if ((corner & 1) != 0 && dx != null) y += dx.y;
                        if ((corner & 2) != 0 && dy != null) y += dy.y;
                        if ((corner & 4) != 0 && dz != null) y += dz.y;
                        if (y > max[0]) max[0] = y;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            for (AnimatedGeoBone child : bone.children()) {
                if (isIgnoredHeadPart(child)) continue;
                collectHeadMaxY(child, max, depth + 1);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 耳朵与表情特效不算头顶：小酒狐耳尖比头发高 0.13 格，原 1.42 正好是头发顶。 */
    private static boolean isIgnoredHeadPart(AnimatedGeoBone bone) {
        try {
            String name = bone.getName();
            if (name == null) return false;
            String lower = name.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("expression")) return true;
            return lower.equals("ear") || lower.startsWith("ear") || lower.contains("_ear");
        } catch (Throwable ignored) {
            return false;
        }
    }
}
