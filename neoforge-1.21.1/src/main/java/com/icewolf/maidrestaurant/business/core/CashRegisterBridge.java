package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.OrderMachineBlockEntity;
import cn.breezeth.ordertocook.core.ModConstants;
import com.icewolf.maidrestaurant.business.util.Diag;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;

/** OtcPlus 1.2 owns currency selection, public funds, staff shares and the receipt display. */
public final class CashRegisterBridge {
    private CashRegisterBridge() {}

    private static final class OptionalApi {
        static final Method RECEIPT = resolve();
        private static Method resolve() {
            if (!net.neoforged.fml.ModList.get().isLoaded("otcplus")) return null;
            try {
                return findReceipt();
            } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
                Diag.warn("cash.compat", "OtcPlus 收款接口不可用，沿用原结算方式 {}", e.toString());
                return null;
            }
        }
    }

    static Method findReceipt() throws ReflectiveOperationException {
        Class<?> api = Class.forName("com.icewolf.otcplus.cash.Payments", false,
                CashRegisterBridge.class.getClassLoader());
        Method method = api.getMethod("receipt", ServerLevel.class, CompoundTag.class, int.class, boolean.class);
        if (!Modifier.isStatic(method.getModifiers()) || method.getReturnType() != boolean.class)
            throw new NoSuchMethodException("Unsupported Payments.receipt");
        return method;
    }

    public static boolean delivery(ServerLevel level, BlockPos machine, ItemStack bag, int net) {
        if (net <= 0 || OptionalApi.RECEIPT == null) return false;
        CompoundTag tag = com.icewolf.maidrestaurant.business.util.ItemStackUtils.getTag(bag);
        if (tag == null || tag.getBoolean(PlayerOrderManager.PLAYER_ORDER)
                || tag.getBoolean(PlayerOrderManager.PLAYER_PACKAGE)) return false;
        String dim = tag.getString(ModConstants.NBT_MACHINE_DIM);
        if (!dim.isEmpty() && !dim.equals(level.dimension().location().toString())) return false;
        int id = tag.getInt(ModConstants.NBT_MACHINE_ID);
        if (id <= 0 && tag.contains(ModConstants.NBT_MACHINE_POS))
            machine = BlockPos.of(tag.getLong(ModConstants.NBT_MACHINE_POS));
        return pay(level, machine, id, tag.getString(ModConstants.NBT_ORDER_ID), net, 0);
    }

    static boolean pay(ServerLevel level, BlockPos machine, int id, String orderId, int amount, int tip) {
        Method api = OptionalApi.RECEIPT;
        if (api == null || amount <= 0) return false;
        // Older escrows/bags have only the original position. Never guess the closest shop.
        if (id <= 0 && machine != null && level.hasChunkAt(machine)
                && level.getBlockEntity(machine) instanceof OrderMachineBlockEntity mbe) {
            id = mbe.getMachineId();
        }
        return submit(api, level, id, orderId, amount, tip);
    }

    static boolean submit(Method api, ServerLevel level, int id, String orderId, int amount, int tip) {
        if (api == null || id <= 0 || amount <= 0) return false;
        CompoundTag ticket = new CompoundTag();
        ticket.putInt(ModConstants.NBT_MACHINE_ID, id);
        ticket.putString(ModConstants.NBT_ORDER_ID, orderId);
        // Price already includes the buyer's tip. OtcPlus shows total - Prestige as customer tip.
        ticket.putInt(ModConstants.NBT_PRESTIGE, amount - (tip > 0 && tip < amount ? tip : 0));
        try {
            return (boolean)api.invoke(null, level, ticket, amount, false);
        } catch (InvocationTargetException e) {
            // A display refresh can throw after crediting. Never issue a second payout on an unknown result.
            Diag.error("收银机入账结果待核对，未重复发币：餐厅 {} 订单 {} 金额 {}", id, orderId, amount, e.getCause());
            return true;
        } catch (IllegalAccessException | IllegalArgumentException | LinkageError e) {
            Diag.warn("cash.invoke", "未能调用收银机，沿用原结算方式 {}", e.toString());
            return false;
        }
    }
}
