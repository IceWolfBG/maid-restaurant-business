    /**
     * 每 tick 入口。节奏<b>完全</b>交给 {@code BusinessManager}（10 tick 一轮），这里只做
     * 「同一 gameTime 去重」，防止被多个入口重复调用时重复派发。
     *
     * <p><b>历史坑</b>：这里曾经用 {@code now - last < PASS_INTERVAL} 做第二道节流。它和
     * BusinessManager 的 10 tick 节流叠加后，只要两个时钟（tickCounter / level.getGameTime）
     * 存在 1 tick 偏差，每一轮都会判定「间隔不足 10」而永久跳过——表现为
     * <b>归属、开关、解锁全部正常，请求池永远 0 条，日志一行没有</b>。
     */
    public static void tick(ServerLevel level, BusinessManager manager) {
        if (level == null) {
            return;
        }
        String dim = level.dimension().location().toString();
        long now = level.getGameTime();
        Long last = LAST_PASS.get(dim);
        if (last != null && now <= last) {
            return;
        }
        LAST_PASS.put(dim, now);
        ++RUNS;
        LAST_RUN_TICK.put(dim, now);
        try {
            cleanup(level);
            for (BlockPos machine : ActivationCache.getActivatedMachines(level)) {
                try {
                    // 打单机不营业就不会生成顾客订单，先保活（可用 automation.keepMachineOpen 关掉）
                    ensureMachineOpen(level, machine);

                    // ① 营业中的顾客订单：只认「操作台槽 0 里的订单」。
                    //    打单机内部的订单由 OrderFetchBridge 搬进操作台，这里不直接下厨——
                    //    否则同一张单会被两条链路同时处理，成品也没有出餐台可落。
                    if (AutomationConfig.autoAccept
                            && MaidUtils.isScheduleBoardEnabled(level, machine, MaidUtils.SCHED_AUTO_COOKING)
                            && ProgressionManager.isCookAndPrepUnlocked(level, machine)) {
                        publishForCounters(level, machine);
                    }

                    // ② 挂单夹（玩家挂的预约单）：走预烹饪闸门，成品直接进冰箱
                    publishForClips(level, machine);
                } catch (Throwable t) {
                    MaidRestaurantBusiness.LOGGER.warn("[烹饪派发] 打单机 {} 处理异常", machine, t);
                }
            }
            syncServingZones(level);
        } catch (Throwable t) {
            MaidRestaurantBusiness.LOGGER.error("[烹饪派发] tick 异常", t);
        }
    }

    // ==================== 打单机营业保活 ====================

    /**
     * OTC 的 {@code active} 是它自己的营业开关：关着时 {@code tick()} 直接 return，
     * 既不刷新顾客订单也不生成到店顾客。本店已经启用自动化时把它拉回营业状态，
     * 否则整条链路会「静默停摆」——表现为主厨完全没活干、日志一行没有。
     */
    private static void ensureMachineOpen(ServerLevel level, BlockPos machine) {
        BlockEntity be = level.getBlockEntity(machine);
        if (!(be instanceof OrderMachineBlockEntity)) {
            return;
        }
        if (isMachineActive(be) || !AutomationConfig.keepMachineOpen) {
            return;
        }
        if (activateMachine(level, machine, be)) {
            verdict(machine, "打单机原本停业，已代为开启营业（否则不会生成顾客订单）");
            MaidRestaurantBusiness.LOGGER.info("[烹饪派发] 打单机 {} 处于停业状态，已按 automation.keepMachineOpen 代为开启", machine);
        }
    }

    // ==================== 顾客订单：只认操作台 ====================

    /**
     * 处理<b>打单机 24 格内、归属本店的出餐台</b>上的订单（操作台槽 0）。
     *
     * <p>一张操作台只会被「离它最近的已激活打单机」处理一次：多台打单机的 24 格往往互相重叠，
     * 不去重就会对同一张单重复发请求。
     *
     * <p>成品落点就是<b>这张操作台自身</b>（OTC 打包时就从这里取），所以同时把厨师备餐区临时指向它。
     */
    private static void publishForCounters(ServerLevel level, BlockPos machine) {
        Scope scope = resolveScope(level, machine);
        RestaurantKey key = scope.key;
        if (key == null) {
            verdict(machine, "无匹配厨师执照：" + scope.reason);
            rejectOnce(level, machine, "找不到与本机店名一致的厨师执照，无法确定餐厅归属");
            return;
        }
        OrderBridge.NearbyStations stations = OrderBridge.scanStationsAround(level, machine);
        if (stations.counters.isEmpty()) {
            verdict(machine, "24 格内没有操作台，顾客订单无处落台");
            return;
        }
        long now = level.getGameTime();
        Map<String, Integer> available = null;
        KitchenStock.Snapshot stock = null;
        int published = 0;
        int orders = 0;
        for (BlockPos counter : stations.counters) {
            if (published >= MAX_REQUESTS_PER_MACHINE) {
                break;
            }
            if (!ownsStation(level, counter, machine)) {
                continue;
            }
            BlockEntity be = level.getBlockEntity(counter);
            if (!(be instanceof cn.breezeth.ordertocook.block.entity.TakeoutBoxBlockEntity box)) {
                continue;
            }
            NonNullList<ItemStack> items = box.getItems();
            if (items == null || items.size() <= OtcStorages.ORDER_SLOT) {
                continue;
            }
            ItemStack order = items.get(OtcStorages.ORDER_SLOT);
            if (order.isEmpty() || !(order.getItem() instanceof OrderItem)) {
                continue;
            }
            ++orders;
            String ledgerKey = counterLedgerKey(counter);
            Entry existing = LEDGER.get(ledgerKey);
            if (existing != null && (existing.blockedUntil > now || !existing.requests.isEmpty())) {
                continue;
            }
            CompoundTag nbt = stackTag(order);
            if (nbt == null || !nbt.contains("FoodList")) {
                continue;
            }
            if (available == null) {
                available = OrderBridge.availableFoodCounts(level, machine);
                stock = KitchenStock.of(level, machine);
            }
            Entry entry = new Entry(counter, OtcStorages.ORDER_SLOT, key, nbt.getLong("ExpiryTick"), now);
            published += fillRequests(level, counter, key, counter, nbt.getCompound("FoodList"), available,
                    entry, published, stock, scope.cook);
            if (!entry.requests.isEmpty()) {
                LEDGER.put(ledgerKey, entry);
            }
        }
        if (orders == 0) {
            verdict(machine, "24 格内操作台都没有待做的顾客订单（订单还没搬上台？）");
        } else if (published > 0) {
            verdict(machine, "已为操作台订单派发 " + published + " 条烹饪请求（落点=对应操作台）");
        } else {
            verdict(machine, "操作台订单已齐备 / 无可用配方，本轮没有缺口");
        }
    }

    // ==================== 挂单夹（预烹饪） ====================

    /**
     * 挂单夹上的预约单：<b>成品不进操作台，直接进冰箱</b>。
     *
     * <p>三条硬性前提（缺一不发）：
     * <ol>
     *   <li>排班表允许「自动预烹饪」，且打单机已达到预烹饪解锁等级；</li>
     *   <li>挂单夹在该打单机 24 格内（{@link OrderBridge#scanStationsAround} 的口径）；</li>
     *   <li>该打单机 24 格内<b>至少有一台冰箱</b>，否则做好的菜没地方放。</li>
     * </ol>
     */
    private static void publishForClips(ServerLevel level, BlockPos machine) {
        if (!AutomationConfig.autoPreCooking) {
            return;
        }
        OrderBridge.NearbyStations stations = OrderBridge.scanStationsAround(level, machine);
        if (stations.clips.isEmpty()) {
            return;
        }
        if (!MaidUtils.isScheduleBoardEnabled(level, machine, MaidUtils.SCHED_AUTO_PRE_COOKING)) {
            return;
        }
        if (!ProgressionManager.isAutoPreCookingUnlocked(level, machine)) {
            verdict(machine, "挂单夹预烹饪未解锁（打单机等级不足）");
            return;
        }
        BlockPos fridge = stations.nearestFridge(machine);
        if (fridge == null) {
            verdict(machine, "挂单夹预烹饪需要 24 格内有冰箱，未找到");
            rejectOnce(level, machine, "24 格内没有冰箱，挂单夹预烹饪跳过");
            return;
        }
        Scope scope = resolveScope(level, machine);
        RestaurantKey key = scope.key;
        if (key == null) {
            return;
        }
        long now = level.getGameTime();
        Map<String, Integer> available = null;
        KitchenStock.Snapshot stock = null;
        int published = 0;
        for (BlockPos clipPos : stations.clips) {
            if (published >= MAX_REQUESTS_PER_MACHINE) {
                break;
            }
            if (!ownsStation(level, clipPos, machine)) {
                continue;
            }
            try {
                BlockEntity be = level.getBlockEntity(clipPos);
                if (!(be instanceof OrderClipBlockEntity clip)) {
                    continue;
                }
                ItemStack order = clip.content();
                if (order.isEmpty()) {
                    continue;
                }
                CompoundTag nbt = stackTag(order);
                if (nbt == null || !nbt.contains("FoodList")) {
                    continue;
                }
                String ledgerKey = clipLedgerKey(clipPos);
                Entry existing = LEDGER.get(ledgerKey);
                if (existing != null && (existing.blockedUntil > now || !existing.requests.isEmpty())) {
                    continue;
                }
                if (available == null) {
                    available = OrderBridge.availableFoodCounts(level, machine);
                    stock = KitchenStock.of(level, machine);
                }
                Entry entry = new Entry(clipPos, 0, key, nbt.getLong("ExpiryTick"), now);
                published += fillRequests(level, clipPos, key, fridge, nbt.getCompound("FoodList"), available,
                        entry, published, stock, scope.cook);
                if (!entry.requests.isEmpty()) {
                    LEDGER.put(ledgerKey, entry);
                }
            } catch (Throwable t) {
                MaidRestaurantBusiness.LOGGER.warn("[烹饪派发] 挂单夹 {} 处理异常", clipPos, t);
            }
        }
        if (published > 0) {
            verdict(machine, "已为挂单夹预烹饪派发 " + published + " 条请求（落点=冰箱 " + fridge + "）");
        }
    }

    /** 该站点（操作台/挂单夹）是否归属这台打单机：取距离最近的已激活打单机。 */
    private static boolean ownsStation(ServerLevel level, BlockPos pos, BlockPos machine) {
        BlockPos owner = OrderBridge.nearestActivatedMachine(level, pos, 0);
        return owner == null || owner.equals(machine);
    }

    /** 取订单物品的 NBT（空物品返回 null）。 */
    private static CompoundTag stackTag(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        return stack.getTag();
    }
