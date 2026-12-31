package com.icewolf.maidrestaurant.business.config;

import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.event.config.ModConfigEvent;

/**
 * 菜单背景图配置（maid_restaurant_business/menu.toml）。
 * 控制玩家能否在游戏内上传饭店菜单背景图到服务器公用图库。
 */
@net.neoforged.fml.common.EventBusSubscriber(modid = "maid_restaurant_business", bus = net.neoforged.fml.common.EventBusSubscriber.Bus.MOD)
public class MenuConfig {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();
    public static final ModConfigSpec SPEC;

    public static final ModConfigSpec.EnumValue<UploadMode> MENU_BG_UPLOAD_MODE;

    public static UploadMode menuBgUploadMode = UploadMode.EVERYONE;

    static {
        BUILDER.push("menu");
        MENU_BG_UPLOAD_MODE = BUILDER
                .comment(
                        "饭店菜单背景图上传权限（默认 EVERYONE）：",
                        "EVERYONE = 所有玩家都可以在点单界面自助上传 PNG 背景（适合单人、朋友服）；",
                        "OP_ONLY = 仅 OP 与单人世界房主可以上传；",
                        "DISABLED = 关闭玩家上传，仍可由管理员把 PNG 放进 config/maid_restaurant_business/menu_bg_server/ 图库。",
                        "上传始终受以下限制：仅 PNG、最长边 1024 像素、单文件 512 KB、文件名不超过 64 字符、单次上传 30 秒内完成、图库最多 64 张 / 16 MB。")
                .defineEnum("menuBgUploadMode", UploadMode.EVERYONE);
        BUILDER.pop();
        SPEC = BUILDER.build();
    }

    @SubscribeEvent
    static void onLoad(ModConfigEvent.Loading event) {
        if (event.getConfig().getModId().equals("maid_restaurant_business")) {
            try {
                loadConfigValues();
            } catch (Exception ignored) {
                // 配置尚未完全加载，等待 Reloading 事件
            }
        }
    }

    @SubscribeEvent
    static void onReload(ModConfigEvent.Reloading event) {
        if (event.getConfig().getModId().equals("maid_restaurant_business")) {
            loadConfigValues();
        }
    }

    private static void loadConfigValues() {
        menuBgUploadMode = MENU_BG_UPLOAD_MODE.get();
    }

    public enum UploadMode {
        EVERYONE,
        OP_ONLY,
        DISABLED
    }
}
