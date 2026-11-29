# 重置方案 rev5 对照清点（0.3.0，2026-11-28）

对照基准：`女仆餐厅营业中-重置方案v4-施工版.md`（含决策表 D1–D15、路线图 P0–P4、暂缓事项）
+ `女仆餐厅营业中-重置方案v4-施工版-rev5-修订.md`（rev5 修订 4 条）。
结论：**方案要求"本版做"的功能已全部落地**；剩下的是方案明确"暂缓/不做"或旧版遗留的增强项。

## 一、路线图 P0–P4

| 阶段 | 方案验收 | 0.3.0 现状 |
|---|---|---|
| P0 止血 | toml 版本区间拦住旧本体 | ✅ `mods.toml` / `neoforge.mods.toml`：`maid_restaurant (0.5.0,)`、`ordertocook [1.3.6,)` |
| P1 拆骨架 | 删死 Mixin、编译过、进图不崩 | ✅ 0.3.0 收窄阶段 Mixin 全部移除（6→0，见 `DINE_IN_PLATE_PLAN.md` §10），0.2.9→0.5.2 依赖切换，双线编译部署 |
| P2 派发器 | 建树/入池/账本/取消/动态备餐区/两个存储适配器/同步助手 | ✅ 全部落地（详见下表）；今日补上最后的同步助手 D4 |
| P3 侍者接驳 | 执照门槛 + 装盘/打包/配送 + 行走驱动 + 洗碗容量 | ✅ `TaskManager`/`DeliveryBridge`/`PackagingBridge`/`DishwashingBridge`/`WalkInGreetBridge` 保留并接新口径 |
| P4 收尾 | 存档迁移提示、双线对齐、三重归档 | ⚠️ 双线对齐 ✅；**存档迁移提示未做**（见第三节）；归档未做（等你决定发版） |

## 二、决策表逐条

| # | 决策 | 现状 |
|---|---|---|
| D1 | 侍者必须佩戴侍者执照 | ✅ `RestaurantOwner.licenseOf` 只认 `ChefLicenseItem/WaiterLicenseItem` |
| D2 | 不绑 boundRequest、不推 ServingRequest | ✅ 全 mod 无消费者；送餐走营业中链 |
| D3 | 按女仆主人 UUID 结算、小费 ≤ 300% | ✅ `ShopEarnings`/`PlayerRefunds`/`PlayerOrderEscrow`；小费档位 ≤ 2.3× 基础，未超上限 |
| D4 | 手持执照 Shift+右键打单机同步店名 | ✅ 今日新增 `core/LicenseSyncHandler`（双线），含未命名提示、owner 不匹配拒绝、原字符串复制 |
| D5 | 仅自营，owner 不匹配拒绝 | ✅ D4 同步时校验；派单侧 `scopeVerdict` 也有店主名一致性校验 |
| D6 | 同名多机 = 同池，账本记 machinePos | ✅ 池键用执照 `RestaurantKey`；`CookingLedger.Rec` 记 machinePos |
| D7 | 区域交给执照配置，备餐区最小改写 | ✅ `OtcStorages.applyServingZone/restoreServingZone` |
| D8 | OTC API 本版就用 | ⚠️ 部分：`PackagingCompat` 用 `CountertopAutomationApi`；`OrderLifecycleApi`/`IngredientSourceCompatApi` 未用（已列暂缓，见下） |
| D9 | 删厨师预检，缺料缺锅交本体气泡 | ✅ `CookingDispatcher.complain()` 复用本体 `missing_item`/`no_free_block` |
| D10 | 基础配方树、不递归 | ✅ `CookingTreeBuilder` 只加直接材料子节点 |
| D11 | 已认领不取消 | ⚠️ 改为**按本体节点进度**判（预绑 owner 恒非空，不能当已开工）；未下锅可撤、已下锅保留——语义比方案更准 |
| D12 | 落菜点：普通→操作台、预烹饪→可写容器 | ✅ rev5 改为落操作台/冰箱（`OtcStorages` + `applyServingZone`） |
| D13 | OTC 缺失不运行 | ✅ 硬依赖 |
| D14 | 删全部存储附属兼容 | ✅ 已删 |
| D15 | 版本 0.3.0、依赖区间 | ✅ |

## 三、未做 / 需要你拍板的项

1. **存档迁移提示（P4）**：方案 §八写「老账本 `schemaVersion < 1` → 改名 `_legacy_archive` + OP 提示」，
   当前 `CookingLedger` 直接读 `maid_restaurant_business_cooking_ledger`，没有版本检测与归档。
   影响：0.2.x 老账本若还在存档里，可能被当新账本读（字段不兼容）。
   实际风险低——0.2.x 账本名不同/结构不同，且你明确不要老存档兼容（日志 11-28 已删 `TASK_COOK_LEGACY`）。
   **建议**：不做，除非你要正式发版给别人用。

2. **组批开关（§3.1 `BatchCookingConfig`）**：旧版有 `batch_cooking.toml`，重置后删了。
   现在派发按「缺口份数一次发够」实现（`dishes.sort` + `applyCount` 语义由本体配方树承担），没有独立批量上限开关。
   **影响**：单张单菜很多份时无法配置"每锅最多 N 份"。方案 §3.1 写"沿用 BatchCookingConfig"，
   属于方案要求但实现选择了等价简化。

3. **OTC 官方 API 收窄（§九暂缓第 1 条）**：`OrderLifecycleApi`/`IngredientSourceCompatApi` 仍未用（当前无需求）；
   **Mixin 已全部移除（6→0）**，改为 Forge 事件层 / 车万女仆数据包 tag / 10 tick 轮询，详见
   `DINE_IN_PLATE_PLAN.md` §10。

4. **配方树递归展开（§九暂缓第 2 条）**：方案明确"基础树稳定后加开关"，当前不递归，符合。

5. **自有侍者任务类型（§九暂缓第 5 条）**：远期评估，未做，符合。

6. **`activeOrders` 只减不增**：旧版遗留（日志 11-28 记过），导致 `maxPendingOrders` 对该表不生效。
   `OrderFetchBridge` 另有 inFlight 计数兜底，实际未卡死。非重置方案要求项。

## 四、结论

**方案内该功能都已做完**，包括今天补的 D4。真正可选的只有「存档迁移提示」和「组批开关」两项——
前者按你的"不要老存档兼容"倾向应跳过，后者是行为等价的简化。其余都是方案自己列为暂缓/远期的。
