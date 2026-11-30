package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.block.entity.OrderMachineBlockEntity;
import cn.breezeth.ordertocook.block.entity.TakeoutBoxBlockEntity;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.config.AutomationConfig;
import com.mastermarisa.maid_restaurant.core.request.CookingRequest;
import com.mastermarisa.maid_restaurant.core.request.CookingRequestBus;
import com.mastermarisa.maid_restaurant.core.request.RequestPool;
import com.mastermarisa.maid_restaurant.data.restaurant.RestaurantKey;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.server.level.ServerLevel;

/**
 * 整条流水线的一次性体检（{@code /mrb diag}）。
 *
 * <p>用途：当玩家反馈「谁都不干活」时，用一段文本把每个环节的输入/输出都摆出来，
 * 直接看出是<b>归属</b>（店名/执照）、<b>映射</b>（操作台→打单机）、<b>闸门</b>（排班表开关/等级）、
 * <b>请求池</b> 还是 <b>候选筛选</b>（忙碌/半径/占用）出了问题，不用再靠猜。
 *
 * <p>只读，不改任何状态。
 */
public final class PipelineDiagnostics {

    private PipelineDiagnostics() {
    }

    public static String describe(ServerLevel level) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== 流水线诊断 ===\n");
        sb.append("开关: 自动接单=").append(AutomationConfig.autoAccept)
          .append(" 打包=").append(AutomationConfig.autoPack)
          .append(" 配送=").append(AutomationConfig.waiterDeliver)
          .append(" 洗碗=").append(AutomationConfig.autoWash)
          .append(" 预烹饪=").append(AutomationConfig.autoPreCooking)
          .append(" 维持营业=").append(AutomationConfig.keepMachineOpen).append('\n');

        java.util.Set<BlockPos> active = ActivationCache.getActivatedMachines(level);
        sb.append("已激活打单机: ").append(active.size()).append(" 台\n");
        sb.append(CookingDispatcher.runtimeStats()).append('\n');
        BusinessManager manager = com.icewolf.maidrestaurant.business.MaidRestaurantBusiness.getManager();
        Map<BlockPos, BlockPos> map = manager == null ? null : manager.getCounterToMachine(level);
        sb.append("操作台→打单机映射: ").append(map == null ? "(无管理器)" : map.size() + " 条").append('\n');
        sb.append("待配送餐盘操作台: ").append(TaskManager.getInstance().getCachedCountersWithPlates(level).size())
          .append(" 个，外卖袋操作台: ")
          .append(TaskManager.getInstance().getCachedCountersWithTakeoutBags(level).size()).append(" 个\n");

        for (BlockPos machine : active) {
            appendMachine(level, machine, map, sb);
        }
        return sb.toString();
    }

    private static void appendMachine(ServerLevel level, BlockPos machine, Map<BlockPos, BlockPos> map, StringBuilder sb) {
        sb.append("\n-- 打单机 ").append(machine.toShortString()).append(" --\n");
        BlockEntity be = level.getBlockEntity(machine);
        if (!(be instanceof OrderMachineBlockEntity)) {
            sb.append("  ⚠ 该坐标不是下单了打单机（激活集合陈旧）\n");
            return;
        }
        sb.append("  店名=").append(nz(RestaurantOwner.machineName(level, machine)))
          .append(" 店主=").append(nz(RestaurantOwner.machineOwnerName(level, machine)))
          .append(" 等级=").append(ProgressionManager.getRestaurantLevel(level, machine))
          .append(" 烹饪解锁=").append(ProgressionManager.isCookAndPrepUnlocked(level, machine))
          .append(" 预烹饪解锁=").append(ProgressionManager.isAutoPreCookingUnlocked(level, machine)).append('\n');
        // OTC 自己的营业开关：关着时它不会生成任何顾客订单，主厨自然没活干
        boolean machineOn = CookingDispatcher.isMachineActive(be);
        int orders = 0;
        try {
            var items = ((OrderMachineBlockEntity) be).getItems();
            if (items != null) {
                for (int slot = 0; slot < items.size(); ++slot) {
                    if (items.get(slot).getItem() instanceof cn.breezeth.ordertocook.item.OrderItem) {
                        ++orders;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        sb.append("  OTC营业开关=").append(machineOn ? "开启" : "⛔关闭（不会生成顾客订单！）")
          .append("  槽内顾客订单=").append(orders).append(" 张")
          .append("  菜单板菜品=").append(menuFoodCount(level, machine)).append(" 道\n");
        String dispatchVerdict = CookingDispatcher.verdictOf(level, machine);
        if (dispatchVerdict != null) {
            sb.append("  最近一次派发判定: ").append(dispatchVerdict).append('\n');
        }
        sb.append("  排班表: 自动烹饪=").append(MaidUtils.isScheduleBoardEnabled(level, machine, MaidUtils.SCHED_AUTO_COOKING))
          .append(" 自动打包=").append(MaidUtils.isScheduleBoardEnabled(level, machine, MaidUtils.SCHED_AUTO_PACKAGING))
          .append(" 自动配送=").append(MaidUtils.isScheduleBoardEnabled(level, machine, MaidUtils.SCHED_AUTO_DELIVERY))
          .append(" 自动预烹饪=").append(MaidUtils.isScheduleBoardEnabled(level, machine, MaidUtils.SCHED_AUTO_PRE_COOKING))
          .append('\n');

        CookingDispatcher.ScopeView scope = CookingDispatcher.scopeOf(level, machine);
        sb.append("  归属: ").append(scope.key == null ? "❌ " + nz(scope.reason) : "✅ " + scope.key.name())
          .append(" 代表主厨=").append(scope.cookName == null ? "(无)" : scope.cookName).append('\n');
        sb.append("  烹饪请求池: ").append(countRequests(level, scope.key)).append(" 条\n");
        appendRequests(sb, level, scope.key);

        OrderBridge.NearbyStations stations = OrderBridge.scanStationsAround(level, machine);
        sb.append("  附近: 操作台=").append(stations.counters.size())
          .append(" 冰箱=").append(stations.fridges.size())
          .append(" 挂单夹=").append(stations.clips.size()).append('\n');
        for (BlockPos counter : stations.counters) {
            sb.append("    · 操作台 ").append(counter.toShortString())
              .append(" 归属=").append(map == null || !map.containsKey(counter) ? "(未映射)" : map.get(counter).toShortString());
            BlockEntity cbe = level.getBlockEntity(counter);
            if (cbe instanceof TakeoutBoxBlockEntity box) {
                var items = box.getItems();
                ItemStack order = items == null || items.isEmpty() ? ItemStack.EMPTY : items.get(0);
                sb.append(" 槽0=").append(order.isEmpty() ? "空" : order.getItem().toString());
            } else {
                sb.append(" 槽0=(非操作台)");
            }
            BlockState above = level.getBlockState(counter.above());
            sb.append(" 上方=").append(above.isAir() ? "空气" : above.getBlock().toString()).append('\n');
        }

        sb.append("  附近女仆（半径 32）:\n");
        List<EntityMaid> maids = level.getEntitiesOfClass(EntityMaid.class,
                new net.minecraft.world.phys.AABB(machine).inflate(32.0));
        if (maids.isEmpty()) {
            sb.append("    （无）\n");
        }
        for (EntityMaid maid : maids) {
            String verdict = RestaurantOwner.scopeVerdict(level, maid, machine);
            sb.append("    · ").append(maid.getName().getString())
              .append(" 职业=").append(nz(MaidUtils.getTaskUid(maid)))
              .append(" 占用=").append(MaidUtils.isOccupied(maid))
              .append(" 有任务=").append(TaskManager.getInstance().hasMaidTask(maid.getUUID()))
              .append(" 半径内=").append(MaidUtils.isWithinMaidRange(maid, machine))
              .append(verdict == null ? " ✅" : " ❌" + verdict);
            if (MaidUtils.isCookMaid(maid)) {
                sb.append(" 主厨执照=").append(RestaurantOwner.chefKeyOf(level, maid) == null ? "无" : "有");
            }
            sb.append('\n');
        }
    }

    /**
     * 池里每条请求的明细：菜品×份数 / 本体进度 / 认领者。
     *
     * <p>玩家报「派了好几条但做不出来」时，看这段就能分清是
     * <b>没人认领</b>（认领=(未认领)）、<b>认领了但没开工</b>（进度=PENDING）、
     * 还是<b>已经在锅里</b>（COOKING/HOLDING_DISH）——分别对应「绑定/候选筛选」「找不到空闲厨具」「正常烹饪」。
     */
    private static void appendRequests(StringBuilder sb, ServerLevel level, RestaurantKey key) {
        if (key == null) {
            return;
        }
        try {
            CookingRequestBus bus = CookingRequestBus.getInstance(level);
            RequestPool<CookingRequest> pool = bus.pool(key.uuid());
            if (pool == null) {
                return;
            }
            for (Object raw : pool.getEntries()) {
                RequestPool.Entry entry = (RequestPool.Entry) raw;
                Object request = entry.getRequest();
                if (!(request instanceof CookingRequest cooking) || cooking.root == null) {
                    continue;
                }
                String item = "?";
                try {
                    if (cooking.root.getIngredient() != null && !cooking.root.getIngredient().isEmpty()) {
                        item = cooking.root.getIngredient().getItems()[0].getHoverName().getString();
                    }
                } catch (Throwable ignored) {
                }
                UUID owner = entry.getOwner();
                sb.append("    · ").append(item).append('×').append(cooking.root.getCount())
                  .append(" 进度=").append(cooking.root.getProgress())
                  .append(" 认领=").append(owner == null ? "(未认领)" : nameOf(level, owner))
                  .append('\n');
            }
        } catch (Throwable ignored) {
        }
    }

    private static String nameOf(ServerLevel level, UUID id) {
        try {
            var entity = level.getEntity(id);
            if (entity != null) {
                return entity.getName().getString();
            }
        } catch (Throwable ignored) {
        }
        String s = id.toString();
        return s.length() > 8 ? s.substring(0, 8) : s;
    }

    private static int countRequests(ServerLevel level, RestaurantKey key) {
        if (key == null) {
            return 0;
        }
        try {
            CookingRequestBus bus = CookingRequestBus.getInstance(level);
            RequestPool<CookingRequest> pool = bus.pool(key.uuid());
            if (pool == null) {
                return 0;
            }
            int n = 0;
            for (Object raw : pool.getEntries()) {
                RequestPool.Entry entry = (RequestPool.Entry) raw;
                UUID owner = entry.getOwner();
                n++;
                // 只数不判，认领情况交给 /mrb cookinfo 的“接管”计数
                if (owner == null) {
                    continue;
                }
            }
            return n;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** OTC 打单机当前能下的菜单菜品数（来自绑定菜单板）；拿不到返回 -1。 */
    private static int menuFoodCount(ServerLevel level, BlockPos machine) {
        try {
            java.lang.reflect.Method method = Class
                    .forName("cn.breezeth.ordertocook.block.entity.OrderMachineBlockEntity")
                    .getMethod("getMenuFoodsForMachine", ServerLevel.class, BlockPos.class);
            Object result = method.invoke(null, level, machine);
            return result instanceof java.util.List ? ((java.util.List<?>) result).size() : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String nz(String text) {
        return text == null || text.isEmpty() ? "(无)" : text;
    }
}
