# 玩家点单「堂食餐盘」制作方案（已实现 · 待实机验证）

> 状态：双线（forge-1.20.1 / neoforge-1.21.1）已实现并编译部署，0.3.0。待实机验证，重点见 §9。
> 实现类：`core/DineInPlateHandler.java`（新）、`PlayerOrderManager`（堂食方法与分流）、`PackagingBridge.stampPlayerPlateIfNeeded`、GUI/Packet 的 dineIn 字段、mixin 与 `PlayerPackageInteractHandler` 拆包分流。
> 目标：在现有「玩家点单（外卖袋配送）」之外新增「堂食（餐盘装）」分支；玩家取食后留下脏盘，接入已有洗碗闭环。

---

## 0. 已拍板决策（用户 2026-11-28）

| 项 | 决策 |
|---|---|
| 堂食入口 | 下单 GUI 加「堂食 / 外带」切换 |
| 取餐位置 | 复用菜单里存的取餐点 `M_DELIVERY_POS`（即现在外卖袋存放位置），不新增位置 |
| 脏盘回收 | 方案 1：放回取餐点/原位，交现有 `DishwashingBridge` 收盘→洗碗→回架子 |
| 价格 | 堂食按 OTC 原价（不加 1.8 倍外带倍率） |
| 结算时机 | **开盖即结算**（防"留最后一份不拿、少付钱"套利） |
| 开盖权限 | **只买家**（`BUYER_UUID`）可开盖；开盖后任何人可取食 |
| 食物分配 | 通用算法：3 次右键内按种类比例发放、每批相近、3 次拿完（见 §3） |
| 掉落餐盘 | 取餐点被占→餐盘成掉落物→右键拆包给食物+脏盘+结算（见 §4） |
| 手动开店 | 操作台上方未标记餐盘右键=店主拿走（OTC 原生），Q 丢顾客→顾客拆包（见 §4） |
| 顾客餐盘 | OTC 普通顾客餐盘**保留**"提前取走"差评提示，不拦截（见 §5） |

---

## 1. OTC 原生机制事实（源码核对）

- 食物种类上限：`OrderGenerator.generateFoodList`（`OrderGenerator.java:255-263`），菜品等级 type 0/1/2/3/4 → 种类数 1/2/3/4/6，**上限 6**，每种数量 1~`maxCount`。
- 装盘：`TakeoutBoxBlockEntity.tryPlateOrder` 只接受 `Delivery=false`；`platedNbt = nbt.copy()` **整份复制订单 NBT** → 餐盘天生带 `FoodList / PLAYER_ORDER / BUYER_UUID / ORDER_ID / MachinePos` 等，无需像外卖袋那样补写 Mixin。
- 成品物品：`ordertocook:food_plate`，`stacksTo(1)`；放置方块 `ordertocook:food_plate_display`。
- **餐盘不是食物**：`FoodPlateItem.use()` 直接 pass，玩家不能"吃"餐盘，食物由 `FoodList` NBT 描述 → 玩家取食必须由我们生成食物堆。
- 动画状态机：`FoodPlateBlock.STAGE`（0~40）；`stage = (variant-1)*4 + phase`，variant 1~10、phase 1~4。
  - `isEatingStage(stage) = stage>0 && !isDirtyStage(stage)`
  - `isDirtyStage(stage) = stage>0 && (stage-1)%4==3` → 即 `phase==4` 为脏盘。
  - 原版时间驱动：`eatingTicks` 到 15/60/80 推 phase1/2/3，到 100（5 秒）自动换 `dirty_plate` 并跳 phase4。
- 生命周期事件 `OrderLifecycleApi` **无餐盘变脏/取食事件**，不能用于监听；`RestaurantSupplyCompatApi.DIRTY_PLATE` 是预留枚举、OTC 无消费逻辑。
- 洗碗闭环（营业中已有）：`DishwashingBridge` 扫 `isDirtyStage` 的展示方块 → 女仆收 `dirty_plate` → 洗碗机 → `clean_plate` → 放回盘子架；OTC 装盘时自动从盘子架取净盘。**下游一行不用改**。

---

## 2. 全流程（两条交付路径）

```
下单(GUI选堂食) → Delivery=false、原价 → 落台槽0
  → PackagingBridge 走 PLATE → 操作台上方生成 food_plate（带玩家 NBT）
  ├─ 女仆配送线：侍者从操作台上方反射拿盘 → 取餐点 M_DELIVERY_POS 放展示方块 + 写送达标记
  │    → 买家右键方块【开盖】→ 结算 → 分批取食 → 末批变脏盘 → DishwashingBridge 回收
  └─ 手动开店线：店主右键操作台上方（无标记，OTC 原生）拿到盘 → Q 丢顾客
       → 顾客 Shift+右键拆包 → 给食物+dirty_plate+结算 → 脏盘进背包/丢地
取餐点被占 → 餐盘成掉落物（带标记）→ 右键拆包 → 同上
```

分流核心：**送达标记 `DINEIN_AT_POINT=true`**（写进餐盘 ItemStack NBT，在 `placePackageAt` 放方块前补写）。

| 载体 | 标记 | 右键行为 |
|---|---|---|
| 操作台上方方块 | 无 | 放行 OTC 原生 → 店主拿走进背包 |
| 取餐点方块 | 有 | 买家开盖结算；之后任何人取食 |
| 背包/掉落餐盘物品 | 有或无 | Shift+右键拆包：给全部食物+脏盘+结算 |

---

## 3. 通用食物分配算法（本次定稿）

设 `K` = 餐盘 NBT `FoodList` 的条目（种类）数，OTC 上限 6。

```
批次数 B = min(K, 3)
base = K / B        // 整除
rem  = K % B
第 i 批(i=0..B-1) 给的种类数 = base + (i < rem ? 1 : 0)   // 余数优先放前
每批把该种食物的全部 count 一次给玩家
```

- 余数放前 ⇒ 第一批给得最多，符合"开盖满盘、越吃越少"的直觉。
- 任意两批种类数相差 ≤ 1 ⇒ 每批尽量相近。
- `B=min(K,3)` ⇒ K≤2 自然退化为"几次右键就几次拿完"，K≥3 恒 3 次。

| K | B | 开盖 | 取食1 | 取食2 | 取食3 | 总右键次数 |
|---|---|---|---|---|---|---|
| 1 | 1 | 1（结算，不给食物） | 1 | — | — | 2 |
| 2 | 2 | 1 | 1 | 1 | — | 3 |
| 3 | 3 | 1 | 1 | 1 | 1 | 4 |
| 4 | 3 | 1 | 2 | 1 | 1 | 4 |
| 5 | 3 | 1 | 2 | 2 | 1 | 4 |
| 6 | 3 | 1 | 2 | 2 | 2 | 4 |

> 与用户手算表逐项一致；公式化后 K 再大也自动均匀（OTC 实际封顶 6）。
> **开盖与取食分开**：第一次右键只揭盖+结算，不发放任何食物；此后每一批取食各占一次右键。

**阶段映射**（variant 在开盖时随机定一次，之后不变）：

| 动作 | 视觉 phase | stage 值 |
|---|---|---|
| 开盖 | 1（盖子打开、出现随机食物） | `(v-1)*4+1` |
| 取食非末批 | `min(batch+1, 3)`（食物逐档变少） | `(v-1)*4+2` / `+3` |
| 取食末批 | **直接 4（脏盘）** | `(v-1)*4+4`，`isDirtyStage=true` |

- K=1：右键① 开盖+结算（不给食物）→ 右键② 取唯一一批 → 直接脏盘。
- K=2：右键① 开盖 → 右键② phase2 → 右键③ 直接脏盘。
- K≥3：开盖 phase1 → phase2 → phase3 → 脏盘；末批不再展示 phase3 之后的多余阶段。
- 进度存餐盘 ItemStack NBT 自加字段：`DINEIN_OPENED`（是否已揭盖）+ `DINEIN_STEP`（已发批次数，开盖后仍为 0）；
  **绝不调用 `startEatingSequence`**（否则 OTC 自动机 5 秒后自己变脏）、`eatingTicks` 保持 -1。

---

## 4. 拆包 / 结算规则

**方块开盖流程（`DineInPlateHandler`，新类，Forge 事件 HIGHEST）**
- 只拦截：方块是 `food_plate_display`、堆叠带 `PLAYER_ORDER` + `DINEIN_AT_POINT`。
- 右键①（开盖）：`BUYER_UUID` 校验（不符则提示"只有点单者可开盖"并取消事件）→ 结算（`escrow.settle(orderId)` + `creditShop`）→ 写 `DINEIN_SETTLED` → 定 variant → 写 `DINEIN_OPENED=true`、`DINEIN_STEP=0` → stage 设 phase1。**本步不发放任何食物。**
- 右键②起（取食）：任何人可取食 → 发第 `step+1` 批 → 非末批推 phase2/3，末批把 `PlateStack` 换成 `dirty_plate`、stage 跳 phase4。
- 全程 `cancel()` 事件，绝不让 OTC `FoodPlateBlock.use` 跑一遍（它会给脏盘并触发提前取走差评）。
- 溢出背包的部分掉在方块上方。

**掉落物 / 背包餐盘拆包（`PlayerPackageInteractHandler`）**
- 识别 `PLAYER_PACKAGE` → 复用 `PlayerOrderManager.unpack` 的给食物逻辑，**额外给 1 个 `ordertocook:dirty_plate`**。
- 一步到位给全部 `FoodList`（不分批），结算同样走幂等入口。
- 覆盖：手动开店 Q 丢顾客、取餐点被占掉落两种情况。

**玩家手持餐盘右键放置（`DineInPlateHandler.tryPlacePlate`）**
- 非潜行、手持 `PLAYER_PACKAGE` 的堂食餐盘，右键方块 → 在目标格落成 `food_plate_display`，
  由 `placePackageAt` 打 `DINEIN_AT_POINT` 送达标记并推进托管 → 之后与侍者送达的餐盘完全一致（开盖/结算/分批取食）。
- 位置口径同送餐点：目标格可替换且下方有支撑；实心方块只认顶面（避免抢门/按钮/拉杆的右键）。
- 点击位置是容器/机器方块（有方块实体）时不抢，放行原生交互；点在已有餐盘展示方块上让位给开盖处理器。
- **只走事件层**：香草纪元走 Connector 时 Forge Mixin 注入不进 Fabric 版 OTC 的 `FoodPlateItem`，
  事件路径才是可靠实现。0.3.0 收窄时已把 `FoodPlateItemMixin` 删除，原生 Forge OTC 下同样由事件层覆盖，不存在双路径。

**结算幂等**
- 新增统一入口 `settleDineIn(orderId, plateStack)`：先查 `DINEIN_SETTLED` 标记与 `escrow.settle` 返回值，只结算一次 `creditShop`，避免开盖/拆包两路径或重复右键二次到账。
- `escrow.settle` 本身幂等（`entries.remove()` 后再取为 null），但 `creditShop` 需靠标记兜底。
- 开盖即结算后托管条目移除，超时扫描不再退款；未开盖就过期的餐盘仍走正常超时退款，需清理占位（见 §7）。

---

## 5. 拦截边界

- **只拦玩家订单餐盘**：判定 `PLAYER_ORDER==true && DINEIN_AT_POINT==true`（方块）或 `PLAYER_PACKAGE==true`（物品）。
- **OTC 普通顾客餐盘**：无上述标记 → 完全放行 OTC 原生 → `FoodPlateBlock.triggerEarlyTakePenalty()` 的"提前取走"差评提示保留。
- 分工：**方块右键（放置 + 开盖）全归 `DineInPlateHandler`**，物品右键（拆包）归 `PlayerPackageInteractHandler`，避免 Shift+右键被拆包抢先。

---

## 6. 挂接点清单（双线）

| # | 文件 | 位置 | 改动 |
|---|---|---|---|
| 1 | `client/screen/RestaurantOrderScreen.java` | `render`(186-216)、`mouseClicked`(390-420)、`trySubmit`(439-448) | 加「堂食/外带」切换按钮与 `dineIn` 字段 |
| 2 | `network/PlayerOrderSubmitPacket.java` | Forge `encode/decode/handle`(39-68)；Neo `STREAM_CODEC`/`handle` | 加布尔字段传堂食意图 |
| 3 | `core/PlayerOrderManager.java` | `submitOrder`、`createPlayerOrder`、`computeBasePrice` | `NBT_DELIVERY` 与计价按 `dineIn` 取反；**堂食仍需 `M_DELIVERY_POS` 取餐点**（餐盘送达位置，不跳过校验） |
| 4 | `core/PackagingBridge.java` | `checkAndStart`(141-201 第166行) | `PackagingCompat.execute` 已按 `Delivery` 自动走 PLATE；补餐盘玩家 NBT 写入（Connector 下不能靠 Mixin） |
| 5 | `core/PlayerOrderManager.java` | `placePackageAt`(393-435 第414行) | 放方块前给餐盘补 `DINEIN_AT_POINT` 标记 |
| 6 | **新** `core/DineInPlateHandler.java` | Forge 事件 HIGHEST（方块右键） | 开盖/分批取食/结算/变脏盘；见 §3-4 |
| 7 | `core/PlayerOrderManager.java` | 新 `unpackDineInPlate` | 拆包给食物+脏盘，复用 `unpack` 给食物逻辑 |
| 8 | `mixin/FoodPlateItemMixin.java` | `use/interactLivingEntity/useOn`(25-77) | 餐盘拆包分支补额外脏盘；掉落餐盘入口 |
| 9 | `core/PlayerPackageInteractHandler.java` | `tryUnpack`(57-75) | 方块与物品分流，避免抢先 |
| 10 | `core/PlayerOrderEscrow.java` | `canUnpack`/`settle`/`reportDeliveryFailure` | 加 `DINEIN_SETTLED` 幂等兜底；堂食失败判定区分（无送餐点） |

**不需改**：`PlayerOrderBellBridge.isPlayerOrder`（只认 `PLAYER_ORDER`，堂食单仍可交单）、`OrderFetchBridge`（对 `PLAYER_ORDER` 放行不区分 Delivery）、`DishwashingBridge`（下游全自动）。

---

## 7. 边界场景与风险

1. **取餐点被占**：`placePackageAt` 检测目标方块非空 → 餐盘作掉落物落在取餐点旁 + 补送达标记；玩家右键掉落餐盘走拆包（给食物+脏盘+结算）。外卖袋已有"挡位不算送达失败"处理可照搬。
2. **未开盖就过期**：托管超时照常退款；餐盘仍占取餐点。建议加扫描清理（过期玩家餐盘方块 → 掉落或移除），避免后续单堆积。
3. **重复结算**：见 §4 幂等，开盖标记 + `escrow.settle` 双保险。
4. **食物溢出**：背包满时食物堆掉方块上方/脚边，不吞。
5. **Connector 铁律**：香草纪元 = Forge + Fabric OTC（Connector 独立类加载器），**Mixin 不生效、直接引用 OTC 类字段会 `NoSuchFieldError`**：
   - STAGE property 用 `state.getStateDefinition().getProperty("stage")` 动态取；
   - `variant` / `eatingTicks` 反射读写私有字段；
   - 方块/物品一律用 `ResourceLocation` 从 `BuiltInRegistries` 取，不引用 `ModBlocks.FOOD_PLATE_DISPLAY` / `ModItems` 静态字段（编译期 `RegistryObject`、运行期裸对象）；
   - 餐盘 NBT 写入放自己 Java（`PlayerOrderManager`），不写 Mixin；只有纯 Forge 环境才保留 `TakeoutBoxBlockEntityMixin` 增强。
   - 但注意：本功能依赖 Forge 事件拦截方块右键；Fabric OTC 环境下 OTC 方块右键是否走 Forge 事件总线需实测（Connector 通常桥接 Forge 事件到 Forge 模组，理论上可读到方块状态）。若读不到，需退化为"背包餐盘拆包"单一路径。
6. **1.21.1 Neo 差异**：`ItemStackUtils.getTag/setTag`、`ResourceLocation.fromNamespaceAndPath`、`BuiltInRegistries`、数据包 `CustomPacketPayload`。

---

## 8. 实施顺序（建议）

1. 双线加 GUI 切换 + packet + `createPlayerOrder`/计价分流（先让"堂食单"能正确生成并走 PLATE）。
2. `placePackageAt` 写送达标记；验证餐盘 NBT 完整继承。
3. 新 `DineInPlateHandler`：开盖结算 + 分批给食物 + 阶段推进 + 变脏盘（先做方块路径）。
4. 补掉落/背包餐盘拆包 + 额外脏盘（手动开店线）。
5. 洗碗闭环联调（确认脏盘被 `DishwashingBridge` 扫到、洗净、回架子）。
6. 边界与 Connector 退化路径实测；双线构建 + 部署校验 SHA256。

---

## 9. 实现状态与实机验证清单（2026-11-28）

### 已实现
- 双线 `DineInPlateHandler`：HIGHEST 右键拦截、买家开盖、分批取食、末批变脏盘。
- 通用分批算法 + 键排序（保证同订单批次内容稳定）。
- 订单/计价 `dineIn` 分流：堂食 `Delivery=false`、OTC 原价。
- `placePackageAt` 堂食一律落 `food_plate_display`（**不塞容器**，否则永远没有开盖动画；放不下走掉落降级）。
- `PackagingBridge.stampPlayerPlateIfNeeded`：Connector/Fabric 装盘不复制订单 NBT 时补写。
- 拆包单一路径：`PlayerPackageInteractHandler` → `unpackDineInPlate`（食物 + 脏盘 + 幂等结算）。
- GUI 面板 248→276，新增「就餐方式」外带/堂食切换 + 悬停说明。
- 双线 lang 各加 4 个 screen 键 + 1 个 `message.business.dinein.only_buyer`。

### 已修（代码审查发现）
- **P0** `DINEIN_STEP` 双重递增导致跳过第 2 批：统一为「传本次批次号 N，发完写 STEP=N，下次传 N+1」。
- **P1** 容器取餐点丢送达标记：堂食不塞容器，改走方块/掉落。
- **P3** 空批次不再播拾取音效。

### 已修（实机反馈：右键开盖报「订单已超时或已处理」）
- **P0 根因**：托管台账的 `markPacked`（订单期→已打包）只有外卖袋 Mixin 会调，**堂食装盘分支完全没有推进**。
  `canUnpack` 要求 `state==STATE_PACKED`，于是餐盘永远被判成「未打包」直接拒绝。
  - 修 1：`PackagingBridge.stampPlayerPlateIfNeeded` 把 `markPacked` 提到幂等 return 之前，无条件执行
    （Forge 版 `tryPlateOrder` 已复制订单 NBT 时会走幂等 return，旧代码连 markPacked 一起跳过）。
  - 修 2：`PlayerOrderManager.placePackageAt` 堂食落位成功后 `markPlatePacked`，覆盖送达/手动放置两条路径。
  - 修 3：`settleDineIn` 先 `markPacked` 再判 `canUnpack`，作为最后兜底（已超时退款的单仍会被拒）。
- **P1** 开盖后 `DINEIN_SETTLED` 未回写方块：OTC 的 `getPlateStack()` 可能返回副本，会导致下次右键
  重走开盖分支、台账已删 → 同一句报错。修：`DineInPlateHandler` 结算后立即 `setStackOnBlockEntityReflective`。
- 诊断：拒绝分支新增日志 `[堂食] 开盖被拒 orderId=… 托管=state=…,expired=…`，下次复现可直接定位。

### 已改（实机反馈：开盖不应连带发食物）
- 新增 `DINEIN_OPENED` 标记：第一次右键**只揭盖 + 结算 + 定外观**，`DINEIN_STEP` 保持 0；
  第二次起右键才是取食，按 `step+1` 发批。
- 原因：`step==0` 原本同时充当"未开盖"和"未取食"，开盖必然连带发第一批；现在两个状态分开存。
- 阶段映射同步调整：开盖占 phase1，取食非末批 `min(batch+1,3)`，末批直接 phase4。
- 双线 BUILD SUCCESSFUL，0.3.0 部署两实例，SHA256 Forge 0b4fbd5d… / Neo f9355270…。

### 已改（新增：玩家手持餐盘右键放置）
- `PlayerPackageInteractHandler` 新增 `tryPlaceDineInPlate`（双线）：非潜行手持堂食餐盘右键方块，
  在目标格落 `food_plate_display`，`placePackageAt` 自动打 `DINEIN_AT_POINT` + 推进托管，
  之后与侍者送达的餐盘完全等价（开盖结算、分批取食、末批变脏盘）。
- 位置口径复用送餐点校验（新增 `PlayerOrderManager.isValidDineInPlacePos`）：可替换 + 下方有支撑；
  实心方块只认顶面；点击容器/机器（有方块实体）不抢交互；点在已有餐盘上让位给开盖。
- `FoodPlateItemMixin` 已随 0.3.0 收窄删除，放置统一由 `DineInPlateHandler.tryPlacePlate` 在事件层完成。
- 双线 BUILD SUCCESSFUL，0.3.0 部署两实例，SHA256 Forge 25c7019f… / Neo cd4a043d…。

### 实机必测（按优先级）1. **Connector 事件桥接**：香草纪元（Forge + Fabric OTC）下右键取餐点餐盘，`DineInPlateHandler` 是否被调用。若不通，退化为「背包/掉落餐盘 Shift+右键拆包」单路径（食物+脏盘+结算仍可用），需临时关闭方块开盖路径或改为物品交互代理。
2. 女仆送达：堂食单装盘 → 侍者搬到 `M_DELIVERY_POS` → 方块带 `DineInAtPoint` → 买家右键开盖。
3. 手动开店：店主右键操作台上方餐盘可拿走（OTC 原生）→ Q 丢顾客 → 顾客 Shift+右键得食物+脏盘。
4. 分批：K=1 一次开盖即脏盘；K=2 两次；K=3/4/5/6 三次，且第二批不丢。
5. 洗碗闭环：末批后脏盘被 `DishwashingBridge` 扫到并洗回盘子架。
6. 价格：堂食总价 = OTC 原价 ×(时限/小费系数)，不含 1.8 外带倍率。

---

## 10. 0.3.0 收窄：Mixin 全量移除 + 旧版本残留清理

### 10.1 为什么删

香草纪元 = Forge 1.20.1 + **Fabric 版 OTC 经 Connector 运行**。Forge 的 Mixin 注入不进 Connector
独立类加载器里的 Fabric 类，所以**所有以 OTC 类为目标的 Mixin 在目标环境里恒不生效**；
它们只在「原生 Forge OTC」的测试实例里生效，等于两条环境跑两套逻辑，反而制造差异。

### 10.2 六个 Mixin 的去向

| Mixin | 目标 | 结论 | 替代 |
|---|---|---|---|
| `TaskWaiterMixin` | 女仆餐厅 `TaskWaiter` | 方法体为空（只写注释，不改返回值） | 直接删除，无功能 |
| `MaidNodeEvaluatorMixin` | 车万女仆 `MaidNodeEvaluator` | 可用官方数据包 tag | `data/touhou_little_maid/tags/blocks(1.20)/block(1.21)/maid_avoid_block.json`（TLM 自己读这个 tag → `DAMAGE_OTHER`） |
| `OrderMachineBlockEntityMixin` | OTC `refreshOrders` | Connector 下不生效 | `OrderBridge.pollOrderRefresh`：随既有 10 tick 调度比较在架订单号，**只认新增订单号**（取走不算刷新） |
| `TakeoutBoxBlockEntityMixin` | OTC `tryPackOrder` | Connector 下不生效 | `PackagingBridge.stampPlayerBagIfNeeded`（早已存在，改为唯一路径） |
| `TakeoutBagItemMixin` | OTC `TakeoutBagItem.use/interactLivingEntity` | Connector 下不生效 | `PlayerPackageInteractHandler`（Forge 事件三条右键路径，早已存在） |
| `FoodPlateItemMixin` | OTC `FoodPlateItem.use/useOn/interactLivingEntity` | Connector 下不生效 | 拆包走 `PlayerPackageInteractHandler`；放置走 `DineInPlateHandler.tryPlacePlate` |

删除后 `maid_restaurant_business.mixins.json`、Forge `MixinConfigs` manifest 属性、
Neo `neoforge.mods.toml` 的 `[[mixins]]` 块一并移除。jar 内已无任何 mixin 类与配置。

### 10.3 顺带修掉的旧版本残留

- **Neo `TaskSafetyUtils` 整套是 0.2.x 死代码**：`recordInteractFail / isTargetDisappeared /
  isItemDisappeared / abandonTask` 等方法零调用，`resetMaidState` 的标记清单还停在旧字段
  （`BusinessCookCounter/Stage`，缺 `BusinessGreet*/BusinessFetch*/BusinessBell*`）。
  Forge 线早已清理，Neo 没同步。现在两线统一：**删除该类**，重置入口收敛到
  `MaidUtils.resetMaidState(ServerLevel, EntityMaid)`（新增 `resetMaidState(EntityMaid)` 便捷重载），
  流程标记清理并入同一方法（`clearBusinessTags`），8 处桥的调用点全部改指 `MaidUtils`。
- **`MaidUtils` 里 `Class.forName("…TaskSafetyUtils")` 自反射**：同一工程内的类用反射调用自己，
  只为绕开「组合入口 → 本体方法」的调用方向；改用同类重载后删除。
- **Neo 线 `maid_avoid_block.json` 路径写错**：放在 `tags/blocks/`（1.20 命名），1.21 起注册表目录
  改单数 `tags/block/`，该文件在 1.21.1 一直没被加载（靠 Mixin 兜底才没出事）。已移到正确路径。
- **Neo 线缺 `order_clip` 掉落表**：Forge 有 `loot_tables/blocks/order_clip.json`，Neo 既没有
  `loot_tables` 也没有 1.21 的 `loot_table`，导致挂单夹被破坏不掉落。已补
  `data/maid_restaurant_business/loot_table/blocks/order_clip.json`。

### 10.4 架构调整

- 堂食餐盘的**方块右键交互全部收进 `DineInPlateHandler`**（放置 + 开盖 + 取食一套状态机），
  `PlayerPackageInteractHandler` 只保留「物品右键拆包」。此前放置在 `PlayerPackageInteractHandler`、
  开盖在 `DineInPlateHandler`，同类交互分散在两个 HIGHEST 监听器里，靠返回 false 互相让位。
- 过时注释统一更新（不再出现「由 Mixin 调用」「与 Mixin 互为兜底」等已不存在的路径）。

### 10.5 验证

- 双线 `BUILD SUCCESSFUL`；jar 内容确认无 `mixin/` 目录、无 `*.mixins.json`、manifest 无 `MixinConfigs`。
- 实机重点：①女仆仍能绕开 OTC 操作台/洗碗台/椅子（tag 生效）；②新订单仍等 `acceptDelay` 才被取；
  ③外卖袋仍可 Shift+右键拆包；④手持餐盘右键放置 + 开盖 + 分批取食。
