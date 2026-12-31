package com.icewolf.maidrestaurant.business;

import com.icewolf.maidrestaurant.business.config.AutomationConfig;
import com.icewolf.maidrestaurant.business.config.GameplayConfig;
import com.icewolf.maidrestaurant.business.config.MenuConfig;
import com.icewolf.maidrestaurant.business.config.PerformanceConfig;
import com.icewolf.maidrestaurant.business.config.TaskSafetyConfig;
import com.icewolf.maidrestaurant.business.config.TakeoutConfig;
import com.icewolf.maidrestaurant.business.core.ActivationCache;
import com.icewolf.maidrestaurant.business.core.BusinessManager;
import com.icewolf.maidrestaurant.business.core.GuideGift;
import com.icewolf.maidrestaurant.business.core.MaidUtils;
import com.icewolf.maidrestaurant.business.core.RuntimeState;
import com.icewolf.maidrestaurant.business.core.OrderBridge;
import com.icewolf.maidrestaurant.business.core.TaskManager;
import com.icewolf.maidrestaurant.business.network.ModMessages;
import com.icewolf.maidrestaurant.business.registry.ModBlockEntities;
import com.icewolf.maidrestaurant.business.registry.ModBlocks;
import com.icewolf.maidrestaurant.business.registry.ModCreativeTabs;
import com.icewolf.maidrestaurant.business.registry.ModItems;
import com.icewolf.maidrestaurant.business.registry.ModMenuTypes;
import com.icewolf.maidrestaurant.business.registry.ModSounds;
import net.minecraft.server.level.ServerLevel;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.EntityLeaveLevelEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.event.server.ServerStartingEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.IConfigSpec;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

@Mod(value="maid_restaurant_business")
public class MaidRestaurantBusiness {
    public static final String MOD_ID = "maid_restaurant_business";
    public static final Logger LOGGER = LogManager.getLogger((String)"MaidRestaurantBusiness");
    private static BusinessManager manager;

    public MaidRestaurantBusiness() {
        IEventBus modEventBus = FMLJavaModLoadingContext.get().getModEventBus();
        ModItems.register(modEventBus);
        ModBlocks.register(modEventBus);
        ModBlockEntities.register(modEventBus);
        ModMenuTypes.register(modEventBus);
        ModCreativeTabs.register(modEventBus);
        ModSounds.register(modEventBus);
        ModMessages.register();
        // 营业中的所有配置统一收纳到 config/maid_restaurant_business/ 子文件夹，避免 config 根目录杂乱
        // 自动化功能开关
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, (IConfigSpec)AutomationConfig.SPEC, "maid_restaurant_business/automation.toml");
        // 玩法与成长（等级解锁/订单调度/收益加成/洗碗阈值/气泡冷却）
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, (IConfigSpec)GameplayConfig.SPEC, "maid_restaurant_business/gameplay.toml");
        // 扫描范围与性能调试
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, (IConfigSpec)PerformanceConfig.SPEC, "maid_restaurant_business/performance.toml");
        // 任务安全与超时保护配置
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, (IConfigSpec)TaskSafetyConfig.SPEC, "maid_restaurant_business/safety.toml");
        // 酒狐速递站（外卖配送）配置
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, (IConfigSpec)TakeoutConfig.SPEC, "maid_restaurant_business/takeout.toml");
        // 菜单背景图上传权限配置
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, (IConfigSpec)MenuConfig.SPEC, "maid_restaurant_business/menu.toml");
        // 把 OTC 操作台 / 冰箱接入女仆餐厅 0.5.x 的存储体系：
        // 厨师才能把菜直接落进出单操作台，也才能从冰箱取食材。
        com.icewolf.maidrestaurant.business.core.OtcStorages.register();
        MinecraftForge.EVENT_BUS.register(this);
    }

    /** 开局送一本《经营指南》：每个存档、每个玩家一次（标记写在玩家持久化数据里）。 */
    @SubscribeEvent
    public void onPlayerLoggedIn(net.minecraftforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof net.minecraft.server.level.ServerPlayer sp) {
            GuideGift.giveIfNeeded(sp);
        }
    }

    @SubscribeEvent
    public void onServerStarting(ServerStartingEvent event) {
        // 先重置上一存档残留的单例与 static 运行时态，再新建管理器（构造内会懒汉创建全新 TaskManager）
        RuntimeState.onServerStarting();
        manager = new BusinessManager(event.getServer());
    }

    @SubscribeEvent
    public void onLevelLoad(LevelEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel serverLevel) {
            ActivationCache.initLevel(serverLevel);
        }
    }

    @SubscribeEvent
    public void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel serverLevel) {
            ActivationCache.clearLevel(serverLevel);
            // 该维度的检索缓存（女仆/操作台/脏盘…）随世界卸载一起丢弃，重载后按新方块位置重建
            TaskManager.getInstance().clearLevel(serverLevel);
            // 激活播报账本 / 订单刷新时间 / 局部扫描缓存同样按维度丢弃，
            // 否则维度重载后账本记着旧状态，会把真正的状态变化当成「没变」吞掉
            OrderBridge.clearLevel(serverLevel);
        }
    }

    @SubscribeEvent
    public void onEntityLeaveLevel(EntityLeaveLevelEvent event) {
        if (event.getLevel() instanceof ServerLevel && event.getEntity() instanceof EntityMaid maid) {
            MaidUtils.onMaidLeaveLevel(maid);
        }
    }

    /**
     * 本体请求池变更（入池/认领/提交/取消/cleanup）的即时回调：立刻顶 / 立刻还备餐区，
     * 不再依赖 10 tick 轮询，避免请求切换瞬间读到被顶过的备餐区。
     */
    @SubscribeEvent
    public void onRestaurantOrdersChanged(com.mastermarisa.maid_restaurant.core.request.RestaurantOrdersChangedEvent event) {
        try {
            com.icewolf.maidrestaurant.business.core.CookingDispatcher.onOrdersChanged(event.getLevel());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 女仆进入世界（含读档/区块加载）时修两件事：
     * ① 「退出时残留的临时备餐区」按执照还原（不需要全维度扫描所有女仆）；
     * ② 若退出时洗碗任务被中断，从 PersistentData 恢复该女仆的洗碗流程。
     */
    @SubscribeEvent
    public void onEntityJoinLevel(net.minecraftforge.event.entity.EntityJoinLevelEvent event) {
        if (event.getEntity() instanceof EntityMaid maid && !event.getLevel().isClientSide()) {
            try {
                if (com.icewolf.maidrestaurant.business.core.OtcStorages.hasStaleServingZone(maid)) {
                    com.icewolf.maidrestaurant.business.core.MaidRestaurantCompat.syncZonesFromLicense(maid);
                }
            } catch (Throwable ignored) {
            }
            try {
                com.icewolf.maidrestaurant.business.core.DishwashingBridge.restoreOnJoin(maid);
            } catch (Throwable ignored) {
            }
        }
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        manager = null;
    }

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END && manager != null) {
            manager.tick(event.getServer());
        }
    }

    public static BusinessManager getManager() {
        return manager;
    }
}
