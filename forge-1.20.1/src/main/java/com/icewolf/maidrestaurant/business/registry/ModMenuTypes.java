package com.icewolf.maidrestaurant.business.registry;

import com.icewolf.maidrestaurant.business.menu.JiuhuStationMenu;
import com.icewolf.maidrestaurant.business.menu.RecipeManageMenu;
import com.icewolf.maidrestaurant.business.menu.ScheduleBoardMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraftforge.common.extensions.IForgeMenuType;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.IForgeRegistry;
import net.minecraftforge.registries.RegistryObject;

public class ModMenuTypes {
    public static final DeferredRegister<MenuType<?>> MENU_TYPES = DeferredRegister.create((IForgeRegistry)ForgeRegistries.MENU_TYPES, (String)"maid_restaurant_business");
    public static final RegistryObject<MenuType<ScheduleBoardMenu>> SCHEDULE_BOARD = MENU_TYPES.register("schedule_board", () -> IForgeMenuType.create(ScheduleBoardMenu::new));
    public static final RegistryObject<MenuType<JiuhuStationMenu>> JIUHU_STATION = MENU_TYPES.register("jiuhu_station", () -> IForgeMenuType.create(JiuhuStationMenu::new));
    public static final RegistryObject<MenuType<RecipeManageMenu>> RECIPE_MANAGE = MENU_TYPES.register("recipe_manage", () -> IForgeMenuType.create(RecipeManageMenu::new));

    public static void register(IEventBus eventBus) {
        MENU_TYPES.register(eventBus);
    }
}
