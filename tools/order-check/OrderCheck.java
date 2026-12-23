package com.icewolf.maidrestaurant.business.core;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
public class OrderCheck {
    static CompoundTag ticket;
    static int credits;
    public static boolean register(net.minecraft.server.level.ServerLevel level, CompoundTag order, int coins, boolean maid) {
        if (order.getInt("order_machine.id") != 10001) return false;
        assert !maid;
        ticket = order;
        credits += coins;
        return true;
    }

    static void checkCash() throws Exception {
        var api = OrderCheck.class.getMethod("register", net.minecraft.server.level.ServerLevel.class,
                CompoundTag.class, int.class, boolean.class);
        assert !CashRegisterBridge.submit(null,null,10001,"dd01",100,0);
        assert !CashRegisterBridge.submit(api,null,10002,"dd02",100,0);
        assert !CashRegisterBridge.submit(api,null,0,"dd03",100,0);
        assert !CashRegisterBridge.submit(api,null,10001,"dd04",0,0);
        assert credits==0;
        assert CashRegisterBridge.submit(api,null,10001,"dd05",60,0);
        assert credits==60 && ticket.getInt("Prestige")==60 && ticket.getString("OrderId").equals("dd05");
        var escrow = new PlayerOrderEscrow();
        var buyer = java.util.UUID.randomUUID();
        String id="dd000006", dim="minecraft:the_nether", other=PlayerOrderEscrow.key(id,dim);
        escrow.createOrder(id,120,20,buyer,"A",123,"minecraft:overworld",900,10001);
        escrow.createOrder(id,101,10,buyer,"A",123,dim,900,10002);
        escrow.createOrder("old",37,0,buyer,"A",456,"minecraft:overworld",900);
        assert !escrow.canUnpack(id,50);
        escrow.markPacked(id);
        escrow.markPacked(other);
        CompoundTag state=new CompoundTag();
        var saver=java.util.Arrays.stream(PlayerOrderEscrow.class.getDeclaredMethods()).filter(m->m.getName().equals("save")).findFirst().orElseThrow();
        var loader=java.util.Arrays.stream(PlayerOrderEscrow.class.getDeclaredMethods()).filter(m->m.getName().equals("load")).findFirst().orElseThrow();
        loader.setAccessible(true);
        var params=saver.getParameterCount()==1?new Object[]{state}:new Object[]{state,null};
        saver.invoke(escrow,params);
        escrow=(PlayerOrderEscrow)loader.invoke(null,params);
        assert escrow.canUnpack(id,899) && !escrow.canUnpack(id,900);
        var full=escrow.settle(id);
        assert full.machineId==10001 && escrow.settle(id)==null && !escrow.canUnpack(id,0);
        assert CashRegisterBridge.submit(api,null,full.machineId,id,full.amount,full.tipAmount);
        assert credits==180 && ticket.getInt("Prestige")==100;
        var partial=escrow.settle(other);
        assert partial.machineId==10002 && partial.refundAmount()==50;
        assert PlayerOrderEscrow.number(other).equals(id);
        assert CashRegisterBridge.submit(api,null,10001,id,partial.amount-partial.refundAmount(),0);
        assert credits==231 && ticket.getInt("Prestige")==51;
        var unpaid=escrow.settle("old");
        assert unpaid.refundAmount()==37 && unpaid.machineId==0;
        escrow.createOrder(id,140,0,buyer,"A",456,dim,900,10002);
        saver.invoke(escrow,params);
        assert state.getCompound("entries").contains(id) && !state.getCompound("entries").contains(other);
        escrow=(PlayerOrderEscrow)loader.invoke(null,params);
        assert escrow.settle(other).machineId==10002 && escrow.settle(id)==null;
        System.out.println("Till routing, offline escrow reload, same-ID shops, tips, refunds and double settlement passed");
    }
    static void checkTraining(boolean linked) throws Exception {
        for (int rank = 0; rank <= 5; rank++) {
            int saved = 0;
            for (int roll = 0; roll < 100; roll++) if (MaidTraining.saves(rank, roll)) saved++;
            assert saved == rank * 5;
            assert Math.abs(MaidTraining.workSpeed(0.4f, rank) - (0.4 + rank * 0.02)) < 1e-6;
            for (double base : new double[]{0.15, 0.20, 0.30})
                assert Math.abs(MaidTraining.tipChance(base, rank) - (base + 0.03 * rank)) < 1e-8;
        }
        Object counter = new Object(), guest = new Object();
        assert !MaidTraining.active(counter);
        if (!linked) {
            assert MaidTraining.during(counter, () -> !MaidTraining.active(counter));
            return;
        }
        var api = Class.forName("com.icewolf.otcplus.review.MaidUpgrades");
        var active = api.getMethod("active", Object.class);
        assert MaidTraining.during(counter, () -> {
            try {
                assert (boolean) active.invoke(null, counter) && !(boolean) active.invoke(null, guest);
                MaidTraining.during(guest, () -> {
                    assert !MaidTraining.active(counter) && MaidTraining.active(guest);
                    throw new IllegalStateException("aborted");
                });
                throw new AssertionError();
            } catch (IllegalStateException expected) {
                assert "aborted".equals(expected.getMessage());
            } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
            return MaidTraining.active(counter);
        });
        assert !(boolean) active.invoke(null, counter) && !(boolean) active.invoke(null, guest);
        System.out.println("Maid training scope, failure cleanup, speed, tips and packaging passed");
    }

    public static void main(String[] args) throws Exception {
        checkTraining(args.length > 1);
        assert OrderCheck.class.desiredAssertionStatus();
        checkCash();
        if (args.length > 1) {
            assert CashRegisterBridge.findReceipt().getReturnType()==boolean.class;
            String root = "com.icewolf.otcplus.review.";
            var cls = OrderCheck.class.getClassLoader();
            var store = Class.forName(root+"ReviewData", false, cls);
            store.getDeclaredMethod("get", net.minecraft.server.level.ServerLevel.class).setAccessible(true);
            var book = store.getDeclaredField("book").getType();
            var lookup = book.getDeclaredMethod("order", String.class);
            var guest = book.getDeclaredMethod("guest", java.util.UUID.class);
            assert lookup.getReturnType() == guest.getReturnType();
            var visit = lookup.getReturnType();
            assert visit.getDeclaredField("locked").getType() == int.class;
            var time = visit.getDeclaredField("time").getType();
            var clock = time.getConstructor(long.class,long.class,long.class,int.class,boolean.class)
                            .newInstance(0L,0L,36000L,1,false);
            var read = time.getMethod("percent",long.class);
            double initial=(double)read.invoke(clock,0L);
            double waiting=(double)read.invoke(clock,1400L);
            assert initial == 100 && waiting < 80;
            System.out.println("OtcPlus data lookup and ServiceTime.percent passed: "+initial+" -> "+waiting);
        }
        CompoundTag regular = new CompoundTag(), express = new CompoundTag();
        regular.putString("OrderId","dd999999");
        express.putString("OrderId","dd1000000");
        regular.putLong("ExpiryTick",6000L);
        express.putLong("ExpiryTick",7100L);
        regular.putInt("Prestige",12);
        express.putInt("Prestige",90);
        assert ServicePriority.score(1,regular,0,85,0) < ServicePriority.score(1,express,0,5,0);
        assert ServicePriority.score(2,regular,0,85,0) > ServicePriority.score(2,express,0,5,0);
        assert ServicePriority.score(3,regular,0,35,0) < ServicePriority.score(3,express,0,61,1);
        assert ServicePriority.score(4,regular,0,35,1) < ServicePriority.score(4,express,0,92,1);
        assert ServicePriority.score(4,regular,0,65,.9) < ServicePriority.score(4,express,0,65,.1);
        express.putLong("ExpiryTick",1200L);
        assert ServicePriority.score(4,regular,0,42,1) > ServicePriority.score(4,express,0,Double.NaN,0);
        assert ServicePriority.effective(4,false)==0 && ServicePriority.effective(3,false)==0;
        assert ServicePriority.effective(2,false)==2 && ServicePriority.effective(4,true)==4;
        assert ServicePriority.effective(-2,true)==0 && ServicePriority.effective(5,true)==0;
        System.out.println("Dispatch policy, deadline, progress and optional compatibility checks passed");
        CompoundTag ref = new CompoundTag();
        ref.putString("OrderId", "X-2");
        assert !OrderIdentity.matches(null, ref);
        assert !OrderIdentity.matches("", new CompoundTag());
        assert !OrderIdentity.matches("X-2", null);
        assert !OrderIdentity.matches("X-1", ref);
        assert OrderIdentity.cargo("X-2", ref, false);
        ref.putBoolean("PlayerPackage", true);
        assert OrderIdentity.cargo("X-2", ref, true);
        assert !OrderIdentity.cargo("X-2", ref, false);
        assert !OrderIdentity.cargo("X-1", ref, true);
        assert !OrderIdentity.liveDineIn(ref, 1, 88);
        ref.putLong("ExpiryTime", 89);
        assert OrderIdentity.liveDineIn(ref, 1, 88);
        assert !OrderIdentity.liveDineIn(ref, 1, 89);
        ref.putLong("ExpiryTick", 100);
        assert OrderIdentity.liveDineIn(ref, 99, 90);
        assert !OrderIdentity.liveDineIn(ref, 100, 80);
        ref.put("delivery_pos",new CompoundTag());
        assert !OrderIdentity.liveDineIn(ref, 1, 1);
        System.out.println("Order identity, parcel separation and expiry checks passed");
        PlayerRefunds accounts = new PlayerRefunds();
        var uuid = java.util.UUID.randomUUID();
        assert !accounts.queueDelivery(null, 6);
        assert !accounts.queueDelivery(uuid, 0);
        assert accounts.queueDelivery(uuid, 99);
        assert accounts.queueDelivery(uuid, 72);
        assert !accounts.queueDelivery(uuid, Integer.MAX_VALUE);
        CompoundTag save = new CompoundTag();
        var saver = java.util.Arrays.stream(PlayerRefunds.class.getDeclaredMethods()).filter(m->m.getName().equals("save")).findFirst().orElseThrow();
        var loader = java.util.Arrays.stream(PlayerRefunds.class.getDeclaredMethods()).filter(m->m.getName().equals("load")).findFirst().orElseThrow();
        loader.setAccessible(true);
        var params = saver.getParameterCount()==1 ? new Object[] {save} : new Object[] {save, null};
        saver.invoke(accounts, params);
        assert save.getCompound("pending").getInt(uuid.toString())==171;
        PlayerRefunds restored=(PlayerRefunds)loader.invoke(null, params);
        assert restored.queueDelivery(uuid, 7);
        saver.invoke(restored, params);
        assert save.getCompound("pending").getInt(uuid.toString())==178;
        System.out.println("Offline income save and reload checks passed");
        BlockPos a=BlockPos.ZERO,b=new BlockPos(1,2,3),clip=new BlockPos(3,2,1);
        assert DeliveryDistance.station(null,b,31,43)==70;
        assert DeliveryDistance.machine(null,b,31,43)==50;
        assert DeliveryDistance.machine(null,a,120000,160000)==200000;
        if(args[0].startsWith("neo")) {
            for (int i=0;i<480;i++){
                var station = new BlockPos(17000000+i,64,21000000+i);
                assert DeliveryDistance.station(null,station,130-i,20+i)==70;
                assert DeliveryDistance.machine(null,station,130-i,20+i)==50;
            }
        }
        System.out.println("Delivery distance checks passed: "+args[0]);
        CompoundTag cook=new CompoundTag(),waiter=new CompoundTag(),bell=new CompoundTag();
        cook.putLong("BusinessFetchMachine",1);
        cook.putLong("BusinessFetchCounter",a.asLong());
        cook.putLong("BusinessFetchClip",clip.asLong());
        var first=new OrderSlots();
        first.include(cook);
        assert !first.available(a) && first.available(clip) && first.available(b);
        waiter.putUUID("BusinessGreetNpc",java.util.UUID.randomUUID());
        waiter.putLong("BusinessGreetCounter",b.asLong());
        first.include(waiter);
        assert !first.available(b) && first.available(clip);
        waiter.putLong("BusinessGreetClip",clip.asLong());
        var second=new OrderSlots();
        second.include(waiter);
        assert !second.available(clip) && second.available(b);
        cook.putBoolean("BusinessFetchToClip",true);
        var third=new OrderSlots();
        third.include(cook);
        assert third.available(a) && !third.available(clip);
        bell.putLong("BusinessBellMachine",7);
        bell.putLong("BusinessBellTarget",b.asLong());
        bell.putInt("BusinessBellStage",1);
        third.include(bell);
        assert third.available(b);
        bell.putInt("BusinessBellStage",2);
        third.include(bell);
        assert !third.available(b);
        cook.remove("BusinessFetchMachine");
        waiter.remove("BusinessGreetNpc");
        bell.remove("BusinessBellMachine");
        var cleared=new OrderSlots();
        cleared.include(cook); cleared.include(waiter);cleared.include(bell);
        assert cleared.available(a) && cleared.available(b) && cleared.available(clip);
        System.out.println("Concurrent counter/clip reservations, source clip, player bell and resets passed");
    }
}
