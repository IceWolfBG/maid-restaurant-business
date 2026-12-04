package com.icewolf.maidrestaurant.business.config;

import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.event.config.ModConfigEvent;

/**
 * 玩法与成长配置（maid_restaurant_business/gameplay.toml）。
 * 含等级解锁、订单调度、收益加成、洗碗阈值、气泡冷却等影响经营节奏的设定。
 */
@net.neoforged.fml.common.EventBusSubscriber(modid = "maid_restaurant_business", bus = net.neoforged.fml.common.EventBusSubscriber.Bus.MOD)
public class GameplayConfig {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();
    public static final ModConfigSpec SPEC;

    public static final ModConfigSpec.BooleanValue LEVEL_BASED_PROGRESSION;
    public static final ModConfigSpec.EnumValue<PriorityMode> PRIORITY_MODE;
    public static final ModConfigSpec.IntValue ACCEPT_DELAY;
    public static final ModConfigSpec.IntValue MIN_PLATES_TO_WASH;
    public static final ModConfigSpec.DoubleValue FAVORABILITY_BONUS;
    public static final ModConfigSpec.IntValue BUBBLE_COOLDOWN;
    public static final ModConfigSpec.IntValue RECIPE_MAX_DEPTH;

    public static boolean levelBasedProgression;
    public static PriorityMode priorityMode;
    public static int acceptDelay;
    public static int minPlatesToWash;
    public static double favorabilityBonus;
    public static int bubbleCooldown;
    public static int recipeMaxDepth;

    static {
        BUILDER.push("gameplay");
        LEVEL_BASED_PROGRESSION = BUILDER.comment("是否按打单机等级解锁自动化功能（false=全部功能直接开启）").define("levelBasedProgression", true);
        PRIORITY_MODE = BUILDER.comment("订单优先级：PRESTIGE=报酬优先（先接钱多的单），FIFO=先到先得").defineEnum("priorityMode", (Enum) PriorityMode.PRESTIGE);
        ACCEPT_DELAY = BUILDER.comment("自动接单延迟（tick，20tick=1秒，默认200=10秒）：打单机刷出新订单后等这么久才搬上操作台，避免玩家刚挂单就被拿走；0=立刻接。").defineInRange("acceptDelay", 200, 0, 1200);
        MIN_PLATES_TO_WASH = BUILDER.comment(
                "洗碗阈值全局值（1-10，默认10）：所有店实际生效的阈值 = min(本值, 排班表设定值)。",
                "也就是本值是上限——排班表可以让女仆洗得更勤快（调低阈值），但压不低本值；调小本值则全店更早开始洗。",
                "默认 10 相当于完全交给排班表决定。该值同时兼作 OTC 包装货架补货的缺额阈值（同一个口径，不是两个数）。").defineInRange("minPlatesToWash", 10, 1, 10);
        FAVORABILITY_BONUS = BUILDER.comment("好感度小费倍率（0-1.0，默认0.1）：堂食送餐交付时，女仆好感等级 1/2/3 分别有 15%/20%/30% 概率触发小费，小费 = 订单报酬 × 好感等级 × 本值（上限为报酬的 300%）；0 = 关闭小费。").defineInRange("favorabilityBonus", 0.1, 0.0, 1.0);
        BUBBLE_COOLDOWN = BUILDER.comment("女仆对话气泡冷却时间（tick，20tick=1秒，默认200=10秒，0=无冷却）").defineInRange("bubbleCooldown", 200, 0, 1200);
        RECIPE_MAX_DEPTH = BUILDER.comment("自动展开最大深度（1-10，默认6）：没放烹饪指南的菜，女仆自己往下追几层（从成品的直接原料算第1层）。",
                "玩家放了书的菜整条路线按书走，不受这个值限制——书里展开多深就做多深。").defineInRange("recipeMaxDepth", 6, 1, 10);
        BUILDER.pop();
        SPEC = BUILDER.build();

        levelBasedProgression = true;
        priorityMode = PriorityMode.PRESTIGE;
        acceptDelay = 200;
        minPlatesToWash = 10;
        favorabilityBonus = 0.1;
        bubbleCooldown = 200;
        recipeMaxDepth = 6;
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
        levelBasedProgression = LEVEL_BASED_PROGRESSION.get();
        priorityMode = PRIORITY_MODE.get();
        acceptDelay = ACCEPT_DELAY.get();
        minPlatesToWash = MIN_PLATES_TO_WASH.get();
        favorabilityBonus = FAVORABILITY_BONUS.get();
        bubbleCooldown = BUBBLE_COOLDOWN.get();
        recipeMaxDepth = RECIPE_MAX_DEPTH.get();
    }

    /** 获取气泡冷却时间。 */
    public static long getBubbleCooldown() {
        return bubbleCooldown;
    }

    /** 自动展开的最大层数（从成品的直接原料算第 1 层）。玩家放书的菜不受它限制。 */
    public static int getRecipeMaxDepth() {
        return Math.max(1, Math.min(10, recipeMaxDepth));
    }

    public enum PriorityMode {
        PRESTIGE,
        FIFO
    }
}
