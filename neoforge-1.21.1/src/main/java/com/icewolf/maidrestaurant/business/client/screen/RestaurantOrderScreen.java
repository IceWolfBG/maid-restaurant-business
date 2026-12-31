package com.icewolf.maidrestaurant.business.client.screen;

import com.icewolf.maidrestaurant.business.client.MenuBackgroundCache;
import com.icewolf.maidrestaurant.business.core.MenuBgConstants;
import com.icewolf.maidrestaurant.business.core.PlayerOrderManager;
import com.icewolf.maidrestaurant.business.network.MenuBgListRequestPacket;
import com.icewolf.maidrestaurant.business.network.MenuBgSetPacket;
import com.icewolf.maidrestaurant.business.network.MenuBgUploadPacket;
import com.icewolf.maidrestaurant.business.network.MenuPriceSetPacket;
import com.icewolf.maidrestaurant.business.network.MenuRenamePacket;
import net.neoforged.neoforge.network.PacketDistributor;
import com.icewolf.maidrestaurant.business.network.PlayerOrderSubmitPacket;
import com.icewolf.maidrestaurant.business.core.OtcCompat;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * 饭店菜单点单界面：摊开的一本红皮菜单书。
 *
 * <p>右页是菜谱（每页 {@value #CAT_PAGE} 道，点一行加 1 份，滚轮翻页，页脚只有页码）；
 * 左页是点单联（已点菜品 −/+、堂食 · 加急 · 小费三行档位、合计与下单）。
 *
 * <p>所有坐标都相对面板左上角，改版式只改下面这段常量，不再逐处心算。
 */
public class RestaurantOrderScreen extends Screen {
    // ===== 面板 =====
    private static final int PANEL_W = 392;
    private static final int PANEL_H = 246;
    /** 封面带宽：页面从 12 开始。 */
    private static final int FRAME = 12;

    // ===== 左右页内容区 =====
    private static final int L_X = 22;
    private static final int L_W = 156;
    private static final int R_X = 214;
    private static final int R_W = 156;

    // ===== 左页 =====
    private static final int Y_TITLE = 23;
    private static final int Y_RULE_TOP = 36;
    private static final int Y_ORDER = 40;
    private static final int ORDER_ROW_H = 18;
    private static final int ORDER_ROWS = 6;
    private static final int Y_RULE_MID = 151;
    private static final int Y_DINE = 155;
    private static final int Y_TIME = 172;
    private static final int Y_TIP = 189;
    private static final int OPT_H = 15;
    private static final int OPT_GAP = 3;
    private static final int Y_RULE_BOT = 206;
    private static final int Y_TOTAL = 212;
    private static final int SUBMIT_X = 106;
    private static final int SUBMIT_Y = 207;
    private static final int SUBMIT_W = 72;
    private static final int SUBMIT_H = 18;
    /** 减 / 加方块边长。 */
    private static final int MINI = 14;
    /** 外带的计价倍率（写死跟服务端外带口径一致，只用于行尾提示）。 */
    private static final String DINE_TAKEOUT_RATE = "1.8";

    // ===== 右页 =====
    private static final int Y_CAT = 44;
    private static final int CAT_ROW_H = 22;
    private static final int CAT_PAGE = 7;
    /** 份数文字右边缘（比内容右边界再收 14px，避免贴着书页边）。 */
    private static final int CAT_QTY_R = 356;
    private static final int Y_PAGE_NUM = 208;
    private static final int SET_BTN_Y = 21;
    private static final int SET_BTN_H = 13;

    // ===== 设置子面板 =====
    private static final int SET_W = 200;
    private static final int SET_H = 306;
    private static final int BG_ROW_H = 16;
    private static final int BG_LIST_VH = 64;

    private final CompoundTag menuTag;
    /** 菜单里的菜品 id，按菜名排序后固定顺序（分页位置不会每次打开都跳）。 */
    private final List<String> ids = new ArrayList<>();
    private final Map<String, Integer> counts = new LinkedHashMap<>();

    private int timeTier = 0;
    private int tipTier = 0;
    private boolean dineIn = true; // 默认堂食（餐盘上桌）；false = 外带外卖袋

    private int px;
    private int py;
    private int page = 0;

    // 版式几何：档位按钮宽度按当前语言实测文字宽度分配（英文比中文宽）
    private Component timeLabel;
    private Component tipLabel;
    private Component dineLabel;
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
    /** 本帧鼠标悬停的、被截断的菜名（内容画完后再弹 tooltip）。 */
    private Component hoverName;

    // ===== 店铺级配置（服务端下发，客户端只读） =====
    private int shopMult = 100;
    private String shopTitle = "";
    private String shopBg = "";
    private boolean canEditShop = false;

    // 背景图设置相关
    private String selectedBg = "";
    private int bgScroll = 0;

    public RestaurantOrderScreen(ItemStack menu) {
        super(Component.translatable("screen.business.restaurant_order.title"));
        CompoundTag mt = com.icewolf.maidrestaurant.business.util.ItemStackUtils.getTag(menu);
        this.menuTag = mt != null ? mt.copy() : new CompoundTag();
        CompoundTag foods = this.menuTag.getCompound(PlayerOrderManager.M_FOODS);
        this.ids.addAll(foods.getAllKeys());
        // NBT 的 key 集合无序，直接拿来分页会出现「翻页后菜变了」；按菜名排一次就稳定了
        this.ids.sort(Comparator.comparing(this::nameOf, String.CASE_INSENSITIVE_ORDER));
        for (String id : this.ids) {
            this.counts.put(id, 0);
        }
        String customTitle = this.menuTag.getString(PlayerOrderManager.M_MENU_TITLE);
        this.displayTitle = customTitle.isBlank()
                ? Component.translatable("screen.business.restaurant_order.title")
                : Component.literal(customTitle);
        this.selectedBg = this.menuTag.getString(PlayerOrderManager.M_MENU_BG);
    }

    /** 菜品 id → 显示名（取不到就退回 id 本身）。 */
    private String nameOf(String id) {
        try {
            ResourceLocation rl = ResourceLocation.tryParse(id);
            Item item = rl == null ? null : BuiltInRegistries.ITEM.get(rl);
            return item == null ? id : item.getDescription().getString();
        } catch (Throwable t) {
            return id;
        }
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
        if (menuId != null && !menuId.isBlank()) {
            this.menuTag.putString(PlayerOrderManager.M_MENU_ID, menuId);
        }
        this.displayTitle = this.shopTitle.isBlank()
                ? Component.translatable("screen.business.restaurant_order.title")
                : Component.literal(this.shopTitle);
        if (this.multBox != null && !this.multBox.isFocused()) {
            this.multBox.setValue(formatMult(this.shopMult));
        // 提前把背景贴图解码好：否则第一帧还拿不到纹理，会闪一下程序化兜底书页
        MenuBackgroundCache.request(this.shopBg.isEmpty() ? MenuBgConstants.BUILTIN_NAME : this.shopBg);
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
        this.titleBox.setValue(this.shopTitle.isBlank()
                ? this.menuTag.getString(PlayerOrderManager.M_MENU_TITLE) : this.shopTitle);
        this.multBox = new EditBox(this.font, spx + 12, spy + 60, 96, 18,
                Component.translatable("screen.business.restaurant_order.settings_mult"));
        this.multBox.setMaxLength(6);
        this.multBox.setHint(Component.literal("1.0"));
        this.multBox.setValue(formatMult(this.shopMult));
        // 提前把背景贴图解码好：否则第一帧还拿不到纹理，会闪一下程序化兜底书页
        MenuBackgroundCache.request(this.shopBg.isEmpty() ? MenuBgConstants.BUILTIN_NAME : this.shopBg);
        PacketDistributor.sendToServer(
                new com.icewolf.maidrestaurant.business.network.ShopConfigRequestPacket());
    }

    private static String formatMult(int mult) {
        return String.format(java.util.Locale.ROOT, "%.2f", mult / 100.0);
    }

    private int settingsX() {
        return Math.max(0, (this.width - SET_W) / 2);
    }

    private int settingsY() {
        return Math.max(0, (this.height - SET_H) / 2);
    }

    /**
     * 统一文字入口。浅色纸页上绝不描边：Minecraft 的阴影是「右下一像素同色加深」，
     * 小字号叠在米色纸上会糊成重影，只有深色底才开阴影。
     */
    private void text(GuiGraphics g, Component c, int x, int y, int color, boolean shadow) {
        g.drawString(this.font, c, x, y, color, shadow);
    }

    private void textCenter(GuiGraphics g, Component c, int cx, int y, int color, boolean shadow) {
        g.drawString(this.font, c, cx - this.font.width(c) / 2, y, color, shadow);
    }

    /** 按宽度截断，放不下时补省略号；truncated[0] 返回是否截断（决定要不要挂 tooltip）。 */
    private String fit(String s, int maxW, boolean[] truncated) {
        if (this.font.width(s) <= maxW) {
            if (truncated != null) truncated[0] = false;
            return s;
        }
        if (truncated != null) truncated[0] = true;
        return this.font.plainSubstrByWidth(s, Math.max(8, maxW - 6)) + "…";
    }

    /**
     * 程序化兜底书页：内置贴图没加载出来的那一帧也要是「一本摊开的书」，
     * 不能退回旧版环装笔记本的样子。配色与内置贴图同一套。
     */
    private void drawBook(GuiGraphics g) {
        int x = this.px;
        int y = this.py;
        int w = PANEL_W;
        int h = PANEL_H;
        g.fill(x, y, x + w, y + h, 0xFF6E1616);                 // 红皮封面
        g.fill(x, y, x + w, y + 1, 0xFF23342D);                 // 墨绿外沿
        g.fill(x, y + h - 1, x + w, y + h, 0xFF23342D);
        g.fill(x, y, x + 1, y + h, 0xFF23342D);
        g.fill(x + w - 1, y, x + w, y + h, 0xFF23342D);
        g.renderOutline(x + 2, y + 2, w - 4, h - 4, 0xFF8A6426);   // 封面细线
        g.renderOutline(x + 9, y + 9, w - 18, h - 18, 0xFFC49240); // 金线
        // 左右两页
        int lx = x + FRAME;
        int rx = x + 204;
        int pw = 176;
        int ty = y + FRAME;
        int ph = h - FRAME * 2;
        g.fill(lx, ty, lx + pw, ty + ph, 0xFFF2E5C6);
        g.fill(rx, ty, rx + pw, ty + ph, 0xFFF2E5C6);
        // 书沟：从纸面向中间渐深（5 档台阶）
        int gx = x + 188;
        int gw = 16;
        int[] shade = {0xFFE0CBA2, 0xFFC9AE80, 0xFFAE8C60, 0xFF95744A, 0xFF8A6740};
        for (int k = 0; k < gw / 2; k++) {
            int c = shade[Math.min(shade.length - 1, k * shade.length / (gw / 2))];
            g.fill(gx + k, ty, gx + k + 1, ty + ph, c);
            g.fill(gx + gw - 1 - k, ty, gx + gw - k, ty + ph, c);
        }
        // 纸口亮边 / 暗边
        g.fill(lx, ty, lx + pw, ty + 1, 0xFFF7ECCE);
        g.fill(lx, ty + ph - 1, lx + pw, ty + ph, 0xFFC9B08A);
        g.fill(rx, ty, rx + pw, ty + 1, 0xFFF7ECCE);
        g.fill(rx, ty + ph - 1, rx + pw, ty + ph, 0xFFC9B08A);
    }

    /**
     * 档位按钮：选中＝红底亮金边，未选＝半透明底细金边，悬停再叠一层高光。
     */
    private void tierButton(GuiGraphics g, int x, int y, int w, int h, boolean sel, boolean hover,
                            Component label, boolean lightBg, boolean shadow,
                            int cBtnBg, int cBtnLine, int cLabel) {
        g.fill(x, y, x + w, y + h, sel ? (lightBg ? 0xFF7B2018 : 0xFF6E4B2A) : cBtnBg);
        if (hover) g.fill(x, y, x + w, y + h, lightBg ? 0x22805A20 : 0x22FFFFFF);
        g.renderOutline(x, y, w, h, sel ? (lightBg ? 0xFFC89440 : 0xFFD9B36C) : cBtnLine);
        textCenter(g, label, x + w / 2, y + (h - 8) / 2,
                sel ? (lightBg ? 0xFFF7EDD2 : 0xFFF4E6C2) : cLabel, shadow);
    }

    private int pageCount() {
        return Math.max(1, (this.ids.size() + CAT_PAGE - 1) / CAT_PAGE);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(graphics, mouseX, mouseY, partialTick);
        this.hits.clear();
        this.hoverName = null;

        if (this.settingsMode) {
            // 1.21.1 的 Screen.render 开头会再调一次 renderBackground（全屏模糊），
            // 面板已画完再调会把整帧糊掉——故不得调用 super.render
            renderSettingsOnly(graphics, mouseX, mouseY, partialTick);
            return;
        }

        // 背景：没选图时用内置菜单书贴图；贴图还没就绪的那一帧走程序化书页兜底
        String bgName = this.shopBg.isEmpty() ? MenuBgConstants.BUILTIN_NAME : this.shopBg;
        boolean bgDrawn = MenuBackgroundCache.blit(graphics, bgName, this.px, this.py, PANEL_W, PANEL_H);
        if (!bgDrawn) {
            drawBook(graphics);
        }
        boolean lightBg = !bgDrawn || MenuBackgroundCache.isLightBackground(bgName);
        int cTitle = lightBg ? 0xFF4A3018 : 0xFFE8D9B0;
        int cText = lightBg ? 0xFF3A2A18 : 0xFFEDE2C8;
        int cLabel = lightBg ? 0xFF6B4A22 : 0xFFB9A882;
        int cTotal = lightBg ? 0xFF8A2E1E : 0xFFE8C87A;
        int cRule = lightBg ? 0x33806040 : 0x33FFFFFF;
        int cBtnBg = lightBg ? 0x2AFFF6E0 : 0xFF3A2F22;
        int cBtnLine = lightBg ? 0xFFA9855A : 0xFFB58A4A;
        int cHover = lightBg ? 0x1E805A20 : 0x22FFFFFF;
        boolean shadow = !lightBg;

        int lx = this.px + L_X;
        int rx = this.px + R_X;
        int lr = lx + L_W;
        int rr = rx + R_W;

        // ===== 左页标题（店名，超长截断） =====
        boolean[] titleCut = new boolean[1];
        Component shown = Component.literal(fit(this.displayTitle.getString(), L_W, titleCut));
        textCenter(graphics, shown, lx + L_W / 2, this.py + Y_TITLE, cTitle, shadow);
        graphics.fill(lx, this.py + Y_RULE_TOP, lr, this.py + Y_RULE_TOP + 1, cRule);

        // ===== 右页标题 + 设置（仅店主可见） =====
        Component setLabel = Component.translatable("screen.business.restaurant_order.settings_btn");
        int setW = this.canEditShop ? this.font.width(setLabel) + 8 : 0;
        int titleRight = rr - (this.canEditShop ? setW + 8 : 0);
        textCenter(graphics, Component.translatable("screen.business.restaurant_order.menu_title"),
                rx + (titleRight - rx) / 2, this.py + Y_TITLE, cTitle, shadow);
        graphics.fill(rx, this.py + Y_RULE_TOP, rr, this.py + Y_RULE_TOP + 1, cRule);
        if (this.canEditShop) {
            int bx = rr - setW;
            int by = this.py + SET_BTN_Y;
            boolean hov = mouseX >= bx && mouseX < bx + setW
                    && mouseY >= by && mouseY < by + SET_BTN_H;
            if (hov) graphics.fill(bx, by, bx + setW, by + SET_BTN_H, cHover);
            graphics.renderOutline(bx, by, setW, SET_BTN_H, cBtnLine);
            textCenter(graphics, setLabel, bx + setW / 2, by + 3, cLabel, shadow);
            this.hits.add(new Hit("settings", "", bx, by, setW, SET_BTN_H));
        }

        // ===== 左页：已点列表 =====
        int orderY = this.py + Y_ORDER;
        List<String> picked = new ArrayList<>();
        for (String id : this.ids) {
            if (this.counts.getOrDefault(id, 0) > 0) picked.add(id);
        }
        if (picked.isEmpty()) {
            textCenter(graphics, Component.translatable("screen.business.restaurant_order.hint_pick"),
                    lx + L_W / 2, orderY + 36, cLabel, shadow);
            textCenter(graphics, Component.translatable("screen.business.restaurant_order.hint_limit",
                            PlayerOrderManager.MAX_KINDS, PlayerOrderManager.MAX_PER_KIND),
                    lx + L_W / 2, orderY + 50, cLabel, shadow);
        }
        for (int i = 0; i < picked.size() && i < ORDER_ROWS; i++) {
            String id = picked.get(i);
            int n = this.counts.getOrDefault(id, 0);
            int ry = orderY + i * ORDER_ROW_H;
            drawIcon(graphics, id, lx + 1, ry + 1);
            boolean[] cut = new boolean[1];
            String nm = fit(nameOf(id), 76, cut);
            text(graphics, Component.literal(nm), lx + 20, ry + 5, cText, shadow);
            Component qty = Component.literal("\u00d7" + n);
            int qtyR = lx + 117;
            text(graphics, qty, qtyR - this.font.width(qty), ry + 5, cTotal, shadow);
            int minusX = lx + 119;
            int plusX = lx + 135;
            mini(graphics, minusX, ry + 2, "-", mouseX, mouseY, cBtnBg, cBtnLine, cText, cHover);
            mini(graphics, plusX, ry + 2, "+", mouseX, mouseY, cBtnBg, cBtnLine, cText, cHover);
            this.hits.add(new Hit("minus", id, minusX, ry + 2, MINI, MINI));
            this.hits.add(new Hit("plus", id, plusX, ry + 2, MINI, MINI));
            if (cut[0] && mouseX >= lx && mouseX < lr && mouseY >= ry && mouseY < ry + ORDER_ROW_H) {
                this.hoverName = Component.literal(nameOf(id));
            }
        }

        // ===== 左页：三行档位（宽度按文字实测分配，英文比中文宽） =====
        this.timeLabel = Component.translatable("screen.business.restaurant_order.time_label");
        this.tipLabel = Component.translatable("screen.business.restaurant_order.tip_label");
        this.dineLabel = Component.translatable("screen.business.restaurant_order.dine_label");
        int labelW = Math.max(this.font.width(this.timeLabel),
                Math.max(this.font.width(this.tipLabel), this.font.width(this.dineLabel)));
        this.btnX0 = lx + Math.max(22, labelW + 6);
        int avail = lr - this.btnX0;
        // 按钮优先统一 30 宽（四按钮那行的上限）；当前语言的文字放不下时才按需加宽，
        // 加宽后行尾就腾不出位置，倍率提示自动省略（悬停说明里仍有）。
        int base = Math.min(30, (avail - 3 * OPT_GAP) / 4);
        this.dineW = Math.min(Math.max(base, tierLabelW("dine_mode.", 2) + 6), (avail - OPT_GAP) / 2);
        this.timeW = Math.min(Math.max(base, tierLabelW("time_tier.", PlayerOrderManager.TIME_TIER_COUNT) + 6),
                (avail - 2 * OPT_GAP) / 3);
        this.tipW = Math.min(Math.max(base, tierLabelW("tip_tier.", PlayerOrderManager.TIP_TIER_COUNT) + 6),
                (avail - 3 * OPT_GAP) / 4);

        graphics.fill(lx, this.py + Y_RULE_MID, lr, this.py + Y_RULE_MID + 1, cRule);
        drawOptRow(graphics, this.dineLabel, this.py + Y_DINE, 2, this.dineW, this.dineIn ? 0 : 1,
                "dine", "screen.business.restaurant_order.dine_mode.",
                this.dineIn ? null : "\u00d7" + DINE_TAKEOUT_RATE, mouseX, mouseY,
                lightBg, shadow, cBtnBg, cBtnLine, cLabel, cHover);
        drawOptRow(graphics, this.timeLabel, this.py + Y_TIME, PlayerOrderManager.TIME_TIER_COUNT,
                this.timeW, this.timeTier, "time", "screen.business.restaurant_order.time_tier.",
                timeFactorText(), mouseX, mouseY, lightBg, shadow, cBtnBg, cBtnLine, cLabel, cHover);
        drawOptRow(graphics, this.tipLabel, this.py + Y_TIP, PlayerOrderManager.TIP_TIER_COUNT,
                this.tipW, this.tipTier, "tip", "screen.business.restaurant_order.tip_tier.",
                null, mouseX, mouseY, lightBg, shadow, cBtnBg, cBtnLine, cLabel, cHover);

        // ===== 左页：合计 + 下单（没点菜时按钮只变灰，文字仍是「确认下单」） =====
        int selectedKinds = picked.size();
        graphics.fill(lx, this.py + Y_RULE_BOT, lr, this.py + Y_RULE_BOT + 1, cRule);
        if (selectedKinds > 0) {
            text(graphics, Component.translatable("screen.business.restaurant_order.total", computeTotal()),
                    lx, this.py + Y_TOTAL, cTotal, shadow);
        }
        int sx = this.px + SUBMIT_X;
        int sy = this.py + SUBMIT_Y;
        boolean canSubmit = selectedKinds > 0 && selectedKinds <= PlayerOrderManager.MAX_KINDS;
        boolean hovSubmit = mouseX >= sx && mouseX < sx + SUBMIT_W
                && mouseY >= sy && mouseY < sy + SUBMIT_H;
        graphics.fill(sx, sy, sx + SUBMIT_W, sy + SUBMIT_H,
                canSubmit ? (lightBg ? 0xFF7B2018 : 0xFF6E4B2A) : cBtnBg);
        if (canSubmit && hovSubmit) {
            graphics.fill(sx, sy, sx + SUBMIT_W, sy + SUBMIT_H, 0x22FFF0D0);
        }
        graphics.renderOutline(sx, sy, SUBMIT_W, SUBMIT_H,
                canSubmit ? (lightBg ? 0xFFC89440 : 0xFFD9B36C) : cBtnLine);
        textCenter(graphics, Component.translatable("screen.business.restaurant_order.submit"),
                sx + SUBMIT_W / 2, sy + 5,
                canSubmit ? (lightBg ? 0xFFF7EDD2 : 0xFFF4E6C2) : cLabel, canSubmit && !lightBg);
        this.hits.add(new Hit("submit", "", sx, sy, SUBMIT_W, SUBMIT_H));

        // ===== 右页：菜谱 =====
        int pages = pageCount();
        this.page = Math.max(0, Math.min(pages - 1, this.page));
        if (this.ids.isEmpty()) {
            textCenter(graphics, Component.translatable("screen.business.restaurant_order.empty"),
                    rx + R_W / 2, this.py + Y_CAT + 60, cLabel, shadow);
        }
        int start = this.page * CAT_PAGE;
        int end = Math.min(this.ids.size(), start + CAT_PAGE);
        for (int idx = start; idx < end; idx++) {
            String id = this.ids.get(idx);
            int n = this.counts.getOrDefault(id, 0);
            int ry = this.py + Y_CAT + (idx - start) * CAT_ROW_H;
            boolean hov = mouseX >= rx && mouseX < rr && mouseY >= ry && mouseY < ry + CAT_ROW_H;
            if (n > 0) {
                graphics.fill(rx, ry, rr, ry + CAT_ROW_H, 0x1AC69E56);
            }
            if (hov) {
                graphics.fill(rx, ry, rr, ry + CAT_ROW_H, cHover);
            }
            drawIcon(graphics, id, rx + 2, ry + 3);
            boolean[] cut = new boolean[1];
            String nm = fit(nameOf(id), 94, cut);
            text(graphics, Component.literal(nm), rx + 26, ry + 7, cText, shadow);
            if (n > 0) {
                Component qty = Component.literal("\u00d7" + n);
                text(graphics, qty, this.px + CAT_QTY_R - this.font.width(qty), ry + 7, cTotal, shadow);
            }
            // 行底分隔线：从菜名左边起、到页边止（和本体便携菜单同款一条线）
            graphics.fill(rx + 26, ry + CAT_ROW_H - 1, rr, ry + CAT_ROW_H, cRule);
            this.hits.add(new Hit("add", id, rx, ry, R_W, CAT_ROW_H));
            if (cut[0] && hov) {
                this.hoverName = Component.literal(nameOf(id));
            }
        }

        // ===== 右页页脚：只有页码（翻页只靠滚轮） =====
        if (pages > 1) {
            Component pageC = Component.translatable("screen.business.restaurant_order.page",
                    String.valueOf(this.page + 1), String.valueOf(pages));
            textCenter(graphics, pageC, rx + R_W / 2, this.py + Y_PAGE_NUM, cLabel, shadow);
        }

        // 档位悬停说明
        for (Hit h : this.hits) {
            if ((h.type.equals("time") || h.type.equals("tip") || h.type.equals("dine"))
                    && h.contains(mouseX, mouseY)) {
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
        if (this.hoverName != null) {
            graphics.renderTooltip(this.font, this.hoverName, mouseX, mouseY);
        }
    }

    /** 一行档位：标签 + 若干按钮，按钮整体从 btnX0 排到内容右边。 */
    private void drawOptRow(GuiGraphics g, Component label, int y, int count, int w, int sel,
                            String type, String keyPrefix, String factor, int mouseX, int mouseY,
                            boolean lightBg, boolean shadow,
                            int cBtnBg, int cBtnLine, int cLabel, int cHover) {
        text(g, label, this.px + L_X, y + 4, cLabel, shadow);
        for (int i = 0; i < count; i++) {
            int bx = this.btnX0 + i * (w + OPT_GAP);
            boolean hov = mouseX >= bx && mouseX < bx + w && mouseY >= y && mouseY < y + OPT_H;
            tierButton(g, bx, y, w, OPT_H, sel == i, hov,
                    Component.translatable(keyPrefix + i), lightBg, shadow, cBtnBg, cBtnLine, cLabel);
            this.hits.add(new Hit(type, String.valueOf(i), bx, y, w, OPT_H));
        }
        // 行尾倍率：只有真要加价/打折时才写（×1.8 外带、×1.5 加急…），挤不下就不写
        if (factor != null) {
            Component f = Component.literal(factor);
            int fx = this.px + L_X + L_W - this.font.width(f);
            int lastRight = this.btnX0 + count * w + (count - 1) * OPT_GAP;
            if (fx >= lastRight + 4) {
                text(g, f, fx, y + 4, lightBg ? 0xFF8A2E1E : 0xFFE8C87A, shadow);
            }
        }
    }

    /** 当前时限档对应的倍率文字；普通档不加价，返回 null。 */
    private String timeFactorText() {
        int rate = PlayerOrderManager.TIME_TIER_RATE[
                Math.max(0, Math.min(PlayerOrderManager.TIME_TIER_COUNT - 1, this.timeTier))];
        if (rate == 100) return null;
        return "\u00d7" + String.format(java.util.Locale.ROOT, "%.1f", rate / 100.0);
    }

    /** 某个档位前缀下所有译文里最宽的那个（决定按钮要不要加宽）。 */
    private int tierLabelW(String prefix, int count) {
        int max = 0;
        for (int i = 0; i < count; i++) {
            max = Math.max(max, this.font.width(
                    Component.translatable("screen.business.restaurant_order." + prefix + i)));
        }
        return max;
    }

    /** 物品图标（16×16；物品缺失时退回订单物品图标，不让整帧崩掉）。 */
    private void drawIcon(GuiGraphics g, String id, int x, int y) {
        try {
            ResourceLocation rl = ResourceLocation.tryParse(id);
            Item item = rl == null ? null : BuiltInRegistries.ITEM.get(rl);
            g.renderItem(new ItemStack(item == null ? OtcCompat.ORDER() : item), x, y);
        } catch (Throwable ignored) {
        }
    }

    /** 14×14 的减 / 加方块。 */
    private void mini(GuiGraphics g, int x, int y, String sign, int mouseX, int mouseY,
                      int cBtnBg, int cBtnLine, int cText, int cHover) {
        boolean hov = mouseX >= x && mouseX < x + MINI && mouseY >= y && mouseY < y + MINI;
        g.fill(x, y, x + MINI, y + MINI, cBtnBg);
        if (hov) g.fill(x, y, x + MINI, y + MINI, cHover);
        g.renderOutline(x, y, MINI, MINI, cBtnLine);
        textCenter(g, Component.literal(sign), x + MINI / 2, y + 3, cText, false);
    }

    /** 设置模式专用：只渲染全屏遮罩 + 设置子面板，不渲染点单主界面，避免两层 GUI 重叠。 */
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
        int fX = spx + 12;
        int fY = spy + 60;
        int fW = 96;
        int fH = 18;
        graphics.fill(fX - 2, fY - 2, fX + fW + 2, fY + fH + 2, 0xFF120C08);
        graphics.renderOutline(fX - 2, fY - 2, fW + 4, fH + 4, 0xFFB58A4A);
        this.multBox.render(graphics, mouseX, mouseY, partialTick);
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
        this.settingsHits.add(new Hit("mult_field", "", spx + 8, spy + 46, 104, 36));
        this.settingsHits.add(new Hit("mult_half", "", halfX, chipY, chipW, chipH));
        this.settingsHits.add(new Hit("mult_double", "", dblX, chipY, chipW, chipH));

        // ===== 背景图区域 =====
        int bgLabelY = spy + 96;
        graphics.drawString(this.font,
                Component.translatable("screen.business.restaurant_order.settings_bg"),
                spx + 12, bgLabelY, 0xFFE8D9B0);

        int prevX = spx + 12;
        int prevY = spy + 110;
        int prevS = 44;
        graphics.fill(prevX, prevY, prevX + prevS, prevY + prevS, 0xFF120C08);
        graphics.renderOutline(prevX, prevY, prevS, prevS, 0xFFB58A4A);
        if (!this.selectedBg.isEmpty()) {
            MenuBackgroundCache.blit(graphics, this.selectedBg, prevX, prevY, prevS, prevS);
            graphics.renderOutline(prevX, prevY, prevS, prevS, 0xFFB58A4A);
        }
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

        int listLabelY = spy + 160;
        graphics.drawString(this.font,
                Component.translatable("screen.business.restaurant_order.bg_select"),
                spx + 12, listLabelY, 0xFFB9A882);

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

        int reqY = spy + 242;
        graphics.drawString(this.font,
                Component.translatable("screen.business.restaurant_order.bg_req"),
                spx + 12, reqY, 0xFF9C8A66);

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
                    case "plus", "add" -> tryIncrease(hit.id);
                    case "time" -> this.timeTier = Integer.parseInt(hit.id);
                    case "tip" -> this.tipTier = Integer.parseInt(hit.id);
                    case "dine" -> this.dineIn = Integer.parseInt(hit.id) == 0;
                    case "submit" -> trySubmit();
                    case "settings" -> openSettings();
                    default -> { }
                }
                return true;
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    /** 减一份；减到 0 就把这道菜从点单里去掉（数量 1 时减号依然可点）。 */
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
        for (String id : this.ids) {
            int n = this.counts.getOrDefault(id, 0);
            if (n > 0) selection.put(id, n);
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
        this.titleBox.setValue(this.shopTitle.isBlank()
                ? this.menuTag.getString(PlayerOrderManager.M_MENU_TITLE) : this.shopTitle);
        this.multBox.setValue(formatMult(this.shopMult));
        // 提前把背景贴图解码好：否则第一帧还拿不到纹理，会闪一下程序化兜底书页
        MenuBackgroundCache.request(this.shopBg.isEmpty() ? MenuBgConstants.BUILTIN_NAME : this.shopBg);
        this.titleBox.setFocused(true);
        this.multBox.setFocused(false);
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
        PacketDistributor.sendToServer(new MenuBgSetPacket(this.selectedBg));
        this.menuTag.putString(PlayerOrderManager.M_MENU_BG, this.selectedBg);
        int mult = Math.round((float) parseMult(this.multBox.getValue()) * 100.0f);
        mult = Math.max(com.icewolf.maidrestaurant.business.core.ShopConfig.MULT_MIN,
                Math.min(com.icewolf.maidrestaurant.business.core.ShopConfig.MULT_MAX, mult));
        PacketDistributor.sendToServer(new MenuPriceSetPacket(mult));
        this.shopMult = mult;
        this.shopTitle = value;
        this.shopBg = this.selectedBg;
        this.displayTitle = value.isBlank()
                ? Component.translatable("screen.business.restaurant_order.title")
                : Component.literal(value);
        closeSettings();
    }

    private int currentMultPercent() {
        int m = (int) Math.round(parseMult(this.multBox.getValue()) * 100.0);
        return Math.max(com.icewolf.maidrestaurant.business.core.ShopConfig.MULT_MIN,
                Math.min(com.icewolf.maidrestaurant.business.core.ShopConfig.MULT_MAX, m));
    }

    private void bumpMult(double factor) {
        int m = (int) Math.round(currentMultPercent() * factor);
        m = Math.max(com.icewolf.maidrestaurant.business.core.ShopConfig.MULT_MIN,
                Math.min(com.icewolf.maidrestaurant.business.core.ShopConfig.MULT_MAX, m));
        this.multBox.setValue(formatMult(m));
    }

    private static double parseMult(String raw) {
        try {
            double v = Double.parseDouble(raw == null ? "" : raw.trim());
            if (v <= 0) return 1.0;
            return Math.max(0.1, Math.min(100.0, v));
        } catch (Exception e) {
            return 1.0;
        }
    }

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
        int w;
        int h;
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
        int total = bytes.length;
        int chunks = (total + MenuBgConstants.CHUNK_SIZE - 1) / MenuBgConstants.CHUNK_SIZE;
        for (int i = 0; i < chunks; i++) {
            int off = i * MenuBgConstants.CHUNK_SIZE;
            int cl = Math.min(MenuBgConstants.CHUNK_SIZE, total - off);
            byte[] slice = new byte[cl];
            System.arraycopy(bytes, off, slice, 0, cl);
            PacketDistributor.sendToServer(new MenuBgUploadPacket(name, i, i == chunks - 1, slice));
        }
        String finalName = name;
        this.minecraft.execute(() -> {
            this.selectedBg = finalName;
            PacketDistributor.sendToServer(new MenuBgListRequestPacket());
            showMsg(player, "message.business.menu.bg_uploaded", finalName);
        });
    }

    private static String sanitizeName(String raw) {
        String n = raw == null ? "" : raw.replaceAll("[^A-Za-z0-9_\\-\\.]", "_").replace("..", "_");
        if (n.toLowerCase().endsWith(".png")) n = n.substring(0, n.length() - 4);
        while (n.startsWith(".")) n = n.substring(1);
        if (n.isEmpty()) n = "menu_bg";
        int maxBase = Math.max(1, MenuBgConstants.MAX_NAME_LENGTH - 4);
        if (n.length() > maxBase) n = n.substring(0, maxBase);
        if (MenuBgConstants.isReservedName(n + ".png")) n = "menu_bg_" + n;
        if (n.length() > maxBase) n = n.substring(0, maxBase);
        return n + ".png";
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
        for (String id : this.ids) {
            int n = this.counts.getOrDefault(id, 0);
            if (n > 0) {
                foodList.putInt(id, n);
                any = true;
            }
        }
        if (!any) return 0;
        int level = this.menuTag.getInt(PlayerOrderManager.M_MENU_LEVEL);
        return PlayerOrderManager.computeTotalPrice(foodList, level, this.shopMult,
                this.timeTier, this.tipTier, this.dineIn);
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
