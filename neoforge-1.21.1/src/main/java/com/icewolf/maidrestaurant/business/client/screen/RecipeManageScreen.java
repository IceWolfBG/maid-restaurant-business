package com.icewolf.maidrestaurant.business.client.screen;

import com.icewolf.maidrestaurant.business.menu.RecipeManageMenu;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Inventory;

/**
 * 排班表的配方管理页（27 格烹饪指南）。
 *
 * <p>用一张 176x184 的 1:1 贴图（{@code textures/gui/recipe_manage_bg.png}）：木框 + 羊皮纸底，
 * 27 格与玩家背包都是「18x18 描边凹槽」——与原版容器槽位同一套像素规格，物品落格后不会浮在纸上。
 *
 * <p>1.21.1 不建议自绘 Screen 结尾再 {@code super.render}（会叠两遍模糊），这里只填背景 + 自绘标签。
 */
public class RecipeManageScreen extends AbstractContainerScreen<RecipeManageMenu> {

    private static final ResourceLocation BG_TEXTURE =
            ResourceLocation.fromNamespaceAndPath("maid_restaurant_business", "textures/gui/recipe_manage_bg.png");

    private static final int GUI_WIDTH = 176;
    private static final int GUI_HEIGHT = 184;

    /** 说明文字的基线（贴图里 82..93 是留给它的空行）。 */
    private static final int HINT_Y = 84;

    public RecipeManageScreen(RecipeManageMenu menu, Inventory inv, Component title) {
        super(menu, inv, title);
        this.imageWidth = GUI_WIDTH;
        this.imageHeight = GUI_HEIGHT;
        this.inventoryLabelY = 100000; // 不画默认 "物品栏" 标签，位置和自定义布局冲突
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(graphics, mouseX, mouseY, partialTick);
        super.render(graphics, mouseX, mouseY, partialTick);
        this.renderTooltip(graphics, mouseX, mouseY);
    }

    @Override
    protected void renderBg(GuiGraphics graphics, float partialTick, int mouseX, int mouseY) {
        int x = this.leftPos;
        int y = this.topPos;

        // 1:1 贴图，槽位已在图里画好，不再用 fill 叠半透明方块（叠出来的格子看不出边界）
        graphics.blit(BG_TEXTURE, x, y, GUI_WIDTH, GUI_HEIGHT, 0, 0,
                GUI_WIDTH, GUI_HEIGHT, GUI_WIDTH, GUI_HEIGHT);

        // 标题画在贴图自带的深棕木牌上：浅金 + 关阴影（金字配黑阴影压在浅色纸上会晃眼）
        drawCenteredNoShadow(graphics, Component.translatable("screen.business.recipe.title"), y + 7, 0xF7D98C);
        drawCenteredNoShadow(graphics, Component.translatable("screen.business.recipe.hint"),
                y + HINT_Y, 0x7A5638);
    }

    /** 居中但不画阴影：{@code drawCenteredString} 的阴影是硬编码开的，这里自己算宽度。 */
    private void drawCenteredNoShadow(GuiGraphics graphics, Component text, int y, int color) {
        int w = this.font.width(text);
        graphics.drawString(this.font, text, this.leftPos + (GUI_WIDTH - w) / 2, y, color, false);
    }

    @Override
    protected void renderLabels(GuiGraphics graphics, int mouseX, int mouseY) {
        // 全部自绘，不渲染默认标签
    }
}
