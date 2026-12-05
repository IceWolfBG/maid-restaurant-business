package com.icewolf.maidrestaurant.business.util;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

/**
 * tooltip 文本按像素宽度折行。
 *
 * <p>原版 tooltip 一条 {@link Component} 就是一行，不会自动换行；本模组的说明文案偏长，
 * 直接塞进列表会顶出屏幕。这里按 {@link Font} 实测宽度切分，断行优先级为：
 * 标点后（且该行已占到 {@link #SOFT_BREAK_MIN}）＞ 汉字之间 ＞ 硬切。
 *
 * <p>文案里的 {@code \n} 仍作硬换行处理，空行输出一个空 {@link Component}。
 */
@OnlyIn(Dist.CLIENT)
public final class TooltipWrap {
    /** 单行最大像素宽度，约 21 个汉字。 */
    public static final int DEFAULT_WIDTH = 190;
    /** 标点断行时，该行至少占最大宽度的比例，避免只落两三个字就换行。 */
    private static final float SOFT_BREAK_MIN = 0.45F;

    private TooltipWrap() {
    }

    public static void add(List<Component> tooltip, String translationKey, ChatFormatting color) {
        add(tooltip, Component.translatable(translationKey), color, DEFAULT_WIDTH);
    }

    public static void add(List<Component> tooltip, Component text, ChatFormatting color, int maxWidth) {
        Font font = Minecraft.getInstance().font;
        for (String paragraph : text.getString().split("\n", -1)) {
            if (paragraph.isBlank()) {
                tooltip.add(Component.empty());
                continue;
            }
            for (String line : wrap(font, paragraph, maxWidth)) {
                tooltip.add(Component.literal(line).withStyle(color));
            }
        }
    }

    private static List<String> wrap(Font font, String text, int maxWidth) {
        List<String> lines = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        int softBreak = -1;
        int anyBreak = -1;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            buf.append(c);
            if (isSoftBreak(c)) {
                softBreak = buf.length();
            } else if (isAnyBreak(c)) {
                anyBreak = buf.length();
            }
            if (font.width(buf.toString()) <= maxWidth) {
                continue;
            }
            int cut = -1;
            if (softBreak > 0 && softBreak < buf.length()
                    && font.width(buf.substring(0, softBreak)) >= maxWidth * SOFT_BREAK_MIN) {
                cut = softBreak;
            } else if (anyBreak > 0 && anyBreak < buf.length()) {
                cut = anyBreak;
            } else if (buf.length() > 1) {
                cut = buf.length() - 1;
            }
            if (cut <= 0) {
                continue;
            }
            lines.add(buf.substring(0, cut).stripTrailing());
            String rest = buf.substring(cut).stripLeading();
            buf.setLength(0);
            buf.append(rest);
            softBreak = -1;
            anyBreak = -1;
            for (int j = 0; j < buf.length(); j++) {
                char r = buf.charAt(j);
                if (isSoftBreak(r)) {
                    softBreak = j + 1;
                } else if (isAnyBreak(r)) {
                    anyBreak = j + 1;
                }
            }
        }
        if (buf.length() > 0) {
            lines.add(buf.toString().stripTrailing());
        }
        return lines;
    }

    /** 标点、空格之后可以断，断得自然。 */
    private static boolean isSoftBreak(char c) {
        return c == ' '
                || c == '\u3000' || c == '\u00a0'
                || c == '\uff0c' || c == '\u3001' || c == '\u3002'
                || c == '\uff1b' || c == '\uff1a' || c == '\uff01' || c == '\uff1f'
                || c == '\uff09' || c == '\u300d' || c == '\u300f'
                || c == ',' || c == '.' || c == ';' || c == ':' || c == ')' || c == '/';
    }

    /** 汉字、假名、谚文之间随时可断，作为标点断行的兜底。 */
    private static boolean isAnyBreak(char c) {
        return c >= '\u2e80';
    }
}
