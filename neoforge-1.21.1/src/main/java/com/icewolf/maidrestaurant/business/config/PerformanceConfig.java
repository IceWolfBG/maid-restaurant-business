package com.icewolf.maidrestaurant.business.config;

import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.event.config.ModConfigEvent;

/**
 * 扫描范围与性能调试配置（maid_restaurant_business/performance.toml）。
 * 普通玩家一般无需改动；debugPerformance 仅在排查性能时临时开启。
 */
@net.neoforged.fml.common.EventBusSubscriber(modid = "maid_restaurant_business", bus = net.neoforged.fml.common.EventBusSubscriber.Bus.MOD)
public class PerformanceConfig {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();
    public static final ModConfigSpec SPEC;

    public static final ModConfigSpec.IntValue SEARCH_RANGE;
    public static final ModConfigSpec.IntValue DISH_SCAN_RANGE;
    public static final ModConfigSpec.BooleanValue DEBUG_PERFORMANCE;

    public static int searchRange;
    public static int dishScanRange;
    public static boolean debugPerformance;

    static {
        BUILDER.push("performance");
        SEARCH_RANGE = BUILDER.comment("统计「现成菜品」的搜索半径（方块，默认16）：以打单机为中心扫操作台与冰箱，用于派单时算还差几份。体积按立方增长，范围越大开销越高。").defineInRange("searchRange", 16, 4, 48);
        DISH_SCAN_RANGE = BUILDER.comment("自动收盘 / 洗碗 / 补货的扫描半径（方块，默认24，最大48）：以每台已激活打单机为中心，扫脏盘、洗碗机、盘子架、货架与储货方块。").defineInRange("dishScanRange", 24, 4, 48);
        DEBUG_PERFORMANCE = BUILDER.comment(
                "诊断日志总开关（默认关闭）。",
                "关闭时：只有真正的异常（反射/存档/API 失败）会写日志，正常业务流程一律静默。",
                "开启后：每 5 秒输出扫描/同步/缓存命中统计，并输出每条任务结束、超时、放弃、",
                "派单/撤销等业务事件（DEBUG 级，同类事件 5 秒最多一条）。排查问题时临时开启，正常游玩请保持 false。").define("debugPerformance", false);
        BUILDER.pop();
        SPEC = BUILDER.build();

        searchRange = 16;
        dishScanRange = 24;
        debugPerformance = false;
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
        searchRange = SEARCH_RANGE.get();
        dishScanRange = DISH_SCAN_RANGE.get();
        debugPerformance = DEBUG_PERFORMANCE.get();
    }
}
