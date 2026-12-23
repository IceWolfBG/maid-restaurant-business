package com.icewolf.maidrestaurant.business.client.screen;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.resources.ResourceLocation;

final class BusinessArt {
    static final int INK = 0x49302a, RED = 0x933d2b, TEAL = 0x205850, LIGHT = 0xffefc5;
    static final ResourceLocation ICONS = gui("business_controls");

    static ResourceLocation gui(String file) {
        return ResourceLocation.fromNamespaceAndPath("maid_restaurant_business", "textures/gui/" + file + ".png");
    }

    static void icon(GuiGraphics g, int id, int x, int y) {
        g.blit(ICONS, x, y, id * 16, 0, 16, 16, 256, 64);
    }

    static void text(GuiGraphics g, Font font, String value, int x, int y, int width, int color, boolean centered) {
        int w = font.width(value);
        if (w <= 0) return;
        float scale = Math.min(1f, (float)width / w);
        g.pose().pushPose();
        g.pose().translate(x + (centered ? Math.round((width - w * scale) / 2) : 0), y + Math.round(4 * (1 - scale)), 0);
        g.pose().scale(scale, scale, 1);
        g.drawString(font, value, 0, 0, color, false);
        g.pose().popPose();
    }

    static void key(GuiGraphics g, int x, int y, int w, int h, boolean active, boolean hover) {
        int body = active ? (hover ? 0x397c72 : 0x29635e) : (hover ? 0xffe2a0 : 0xeec693);
        g.fill(x+1,y,x+w-1,y+h,0xff673b30);
        g.fill(x,y+1,x+w,y+h-1,0xff673b30);
        g.fill(x+1,y+1,x+w-1,y+h-1,active ? 0xff163c3a : 0xffaf7045);
        g.fill(x+1,y+1,x+w-1,y+h-3,active ? 0xff78b096 : 0xffffeed0);
        g.fill(x+2,y+2,x+w-2,y+h-3,body | 0xff000000);
    }
    private BusinessArt() {}
}
