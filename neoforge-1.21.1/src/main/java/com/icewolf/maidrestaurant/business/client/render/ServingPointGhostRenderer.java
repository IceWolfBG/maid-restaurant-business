package com.icewolf.maidrestaurant.business.client.render;

import com.icewolf.maidrestaurant.business.core.OrderBridge;
import com.icewolf.maidrestaurant.business.core.PlayerOrderManager;
import com.icewolf.maidrestaurant.business.registry.ModItems;
import com.icewolf.maidrestaurant.business.util.ItemStackUtils;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

/**
 * 饭店菜单「选上菜点」可视化：手持已绑定打单机的饭店菜单时，给送餐点（或准星指向的候选方块）
 * 描一个厚边框，取代旧的悬浮菜单贴图。
 *
 * <p>画法对齐女仆餐厅本体 0.5.6 的 {@code HeldItemOverlayRenderer}：
 * <ul>
 *   <li><b>滑动动画</b>：框的中心每帧向目标推进一段（{@link LerpVec}，同本体
 *       {@code Vec3CacheHolder}），所以换方块时框是滑过去的，不是瞬移；</li>
 *   <li><b>按类型上色</b>：目标是有存储容器的方块染蓝（食物直接进容器），
 *       放置点染橙（盘子落在这一格），不可放置时染红提示；</li>
 *   <li><b>位姿</b>：{@link SelectionOutlineRenderer} 内部用 {@code SpaceSupport.renderPose}，
 *       船上随船体旋转与缩放。</li>
 * </ul>
 *
 * <p>候选点与服务端 {@code PlayerOrderManager.setDeliveryPos} 的判定逐条对齐：先看点击的方块
 * 本身是不是容器（是就落在容器本身），否则取点击面相邻那格，并要求可替换、下方能承重。
 *
 * <p>只在客户端生效，不修改任何服务端逻辑。
 */
@EventBusSubscriber(modid = "maid_restaurant_business", value = Dist.CLIENT)
public final class ServingPointGhostRenderer {

    /** 本体用色：放置点橙、存储容器蓝，取自 HeldItemOverlayRenderer。 */
    private static final float[] ORANGE = {221 / 255F, 120 / 255F, 41 / 255F, 1F};
    private static final float[] BLUE = {139 / 255F, 193 / 255F, 250 / 255F, 1F};
    /** 不可放置（会悬空 / 被占）时用红色，提前告诉玩家点了也不会生效。 */
    private static final float[] RED = {214 / 255F, 73 / 255F, 73 / 255F, 1F};

    /** 边框粗细：本体 0.5.6 的 {@code HeldItemOverlayRenderer} 对所有框统一用 0.075，这里保持一致。 */
    private static final float THICKNESS = 0.075F;

    /** 插值速度（每帧向目标推进的比例），与本体 LERP_SPEED 同量级。 */
    private static final double LERP_SELECTED = 0.3;
    private static final double LERP_CURSOR = 0.2;
    /** 超过这个距离直接吸附，避免换维度 / 传送时框飞越半张地图。 */
    private static final double SNAP_SELECTED = 16.0;
    private static final double SNAP_CURSOR = 6.0;

    private static final LerpVec SELECTED_CACHE = new LerpVec();
    private static final LerpVec CURSOR_CACHE = new LerpVec();

    private ServingPointGhostRenderer() {
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES) return;

        Minecraft mc = Minecraft.getInstance();
        Player player = mc.player;
        Level level = mc.level;
        if (player == null || level == null) return;

        // 主手或副手持饭店菜单都生效
        ItemStack menu = player.getMainHandItem();
        if (!menu.is(ModItems.RESTAURANT_MENU.get())) {
            menu = player.getOffhandItem();
            if (!menu.is(ModItems.RESTAURANT_MENU.get())) {
                resetCaches();
                return;
            }
        }

        CompoundTag tag = ItemStackUtils.getTag(menu);
        if (tag == null || !tag.contains(PlayerOrderManager.M_MACHINE)
                || !tag.getString(PlayerOrderManager.M_DIM).equals(level.dimension().location().toString())) {
            resetCaches();
            return;
        }

        PoseStack poseStack = event.getPoseStack();
        Vec3 cameraOffset = event.getCamera().getPosition().reverse();
        VertexConsumer consumer = SelectionOutlineRenderer.buffer(mc);
        float partialTick = event.getPartialTick().getGameTimeDeltaPartialTick(false);

        // ---------- 已选定的送餐点：常驻 ----------
        BlockPos selected = null;
        float[] selectedColor = ORANGE;
        if (tag.contains(PlayerOrderManager.M_DELIVERY_POS)) {
            CompoundTag dp = tag.getCompound(PlayerOrderManager.M_DELIVERY_POS);
            selected = new BlockPos(dp.getInt("x"), dp.getInt("y"), dp.getInt("z"));
            // 老菜单没有 container 标记，按当前世界状态补判一次
            boolean container = dp.contains("container")
                    ? dp.getBoolean("container")
                    : OrderBridge.getItemHandler(level.getBlockEntity(selected)) != null;
            selectedColor = container ? BLUE : ORANGE;
        }
        if (selected != null) {
            Vec3 center = SELECTED_CACHE.lerpTo(Vec3.atCenterOf(selected), LERP_SELECTED, SNAP_SELECTED);
            SelectionOutlineRenderer.outline(poseStack, consumer, cameraOffset,
                    selected, center, partialTick, THICKNESS, selectedColor);
        } else {
            SELECTED_CACHE.reset();
        }

        // ---------- 准星候选：跟手滑动 ----------
        Candidate candidate = candidate(mc, level, tag);
        if (candidate != null && !candidate.pos.equals(selected)) {
            Vec3 center = CURSOR_CACHE.lerpTo(Vec3.atCenterOf(candidate.pos), LERP_CURSOR, SNAP_CURSOR);
            SelectionOutlineRenderer.outline(poseStack, consumer, cameraOffset,
                    candidate.pos, center, partialTick, THICKNESS, candidate.color);
        } else {
            CURSOR_CACHE.reset();
        }
    }

    private static void resetCaches() {
        SELECTED_CACHE.reset();
        CURSOR_CACHE.reset();
    }

    /** 候选落点 + 它的颜色。 */
    private record Candidate(BlockPos pos, float[] color) {
    }

    /**
     * 复刻服务端的落点判定：
     * <ol>
     *   <li>超出绑定半径 → 不画（服务端会直接拒绝）；</li>
     *   <li>点到的方块本身是容器 → 落点就是这个方块，蓝色；</li>
     *   <li>否则取点击面相邻那格，可替换且下方能承重 → 橙色，否则红色。</li>
     * </ol>
     */
    private static Candidate candidate(Minecraft mc, Level level, CompoundTag tag) {
        HitResult hit = mc.hitResult;
        if (hit == null || hit.getType() != HitResult.Type.BLOCK) return null;
        BlockHitResult bhr = (BlockHitResult) hit;
        BlockPos clicked = bhr.getBlockPos();

        BlockPos machine = BlockPos.of(tag.getLong(PlayerOrderManager.M_MACHINE));
        long r2 = (long) PlayerOrderManager.BIND_RADIUS * PlayerOrderManager.BIND_RADIUS;
        if (machine.distSqr(clicked) > r2) return null;

        if (OrderBridge.getItemHandler(level.getBlockEntity(clicked)) != null) {
            return new Candidate(clicked, BLUE);
        }

        BlockPos point = clicked.relative(bhr.getDirection());
        boolean placeable = level.getBlockState(point).canBeReplaced()
                && level.getBlockState(point.below()).isFaceSturdy(level, point.below(), Direction.UP);
        return new Candidate(point, placeable ? ORANGE : RED);
    }
}
