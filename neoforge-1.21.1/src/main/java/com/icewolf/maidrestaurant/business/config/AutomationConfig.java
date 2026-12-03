package com.icewolf.maidrestaurant.business.config;

import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.event.config.ModConfigEvent;

/**
 * 自动化功能开关配置（maid_restaurant_business/automation.toml）。
 * 只放“是否启用某类自动化”的布尔开关，方便玩家一眼对照排班表/打单机开关。
 */
@net.neoforged.fml.common.EventBusSubscriber(modid = "maid_restaurant_business", bus = net.neoforged.fml.common.EventBusSubscriber.Bus.MOD)
public class AutomationConfig {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();
    public static final ModConfigSpec SPEC;

    public static final ModConfigSpec.BooleanValue AUTO_ACCEPT;
    public static final ModConfigSpec.BooleanValue ACCEPT_DELIVERY;
    public static final ModConfigSpec.BooleanValue AUTO_PACK;
    public static final ModConfigSpec.BooleanValue WAITER_DELIVER;
    public static final ModConfigSpec.BooleanValue AUTO_WASH;
    public static final ModConfigSpec.BooleanValue AUTO_PRE_COOKING;

    public static boolean autoAccept;
    public static boolean acceptDelivery;
    public static boolean autoPack;
    public static boolean waiterDeliver;
    public static boolean autoWash;
    public static boolean autoPreCooking;

    static {
        BUILDER.push("automation");
        AUTO_ACCEPT = BUILDER.comment("自动接单总开关（默认开）：到店顾客接待、打单机订单自动入台、烹饪派单、点单铃都受它控制。排班表上还有一个单独的「自动接单」开关（打单机 3 级解锁），两处都为开才生效。").define("autoAccept", true);
        ACCEPT_DELIVERY = BUILDER.comment("是否接外卖（配送）订单（默认关）。关闭时只接堂食订单。").define("acceptDelivery", false);
        AUTO_PACK = BUILDER.comment("自动装盘/打包总开关（默认开）：侍者把台上的菜装盘、把外卖袋打包。排班表上还有单独的「装盘」开关。").define("autoPack", true);
        WAITER_DELIVER = BUILDER.comment("侍者女仆自动送餐（默认开）：堂食餐盘送到对应顾客、外卖袋送进酒狐速递站、玩家订单包裹送到送餐点。排班表上还有单独的「配送」开关。").define("waiterDeliver", true);
        AUTO_WASH = BUILDER.comment("自动收盘/洗碗/补货总开关（默认开）：收走脏盘、用洗碗机洗净放回盘子架、给货架补点单纸。排班表上还有「收盘」「洗碗」两个开关。").define("autoWash", true);
        AUTO_PRE_COOKING = BUILDER.comment(
                "自动预烹饪（默认开）：厨师提前烹饪挂单夹里的预约单，成品直接进冰箱；订单还没放进操作台也会先做。",
                "需排班表开启「预烹饪」且打单机 4 级解锁，并要求打单机 24 格内至少有一台冰箱。").define("autoPreCooking", true);
        BUILDER.pop();
        SPEC = BUILDER.build();

        autoAccept = true;
        acceptDelivery = false;
        autoPack = true;
        waiterDeliver = true;
        autoWash = true;
        autoPreCooking = true;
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
        autoAccept = AUTO_ACCEPT.get();
        acceptDelivery = ACCEPT_DELIVERY.get();
        autoPack = AUTO_PACK.get();
        waiterDeliver = WAITER_DELIVER.get();
        autoWash = AUTO_WASH.get();
        autoPreCooking = AUTO_PRE_COOKING.get();
    }
}
