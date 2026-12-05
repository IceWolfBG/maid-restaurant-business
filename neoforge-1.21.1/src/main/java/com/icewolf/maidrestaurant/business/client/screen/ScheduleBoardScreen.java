package com.icewolf.maidrestaurant.business.client.screen;

import com.icewolf.maidrestaurant.business.config.GameplayConfig;
import com.icewolf.maidrestaurant.business.menu.RecipeManageMenu;
import com.icewolf.maidrestaurant.business.menu.ScheduleBoardMenu;
import com.icewolf.maidrestaurant.business.network.ModMessages;
import com.icewolf.maidrestaurant.business.network.OpenRecipeMenuPacket;
import com.icewolf.maidrestaurant.business.network.ScheduleBoardUpdatePacket;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Inventory;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public class ScheduleBoardScreen extends AbstractContainerScreen<ScheduleBoardMenu> {
    private static final int GUI_WIDTH = 220;
    private static final int GUI_HEIGHT = 248;
    private static final ResourceLocation BG_TEXTURE = ResourceLocation.fromNamespaceAndPath("maid_restaurant_business", "textures/gui/schedule_board_bg.png");

    private Button autoEnabledBtn;
    private Button autoAcceptBtn;
    private Button autoDeliveryBtn;
    private Button autoPackagingBtn;
    private Button autoCookingBtn;
    private Button autoPreCookingBtn;
    private Button autoCollectBtn;
    private Button autoWashBtn;
    private Button minPlatesMinusBtn;
    private Button minPlatesPlusBtn;
    private Button workScheduleBtn;
    private Button bellEnabledBtn;

    /** 功能按钮的解锁门槛与后端 ProgressionManager 一致；配送/装盘 0，烹饪 1，洗碗/收盘 2，接单 3，预烹饪 4。 */
    private final List<FeatureButton> featureButtons = new ArrayList<FeatureButton>();

    private static final class FeatureButton {
        final String nameKey;
        final String color;
        final int requiredLevel;
        final BooleanSupplier state;
        Button button;
        String text = "";

        FeatureButton(String nameKey, String color, int requiredLevel, BooleanSupplier state) {
            this.nameKey = nameKey;
            this.color = color;
            this.requiredLevel = requiredLevel;
            this.state = state;
        }
    }

    public ScheduleBoardScreen(ScheduleBoardMenu menu, Inventory inv, Component title) {
        super(menu, inv, title);
        this.imageWidth = GUI_WIDTH;
        this.imageHeight = GUI_HEIGHT;
    }

    protected void init() {
        super.init();
        this.featureButtons.clear(); // 窗口缩放会重新 init，避免刷到上一轮已经移除的按钮
        int x = this.leftPos;
        int y = this.topPos;
        int centerX = x + (GUI_WIDTH - 150) / 2; // 居中按钮的x坐标
        int btnHeight = 18; // 按钮高度
        int leftX = x + 15; // 左侧按钮x坐标
        int rightX = x + GUI_WIDTH - 100; // 右侧按钮x坐标
        int rowGap = 22; // 行间距

        // ========== 总控设置区域 ==========
        // 营业时间按钮（点击循环切换白天/黑天/全天/歇业）
        workScheduleBtn = addRenderableWidget(Button.builder(workScheduleText(menu.getWorkSchedule()), btn -> {
            int newVal = (menu.getWorkSchedule() + 1) % 4;
            net.neoforged.neoforge.network.PacketDistributor.sendToServer(new ScheduleBoardUpdatePacket(menu.getBlockPos(), ScheduleBoardUpdatePacket.TYPE_WORK_SCHEDULE, newVal));
            btn.setMessage(workScheduleText(newVal));
        }).bounds(centerX, y + 28, 150, btnHeight).build());
        
        // 总自动化开关
        autoEnabledBtn = addRenderableWidget(Button.builder(toggleText(menu.isAutoEnabled()), btn -> {
            boolean newVal = !menu.isAutoEnabled();
            net.neoforged.neoforge.network.PacketDistributor.sendToServer(new ScheduleBoardUpdatePacket(menu.getBlockPos(), ScheduleBoardUpdatePacket.TYPE_AUTO_ENABLED, newVal));
            btn.setMessage(toggleText(newVal));
        }).bounds(centerX, y + 28 + rowGap, 150, btnHeight).build());

        // 自动接单开关（3 级解锁，等级不足时按钮显示「未解锁」且不响应点击）
        autoAcceptBtn = addFeature("screen.business.schedule_board.name.auto_accept", "§b", 3, menu::isAutoAccept,
                v -> net.neoforged.neoforge.network.PacketDistributor.sendToServer(new ScheduleBoardUpdatePacket(menu.getBlockPos(), ScheduleBoardUpdatePacket.TYPE_AUTO_ACCEPT, v)),
                centerX, y + 28 + rowGap * 2, 150, btnHeight);

        // ========== 功能开关区域 ==========
        int funcStartY = y + 28 + rowGap * 3 + 8;

        // 自动配送（0 级）
        autoDeliveryBtn = addFeature("screen.business.schedule_board.name.delivery", "", 0, menu::isAutoDelivery,
                v -> net.neoforged.neoforge.network.PacketDistributor.sendToServer(new ScheduleBoardUpdatePacket(menu.getBlockPos(), ScheduleBoardUpdatePacket.TYPE_AUTO_DELIVERY, v)),
                leftX, funcStartY, 85, btnHeight);

        // 自动装盘/打包（0 级）
        autoPackagingBtn = addFeature("screen.business.schedule_board.name.packaging", "", 0, menu::isAutoPackaging,
                v -> net.neoforged.neoforge.network.PacketDistributor.sendToServer(new ScheduleBoardUpdatePacket(menu.getBlockPos(), ScheduleBoardUpdatePacket.TYPE_AUTO_PACKAGING, v)),
                rightX, funcStartY, 85, btnHeight);

        // 自动烹饪（1 级）
        autoCookingBtn = addFeature("screen.business.schedule_board.name.cooking", "", 1, menu::isAutoCooking,
                v -> net.neoforged.neoforge.network.PacketDistributor.sendToServer(new ScheduleBoardUpdatePacket(menu.getBlockPos(), ScheduleBoardUpdatePacket.TYPE_AUTO_COOKING, v)),
                leftX, funcStartY + rowGap, 85, btnHeight);

        // 自动预烹饪（4 级）
        autoPreCookingBtn = addFeature("screen.business.schedule_board.name.pre_cooking", "", 4, menu::isAutoPreCooking,
                v -> net.neoforged.neoforge.network.PacketDistributor.sendToServer(new ScheduleBoardUpdatePacket(menu.getBlockPos(), ScheduleBoardUpdatePacket.TYPE_AUTO_PRE_COOKING, v)),
                rightX, funcStartY + rowGap, 85, btnHeight);

        // 自动收盘子（2 级）
        autoCollectBtn = addFeature("screen.business.schedule_board.name.collect", "", 2, menu::isAutoCollect,
                v -> net.neoforged.neoforge.network.PacketDistributor.sendToServer(new ScheduleBoardUpdatePacket(menu.getBlockPos(), ScheduleBoardUpdatePacket.TYPE_AUTO_COLLECT, v)),
                leftX, funcStartY + rowGap * 2, 85, btnHeight);

        // 自动洗碗（2 级）
        autoWashBtn = addFeature("screen.business.schedule_board.name.wash", "", 2, menu::isAutoWash,
                v -> net.neoforged.neoforge.network.PacketDistributor.sendToServer(new ScheduleBoardUpdatePacket(menu.getBlockPos(), ScheduleBoardUpdatePacket.TYPE_AUTO_WASH, v)),
                rightX, funcStartY + rowGap * 2, 85, btnHeight);

        refreshFeatureButtons();

        // ========== 洗碗阈值区域 ==========
        int washAreaY = funcStartY + rowGap * 3 + 6;
        int washBtnY = washAreaY + 15;
        int smallBtnHeight = 16;
        
        // 铃铛声开关
        bellEnabledBtn = addRenderableWidget(Button.builder(Component.translatable("screen.business.schedule_board.bell", onOff(menu.isBellEnabled())), btn -> {
            boolean newVal = !menu.isBellEnabled();
            net.neoforged.neoforge.network.PacketDistributor.sendToServer(new ScheduleBoardUpdatePacket(menu.getBlockPos(), ScheduleBoardUpdatePacket.TYPE_BELL_ENABLED, newVal));
            btn.setMessage(Component.translatable("screen.business.schedule_board.bell", onOff(newVal)));
        }).bounds(leftX, washBtnY, 52, smallBtnHeight).build());
        
        // 洗碗阈值减号
        minPlatesMinusBtn = addRenderableWidget(Button.builder(Component.literal("§c-"), btn -> {
            int newVal = Math.max(1, menu.getMinPlatesToWash() - 1);
            net.neoforged.neoforge.network.PacketDistributor.sendToServer(new ScheduleBoardUpdatePacket(menu.getBlockPos(), ScheduleBoardUpdatePacket.TYPE_MIN_PLATES, newVal));
        }).bounds(x + 80, washBtnY, 18, smallBtnHeight).build());

        // 洗碗阈值加号
        minPlatesPlusBtn = addRenderableWidget(Button.builder(Component.literal("§a+"), btn -> {
            int newVal = Math.min(10, menu.getMinPlatesToWash() + 1);
            net.neoforged.neoforge.network.PacketDistributor.sendToServer(new ScheduleBoardUpdatePacket(menu.getBlockPos(), ScheduleBoardUpdatePacket.TYPE_MIN_PLATES, newVal));
        }).bounds(x + GUI_WIDTH - 98, washBtnY, 18, smallBtnHeight).build());

        // ========== 配方管理入口 ==========
        int recipeBtnY = washAreaY + 52;
        addRenderableWidget(Button.builder(Component.translatable("screen.business.schedule_board.recipe_btn"), btn -> {
            // 1.21.1 的 MenuType 只有两参工厂，客户端要先把坐标存在静态里，开屏时读
            RecipeManageMenu.setPendingBlockPos(menu.getBlockPos());
            net.neoforged.neoforge.network.PacketDistributor.sendToServer(new OpenRecipeMenuPacket(menu.getBlockPos()));
        }).bounds(centerX, recipeBtnY, 150, btnHeight).build());
    }

    /** 等级是否够用；关闭等级解锁时全部视为已解锁。 */
    private boolean isUnlocked(int requiredLevel) {
        return !GameplayConfig.levelBasedProgression || menu.getRestaurantLevel() >= requiredLevel;
    }

    /** 按钮文案：全部走语言键，随客户端语言切换；未解锁时只留灰字提示。 */
    private Component featureText(FeatureButton f) {
        Component name = Component.translatable(f.nameKey);
        if (!isUnlocked(f.requiredLevel)) {
            return Component.translatable("screen.business.schedule_board.feature.locked", name);
        }
        return Component.literal(f.color).append(name).append(": ").append(onOff(f.state.getAsBoolean()));
    }

    private Button addFeature(String nameKey, String color, int requiredLevel, BooleanSupplier state,
                              Consumer<Boolean> setter, int x, int y, int w, int h) {
        FeatureButton f = new FeatureButton(nameKey, color, requiredLevel, state);
        f.button = Button.builder(Component.literal(""), btn -> {
            if (!isUnlocked(f.requiredLevel)) {
                return;
            }
            setter.accept(!f.state.getAsBoolean());
            refreshFeatureButtons();
        }).bounds(x, y, w, h).build();
        featureButtons.add(f);
        return addRenderableWidget(f.button);
    }

    /** 服务端等级同步到达后，把按钮文案与可点击状态刷成最新值。 */
    private void refreshFeatureButtons() {
        for (FeatureButton f : featureButtons) {
            String text = featureText(f).getString();
            if (!text.equals(f.text)) {
                f.text = text;
                f.button.setMessage(Component.literal(text));
            }
            f.button.active = isUnlocked(f.requiredLevel);
        }
    }

    private static Component scheduleName(int schedule) {
        int s = (schedule >= 0 && schedule <= 3) ? schedule : 2;
        return Component.translatable("screen.business.schedule_board.schedule." + s);
    }

    private static Component workScheduleText(int schedule) {
        return Component.translatable("screen.business.schedule_board.work_schedule", scheduleName(schedule));
    }

    private static Component toggleText(boolean enabled) {
        return Component.translatable("screen.business.schedule_board.toggle." + (enabled ? "on" : "off"));
    }

    private static Component onOff(boolean on) {
        return Component.translatable("screen.business.schedule_board.state." + (on ? "on" : "off"));
    }

    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(graphics, mouseX, mouseY, partialTick);
        refreshFeatureButtons();
        super.render(graphics, mouseX, mouseY, partialTick);
        this.renderTooltip(graphics, mouseX, mouseY);
    }

    protected void renderBg(GuiGraphics graphics, float partialTick, int mouseX, int mouseY) {
        RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);

        int x = this.leftPos;
        int y = this.topPos;
        int rowGap = 22;

        // 绘制GUI背景图（深色橡木边框+米白羊皮纸+顶部金色装饰）
        RenderSystem.setShaderTexture(0, BG_TEXTURE);
        // 贴图 128x128（整张拉伸到 220x210 面板），源尺寸要跟着改，否则只画出左上四分之一
        graphics.blit(BG_TEXTURE, x, y, GUI_WIDTH, GUI_HEIGHT, 0, 0, 128, 128, 128, 128);

        // 标题文字
        graphics.drawCenteredString(this.font, Component.translatable("screen.business.schedule_board.title"), x + GUI_WIDTH / 2, y + 8, 0xFF4A2C0A);

        // ========== 总控设置区域 ==========
        // 区域标签（在按钮上方）
        graphics.drawCenteredString(this.font, Component.translatable("screen.business.schedule_board.section.control"), x + GUI_WIDTH / 2, y + 20, 0xFF6B4423);

        // ========== 功能开关区域 ==========
        int funcStartY = y + 28 + rowGap * 3 + 8;
        // 区域标签（在按钮上方）
        graphics.drawCenteredString(this.font, Component.translatable("screen.business.schedule_board.section.feature"), x + GUI_WIDTH / 2, funcStartY - 10, 0xFF6B4423);

        // ========== 洗碗阈值区域 ==========
        int washAreaY = funcStartY + rowGap * 3 + 6;
        graphics.fill(x + 12, washAreaY, x + GUI_WIDTH - 12, washAreaY + 36, 0x90E8D4B8);
        // 洗碗阈值区域边框
        graphics.fill(x + 12, washAreaY, x + GUI_WIDTH - 12, washAreaY + 1, 0x808B6914);
        graphics.fill(x + 12, washAreaY + 35, x + GUI_WIDTH - 12, washAreaY + 36, 0x808B6914);
        // 洗碗阈值标签
        graphics.drawCenteredString(this.font, Component.translatable("screen.business.schedule_board.section.wash"), x + GUI_WIDTH / 2, washAreaY + 3, 0xFF4A2C0A);
        // 洗碗阈值数值（显示在加减按钮中间）
        graphics.drawCenteredString(this.font, Component.translatable("screen.business.schedule_board.wash_count", menu.getMinPlatesToWash()), x + GUI_WIDTH / 2 + 5, washAreaY + 18, 0xFF4A2C0A);

        // ========== 配方管理区域 ==========
        graphics.drawCenteredString(this.font, Component.translatable("screen.business.schedule_board.section.recipe"),
                x + GUI_WIDTH / 2, washAreaY + 39, 0xFF6B4423);
    }

    protected void renderLabels(GuiGraphics graphics, int mouseX, int mouseY) {
        // 不渲染默认标签
    }
}
