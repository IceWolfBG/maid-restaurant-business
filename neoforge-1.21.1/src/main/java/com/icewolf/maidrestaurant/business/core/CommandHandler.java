package com.icewolf.maidrestaurant.business.core;

import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import com.icewolf.maidrestaurant.business.config.AutomationConfig;
import com.icewolf.maidrestaurant.business.config.GameplayConfig;
import com.icewolf.maidrestaurant.business.config.PerformanceConfig;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

@EventBusSubscriber(modid = MaidRestaurantBusiness.MOD_ID, bus = EventBusSubscriber.Bus.GAME)
public class CommandHandler {
    /**
     * 安全保存配置值
     * 先修改运行时静态字段（立即生效），再尝试保存到配置文件
     * 如果配置对象未分配，保存失败但不影响运行时功能
     */
    private static void safeSetBoolean(net.neoforged.neoforge.common.ModConfigSpec.BooleanValue configValue, boolean value) {
        try {
            configValue.set(value);
            saveConfigToFile();
        } catch (Exception e) {
            MaidRestaurantBusiness.LOGGER.warn("配置保存失败（运行时值已生效）: " + e.getMessage());
        }
    }
    
    private static void saveConfigToFile() {
        try {
            var configDir = net.neoforged.fml.loading.FMLPaths.CONFIGDIR.get().toFile();
            String[] configFiles = {
                "maid_restaurant_business/automation.toml",
                "maid_restaurant_business/gameplay.toml", 
                "maid_restaurant_business/performance.toml"
            };
            
            for (String configFileName : configFiles) {
                var configFile = new java.io.File(configDir, configFileName);
                if (configFile.exists()) {
                    String fileContent = new String(java.nio.file.Files.readAllBytes(configFile.toPath()), java.nio.charset.StandardCharsets.UTF_8);
                    
                    fileContent = updateConfigValue(fileContent, "autoAccept", String.valueOf(AutomationConfig.autoAccept));
                    fileContent = updateConfigValue(fileContent, "acceptDelivery", String.valueOf(AutomationConfig.acceptDelivery));
                    fileContent = updateConfigValue(fileContent, "autoPack", String.valueOf(AutomationConfig.autoPack));
                    fileContent = updateConfigValue(fileContent, "waiterDeliver", String.valueOf(AutomationConfig.waiterDeliver));
                    fileContent = updateConfigValue(fileContent, "autoWash", String.valueOf(AutomationConfig.autoWash));
                    fileContent = updateConfigValue(fileContent, "levelBasedProgression", String.valueOf(GameplayConfig.levelBasedProgression));
                    fileContent = updateConfigValue(fileContent, "maxPendingOrders", String.valueOf(GameplayConfig.maxPendingOrders));
                    fileContent = updateConfigValue(fileContent, "searchRange", String.valueOf(PerformanceConfig.searchRange));
                    fileContent = updateConfigValue(fileContent, "acceptDelay", String.valueOf(GameplayConfig.acceptDelay));
                    fileContent = updateConfigValue(fileContent, "minPlatesToWash", String.valueOf(GameplayConfig.minPlatesToWash));
                    fileContent = updateConfigValue(fileContent, "dishScanRange", String.valueOf(PerformanceConfig.dishScanRange));
                    fileContent = updateConfigValue(fileContent, "favorabilityBonus", String.valueOf(GameplayConfig.favorabilityBonus));
                    fileContent = updateConfigValue(fileContent, "bubbleCooldown", String.valueOf(GameplayConfig.bubbleCooldown));
                    
                    java.nio.file.Files.write(configFile.toPath(), fileContent.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            }
        } catch (Exception e) {
            MaidRestaurantBusiness.LOGGER.warn("配置保存失败: " + e.getMessage());
        }
    }
    
    private static String updateConfigValue(String content, String key, String value) {
        // 使用正则表达式替换配置值
        String pattern = "(\\s*" + java.util.regex.Pattern.quote(key) + "\\s*=\\s*)[^\\n\\r]*";
        return content.replaceAll(pattern, "$1" + value);
    }

    private static void safeSetInt(net.neoforged.neoforge.common.ModConfigSpec.IntValue configValue, int value) {
        try {
            configValue.set(value);
            saveConfigToFile();
        } catch (Exception e) {
            MaidRestaurantBusiness.LOGGER.warn("配置保存失败（运行时值已生效）: " + e.getMessage());
        }
    }

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        dispatcher.register(
            Commands.literal("mrb")
                .requires(src -> src.hasPermission(2))
                .executes(CommandHandler::showStatus)
                .then(Commands.literal("set")
                    .then(Commands.literal("autoAccept").then(Commands.argument("value", BoolArgumentType.bool()).executes(ctx -> setBool(ctx, "autoAccept"))))
                    .then(Commands.literal("acceptDelivery").then(Commands.argument("value", BoolArgumentType.bool()).executes(ctx -> setBool(ctx, "acceptDelivery"))))
                    .then(Commands.literal("autoPack").then(Commands.argument("value", BoolArgumentType.bool()).executes(ctx -> setBool(ctx, "autoPack"))))
                    .then(Commands.literal("waiterDeliver").then(Commands.argument("value", BoolArgumentType.bool()).executes(ctx -> setBool(ctx, "waiterDeliver"))))
                    .then(Commands.literal("autoWash").then(Commands.argument("value", BoolArgumentType.bool()).executes(ctx -> setBool(ctx, "autoWash"))))
                    .then(Commands.literal("priorityMode")
                        .then(Commands.literal("PRESTIGE").executes(ctx -> setPriority(ctx, GameplayConfig.PriorityMode.PRESTIGE)))
                        .then(Commands.literal("FIFO").executes(ctx -> setPriority(ctx, GameplayConfig.PriorityMode.FIFO))))
                    .then(Commands.literal("maxPendingOrders").then(Commands.argument("value", IntegerArgumentType.integer(1, 10)).executes(ctx -> setInt(ctx, "maxPendingOrders"))))
                    .then(Commands.literal("searchRange").then(Commands.argument("value", IntegerArgumentType.integer(4, 48)).executes(ctx -> setInt(ctx, "searchRange"))))
                    .then(Commands.literal("acceptDelay").then(Commands.argument("value", IntegerArgumentType.integer(0, 1200)).executes(ctx -> setInt(ctx, "acceptDelay"))))
                    .then(Commands.literal("minPlatesToWash").then(Commands.argument("value", IntegerArgumentType.integer(1, 10)).executes(ctx -> setInt(ctx, "minPlatesToWash"))))
                    .then(Commands.literal("levelBasedProgression").then(Commands.argument("value", BoolArgumentType.bool()).executes(ctx -> setBool(ctx, "levelBasedProgression"))))
                )
                .then(Commands.literal("cookinfo").executes(CommandHandler::showCookInfo))
                .then(Commands.literal("diag").executes(CommandHandler::showDiag))
                .then(Commands.literal("clearcook").executes(CommandHandler::clearCookRequests))
                .then(Commands.literal("reload").executes(CommandHandler::reloadConfig))
        );
    }

    private static int showStatus(CommandContext<CommandSourceStack> ctx) {
        try {
            CommandSourceStack src = ctx.getSource();
            src.sendSuccess(() -> Component.literal("§6=== 女仆餐厅：经营 配置 ==="), false);
            src.sendSuccess(() -> Component.literal("§e自动接单: §f" + AutomationConfig.autoAccept), false);
            src.sendSuccess(() -> Component.literal("§e接外卖单: §f" + AutomationConfig.acceptDelivery), false);
            src.sendSuccess(() -> Component.literal("§e自动装盘: §f" + AutomationConfig.autoPack), false);
            src.sendSuccess(() -> Component.literal("§e侍者送餐: §f" + AutomationConfig.waiterDeliver), false);
            src.sendSuccess(() -> Component.literal("§e自动洗碗: §f" + AutomationConfig.autoWash), false);
            src.sendSuccess(() -> Component.literal("§e优先级: §f" + GameplayConfig.priorityMode), false);
            src.sendSuccess(() -> Component.literal("§e最大订单数: §f" + GameplayConfig.maxPendingOrders), false);
            src.sendSuccess(() -> Component.literal("§e搜索范围: §f" + PerformanceConfig.searchRange), false);
            src.sendSuccess(() -> Component.literal("§e自动接单延迟: §f" + GameplayConfig.acceptDelay + "tick (" + (GameplayConfig.acceptDelay / 20) + "秒)"), false);
            src.sendSuccess(() -> Component.literal("§e洗碗阈值: §f" + GameplayConfig.minPlatesToWash + "个脏盘子"), false);
            src.sendSuccess(() -> Component.literal("§e等级解锁: §f" + GameplayConfig.levelBasedProgression + " §7(false=全部功能直接开启)"), false);
            src.sendSuccess(() -> Component.literal("§7修改: /mrb set <选项> <值>"), false);
            return 1;
        } catch (Exception e) {
            MaidRestaurantBusiness.LOGGER.error("CommandHandler.showStatus 执行失败", e);
            ctx.getSource().sendFailure(Component.literal("命令执行失败: " + e.getMessage()));
            return 0;
        }
    }

    private static int setBool(CommandContext<CommandSourceStack> ctx, String key) {
        try {
            boolean value = BoolArgumentType.getBool(ctx, "value");
            switch (key) {
                case "autoAccept":
                    AutomationConfig.autoAccept = value;
                    safeSetBoolean(AutomationConfig.AUTO_ACCEPT, value);
                    break;
                case "acceptDelivery":
                    AutomationConfig.acceptDelivery = value;
                    safeSetBoolean(AutomationConfig.ACCEPT_DELIVERY, value);
                    break;
                case "autoPack":
                    AutomationConfig.autoPack = value;
                    safeSetBoolean(AutomationConfig.AUTO_PACK, value);
                    break;
                case "waiterDeliver":
                    AutomationConfig.waiterDeliver = value;
                    safeSetBoolean(AutomationConfig.WAITER_DELIVER, value);
                    break;
                case "autoWash":
                    AutomationConfig.autoWash = value;
                    safeSetBoolean(AutomationConfig.AUTO_WASH, value);
                    break;
                case "levelBasedProgression":
                    GameplayConfig.levelBasedProgression = value;
                    safeSetBoolean(GameplayConfig.LEVEL_BASED_PROGRESSION, value);
                    break;
            }
            ctx.getSource().sendSuccess(() -> Component.literal("§a已设置 " + key + " = " + value), false);
            return 1;
        } catch (Exception e) {
            MaidRestaurantBusiness.LOGGER.error("CommandHandler.setBool 执行失败, key=" + key, e);
            ctx.getSource().sendFailure(Component.literal("命令执行失败: " + e.getMessage()));
            return 0;
        }
    }

    private static int setPriority(CommandContext<CommandSourceStack> ctx, GameplayConfig.PriorityMode mode) {
        try {
            GameplayConfig.priorityMode = mode;
            ctx.getSource().sendSuccess(() -> Component.literal("§a已设置优先级 = " + mode), false);
            return 1;
        } catch (Exception e) {
            MaidRestaurantBusiness.LOGGER.error("CommandHandler.setPriority 执行失败", e);
            ctx.getSource().sendFailure(Component.literal("命令执行失败: " + e.getMessage()));
            return 0;
        }
    }

    private static int setInt(CommandContext<CommandSourceStack> ctx, String key) {
        try {
            int value = IntegerArgumentType.getInteger(ctx, "value");
            switch (key) {
                case "maxPendingOrders":
                    GameplayConfig.maxPendingOrders = value;
                    safeSetInt(GameplayConfig.MAX_PENDING_ORDERS, value);
                    break;
                case "searchRange":
                    PerformanceConfig.searchRange = value;
                    safeSetInt(PerformanceConfig.SEARCH_RANGE, value);
                    break;
                case "acceptDelay":
                    GameplayConfig.acceptDelay = value;
                    safeSetInt(GameplayConfig.ACCEPT_DELAY, value);
                    break;
                case "minPlatesToWash":
                    GameplayConfig.minPlatesToWash = value;
                    safeSetInt(GameplayConfig.MIN_PLATES_TO_WASH, value);
                    break;
            }
            ctx.getSource().sendSuccess(() -> Component.literal("§a已设置 " + key + " = " + value), false);
            return 1;
        } catch (Exception e) {
            MaidRestaurantBusiness.LOGGER.error("CommandHandler.setInt 执行失败, key=" + key, e);
            ctx.getSource().sendFailure(Component.literal("命令执行失败: " + e.getMessage()));
            return 0;
        }
    }

    /** 调试：打印每台激活打单机的店名/执照匹配结果，以及订单缺什么、会展开成什么配方树。 */
    private static int showCookInfo(CommandContext<CommandSourceStack> ctx) {
        try {
            net.minecraft.server.level.ServerLevel level = ctx.getSource().getLevel();
            java.util.Set<net.minecraft.core.BlockPos> machines = ActivationCache.getActivatedMachines(level);
            if (machines.isEmpty()) {
                ctx.getSource().sendSuccess(() -> Component.literal("\u00a7e当前维度没有已激活的打单机"), false);
                return 0;
            }
            for (net.minecraft.core.BlockPos pos : machines) {
                String text = CookingDispatcher.describe(level, pos);
                ctx.getSource().sendSuccess(() -> Component.literal(
                        "\u00a7e=== " + pos.toShortString() + " ===\n\u00a7f" + text), false);
            }
            return 1;
        } catch (Throwable t) {
            ctx.getSource().sendFailure(Component.literal("cookinfo 失败: " + t));
            return 0;
        }
    }

    /** 整条流水线体检：归属 / 映射 / 闸门 / 请求池 / 候选筛选一次打完。 */
    /** 调试：清空本店烹饪请求池（清掉旧版本遗留的重复请求）。 */
    private static int clearCookRequests(CommandContext<CommandSourceStack> ctx) {
        try {
            net.minecraft.server.level.ServerLevel level = ctx.getSource().getLevel();
            java.util.Set<net.minecraft.core.BlockPos> machines = ActivationCache.getActivatedMachines(level);
            if (machines.isEmpty()) {
                ctx.getSource().sendSuccess(() -> Component.literal("\u00a7e当前维度没有已激活的打单机"), false);
                return 0;
            }
            for (net.minecraft.core.BlockPos pos : machines) {
                String text = CookingDispatcher.clearRequests(level, pos);
                ctx.getSource().sendSuccess(() -> Component.literal(
                        "\u00a7a" + pos.toShortString() + "：" + text), false);
            }
            return 1;
        } catch (Throwable t) {
            ctx.getSource().sendFailure(Component.literal("clearcook 失败: " + t));
            return 0;
        }
    }

    private static int showDiag(CommandContext<CommandSourceStack> ctx) {
        try {
            net.minecraft.server.level.ServerLevel level = ctx.getSource().getLevel();
            String text = PipelineDiagnostics.describe(level);
            ctx.getSource().sendSuccess(() -> Component.literal("\u00a7e" + text), false);
            return 1;
        } catch (Throwable t) {
            ctx.getSource().sendFailure(Component.literal("diag 失败: " + t));
            return 0;
        }
    }

    private static int reloadConfig(CommandContext<CommandSourceStack> ctx) {
        try {
            AutomationConfig.autoAccept = AutomationConfig.AUTO_ACCEPT.get();
            AutomationConfig.acceptDelivery = AutomationConfig.ACCEPT_DELIVERY.get();
            AutomationConfig.autoPack = AutomationConfig.AUTO_PACK.get();
            AutomationConfig.waiterDeliver = AutomationConfig.WAITER_DELIVER.get();
            AutomationConfig.autoWash = AutomationConfig.AUTO_WASH.get();
            GameplayConfig.priorityMode = GameplayConfig.PRIORITY_MODE.get();
            GameplayConfig.maxPendingOrders = GameplayConfig.MAX_PENDING_ORDERS.get();
            PerformanceConfig.searchRange = PerformanceConfig.SEARCH_RANGE.get();
            GameplayConfig.acceptDelay = GameplayConfig.ACCEPT_DELAY.get();
            GameplayConfig.minPlatesToWash = GameplayConfig.MIN_PLATES_TO_WASH.get();
            GameplayConfig.levelBasedProgression = GameplayConfig.LEVEL_BASED_PROGRESSION.get();
            ctx.getSource().sendSuccess(() -> Component.literal("§a配置已从文件重新加载"), false);
            return 1;
        } catch (Exception e) {
            MaidRestaurantBusiness.LOGGER.error("CommandHandler.reloadConfig 执行失败", e);
            ctx.getSource().sendFailure(Component.literal("命令执行失败: " + e.getMessage()));
            return 0;
        }
    }
}
