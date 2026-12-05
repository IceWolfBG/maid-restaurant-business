package com.icewolf.maidrestaurant.business.client.screen;

import cn.breezeth.ordertocook.core.ModConstants;
import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import com.icewolf.maidrestaurant.business.client.MenuBackgroundCache;
import com.icewolf.maidrestaurant.business.client.screen.MenuBgFilePickerScreen;
import com.icewolf.maidrestaurant.business.core.MenuBgConstants;
import com.icewolf.maidrestaurant.business.core.PlayerOrderManager;
import com.icewolf.maidrestaurant.business.network.MenuBgListRequestPacket;
import com.icewolf.maidrestaurant.business.network.MenuBgSetPacket;
import com.icewolf.maidrestaurant.business.network.MenuBgUploadPacket;
import com.icewolf.maidrestaurant.business.network.MenuPriceSetPacket;
import com.icewolf.maidrestaurant.business.network.MenuRenamePacket;
import com.icewolf.maidrestaurant.business.network.PlayerOrderSubmitPacket;
import com.icewolf.maidrestaurant.business.core.OtcCompat;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.PacketDistributor;

/** 饭店菜单点单界面：勾选菜品与数量（一次最多 6 种、每种 6 个），选择配送时限与小费档位，提交后发网络包。 */
public class RestaurantOrderScreen extends Screen {
    // 面板按「环装笔记本」版式：左装订条 + 双列菜品 + 滚轮翻页 + 档位 + 结算
    private static final int PANEL_W = 230;
    private static final int PANEL_H = 274;
    private static final int BIND_W = 14;
    private static final int CELL_W = 101;
    private static final int CELL_H = 26;
    private static final int GRID_COLS = 2;
    private static final int GRID_ROWS = 4;
    /** 每页菜品数（两列 × 四行） */
    private static final int PAGE_SIZE = GRID_COLS * GRID_ROWS;
    private static final int SET_W = 200;
    private static final int SET_H = 306;

    // 版式锚点：全部相对面板左上角（GUI 像素）。改版式只动这里，不再逐行心算错位。
    private static final int Y_TITLE = 8;
    private static final int Y_RULE_TOP = 21;
    private static final int Y_GRID = 26;
    /** 页码：紧贴菜品区最后一行下方，右对齐，无翻页箭头（翻页只走滚轮） */
    private static final int Y_PAGE = 132;
    private static final int Y_TIME = 148;
    private static final int Y_TIP = 173;
    private static final int Y_DINE = 198;
    private static final int Y_RULE_BOTTOM = 222;
    private static final int Y_SUMMARY = 227;
    private static final int Y_SUBMIT = 241;
    private static final int BTN_H = 18;
    /** 档位按钮之间的间隙；按钮宽度按当前语言的文字实测宽度分配，不写死。 */
    private static final int TIER_GAP = 3;
    private static final int SET_BTN_H = 15;
    private static final int SUBMIT_W = 96;
    private static final int SUBMIT_H = 22;

    private final CompoundTag menuTag;
    private final List<String> ids = new ArrayList<>();
    private final Map<String, Integer> counts = new TreeMap<>();

    private int timeTier = 0;
    private int tipTier = 0;
    private boolean dineIn = true; // 默认堂食（餐盘上桌）；false=外带外卖袋

    private int px;
    private int py;
    /** 当前页（0 起） */
    private int page = 0;

    // 版式几何：每次 render 按当前语言的文字宽度重算（英文/中文按钮宽不同）
    private Component timeLabel;
    private Component tipLabel;
    private Component dineLabel;
    private Component multBadge;
    private int btnX0;
    private int timeW;
    private int tipW;
    private int dineW;

    private final List<Hit> hits = new ArrayList<>();
    private final List<Hit> settingsHits = new ArrayList<>();
    private boolean settingsMode = false;
    private EditBox titleBox;
    private EditBox multBox;
    private Component displayTitle;

    // ===== 店铺级配置（服务端下发，客户端只读） =====
    /** 定价倍率（百分比整数，100 = ×1.0）；在服务端同步到达前按 1 倍估算。 */
    private int shopMult = 100;
    private String shopTitle = "";
    private String shopBg = "";
    /** 当前玩家是不是这家店的店主：决定设置按钮是否可见。 */
    private boolean canEditShop = false;

    // 背景图设置相关
    private String selectedBg = "";
    private int bgScroll = 0;
    private static final int BG_ROW_H = 16;
    private static final int BG_LIST_VH = 64;

    public RestaurantOrderScreen(ItemStack menu) {
        super(Component.translatable("screen.business.restaurant_order.title"));
        CompoundTag mt = com.icewolf.maidrestaurant.business.util.ItemStackUtils.getTag(menu);
        this.menuTag = mt != null ? mt.copy() : new CompoundTag();
        CompoundTag foods = this.menuTag.getCompound(PlayerOrderManager.M_FOODS);
        this.ids.addAll(foods.getAllKeys());
        for (String id : this.ids) {
            this.counts.put(id, 0);
        }
        String customTitle = this.menuTag.getString(PlayerOrderManager.M_MENU_TITLE);
        this.displayTitle = customTitle.isBlank()
                ? Component.translatable("screen.business.restaurant_order.title")
                : Component.literal(customTitle);
        this.selectedBg = this.menuTag.getString(PlayerOrderManager.M_MENU_BG);
    }

    /**
     * 服务端下发的店铺配置：倍率、点单名称、背景名、以及自己是不是店主。
     * 客户端一律以服务端为准（菜单物品 NBT 里那份只是离线缓存）。
     */
    public void acceptShopConfig(int mult, String title, String bg, String menuId, boolean canEdit) {
        this.shopMult = mult <= 0 ? 100 : mult;
        this.shopTitle = title == null ? "" : title;
        this.shopBg = bg == null ? "" : bg;
        this.canEditShop = canEdit;
        // 服务端刚给这份菜单分配/确认的 ID 写回本地副本，下单与后续设置都要靠它定位价目表
        if (menuId != null && !menuId.isBlank()) {
            this.menuTag.putString(PlayerOrderManager.M_MENU_ID, menuId);
        }
        this.displayTitle = this.shopTitle.isBlank()
                ? Component.translatable("screen.business.restaurant_order.title")
                : Component.literal(this.shopTitle);
        // 服务端回包后同步输入框（正在输入时不打断玩家）
        if (this.multBox != null && !this.multBox.isFocused()) {
            this.multBox.setValue(formatMult(this.shopMult));
        }
        if (this.settingsMode) {
            this.selectedBg = this.shopBg;
        }
    }

    @Override
    protected void init() {
        this.px = (this.width - PANEL_W) / 2;
        this.py = (this.height - PANEL_H) / 2;

        int spx = this.settingsX();
        int spy = this.settingsY();
        this.titleBox = new EditBox(this.font, spx + 12, spy + 26, SET_W - 24, 18,
                Component.translatable("screen.business.restaurant_order.settings_title"));
        this.titleBox.setMaxLength(32);
        this.titleBox.setHint(Component.translatable("screen.business.restaurant_order.title"));
        this.titleBox.setValue(this.shopTitle.isBlank() ? this.menuTag.getString(PlayerOrderManager.M_MENU_TITLE) : this.shopTitle);
        this.multBox = new EditBox(this.font, spx + 12, spy + 60, 96, 18,
                Component.translatable("screen.business.restaurant_order.settings_mult"));
        this.multBox.setMaxLength(6);
        this.multBox.setHint(Component.literal("1.0"));
        this.multBox.setValue(formatMult(this.shopMult));
        // 店铺配置由服务端权威下发：倍率、名称、背景、以及「我是不是店主」
        PacketDistributor.sendToServer(new com.icewolf.maidrestaurant.business.network.ShopConfigRequestPacket());
    }

    private static String formatMult(int mult) {
        return String.format(java.util.Locale.ROOT, "%.2f", mult / 100.0);
    }

    /** 设置子面板按屏幕居中（比面板高，按面板居中会顶出屏幕）。 */
    private int settingsX() {
        return Math.max(0, (this.width - SET_W) / 2);
    }

    private int settingsY() {
        return Math.max(0, (this.height - SET_H) / 2);
    }

    /**
     * 统一文字入口。浅色纸页上绝不描边：Minecraft 的阴影是「右下一像素同色加深」，
     * 小字号叠在米色纸上会糊成重影（玩家说的“文字有虚影”），只有深色底才开阴影。
     */
    private void text(GuiGraphics g, Component c, int x, int y, int color, boolean shadow) {
        g.drawString(this.font, c, x, y, color, shadow);
    }

    private void textCenter(GuiGraphics g, Component c, int cx, int y, int color, boolean shadow) {
        g.drawString(this.font, c, cx - this.font.width(c) / 2, y, color, shadow);
    }

    /**
     * 档位按钮：选中＝实底 + 亮描边，未选＝淡底 + 细描边，悬停再叠一层高光。
     * 尺寸由调用方给，行高统一 18，纵向文字居中。
     */
    private void tierButton(GuiGraphics g, int x, int y, int w, int h, boolean sel, boolean hover,
                            Component label, boolean lightBg, boolean shadow,
                            int cBtnBg, int cBtnLine, int cLabel) {
        g.fill(x, y, x + w, y + h, sel ? (lightBg ? 0x55805A20 : 0xFF6E4B2A) : cBtnBg);
        if (hover) g.fill(x, y, x + w, y + h, lightBg ? 0x1C805A20 : 0x22FFFFFF);
        g.renderOutline(x, y, w, h, sel ? (lightBg ? 0xFF8A5A1E : 0xFFD9B36C) : cBtnLine);
        textCenter(g, label, x + w / 2, y + (h - 8) / 2,
                sel ? (lightBg ? 0xFF4A2A08 : 0xFFF4E6C2) : cLabel, shadow);
    }


    /** 自绘纸页：米色纸面 + 左侧装订条与环扣。全部程序化绘制，不使用任何外部贴图。 */
    private void drawPage(GuiGraphics g) {
        int x = this.px;
        int y = this.py;
        int w = PANEL_W;
        int h = PANEL_H;
        g.fill(x, y, x + w, y + h, 0xFFF0E2BD);
        // 页面上下的轻微暗边，模拟纸页厚度
        g.fill(x, y, x + w, y + 2, 0xFFE3D2A8);
        g.fill(x, y + h - 2, x + w, y + h, 0xFFE3D2A8);
        // 左装订条
        g.fill(x, y, x + BIND_W, y + h, 0xFF7A5533);
        g.fill(x + BIND_W - 2, y, x + BIND_W, y + h, 0xFF5C3D22);
        // 四个环扣
        for (int i = 0; i < 4; i++) {
            int ry = y + 24 + i * 64;
            g.fill(x + 3, ry, x + 11, ry + 6, 0xFF3A2A1A);
            g.fill(x + 3, ry, x + 5, ry + 2, 0xFFF0E2BD);
            g.fill(x + 9, ry, x + 11, ry + 2, 0xFFF0E2BD);
            g.fill(x + 4, ry + 1, x + 10, ry + 2, 0xFFBFA277);
        }
        g.renderOutline(x, y, w, h, 0xFF6B4A2A);
    }

    /** 一页的菜品数上限与总页数（至少 1 页，空菜单也能翻到 1/1）。 */
    private int pageCount() {
        return Math.max(1, (this.ids.size() + PAGE_SIZE - 1) / PAGE_SIZE);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(graphics, mouseX, mouseY, partialTick);
        this.hits.clear();

        // 设置模式：只渲染全屏遮罩 + 设置子面板，不再渲染点单主界面，避免两层 GUI 重叠
        if (this.settingsMode) {
            renderSettingsOnly(graphics, mouseX, mouseY, partialTick);
            // 1.21.1 的 Screen.render 开头会自动再调一次 renderBackground（含全屏模糊后处理），
            // 面板已画完再调会把整帧（含面板）糊掉并叠加菜单底色，形成"虚影"——故不得调用 super.render
            return;
        }

        // 背景：优先用服务器托管的背景图（拉伸铺满）；没有就自绘纸页
        String bgName = this.shopBg;
        boolean bgDrawn = !bgName.isEmpty()
                && MenuBackgroundCache.blit(graphics, bgName, this.px, this.py, PANEL_W, PANEL_H);
        if (!bgDrawn) {
            drawPage(graphics);
        }
        boolean lightBg = !bgDrawn || MenuBackgroundCache.isLightBackground(bgName);
        int cTitle = lightBg ? 0xFF4A3018 : 0xFFE8D9B0;
        int cText = lightBg ? 0xFF3A2A18 : 0xFFEDE2C8;
        int cLabel = lightBg ? 0xFF6B4A22 : 0xFFB9A882;
        int cCount = lightBg ? 0xFF2A1E10 : 0xFFFFFFFF;
        int cTotal = lightBg ? 0xFF8A2E1E : 0xFFE8C87A;
        int cRule = lightBg ? 0x33806040 : 0x33FFFFFF;
        int cBtnBg = lightBg ? 0x30806040 : 0xFF3A2F22;
        int cBtnLine = lightBg ? 0xFFA9855A : 0xFFB58A4A;
        boolean shadow = !lightBg;

        // 内容区左右边界：左边让开装订条，右侧留 8px 页边
        int contentX = this.px + 16;
        int contentR = this.px + PANEL_W - 8;

        // ===== 版式尺寸按当前语言实测文字宽度算：英文比中文宽，写死就会压字 =====
        this.timeLabel = Component.translatable("screen.business.restaurant_order.time_label");
        this.tipLabel = Component.translatable("screen.business.restaurant_order.tip_label");
        this.dineLabel = Component.translatable("screen.business.restaurant_order.dine_label");
        int labelW = Math.max(this.font.width(this.timeLabel),
                Math.max(this.font.width(this.tipLabel), this.font.width(this.dineLabel))) + 8;
        this.btnX0 = contentX + labelW;
        this.timeW = Math.max(34, (contentR - this.btnX0
                - (PlayerOrderManager.TIME_TIER_COUNT - 1) * TIER_GAP) / PlayerOrderManager.TIME_TIER_COUNT);
        this.tipW = Math.max(28, (contentR - this.btnX0
                - (PlayerOrderManager.TIP_TIER_COUNT - 1) * TIER_GAP) / PlayerOrderManager.TIP_TIER_COUNT);
        this.multBadge = Component.translatable("screen.business.restaurant_order.mult_badge",
                formatMult(this.shopMult));
        int chipW0 = this.font.width(this.multBadge) + 10;
        int chipX0 = contentR - chipW0;
        this.dineW = Math.max(34, (chipX0 - 8 - this.btnX0 - TIER_GAP) / 2);

        // 设置按钮宽度按译文实测（英文 Settings 比「设置」宽一倍），标题再按剩余宽度让位
        Component setLabel = Component.translatable("screen.business.restaurant_order.settings_btn");
        int setBtnW = this.canEditShop ? this.font.width(setLabel) + 10 : 0;
        int titleRight = contentR - (this.canEditShop ? setBtnW + 8 : 0);
        Component titleC = this.displayTitle;
        String titleStr = titleC.getString();
        if (this.font.width(titleStr) > titleRight - contentX) {
            titleStr = this.font.plainSubstrByWidth(titleStr, Math.max(24, titleRight - contentX - 6)) + "…";
            titleC = Component.literal(titleStr);
        }
        int titleCx = contentX + (titleRight - contentX) / 2;
        textCenter(graphics, titleC, titleCx, this.py + Y_TITLE, cTitle, shadow);
        graphics.fill(contentX - 2, this.py + Y_RULE_TOP, contentR, this.py + Y_RULE_TOP + 1, cRule);

        // 右上角设置按钮：只有店主可见（真正的写权限在服务端各设置包里校验）
        if (this.canEditShop) {
            int setBtnH = SET_BTN_H;
            int setBtnX = contentR - setBtnW;
            int setBtnY = this.py + 5;
            boolean hov = mouseX >= setBtnX && mouseX < setBtnX + setBtnW
                    && mouseY >= setBtnY && mouseY < setBtnY + setBtnH;
            graphics.fill(setBtnX, setBtnY, setBtnX + setBtnW, setBtnY + setBtnH,
                    hov ? (lightBg ? 0x33805A20 : 0xFF8A6234) : cBtnBg);
            graphics.renderOutline(setBtnX, setBtnY, setBtnW, setBtnH, cBtnLine);
            textCenter(graphics, setLabel, setBtnX + setBtnW / 2, setBtnY + 4, cLabel, shadow);
            this.hits.add(new Hit("settings", "", setBtnX, setBtnY, setBtnW, setBtnH));
        }

        // ===== 菜品：两列四行，图标 + 份数 + 加减 =====
        int pages = pageCount();
        this.page = Math.max(0, Math.min(pages - 1, this.page));
        int gridX = this.px + BIND_W;
        int gridY = this.py + Y_GRID;
        int colPitch = CELL_W + 6;
        if (this.ids.isEmpty()) {
            textCenter(graphics,
                    Component.translatable("screen.business.restaurant_order.empty"),
                    this.px + BIND_W + (PANEL_W - BIND_W - 8) / 2, gridY + 40, cLabel, shadow);
        }
        int start = this.page * PAGE_SIZE;
        int end = Math.min(this.ids.size(), start + PAGE_SIZE);
        for (int idx = start; idx < end; idx++) {
            int cell = idx - start;
            int cx = gridX + (cell % GRID_COLS) * colPitch;
            int cy = gridY + (cell / GRID_COLS) * CELL_H;
            String id = this.ids.get(idx);
            ResourceLocation rl = ResourceLocation.tryParse(id);
            Item item = rl != null ? BuiltInRegistries.ITEM.get(rl) : OtcCompat.ORDER();
            int n = this.counts.getOrDefault(id, 0);

            graphics.renderItem(new ItemStack(item), cx + 3, cy + 5);
            Component countC = Component.literal("\u00d7" + n);
            text(graphics, countC, cx + 24, cy + 9, n > 0 ? cCount : cLabel, shadow);

            // 减 / 加：16×16 的方片，悬停叠高光，整块可点
            int by = cy + 5;
            int minusX = cx + 54;
            int plusX = cx + 74;
            boolean hovMinus = mouseX >= minusX && mouseX < minusX + 16 && mouseY >= by && mouseY < by + 16;
            boolean hovPlus = mouseX >= plusX && mouseX < plusX + 16 && mouseY >= by && mouseY < by + 16;
            for (int i = 0; i < 2; i++) {
                int bx = i == 0 ? minusX : plusX;
                boolean hov = i == 0 ? hovMinus : hovPlus;
                graphics.fill(bx, by, bx + 16, by + 16, cBtnBg);
                if (hov) graphics.fill(bx, by, bx + 16, by + 16, lightBg ? 0x1C805A20 : 0x22FFFFFF);
                graphics.renderOutline(bx, by, 16, 16, cBtnLine);
                textCenter(graphics, Component.literal(i == 0 ? "-" : "+"), bx + 8, by + 4, cText, shadow);
            }
            this.hits.add(new Hit("minus", id, minusX, by, 16, 16));
            this.hits.add(new Hit("plus", id, plusX, by, 16, 16));

            // 行尾细分隔线（和纸页横线同一语言）
            graphics.fill(cx + 2, cy + CELL_H - 2, cx + CELL_W - 2, cy + CELL_H - 1, cRule);
            // 悬停看菜名（格子太窄，名字放进 tooltip）
            if (mouseX >= cx + 2 && mouseX < cx + 21 && mouseY >= cy + 5 && mouseY < cy + 21) {
                graphics.renderTooltip(this.font, item.getDescription(), mouseX, mouseY);
            }
        }

        // ===== 页码：去掉左右箭头，翻页只走滚轮；只在多页时显示，右对齐在菜品区页脚 =====
        if (pages > 1) {
            Component pageC = Component.translatable("screen.business.restaurant_order.page",
                    String.valueOf(this.page + 1), String.valueOf(pages));
            int pageX = contentR - this.font.width(pageC);
            graphics.drawString(this.font, pageC, pageX, this.py + Y_PAGE, cLabel, shadow);
            if (mouseX >= pageX - 4 && mouseX <= contentR
                    && mouseY >= this.py + Y_PAGE - 2 && mouseY <= this.py + Y_PAGE + 11) {
                graphics.renderTooltip(this.font,
                        Component.translatable("screen.business.restaurant_order.page_tip"), mouseX, mouseY);
            }
        }

        // ===== 就餐方式 + 定价倍率（只读） =====
        int dineY = this.py + Y_DINE;
        graphics.drawString(this.font, this.dineLabel, contentX, dineY + 5, cLabel, shadow);
        for (int d = 0; d < 2; d++) {
            int bx = this.btnX0 + d * (this.dineW + TIER_GAP);
            boolean sel = this.dineIn == (d == 1);
            boolean hov = mouseX >= bx && mouseX < bx + this.dineW && mouseY >= dineY && mouseY < dineY + BTN_H;
            tierButton(graphics, bx, dineY, this.dineW, BTN_H, sel, hov,
                    Component.translatable("screen.business.restaurant_order.dine_mode." + d),
                    lightBg, shadow, cBtnBg, cBtnLine, cLabel);
            this.hits.add(new Hit("dine", String.valueOf(d), bx, dineY, this.dineW, BTN_H));
        }
        // 定价倍率：店主在「设置」里改，这里只读。宽度随倍率位数变化，永远右对齐
        int chipW = this.font.width(this.multBadge) + 10;
        int chipX = contentR - chipW;
        graphics.fill(chipX, dineY, chipX + chipW, dineY + BTN_H, cBtnBg);
        graphics.renderOutline(chipX, dineY, chipW, BTN_H, cBtnLine);
        textCenter(graphics, this.multBadge, chipX + chipW / 2, dineY + 5, cLabel, shadow);
        if (mouseX >= chipX && mouseX < chipX + chipW && mouseY >= dineY && mouseY < dineY + BTN_H) {
            graphics.renderTooltip(this.font,
                    Component.translatable("screen.business.restaurant_order.mult_tip", formatMult(this.shopMult)),
                    mouseX, mouseY);
        }

        // ===== 配送时限 =====
        int timeY = this.py + Y_TIME;
        graphics.drawString(this.font, this.timeLabel, contentX, timeY + 5, cLabel, shadow);
        for (int t = 0; t < PlayerOrderManager.TIME_TIER_COUNT; t++) {
            int bx = this.btnX0 + t * (this.timeW + TIER_GAP);
            boolean sel = this.timeTier == t;
            boolean hov = mouseX >= bx && mouseX < bx + this.timeW && mouseY >= timeY && mouseY < timeY + BTN_H;
            tierButton(graphics, bx, timeY, this.timeW, BTN_H, sel, hov,
                    Component.translatable("screen.business.restaurant_order.time_tier." + t),
                    lightBg, shadow, cBtnBg, cBtnLine, cLabel);
            this.hits.add(new Hit("time", String.valueOf(t), bx, timeY, this.timeW, BTN_H));
        }

        // ===== 小费 =====
        int tipY = this.py + Y_TIP;
        graphics.drawString(this.font, this.tipLabel, contentX, tipY + 5, cLabel, shadow);
        for (int t = 0; t < PlayerOrderManager.TIP_TIER_COUNT; t++) {
            int bx = this.btnX0 + t * (this.tipW + TIER_GAP);
            boolean sel = this.tipTier == t;
            boolean hov = mouseX >= bx && mouseX < bx + this.tipW && mouseY >= tipY && mouseY < tipY + BTN_H;
            tierButton(graphics, bx, tipY, this.tipW, BTN_H, sel, hov,
                    Component.translatable("screen.business.restaurant_order.tip_tier." + t),
                    lightBg, shadow, cBtnBg, cBtnLine, cLabel);
            this.hits.add(new Hit("tip", String.valueOf(t), bx, tipY, this.tipW, BTN_H));
        }

        // ===== 结算 =====
        int selectedKinds = 0;
        int totalItems = 0;
        for (int v : this.counts.values()) {
            if (v > 0) selectedKinds++;
            totalItems += v;
        }
        graphics.fill(contentX - 2, this.py + Y_RULE_BOTTOM, contentR, this.py + Y_RULE_BOTTOM + 1, cRule);
        graphics.drawString(this.font,
                Component.translatable("screen.business.restaurant_order.summary", selectedKinds, totalItems),
                contentX, this.py + Y_SUMMARY, cLabel, shadow);
        Component totalLine = Component.translatable("screen.business.restaurant_order.total", computeTotal());
        graphics.drawString(this.font, totalLine,
                contentR - this.font.width(totalLine), this.py + Y_SUMMARY, cTotal, shadow);

        int submitX = contentR - SUBMIT_W;
        int submitY = this.py + Y_SUBMIT;
        boolean canSubmit = selectedKinds > 0 && selectedKinds <= PlayerOrderManager.MAX_KINDS;
        boolean hovSubmit = mouseX >= submitX && mouseX < submitX + SUBMIT_W
                && mouseY >= submitY && mouseY < submitY + SUBMIT_H;
        graphics.fill(submitX, submitY, submitX + SUBMIT_W, submitY + SUBMIT_H,
                canSubmit ? (lightBg ? 0xFF8A5A1E : 0xFF6E4B2A) : cBtnBg);
        if (canSubmit && hovSubmit) {
            graphics.fill(submitX, submitY, submitX + SUBMIT_W, submitY + SUBMIT_H,
                    lightBg ? 0x22FFF0D0 : 0x22FFFFFF);
        }
        graphics.renderOutline(submitX, submitY, SUBMIT_W, SUBMIT_H,
                canSubmit ? (lightBg ? 0xFF5E3A10 : 0xFFD9B36C) : cBtnLine);
        textCenter(graphics,
                Component.translatable("screen.business.restaurant_order.submit"),
                submitX + SUBMIT_W / 2, submitY + 7,
                canSubmit ? (lightBg ? 0xFFFBF1DA : 0xFFF4E6C2) : cLabel, canSubmit && !lightBg);
        this.hits.add(new Hit("submit", "", submitX, submitY, SUBMIT_W, SUBMIT_H));

        // 档位按钮悬停说明
        for (Hit h : this.hits) {
            if ((h.type.equals("time") || h.type.equals("tip") || h.type.equals("dine")) && h.contains(mouseX, mouseY)) {
                int idx = Integer.parseInt(h.id);
                String key = h.type.equals("time")
                        ? "screen.business.restaurant_order.time_tip." + idx
                        : h.type.equals("tip")
                                ? "screen.business.restaurant_order.tip_tip." + idx
                                : "screen.business.restaurant_order.dine_tip." + idx;
                graphics.renderTooltip(this.font, Component.translatable(key), mouseX, mouseY);
                break;
            }
        }

        // 本界面无任何注册 widget（按钮均自绘 + hits 判定），且 1.21.1 的 super.render 会重放
        // renderBackground（全屏模糊 + 菜单底色）叠在面板之上，绝不调用
    }

    /** 设置模式专用：只渲染全屏遮罩 + 设置子面板（自定义点单名称 + 背景图），不渲染点单主界面。 */
    private void renderSettingsOnly(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        this.settingsHits.clear();
        int spx = this.settingsX();
        int spy = this.settingsY();
        graphics.fill(0, 0, this.width, this.height, 0xC0000000);
        graphics.fill(spx, spy, spx + SET_W, spy + SET_H, 0xFF241B13);
        graphics.renderOutline(spx, spy, SET_W, SET_H, 0xFFB58A4A);
        graphics.drawCenteredString(this.font,
                Component.translatable("screen.business.restaurant_order.settings_title"),
                spx + SET_W / 2, spy + 12, 0xFFE8D9B0);
        this.titleBox.render(graphics, mouseX, mouseY, partialTick);

        // ===== 定价倍率 =====
        int multLabelY = spy + 48;
        graphics.drawString(this.font,
                Component.translatable("screen.business.restaurant_order.settings_mult"),
                spx + 12, multLabelY, 0xFFE8D9B0);
        // 输入框自带的底色偏淡，玩家常看不出这里能点，故在下面垫一个明显的凹陷框
        int fX = spx + 12;
        int fY = spy + 60;
        int fW = 96;
        int fH = 18;
        graphics.fill(fX - 2, fY - 2, fX + fW + 2, fY + fH + 2, 0xFF120C08);
        graphics.renderOutline(fX - 2, fY - 2, fW + 4, fH + 4, 0xFFB58A4A);
        this.multBox.render(graphics, mouseX, mouseY, partialTick);
        // 快速缩放：÷2 / ×2（0.1~100 跨度太大，纯手输不方便）
        int chipY = spy + 60;
        int chipW = 24;
        int chipH = 18;
        int halfX = spx + 116;
        int dblX = spx + 144;
        graphics.fill(halfX, chipY, halfX + chipW, chipY + chipH, 0xFF3A2F22);
        graphics.renderOutline(halfX, chipY, chipW, chipH, 0xFFB58A4A);
        graphics.drawCenteredString(this.font, Component.literal("÷2"), halfX + chipW / 2, chipY + 5, 0xFFE8D9B0);
        graphics.fill(dblX, chipY, dblX + chipW, chipY + chipH, 0xFF3A2F22);
        graphics.renderOutline(dblX, chipY, chipW, chipH, 0xFFB58A4A);
        graphics.drawCenteredString(this.font, Component.literal("×2"), dblX + chipW / 2, chipY + 5, 0xFFE8D9B0);
        graphics.drawString(this.font,
                Component.translatable("screen.business.restaurant_order.settings_mult_hint"),
                spx + 12, spy + 80, 0xFF9C8A66);
        // 点任意一处（标签、输入框、提示）都把光标给到输入框，避免“看着能点却点不动”
        this.settingsHits.add(new Hit("mult_field", "", spx + 8, spy + 46, 104, 36));
        this.settingsHits.add(new Hit("mult_half", "", halfX, chipY, chipW, chipH));
        this.settingsHits.add(new Hit("mult_double", "", dblX, chipY, chipW, chipH));

        // ===== 背景图区域 =====
        int bgLabelY = spy + 96;
        graphics.drawString(this.font,
                Component.translatable("screen.business.restaurant_order.settings_bg"),
                spx + 12, bgLabelY, 0xFFE8D9B0);

        // 预览框
        int prevX = spx + 12;
        int prevY = spy + 110;
        int prevS = 44;
        graphics.fill(prevX, prevY, prevX + prevS, prevY + prevS, 0xFF120C08);
        graphics.renderOutline(prevX, prevY, prevS, prevS, 0xFFB58A4A);
        if (!this.selectedBg.isEmpty()) {
            MenuBackgroundCache.blit(graphics, this.selectedBg, prevX, prevY, prevS, prevS);
            graphics.renderOutline(prevX, prevY, prevS, prevS, 0xFFB58A4A);
        }
        // 选中文件名（预览右侧，超长截断）
        String shownName = this.selectedBg.isEmpty()
                ? Component.translatable("screen.business.restaurant_order.bg_none").getString()
                : this.selectedBg;
        if (this.font.width(shownName) > SET_W - 70) {
            shownName = this.font.plainSubstrByWidth(shownName, SET_W - 70) + "…";
        }
        graphics.drawString(this.font, shownName, spx + 62, spy + 104, 0xFFEDE2C8);
        graphics.drawString(this.font,
                Component.translatable("screen.business.restaurant_order.bg_preview"),
                spx + 62, spy + 120, 0xFFB9A882);

        // 列表标题
        int listLabelY = spy + 160;
        graphics.drawString(this.font,
                Component.translatable("screen.business.restaurant_order.bg_select"),
                spx + 12, listLabelY, 0xFFB9A882);

        // 服务器图库文件名列表（可滚动）
        List<String> names = MenuBackgroundCache.getServerNames();
        int listX = spx + 10;
        int listY = spy + 174;
        int listW = SET_W - 20;
        int bgMaxScroll = Math.max(0, names.size() * BG_ROW_H - BG_LIST_VH);
        this.bgScroll = Math.max(0, Math.min(bgMaxScroll, this.bgScroll));
        graphics.enableScissor(listX, listY, listX + listW, listY + BG_LIST_VH);
        for (int i = 0; i < names.size(); i++) {
            int rowY = listY + i * BG_ROW_H - this.bgScroll;
            if (rowY + BG_ROW_H < listY || rowY > listY + BG_LIST_VH) continue;
            String name = names.get(i);
            boolean sel = name.equals(this.selectedBg);
            if (sel) graphics.fill(listX, rowY, listX + listW, rowY + BG_ROW_H - 1, 0xFF6E4B2A);
            // 内置图显示本地化名称，玩家/服务器图库中的图显示原始文件名
            String dispName = MenuBgConstants.isBuiltin(name)
                    ? Component.translatable("screen.business.restaurant_order.bg_builtin").getString()
                    : name;
            graphics.drawString(this.font,
                    this.font.plainSubstrByWidth(dispName, listW - 6),
                    listX + 4, rowY + 4, sel ? 0xFFF4E6C2 : 0xFFEDE2C8);
            this.settingsHits.add(new Hit("bg", name, listX, rowY, listW, BG_ROW_H));
        }
        graphics.disableScissor();
        if (bgMaxScroll > 0) {
            int trackX = listX + listW + 2;
            int barH = Math.max(16, BG_LIST_VH * BG_LIST_VH / Math.max(1, names.size() * BG_ROW_H));
            int barY = listY + (BG_LIST_VH - barH) * this.bgScroll / bgMaxScroll;
            graphics.fill(trackX, listY, trackX + 4, listY + BG_LIST_VH, 0xFF2A2118);
            graphics.fill(trackX, barY, trackX + 4, barY + barH, 0xFFB58A4A);
        }

        // 需求提醒（常驻显示，避免玩家白做不符合要求的图）
        int reqY = spy + 242;
        graphics.drawString(this.font,
                Component.translatable("screen.business.restaurant_order.bg_req"),
                spx + 12, reqY, 0xFF9C8A66);

        // 上传 / 清除 按钮
        int upY = spy + 256;
        int upOkX = spx + 12;
        int upClrX = spx + SET_W - 12 - 80;
        graphics.fill(upOkX, upY, upOkX + 80, upY + 20, 0xFF6E4B2A);
        graphics.renderOutline(upOkX, upY, 80, 20, 0xFFD9B36C);
        graphics.drawCenteredString(this.font,
                Component.translatable("screen.business.restaurant_order.bg_upload"),
                upOkX + 40, upY + 6, 0xFFF4E6C2);
        graphics.fill(upClrX, upY, upClrX + 80, upY + 20, 0xFF3A2F22);
        graphics.renderOutline(upClrX, upY, 80, 20, 0xFFB58A4A);
        graphics.drawCenteredString(this.font,
                Component.translatable("screen.business.restaurant_order.bg_clear"),
                upClrX + 40, upY + 6, 0xFFE8D9B0);
        this.settingsHits.add(new Hit("bg_upload", "", upOkX, upY, 80, 20));
        this.settingsHits.add(new Hit("bg_clear", "", upClrX, upY, 80, 20));

        // 确定 / 取消
        int btnY = spy + 280;
        int okX = spx + 12;
        int cancelX = spx + SET_W - 12 - 80;
        graphics.fill(okX, btnY, okX + 80, btnY + 20, 0xFF6E4B2A);
        graphics.renderOutline(okX, btnY, 80, 20, 0xFFD9B36C);
        graphics.drawCenteredString(this.font,
                Component.translatable("screen.business.restaurant_order.settings_ok"),
                okX + 40, btnY + 6, 0xFFF4E6C2);
        graphics.fill(cancelX, btnY, cancelX + 80, btnY + 20, 0xFF3A2F22);
        graphics.renderOutline(cancelX, btnY, 80, 20, 0xFFB58A4A);
        graphics.drawCenteredString(this.font,
                Component.translatable("screen.business.restaurant_order.settings_cancel"),
                cancelX + 40, btnY + 6, 0xFFE8D9B0);
        this.settingsHits.add(new Hit("rename_ok", "", okX, btnY, 80, 20));
        this.settingsHits.add(new Hit("rename_cancel", "", cancelX, btnY, 80, 20));

        // 上传按钮悬停提示完整需求（多行，避免单行超宽出屏）
        for (Hit h : this.settingsHits) {
            if (h.type.equals("bg_upload") && h.contains(mouseX, mouseY)) {
                graphics.renderComponentTooltip(this.font, List.of(
                        Component.translatable("screen.business.restaurant_order.bg_req_tip_1"),
                        Component.translatable("screen.business.restaurant_order.bg_req_tip_2"),
                        Component.translatable("screen.business.restaurant_order.bg_req_tip_3")
                ), mouseX, mouseY);
                break;
            }
        }
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (this.settingsMode) {
            this.titleBox.mouseClicked(mouseX, mouseY, button);
            this.multBox.mouseClicked(mouseX, mouseY, button);
            for (Hit hit : this.settingsHits) {
                if (hit.contains(mouseX, mouseY)) {
                    switch (hit.type) {
                        case "mult_field" -> {
                            this.titleBox.setFocused(false);
                            this.multBox.setFocused(true);
                            this.multBox.setCursorPosition(this.multBox.getValue().length());
                        }
                        case "mult_half" -> bumpMult(0.5);
                        case "mult_double" -> bumpMult(2.0);
                        case "rename_ok" -> applySettings();
                        case "rename_cancel" -> closeSettings();
                        case "bg" -> this.selectedBg = hit.id;
                        case "bg_upload" -> openUploadDialog();
                        case "bg_clear" -> this.selectedBg = "";
                    }
                    return true;
                }
            }
            return true;
        }
        for (Hit hit : this.hits) {
            if (hit.contains(mouseX, mouseY)) {
                switch (hit.type) {
                    case "minus" -> decrease(hit.id);
                    case "plus" -> tryIncrease(hit.id);
                    case "time" -> this.timeTier = Integer.parseInt(hit.id);
                    case "tip" -> this.tipTier = Integer.parseInt(hit.id);
                    case "dine" -> this.dineIn = Integer.parseInt(hit.id) == 1;
                    case "submit" -> trySubmit();
                    case "settings" -> openSettings();
                }
                return true;
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    /** 减一份，最低停在 0：旧版能一路减成负数，合计会算成「-2 份」。 */
    private void decrease(String id) {
        int current = this.counts.getOrDefault(id, 0);
        this.counts.put(id, Math.max(0, current - 1));
    }

    private void tryIncrease(String id) {
        int current = this.counts.getOrDefault(id, 0);
        if (current >= PlayerOrderManager.MAX_PER_KIND) return;
        if (current == 0) {
            long kinds = this.counts.values().stream().filter(v -> v > 0).count();
            if (kinds >= PlayerOrderManager.MAX_KINDS) {
                if (this.minecraft != null && this.minecraft.player != null) {
                    this.minecraft.player.displayClientMessage(
                            Component.translatable("message.business.order.too_many_kinds"), true);
                }
                return;
            }
        }
        this.counts.put(id, current + 1);
    }

    private void trySubmit() {
        LinkedHashMap<String, Integer> selection = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> e : this.counts.entrySet()) {
            if (e.getValue() > 0) selection.put(e.getKey(), e.getValue());
        }
        if (selection.isEmpty()) return;
        PacketDistributor.sendToServer(
                new PlayerOrderSubmitPacket(this.menuTag, selection, this.timeTier, this.tipTier, this.dineIn));
        if (this.minecraft != null) this.minecraft.setScreen(null);
    }

    @Override
    public boolean charTyped(char codePoint, int modifiers) {
        if (this.settingsMode) {
            if (this.multBox.isFocused()) return this.multBox.charTyped(codePoint, modifiers);
            return this.titleBox.charTyped(codePoint, modifiers);
        }
        return super.charTyped(codePoint, modifiers);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (this.settingsMode) {
            if (keyCode == 256) { closeSettings(); return true; }
            if (keyCode == 257 || keyCode == 335) { applySettings(); return true; }
            if (this.multBox.isFocused()) return this.multBox.keyPressed(keyCode, scanCode, modifiers);
            return this.titleBox.keyPressed(keyCode, scanCode, modifiers);
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    private void openSettings() {
        this.settingsMode = true;
        this.selectedBg = this.shopBg;
        this.titleBox.setValue(this.shopTitle.isBlank() ? this.menuTag.getString(PlayerOrderManager.M_MENU_TITLE) : this.shopTitle);
        this.multBox.setValue(formatMult(this.shopMult));
        this.titleBox.setFocused(true);
        this.multBox.setFocused(false);
        // 拉取服务器当前图库列表
        PacketDistributor.sendToServer(new MenuBgListRequestPacket());
    }

    private void closeSettings() {
        this.settingsMode = false;
        this.titleBox.setFocused(false);
        this.multBox.setFocused(false);
    }

    private void applySettings() {
        String value = this.titleBox.getValue().trim();
        if (value.isEmpty()) {
            this.menuTag.remove(PlayerOrderManager.M_MENU_TITLE);
        } else {
            this.menuTag.putString(PlayerOrderManager.M_MENU_TITLE, value);
        }
        PacketDistributor.sendToServer(new MenuRenamePacket(value));
        // 同步背景图选择
        PacketDistributor.sendToServer(new MenuBgSetPacket(this.selectedBg));
        this.menuTag.putString(PlayerOrderManager.M_MENU_BG, this.selectedBg);
        // 定价倍率：0.1 ~ 100 倍，换算成百分比整数提交（服务端最终钳制）
        int mult = Math.round((float) parseMult(this.multBox.getValue()) * 100.0f);
        mult = Math.max(com.icewolf.maidrestaurant.business.core.ShopConfig.MULT_MIN,
                Math.min(com.icewolf.maidrestaurant.business.core.ShopConfig.MULT_MAX, mult));
        PacketDistributor.sendToServer(new MenuPriceSetPacket(mult));
        // 本地立即生效，服务端回包再校正一次
        this.shopMult = mult;
        this.shopTitle = value;
        this.shopBg = this.selectedBg;
        this.displayTitle = value.isBlank()
                ? Component.translatable("screen.business.restaurant_order.title")
                : Component.literal(value);
        closeSettings();
    }

    /** 当前输入框里的倍率（百分比整数，已钳到合法区间）。 */
    private int currentMultPercent() {
        int m = (int) Math.round(parseMult(this.multBox.getValue()) * 100.0);
        return Math.max(com.icewolf.maidrestaurant.business.core.ShopConfig.MULT_MIN,
                Math.min(com.icewolf.maidrestaurant.business.core.ShopConfig.MULT_MAX, m));
    }

    /** 按倍数缩放输入框里的倍率（÷2 / ×2 用），结果钳到 0.1~100 并回写文本。 */
    private void bumpMult(double factor) {
        int m = (int) Math.round(currentMultPercent() * factor);
        m = Math.max(com.icewolf.maidrestaurant.business.core.ShopConfig.MULT_MIN,
                Math.min(com.icewolf.maidrestaurant.business.core.ShopConfig.MULT_MAX, m));
        this.multBox.setValue(formatMult(m));
    }

    /** 解析玩家输入的倍率文本；非法或越界一律落到合法区间（默认 1 倍）。 */
    private static double parseMult(String raw) {
        try {
            double v = Double.parseDouble(raw == null ? "" : raw.trim());
            if (v <= 0) return 1.0;
            return Math.max(0.1, Math.min(100.0, v));
        } catch (Exception e) {
            return 1.0;
        }
    }

    /** 打开游戏内文件选择界面（不依赖 AWT/Swing，避免被启动器的 headless 参数阻断）。 */
    private void openUploadDialog() {
        if (this.minecraft == null || this.minecraft.player == null) return;
        final net.minecraft.client.player.LocalPlayer player = this.minecraft.player;
        MenuBgFilePickerScreen picker = new MenuBgFilePickerScreen(this,
                (File f) -> validateAndUpload(player, f));
        this.minecraft.setScreen(picker);
    }

    private void validateAndUpload(net.minecraft.client.player.LocalPlayer player, File f) {
        if (f == null) return;
        String lower = f.getName().toLowerCase();
        if (!lower.endsWith(".png")) {
            showMsg(player, "message.business.menu.bg_notpng");
            return;
        }
        long len = f.length();
        if (len > MenuBgConstants.MAX_FILE_BYTES) {
            showMsg(player, "message.business.menu.bg_toobig");
            return;
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(f.toPath());
        } catch (IOException e) {
            showMsg(player, "message.business.menu.bg_readfail");
            return;
        }
        // 本地解码取尺寸，提前拦掉超尺寸图，避免玩家白做
        int w, h;
        try (NativeImage img = MenuBackgroundCache.readImage(bytes)) {
            w = img.getWidth();
            h = img.getHeight();
        } catch (Exception e) {
            showMsg(player, "message.business.menu.bg_notpng");
            return;
        }
        if (w > MenuBgConstants.MAX_EDGE || h > MenuBgConstants.MAX_EDGE) {
            showMsg(player, "message.business.menu.bg_toobig_dim", String.valueOf(w), String.valueOf(h));
            return;
        }
        String name = sanitizeName(f.getName());
        // 分片上传
        int total = bytes.length;
        int chunks = (total + MenuBgConstants.CHUNK_SIZE - 1) / MenuBgConstants.CHUNK_SIZE;
        for (int i = 0; i < chunks; i++) {
            int off = i * MenuBgConstants.CHUNK_SIZE;
            int cl = Math.min(MenuBgConstants.CHUNK_SIZE, total - off);
            byte[] slice = new byte[cl];
            System.arraycopy(bytes, off, slice, 0, cl);
            PacketDistributor.sendToServer(new MenuBgUploadPacket(name, i, i == chunks - 1, slice));
        }
        // 选中刚上传的图并刷新列表
        String finalName = name;
        this.minecraft.execute(() -> {
            this.selectedBg = finalName;
            PacketDistributor.sendToServer(new MenuBgListRequestPacket());
            showMsg(player, "message.business.menu.bg_uploaded", finalName);
        });
    }

    private static String sanitizeName(String raw) {
        String n = raw.replaceAll("[^A-Za-z0-9_\\-\\.]", "_");
        if (!n.toLowerCase().endsWith(".png")) n += ".png";
        return n;
    }

    private static void showMsg(net.minecraft.client.player.LocalPlayer player, String key, String... args) {
        if (player != null) {
            player.displayClientMessage(Component.translatable(key, (Object[]) args), true);
        }
    }

    /**
     * 按当前勾选与档位实时计算总金额，口径与服务端 {@code PlayerOrderManager.computeTotalPrice} 一致
     * （含店铺定价倍率，倍率由服务端下发）。
     */
    private int computeTotal() {
        CompoundTag foodList = new CompoundTag();
        boolean any = false;
        for (Map.Entry<String, Integer> e : this.counts.entrySet()) {
            if (e.getValue() > 0) {
                foodList.putInt(e.getKey(), e.getValue());
                any = true;
            }
        }
        if (!any) return 0;
        int level = this.menuTag.getInt(PlayerOrderManager.M_MENU_LEVEL);
        return PlayerOrderManager.computeTotalPrice(foodList, level, this.shopMult, this.timeTier, this.tipTier, this.dineIn);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double delta) {
        if (this.settingsMode) {
            this.bgScroll = Math.max(0, this.bgScroll - (int) (delta * BG_ROW_H));
            return true;
        }
        if (delta > 0) this.page = Math.max(0, this.page - 1);
        else if (delta < 0) this.page = Math.min(pageCount() - 1, this.page + 1);
        return true;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private record Hit(String type, String id, int x, int y, int w, int h) {
        boolean contains(double mx, double my) {
            return mx >= x && mx <= x + w && my >= y && my <= y + h;
        }
    }
}
