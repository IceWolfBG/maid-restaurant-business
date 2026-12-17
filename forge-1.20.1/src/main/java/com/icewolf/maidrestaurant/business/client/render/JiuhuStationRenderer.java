package com.icewolf.maidrestaurant.business.client.render;

import com.icewolf.maidrestaurant.business.block.JiuhuStationBlock;
import com.icewolf.maidrestaurant.business.block.entity.JiuhuStationBlockEntity;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import org.joml.Quaternionf;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * 酒狐速递站渲染器（优化版模型/动画）。
 *
 * <p>静态主体（body/shelf/dec/roof，65 个元素）由方块模型 {@code models/block/jiuhu_station.json} 绘制；
 * 动态部件（bag1..bag5、gap、eye、spark0..spark5，共 13 个骨骼）在这里按槽位状态逐帧绘制，
 * 数据来自优化版 {@code sakefox_station.bbmodel}，自动生成到 {@link JiuhuModelData}。
 *
 * <p>动画约定（与 bbmodel 一致）：
 * <ul>
 *   <li>槽位 0..4 对应袋位 bag1..bag5；</li>
 *   <li>无袋子 / 5 个袋子都用 {@code idle}（动态部件被缩放到 0 隐藏）；</li>
 *   <li>1..4 个袋子（最靠右的占用袋位 = N）用 {@code stock_N}（只显示 bag1..bagN）；</li>
 *   <li>某个槽位的袋子被取走时播放该袋位对应的 {@code deliver_bagN}（bag3 的动画名就是 {@code deliver}），每次 3.2 秒。</li>
 * </ul>
 */
public class JiuhuStationRenderer implements BlockEntityRenderer<JiuhuStationBlockEntity> {

    private static final ResourceLocation TEXTURE = new ResourceLocation(
            "maid_restaurant_business", "textures/block/sakefox_station.png");

    private static final Direction[] FACES = {
            Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP, Direction.DOWN
    };

    /** 每个面的顶点顺序（位: 4=x1, 2=y1, 1=z1），与 bbmodel 面 UV 对应 */
    private static final int[][] CORNERS = {
            {6, 4, 0, 2}, {3, 1, 5, 7}, {7, 5, 4, 6}, {2, 0, 1, 3}, {2, 3, 7, 6}, {1, 0, 4, 5}
    };

    private static final float U_SCALE = 1.0f / JiuhuModelData.TEX_SIZE;

    private static final class State {
        Object beRef;
        boolean init;
        final boolean[] occ = new boolean[5];
        boolean delivering;
        double startSec;
        int deliveryBag = 1; // 1..5
        final ArrayDeque<Integer> pending = new ArrayDeque<>();
    }

    private final Map<BlockPos, State> states = new HashMap<>();

    public JiuhuStationRenderer(BlockEntityRendererProvider.Context ctx) {
    }

    private static float sample(float[] keys, float t, int axis, float dflt) {
        if (keys == null) return dflt;
        int n = keys.length / 4;
        if (n == 0) return dflt;
        if (t <= keys[0]) return keys[axis];
        int last = (n - 1) * 4;
        if (t >= keys[last]) return keys[last + axis];
        for (int k = 0; k < n - 1; k++) {
            int a = k * 4;
            int c = (k + 1) * 4;
            if (t >= keys[a] && t <= keys[c]) {
                float span = keys[c] - keys[a];
                if (span <= 1e-6f) return keys[a + axis];
                float f = (t - keys[a]) / span;
                return keys[a + axis] + (keys[c + axis] - keys[a + axis]) * f;
            }
        }
        return keys[last + axis];
    }

    /**
     * 应用某个动画对某根骨骼的变换：以骨骼 origin 为轴心做 位移/旋转/缩放。
     * scale 被动画压到接近 0 时视为“隐藏”（用 forceVisible 的已占用袋子改为判空跳过）。
     */
    private static void applyAnim(PoseStack pose, JiuhuModelData.Anim anim, int bone, float t, boolean forceVisible) {
        float[] o = JiuhuModelData.ORIGIN[bone];
        float px = sample(anim.pos[bone], t, 1, 0f);
        float py = sample(anim.pos[bone], t, 2, 0f);
        float pz = sample(anim.pos[bone], t, 3, 0f);
        float rx = sample(anim.rot[bone], t, 1, 0f);
        float ry = sample(anim.rot[bone], t, 2, 0f);
        float rz = sample(anim.rot[bone], t, 3, 0f);
        float sx = sample(anim.scale[bone], t, 1, 1f);
        float sy = sample(anim.scale[bone], t, 2, 1f);
        float sz = sample(anim.scale[bone], t, 3, 1f);
        if (forceVisible && (sx <= 0.002f || sy <= 0.002f || sz <= 0.002f)) {
            // 已占用的袋子不能被“隐显用”的缩放到 0 误隐藏：按静止姿态绘制
            px = py = pz = rx = ry = rz = 0f;
            sx = sy = sz = 1f;
        }
        // 注意：调用方已经把 PoseStack 缩放到「模型像素」坐标系（1 格 = 16），
        // 所以这里的 origin / 位移都直接用像素值，不能再除 16（除错会导致骨骼绕方块角旋转、位移只剩 1/16）。
        pose.translate(o[0] + px, o[1] + py, o[2] + pz);
        if (rz != 0f) pose.mulPose(new Quaternionf().rotateZ((float) Math.toRadians(rz)));
        if (ry != 0f) pose.mulPose(new Quaternionf().rotateY((float) Math.toRadians(ry)));
        if (rx != 0f) pose.mulPose(new Quaternionf().rotateX((float) Math.toRadians(rx)));
        pose.scale(sx, sy, sz);
        pose.translate(-o[0], -o[1], -o[2]);
    }

    private static boolean isHiddenByAnim(JiuhuModelData.Anim anim, int bone, float t, boolean forceVisible) {
        if (forceVisible) return false;
        return sample(anim.scale[bone], t, 1, 1f) <= 0.002f
                || sample(anim.scale[bone], t, 2, 1f) <= 0.002f
                || sample(anim.scale[bone], t, 3, 1f) <= 0.002f;
    }

    private static void drawParts(PoseStack pose, VertexConsumer vc, int bone, int light, int overlay) {
        PoseStack.Pose p = pose.last();
        for (float[] q : JiuhuModelData.PARTS[bone]) {
            float x0 = q[0], y0 = q[1], z0 = q[2], x1 = q[3], y1 = q[4], z1 = q[5];
            for (int f = 0; f < 6; f++) {
                float u1 = q[6 + f * 4] * U_SCALE;
                float v1 = q[7 + f * 4] * U_SCALE;
                float u2 = q[8 + f * 4] * U_SCALE;
                float v2 = q[9 + f * 4] * U_SCALE;
                Direction n = FACES[f];
                int[] c = CORNERS[f];
                for (int j = 0; j < 4; j++) {
                    int ci = c[j];
                    float x = (ci & 4) == 0 ? x0 : x1;
                    float y = (ci & 2) == 0 ? y0 : y1;
                    float z = (ci & 1) == 0 ? z0 : z1;
                    float u = j >= 2 ? u2 : u1;
                    float v = (j == 1 || j == 2) ? v2 : v1;
                    vc.vertex(p.pose(), x, y, z)
                            .color(255, 255, 255, 255)
                            .uv(u, v)
                            .overlayCoords(overlay)
                            .uv2(light)
                            .normal(p.normal(), n.getStepX(), n.getStepY(), n.getStepZ())
                            .endVertex();
                }
            }
        }
    }

    private static void trigger(State st, int slot, double nowSec) {
        int bag = slot + 1; // 槽位 i ↔ bag(i+1)
        if (!st.delivering) {
            st.delivering = true;
            st.deliveryBag = bag;
            st.startSec = nowSec;
        } else if (st.pending.size() < 4) {
            st.pending.add(bag);
        }
    }

    @Override
    public void render(JiuhuStationBlockEntity be, float partial, PoseStack pose,
                       MultiBufferSource buf, int light, int overlay) {
        Level level = be.getLevel();
        if (level == null) return;
        double nowSec = (level.getGameTime() + partial) / 20.0;

        // 动画状态绑定 BlockEntity 实例：拆掉重建（同坐标）不能继承旧的交付状态
        State st = states.get(be.getBlockPos());
        if (st == null || st.beRef != be) {
            st = new State();
            st.beRef = be;
            states.put(be.getBlockPos(), st);
        }
        boolean[] cur = new boolean[5];
        for (int i = 0; i < 5; i++) cur[i] = !be.getItem(i).isEmpty();

        if (!st.init) {
            System.arraycopy(cur, 0, st.occ, 0, 5);
            st.init = true;
        } else {
            for (int i = 0; i < 5; i++) {
                if (st.occ[i] && !cur[i]) trigger(st, i, nowSec);
                st.occ[i] = cur[i];
            }
        }

        // 当前动画与时间
        JiuhuModelData.Anim anim;
        float t;
        boolean active = false;
        if (st.delivering) {
            JiuhuModelData.Anim da = JiuhuModelData.ANIMS[JiuhuModelData.ANIM_DELIVER_1 + (st.deliveryBag - 1)];
            float dt = (float) (nowSec - st.startSec);
            if (dt >= da.length) {
                if (!st.pending.isEmpty()) {
                    st.deliveryBag = st.pending.poll();
                    st.startSec = nowSec;
                    da = JiuhuModelData.ANIMS[JiuhuModelData.ANIM_DELIVER_1 + (st.deliveryBag - 1)];
                    dt = 0f;
                } else {
                    st.delivering = false;
                }
            }
            if (st.delivering) {
                anim = da;
                t = Math.max(0f, dt);
                active = true;
            } else {
                anim = null;
                t = 0f;
            }
        } else {
            anim = null;
            t = 0f;
        }
        if (!active) {
            int maxBag = 0;
            for (int i = 0; i < 5; i++) if (cur[i]) maxBag = i + 1;
            int idx = (maxBag >= 1 && maxBag <= 4)
                    ? JiuhuModelData.ANIM_STOCK_0 + maxBag   // stock_N：显示 bag1..bagN
                    : 0;                                      // idle：无袋或满 5 袋（动态件隐藏/袋子静止）
            anim = JiuhuModelData.ANIMS[idx];
            t = (float) (nowSec % anim.length);
        }

        Direction facing = be.getBlockState().getValue(JiuhuStationBlock.FACING);
        int yDeg = switch (facing) {
            case EAST -> 90;
            case SOUTH -> 180;
            case WEST -> 270;
            default -> 0;
        };
        pose.pushPose();
        pose.translate(0.5, 0.0, 0.5);
        pose.mulPose(new Quaternionf().rotateY((float) Math.toRadians(-yDeg)));
        pose.scale(1f / 16f, 1f / 16f, 1f / 16f);
        pose.translate(-8f, 0f, -8f);

        VertexConsumer vc = buf.getBuffer(RenderType.entityCutoutNoCull(TEXTURE));

        // body/shelf/dec/roof 由静态模型绘制，这里只画动态骨骼（bag1..spark5）
        for (int bone = JiuhuModelData.B_BAG1; bone <= JiuhuModelData.B_SPARK5; bone++) {
            boolean isBag = bone <= JiuhuModelData.B_BAG5;
            int bagNo = isBag ? (bone - JiuhuModelData.B_BAG1 + 1) : 0;
            boolean occupied = isBag && cur[bagNo - 1];
            boolean visible = isBag
                    ? (occupied || (active && bagNo == st.deliveryBag))
                    : true;
            if (!visible) continue;
            boolean forceVisible = occupied;
            if (isHiddenByAnim(anim, bone, t, forceVisible)) continue;
            pose.pushPose();
            applyAnim(pose, anim, bone, t, forceVisible);
            drawParts(pose, vc, bone, isBag ? light : 15728880, overlay);
            pose.popPose();
        }
        pose.popPose();
    }
}
