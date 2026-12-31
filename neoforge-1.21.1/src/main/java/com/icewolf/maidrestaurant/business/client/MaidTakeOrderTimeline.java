package com.icewolf.maidrestaurant.business.client;

import com.icewolf.maidrestaurant.business.core.MaidTakeOrderState;
import com.icewolf.maidrestaurant.business.core.MaidTakeOrderState.Phase;

/**
 * 接单动画的纯数学时间线：输入「阶段 + 阶段内进度 0..1 + 体型档位」，输出骨骼姿态角度（度）与道具变换参数。
 *
 * <p>姿态（{@link MaidCarryPoseAnimation}）与点菜板/羽毛笔（{@link MaidTakeOrderLayer}）共用同一套采样，
 * 保证手和道具始终对得上。所有段都是可拼接的：INTRO 结尾 = LOOP 起点 = WRITE 起点（基准持握姿），
 * LOOP 是首尾同姿的周期函数，随时可切走。小酒狐与迷你酒狐各有单独的手部基准姿（见 pose 的 tier 分支）。</p>
 */
final class MaidTakeOrderTimeline {
    private static final float PI = (float) Math.PI;

    /** 低头方向符号：+X 旋转在 TLM 模型（面朝 -Z）里是抬头，所以低头取负；实机若反了改这里。 */
    private static final float HEAD_SIGN = -1F;
    /** 身体前倾方向符号。 */
    private static final float LEAN_SIGN = -1F;

    // 普通体型基准持握姿（经过实机验证的接单姿势）
    static final float HOLD_LA_X = 10F;
    static final float HOLD_LA_Z = -20F;
    static final float HOLD_LF_X = 75F;
    static final float HOLD_LF_Y = -5F;
    static final float HOLD_RA_X = 25F;
    static final float HOLD_RA_Z = 20F;
    static final float HOLD_RF_X = 85F;
    static final float HOLD_RF_Y = 30F;

    // 小酒狐（winefox_little 等偏小体型）：长臂内收并抬高到胸口前（手位 y≈1.02），不再垂肘写字
    private static final float LITTLE_LA_X = 10F;
    private static final float LITTLE_LA_Z = 10F;
    private static final float LITTLE_LF_X = 80F;
    private static final float LITTLE_LF_Y = -40F;
    private static final float LITTLE_RA_X = 10F;
    private static final float LITTLE_RA_Z = -10F;
    private static final float LITTLE_RF_X = 80F;
    private static final float LITTLE_RF_Y = 40F;

    // 迷你酒狐（winefox_mini 等超小体型）：短臂抬起前伸，手在胸口前上方（举高点，板挡脸也萌）
    private static final float MINI_LA_X = 70F;
    private static final float MINI_LA_Z = 0F;
    private static final float MINI_LF_X = 10F;
    private static final float MINI_LF_Y = 0F;
    private static final float MINI_RA_X = 70F;
    private static final float MINI_RA_Z = 0F;
    private static final float MINI_RF_X = 10F;
    private static final float MINI_RF_Y = 0F;

    // 记单「只写一行」的笔位（世界格偏移，相对右手锚点）
    private static final float WRITE_LINE_Y = 0.022F;
    private static final float WRITE_X0 = -0.058F;
    private static final float WRITE_X1 = 0.058F;

    private MaidTakeOrderTimeline() {}

    /** 骨骼姿态（角度制，相对模型默认姿态的覆盖值）。 */
    static final class Pose {
        float laX, laY, laZ, lfX, lfY, lfZ;
        float raX, raY, raZ, rfX, rfY, rfZ;
        float headX, headY, headZ;
        float bodyX, bodyY;
    }

    /** 道具变换：缩放 / 额外旋转 / 相对手部锚点的世界格偏移。 */
    static final class Props {
        float padScale = 1F;
        float padRoll, padYaw, padDx, padDy, padDz;
        float quillScale = 1F;
        float quillRoll, quillDx, quillDy, quillDz;
    }

    private static final class WriteSample {
        float stroke, wobble, wobbleAlt, nod, dx, dy, roll;
    }

    /** 记单阶段的采样：只写一行（提笔移行首 → 慢写一行 → 顿笔句点 → 抬笔）。 */
    private static WriteSample writeSample(float sec) {
        final float moveDur = 0.14F;
        final float writeDur = 0.92F;
        final float dotDur = 0.10F;
        WriteSample s = new WriteSample();
        if (sec < moveDur) {
            float m = smooth01(sec / moveDur);
            s.stroke = 0F;
            s.dx = lerp(0.010F, WRITE_X0, m) + sinf(PI * m) * 0.012F;
            s.dy = lerp(0.032F, WRITE_LINE_Y, m) + sinf(PI * m) * 0.020F;
            s.roll = 0F;
        } else if (sec < moveDur + writeDur) {
            float p = (sec - moveDur) / writeDur;
            float adv = lerp(p, smooth01(p), 0.35F);
            s.stroke = p;
            float wave = sinf(2F * PI * 2F * p);
            s.wobble = wave;
            s.wobbleAlt = sinf(2F * PI * 2F * p + 0.6F);
            s.dx = lerp(WRITE_X0, WRITE_X1, adv) + wave * 0.006F;
            s.dy = WRITE_LINE_Y + sinf(2F * PI * 3F * p) * 0.0035F - (1F - p) * 0.002F;
            s.roll = sinf(2F * PI * 2F * p + 0.5F) * 4F;
        } else if (sec < moveDur + writeDur + dotDur) {
            float p = clamp01((sec - moveDur - writeDur) / dotDur);
            s.stroke = 1F;
            s.dx = lerp(WRITE_X1, WRITE_X1 - 0.012F, p);
            s.dy = lerp(WRITE_LINE_Y, WRITE_LINE_Y - 0.010F, p) - sinf(PI * p) * 0.014F;
            s.roll = 6F * sinf(PI * p);
        } else {
            float p = clamp01((sec - moveDur - writeDur - dotDur) / 0.12F);
            s.stroke = 1F;
            s.dx = WRITE_X1 - 0.012F;
            s.dy = WRITE_LINE_Y - 0.010F + p * 0.024F;
            s.roll = 0F;
        }
        float nodStart = moveDur + writeDur - 0.06F;
        float u = (sec - nodStart) / 0.24F;
        s.nod = (u > 0F && u < 1F) ? sinf(PI * u) : 0F;
        return s;
    }

    /** 计算骨骼姿态；t 为当前阶段进度 0..1（LOOP 循环时传周期内进度）；tier 为体型档位。 */
    static Pose pose(Phase phase, float t, int tier) {
        boolean little = tier == MaidTakeOrderClientState.TIER_LITTLE;
        boolean mini = tier == MaidTakeOrderClientState.TIER_MINI;
        float baseLaX = mini ? MINI_LA_X : (little ? LITTLE_LA_X : HOLD_LA_X);
        float baseLaZ = mini ? MINI_LA_Z : (little ? LITTLE_LA_Z : HOLD_LA_Z);
        float baseLfX = mini ? MINI_LF_X : (little ? LITTLE_LF_X : HOLD_LF_X);
        float baseLfY = mini ? MINI_LF_Y : (little ? LITTLE_LF_Y : HOLD_LF_Y);
        float baseRaX = mini ? MINI_RA_X : (little ? LITTLE_RA_X : HOLD_RA_X);
        float baseRaZ = mini ? MINI_RA_Z : (little ? LITTLE_RA_Z : HOLD_RA_Z);
        float baseRfX = mini ? MINI_RF_X : (little ? LITTLE_RF_X : HOLD_RF_X);
        float baseRfY = mini ? MINI_RF_Y : (little ? LITTLE_RF_Y : HOLD_RF_Y);
        float armAmp = mini ? 0.45F : (little ? 0.75F : 1F);
        float headBase = mini ? 8F : (little ? 11F : 12F);

        Pose p = new Pose();
        float laX = baseLaX, laZ = baseLaZ, lfX = baseLfX, lfY = baseLfY;
        float raX = baseRaX, raY = 0F, raZ = baseRaZ, rfX = baseRfX, rfY = baseRfY;
        float hX = 0F, hY = 0F, hZ = 0F, bX = 0F, bY = 0F;

        if (phase == Phase.INTRO) {
            float dip = smooth01(t / 0.38F);
            float rise = easeOutBack(clamp01((t - 0.38F) / 0.52F));
            float dAmp = mini ? 0.5F : (little ? 0.7F : 1F);
            float dLaX = -16F * dAmp, dLaZ = -5F * dAmp, dLfX = 22F * dAmp;
            float dRaX = -16F * dAmp, dRaZ = 5F * dAmp, dRfX = 20F * dAmp;
            float cLaX = lerp(0F, dLaX, dip), cLaZ = lerp(0F, dLaZ, dip), cLfX = lerp(0F, dLfX, dip);
            float cRaX = lerp(0F, dRaX, dip), cRaZ = lerp(0F, dRaZ, dip), cRfX = lerp(0F, dRfX, dip);
            laX = lerp(cLaX, baseLaX, rise);
            laZ = lerp(cLaZ, baseLaZ, rise);
            lfX = lerp(cLfX, baseLfX, rise);
            lfY = baseLfY * rise;
            raX = lerp(cRaX, baseRaX, rise);
            raZ = lerp(cRaZ, baseRaZ, rise);
            rfX = lerp(cRfX, baseRfX, rise);
            rfY = baseRfY * rise;
            hX = headDown(headBase * smooth01((t - 0.30F) / 0.55F));
            bX = LEAN_SIGN * 1.5F * smooth01((t - 0.35F) / 0.55F);
        } else if (phase == Phase.LOOP) {
            float w = 2F * PI * t;
            float breath = sinf(2F * w);
            laX += 1.2F * breath;
            lfX += 1.5F * sinf(2F * w + 0.5F);
            raX += 1.4F * sinf(2F * w + 0.9F);
            rfX += 3.0F * armAmp * sinf(3F * w);
            rfY += 4.0F * armAmp * sinf(2F * w);
            hX = headDown(headBase + 3.5F * sinf(2F * w));
            hY = 4.5F * sinf(w);
            hZ = 2.8F * sinf(w + 0.7F);
            bX = LEAN_SIGN * (1.5F + 0.8F * sinf(2F * w));
            bY = 1.2F * sinf(w);
        } else if (phase == Phase.WRITE) {
            float sec = t * (MaidTakeOrderState.WRITE_TICKS / 20F);
            WriteSample ws = writeSample(sec);
            laX += 0.6F * armAmp * sinf(sec * 5F);
            lfX += 0.8F * armAmp * sinf(sec * 5F + 0.5F);
            raX += 1.2F * armAmp * ws.wobble;
            raY += 0.8F * armAmp * ws.wobbleAlt;
            rfX += 2.6F * armAmp * ws.wobble;
            rfY += 3.4F * armAmp * ws.wobbleAlt;
            hX = headDown(headBase + 1.5F + 5.0F * ws.nod + sinf(sec * 4F) * 0.8F);
            hY = -3F;
            bX = LEAN_SIGN * (2.0F + 0.5F * ws.nod);
        } else {
            float sec = t * (MaidTakeOrderState.OUTRO_TICKS / 20F);
            float fl = clamp01(sec / 0.16F);
            float flW = fl < 1F ? sinf(PI * fl) : 0F;
            float blend = smooth01((t - 0.32F) / 0.68F);
            float keep = 1F - blend;
            laX = baseLaX * keep;
            laZ = baseLaZ * keep;
            lfX = baseLfX * keep;
            lfY = baseLfY * keep;
            raX = baseRaX * keep;
            raZ = baseRaZ * keep;
            rfX = baseRfX * keep + 8F * armAmp * flW;
            rfY = baseRfY * keep + 10F * armAmp * flW;
            float nodU = clamp01((t - 0.20F) / 0.36F);
            float nod = (nodU > 0F && nodU < 1F) ? sinf(PI * nodU) : 0F;
            float lift = smooth01((t - 0.32F) / 0.68F);
            hX = headDown((headBase + 1.5F) * (1F - lift) + 6.5F * nod);
            hY = -3F * keep;
            bX = LEAN_SIGN * 2.0F * keep;
        }
        p.laX = laX;
        p.laZ = laZ;
        p.lfX = lfX;
        p.lfY = lfY;
        p.raX = raX;
        p.raY = raY;
        p.raZ = raZ;
        p.rfX = rfX;
        p.rfY = rfY;
        p.headX = hX;
        p.headY = hY;
        p.headZ = hZ;
        p.bodyX = bX;
        p.bodyY = bY;
        return p;
    }

    /** 计算点菜板/羽毛笔变换；t 为当前阶段进度 0..1。 */
    static Props props(Phase phase, float t) {
        Props p = new Props();
        if (phase == Phase.INTRO) {
            float ap = clamp01((t - 0.15F) / 0.55F);
            float aq = clamp01((t - 0.28F) / 0.55F);
            p.padScale = easeOutBack(ap);
            p.quillScale = easeOutBack(aq);
            float ep = easeOutCubic(ap);
            float eq = easeOutCubic(aq);
            p.padRoll = -28F * (1F - ep);
            p.padYaw = -18F * (1F - ep);
            p.padDy = -0.070F * (1F - ep);
            p.quillRoll = -150F * (1F - eq);
            p.quillDy = -0.060F * (1F - eq);
        } else if (phase == Phase.LOOP) {
            float w = 2F * PI * t;
            p.padDy = sinf(2F * w) * 0.005F;
            p.padRoll = sinf(2F * w + 0.5F) * 1.2F;
            p.quillDx = sinf(3F * w) * 0.008F;
            p.quillDy = 0.006F + Math.max(0F, sinf(4F * w)) * 0.010F;
            p.quillRoll = sinf(4F * w) * 5F;
        } else if (phase == Phase.WRITE) {
            float sec = t * (MaidTakeOrderState.WRITE_TICKS / 20F);
            WriteSample ws = writeSample(sec);
            p.padDy = sinf(sec * 5F) * 0.0015F;
            p.padRoll = ws.wobble * 0.8F;
            p.quillDx = ws.dx;
            p.quillDy = ws.dy;
            p.quillRoll = ws.roll;
        } else {
            float sec = t * (MaidTakeOrderState.OUTRO_TICKS / 20F);
            float settle = 1F - smooth01(t / 0.25F);
            p.quillDx += (WRITE_X1 - 0.012F) * settle;
            p.quillDy += (WRITE_LINE_Y - 0.010F) * settle;
            float fl = clamp01(sec / 0.16F);
            if (fl < 1F) {
                float a = 2F * PI * fl;
                p.quillDx += sinf(a) * 0.014F;
                p.quillDy += -0.006F * (1F - cosf(a));
                p.quillRoll = sinf(a) * 20F;
            }
            float vanish = clamp01((t - 0.55F) / 0.40F);
            float vs = Math.max(0F, 1F - easeInCubic(vanish));
            p.padScale = vs;
            p.quillScale = vs;
            p.padRoll += 35F * vanish;
            p.quillRoll += 70F * vanish;
            p.padDy += 0.035F * vanish;
            p.quillDy += 0.035F * vanish;
        }
        return p;
    }

    private static float headDown(float deg) {
        return deg * HEAD_SIGN;
    }

    private static float clamp01(float v) {
        return v < 0F ? 0F : Math.min(v, 1F);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float smooth01(float t) {
        t = clamp01(t);
        return t * t * (3F - 2F * t);
    }

    private static float easeOutBack(float t) {
        t = clamp01(t);
        float c1 = 1.70158F;
        float c3 = c1 + 1F;
        float u = t - 1F;
        return 1F + c3 * u * u * u + c1 * u * u;
    }

    private static float easeOutCubic(float t) {
        float u = 1F - clamp01(t);
        return 1F - u * u * u;
    }

    private static float easeInCubic(float t) {
        t = clamp01(t);
        return t * t * t;
    }

    private static float sinf(float v) {
        return (float) Math.sin(v);
    }

    private static float cosf(float v) {
        return (float) Math.cos(v);
    }
}
