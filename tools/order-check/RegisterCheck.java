package com.icewolf.otcplus.cash;

import java.util.UUID;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.BlockPos;
import com.icewolf.maidrestaurant.business.core.CashRegisterBridge;

// Uses OtcPlus's actual dev ledger. Only the world, shop lookup and currency are simulated.
public class RegisterCheck {
    static final Ledger ledger = new Ledger();
    static final UUID boss = UUID.randomUUID(), staff = UUID.randomUUID();
    static final Ledger.Shop shop = ledger.new Shop(10001, boss);

    public static boolean receipt(ServerLevel world, CompoundTag tag, int amount, boolean maid) {
        if (tag.getInt("order_machine.id") != shop.id || shop.terminal == null) return false;
        shop.receive("otc", amount, maid, tag.getString("OrderId"), tag.getInt("Prestige"));
        return true;
    }

    public static void main(String[] args) throws Exception {
        var signature = new Class<?>[]{ServerLevel.class,CompoundTag.class,int.class,boolean.class};
        var submit = CashRegisterBridge.class.getDeclaredMethod("submit", java.lang.reflect.Method.class,
                ServerLevel.class,int.class,String.class,int.class,int.class);
        submit.setAccessible(true);
        var api=RegisterCheck.class.getMethod("receipt",signature);
        assert !(boolean)submit.invoke(null,api,null,10001,"unbound",60,0);
        assert shop.attach(BlockPos.ZERO);
        for(int i=0;i<4;i++)assert shop.reserve(5);
        shop.apply(staff,"Waiter");
        shop.manage(boss, staff.toString(), 101);
        for(int i=0;i<6;i++)shop.manage(boss,staff.toString(),5);
        assert (boolean)submit.invoke(null,api,null,10001,"jiuhu",60,0);
        assert shop.lastSale==60 && shop.customerTip==0 && shop.maidTip==0;
        assert shop.fund.balance("otc")==1200 && shop.people.get(boss).balance("otc")==3000;
        assert shop.people.get(staff).balance("otc")==1800;
        assert (boolean)submit.invoke(null,api,null,10001,"menu",120,20);
        assert shop.lastSale==120 && shop.customerTip==20 && shop.maidTip==0;
        assert (boolean)submit.invoke(null,api,null,10001,"partial",51,0);
        assert shop.lastSale==51 && shop.customerTip==0 && shop.maidTip==0;
        assert shop.turnover.get("otc")==231L && shop.orders.get("otc")==3L;
        assert shop.fund.balance("otc")==4620 && shop.people.get(boss).balance("otc")==11550;
        assert shop.people.get(staff).balance("otc")==6930;
        System.out.println("Real OtcPlus ledger: 231 = owner 115.50 + staff 69.30 + fund 46.20, 3 receipts");
    }
}
