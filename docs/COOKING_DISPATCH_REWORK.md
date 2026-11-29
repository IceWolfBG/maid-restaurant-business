# 烹饪派发：0.2.4-fix3「先算后派」在新本体（maid_restaurant 0.5.2）上的移植

> 起因：0.3.0 早期版本是「先派任务、由女仆自己去发现做不了」，出现了
> 「需求 3 份却选一次产 9 份的配方」「材料分别在两个厨师身上却以为能做」「做不了的菜排在前头把主厨卡死」。
> 现按需求改回 0.2.4-fix3 的顺序：**先计算（厨具 → 这位厨师的食材 → 定人 → 份数），能做的才派**。

---

## 一、两代实现的结构对照

| 环节 | 0.2.4-fix3（旧） | 0.3.0 早期 | 现在（重构后） |
| --- | --- | --- | --- |
| 请求载体 | 自建 `CookRequest(id,type,remain,targets,extraData)` | 本体 `CookingRequest(RecipeNode)` | 同左（本体唯一入口） |
| 谁决定「谁来做」 | 我们：`collectIdleCooks` + 逐个 `getCookCountByMaid` | 本体：池里 FIFO 认领 | 我们：`pickDish` 逐厨师算能做性 → **池里绑定 owner** |
| 菜谱选择 | `findAllRecipes` 三段排序 | `CookingTreeBuilder` 排序 | 同左 + 按厨师库存判 canCraft |
| 食材口径 | 每位厨师**可达范围**内的容器 + 自己背包 | **全店并集**容器 + 所有厨师背包 | 每位厨师**执照储存区**容器 + 自己随身 |
| 厨具判定 | `CookingDeviceStatsManager` 数量/占用 | 全店工作区并集 | 每位厨师**自己执照工作区**的厨具 |
| 任务份数 | `min(能做次数×产出, 剩余需求)` | 缺口全量 | `min(能做次数×产出, 缺口)` + 零头对齐 |
| 做不了时 | 不派，汇总气泡 | 仍派一条「提示」请求 | **不派**，只记判定/诊断 |
| 一位厨师同时 | 只 1 条（`handler.size()>0` 跳过） | 不限 | 只 1 条（池内认领 + 账本 owner） |
| 撤销 | 未开始的可撤 | 未认领可撤 | 未认领可撤；超时 5 分钟强制撤并重派 |

---

## 二、关键实现点

### 1. 按厨师拆分库存（新增 `KitchenStock.CookStock`）

```java
List<CookStock> stocks = KitchenStock.cooksOf(level, machine);   // 每位厨师一份
```

每位厨师只统计：

- `ChefScheduler.getWorkZone(maid)` → 遍历出的**厨具能力集合**（`hasCapability`）
- `ChefScheduler.getStorageZone(maid)` → 遍历出的**容器坐标**，用 `StorageRegistry.tryGetAt` 识别
- 自己随身：`MaidWorldView.of(maid).held(ingredient)`

**不再**把别的厨师随身、别的厨师储存区算进来。这就是「材料分别在两个厨师上却以为能做」的根治。

读不到区域分两种，别混：**没划工作区**（`getWorkZone` 返回 null）是明确结论 → 判缺厨具；
只有**本体 API 读不到**（抛异常，`CookStock.unknown()`）才当未知放行。详见第五部分第 3 条。

### 2. 能开火几次（等价旧版 `getCookCountByMaid`）

```java
int need1 = capability.getIngredientCount(recipe, 1, input, registryAccess); // 开火 1 次的用量
int avail = cookStock.count(level, cook, input.getIngredient());             // 他自己能凑到的
maxCraft  = min(maxCraft, avail / need1);
```

`canCraft = 有厨具 && maxCraft >= 1`；本轮份数 `serve = min(缺口, maxCraft × 单次产出)`，
再做零头对齐（余数留给下一轮补，见 `COOKING_SELECTION_IMPROVEMENTS.md` A1-c）。

### 3. 定向派发给指定厨师

本体 `RequestPool.enqueue(T, UUID)` 的第二个参数是 **entry id**，不是 owner；
公开的 `claim(maid)` 只能「认领第一条无主请求」，会误抢。

因此：入池后用反射把 `RequestPool.Entry.owner` 写成目标厨师 UUID。

- `claim(maid)` 第一轮匹配 `owner == maid`，**只有他能拿到**；
- 反射失败（本体升级改名）降级为不绑定、退回 FIFO，日志里 `绑定=false`；
- 账本也记录 `owner`，用于「每位厨师同时只挂一条」与重进后的判定。

### 4. 空闲判定（替代旧版 `CookRequestHandler`）

```java
Set<UUID> busy = busyCooks(machine);  // 池里任何已被认领/已绑定的 owner + 账本里未完成请求的 owner
```

一位厨师已有一条在途请求 → 本轮不再派给他（旧版同样逻辑：一人一条）。

### 5. 做不了的菜不再入池

旧实现会给 `!canCraft` 的菜也发一条「提示用」请求，导致主厨认领后卡在缺料菜上。
现在 `pickDish` 返回 null 就什么都不发（「都忙」不算做不了，那种情况会排队入池，见第六部分），
判定原因写进 `/mrb diag` 的「最近一次派发判定」：

- `没有可用主厨（执照没绑定/店名不符）`
- `厨师都在忙（每人同时只挂一条）`
- `没有可用配方`
- `厨师没划工作区（按缺厨具处理）`
- `厨师工作区里没有对应厨具`
- `厨师储存区材料不够`

### 6. 超时与撤销

- 订单消失 / 过期 / 超过 `ENTRY_TIMEOUT`（6000 tick）→ 撤未认领的请求；
- **超过 `ENTRY_TIMEOUT` 仍未完成的一律撤掉重派**：绑定后 `isClaimed` 立即为 true，
  若沿用「已认领不撤」会让卡死的请求永远超时不了，订单永久缺那一份；
- 正常烹饪（远小于 5 分钟）不受影响。

---

## 三、已知近似 / 后续可做

1. **同物品被两个输入共用**：`IMaidStorage.count` 只能按 `Ingredient` 查，无法枚举容器内全部物品，
   所以「两种原料抢同一种物品」会比旧版的逐 Item 贪心略乐观。少见，且比「全店合并」安全得多。
2. **同一片储存区被两位厨师共用**：两人各自统计都会看到同一份材料，同一轮可能都判定可做。
   旧版同样存在；靠「一人一条 + 主厨很快把料取走」自然收敛。
   **2026-11-29 已补「材料占用」**（`CookingTreeBuilder.plan(..., StockQuery)` +
   `CookingDispatcher.COMMITTED`）：**按容器分桶记账**——派出时把这份料按本体取料顺序
   （`SupplyTarget` 的 target 顺序）落到具体容器上，判定时厨师只查自己看得见的容器，
   每桶取 `max(0, 现有 − 已占)` 再求和。所以「容器集合完全相同」与「部分重合」都不会重复计料，
   也不会因为「有交集就全额扣」算出负数（那种做法会让补料永远抵不过旧账）。
   派出时就落下、请求离开池才丢，未认领的空窗期也不会漏。
   同一位厨师身上排两条共用料的菜、两位厨师共用（哪怕只共用一部分）储存区，这两种情况都覆盖了。
3. **厨具数量/占用上限**：旧版 `CookingDeviceStatsManager.canPublishTask` 没有移植。
   现在依赖「一位厨师一条 + 本体 `searchWorkBlock` 自己找空位」。若实测出现两台设备被派到同一口锅再加。
4. **中间产物**（面团等）仍然不展开子树，这是既有设计限制。

---

## 四、验证路径

1. `/mrb diag` → 看「按厨师盘点（派发判定口径）」，确认每位厨师的厨具/容器数正确；
2. `/mrb cookinfo` → 每道菜会按厨师列出 `能做 / 缺料 / 缺厨具` 与 `开火N次×产出M=总T份`；
3. 放一张「3 个熟猪排」的单 → 应选产出 1 的配方做 3 次（或产出 2 先做 2 再三补 1），不会出现一次 9 份；
4. 把同一道菜需要的两种材料分别放进两个厨师的储存区 → 不应派单（各自都凑不齐）；
5. 退出重进 → 账本里的 owner 与份数仍在，请求不会翻倍。

---

## 五、缺料/缺厨具的提示与计算（与本体统一）

「先算后派」之后，做不了的菜不再入池，玩家会看不到原因。这一节把「报缺」接回本体：

### 1. 提示：复用本体的语言键与气泡工具

| 情况 | 复用对象 | 本体里的出处 |
|---|---|---|
| 缺材料 | `message.maid_restaurant.missing_item`（主人,我缺少%s!）+ `ChatBubbleUtil.setTextChatBubble` | `MaidGatherMaterialTask.complainMissing` |
| 缺厨具/无空位 | `message.maid_restaurant.no_free_block`（主人,我找不到空闲的%s方块!） | `MaidApproachWorkBlockTask`（`searchWorkBlock` 返回 null 时） |
| 没有任何配方 | 我们补的 `message.business.cook.no_recipe`（本体只在 GUI tooltip 里给 `no_recipe`） | — |

- 参数格式与本体完全一致：缺料取 `Ingredient.getItems()[0].getDisplayName()`，缺厨具取
  `ICookCapability.getIcon().getDisplayName()`；
- 只对「最接近能做」的那位厨师发（有厨具的优先），同一厨师同一道菜 10 秒内不重复；
- 气泡失败一律静默降级（本体升级改名不能影响派发）；
- `/mrb diag` 的判定结论同时写出具体缺口（`缺少 熟牛肉（需2/有0）` / `缺厨具：炒锅`），
  `/mrb cookinfo` 按厨师逐条列出，看不到气泡时用它排查。

### 2. 计算：材料口径换成 `MaidSupplySource`

`KitchenStock.CookStock.count()` 不再自己遍历容器列表，改为直接问本体的供给源：

```java
MaidSupplySource source = MaidSupplySource.of(level, cook);      // = ChefScheduler.getStorageZone(maid)
List<SupplyTarget> targets = source.find(ingredient, Integer.MAX_VALUE);
total += sum(targets.available());                                // 储存区
total += MaidWorldView.of(cook).held(ingredient);                 // 随身
```

这正是本体 `NodePlanner.fetch` 判定材料、`MaidGatherMaterialTask` 实际取料用的同一个来源
（同一个 zone、同一套「按距离排序 + 位置缓存」），所以「我判定有料」=「女仆真取得到」。
取不到供给源时退回自己盘出来的容器列表，行为与旧版一致。

### 3. 厨具判定：没划工作区 = 缺厨具（不是「未知」）

原实现 `hasCapability` 在 `capabilities.isEmpty()` 时返回 true，于是「工作区划了但里面真没这种厨具」
也会被当成「有厨具」→ 派单后女仆站在那里找不到工作方块。

中间版本又矫枉过正：把「工作区格数 == 0」当成「未知」放行。这是错的——
玩家没划工作区时，本体 `MaidApproachWorkBlockTask.start` 拿到 `workZone == null` 会**直接 return**，
连 `searchWorkBlock` 都不调（也就不会自己喊 `no_free_block`），女仆根本不会走到灶台前。
放行派单的结果就是「女仆原地站着、没有任何提示」，比误报缺厨具糟糕得多。

现口径：

| 情况 | `workZoneKnown` | `hasWorkZone` | 判定 |
| --- | --- | --- | --- |
| 本体 API 抛异常/遍历出错 | false | — | **未知 → 放行**（避免接口变动把整店判死） |
| `getWorkZone` 返回 null（没划区 / 没设店名） | true | false | **缺厨具** → 喊 `no_free_block` |
| 划了工作区，里面没有该厨具 | true | true | **缺厨具** → 喊 `no_free_block` |
| 划了工作区，里面有该厨具 | true | true | 有厨具 |

- `unknown()` 收窄为 `!workZoneKnown`：只有「读不到」才是未知；
- `hasWorkZone` / `workZoneKnown` 是**两个**字段：「读到 null」与「没读到」必须分开，
  否则整店没划工作区时会被当成未知而盲目派单；
- `workZoneBlocks` 退化为纯诊断量，不再参与判定（格数 0 也可能只是区域内全是空气）；
- `/mrb diag` 与 `/mrb cookinfo` 的按厨师段会分别打印「未划工作区(按缺厨具处理)」
  「工作区里没有厨具」「读不到工作区(按未知放行)」，全店并集段还会显示「几位厨师划过工作区」，
  一眼能分清是没划区还是真的缺锅。

### 4. 单配方只盘一次料

`pickRecipe` 里原本为「够几样」「最多能开火几次」各调一次 `stock.count`（每样材料两次扫容器）。
现在一次遍历同时得出：够开火 1 次的种类数（排序 tie-break）、`maxCraft`（本轮做多少份）、
以及缺料清单（`Plan.missing`）。10 tick 一轮的派发开销大致减半。

---

## 六、多厨师并行 / 排队 / 成品到齐就撤（0.3.0 二次修正）

进游戏实测暴露两个 bug，根因都在「派发器自己的状态机」上，与本体无关。

### 1. 三个菜全堆给同一位厨师，另一位从头到尾不动

**根因**：`publishForCounters` / `publishForClips` 是**先收集、后入池**——同一张单的多道菜
在一个循环里逐个 `pickDish(...)`，全部收集完才统一 `enqueue`，而 `busy` 只在入池循环里更新。
于是收集阶段 `busy` 一直没变，三道菜都按「所有人都空闲」去挑，被距离最近的那位厨师全部吃掉。

**修法**：`pickDish` 返回后**立刻** `busy.add(chosen.cook)`，`enqueue` 失败再 `busy.remove` 回滚。
`busy` 的初始值仍来自 `busyCooks`（池内 owner + 账本 owner），所以跨轮也不会重复堆给同一人。

### 2. 「有成品就取消」完全不生效

**根因**：`cancelDish` 用 `isClaimed(machine, rec.id)`（= 池里 `Entry.owner != null`）判断
「已下锅不能撤」。但派发时为了不让做不了的厨师抢走请求，我们**入池就预绑 owner**，
绑定瞬间 `owner` 就非 null → 「已认领」恒为真 → **所有请求永久不可撤**。

**修法**：改用本体自己的真实开工信号 `ExecutionNode.getProgress()`：

```java
// MaidApproachWorkBlockTask.onReached(...)：女仆站到工作方块旁才会 setProgress(EXECUTING)
boolean isExecuting(machine, id) {
    request.root.getProgress() != Progress.PENDING;   // PENDING = 只是排队/刚预绑
}
```

- `cancelDish`：`isExecuting` 为 true 才保留（真的在下锅，锅里半成品得有人收），否则撤；
- `cleanup`：订单消失/过期时同样按 `isExecuting` 判断（超时 `ENTRY_TIMEOUT` 一律撤掉重派）；
- `isClaimed` 随之删除，避免以后又被拿去当「已开工」用。

### 3. 都忙时改为「排队入池」，且「全店都能做」时不绑 owner

用户对比本体行为：本体点三种菜时，两位主厨各认领一条，最后一条排队，谁先闲谁接。
我们原来的做法是「没有空闲厨师就整道菜不派」，且**总是**把请求定向绑给某位厨师，
于是「绑给忙的那位，另一位空闲也抢不到」。

现在 `pickDish` 的口径：

1. 遍历**全部**本店厨师（不只空闲的），逐个用自己的 `CookStock` 规划；
2. 记下第一个「空闲且能做」的，以及第一个「忙但能做」的（排队候选）；
3. 空闲优先；都忙 → 用排队候选照样入池（请求留在池里，那位做完手上这条就接）；
4. **绑定口径**：`bind = 存在任何一位厨师做不了这道菜`
   - `true` → 定向写 `Entry.owner`（否则会被做不了的厨师 claim 走，卡在缺料/缺厨具上空转，
     本体 `MaidGatherMaterialTask` 缺料只会喊气泡、**不会释放请求**）；
   - `false`（全店厨师都能做）→ `owner = null`，完全交给本体原生 claim：
     谁先闲谁接，排队行为最自然，取消请求也不会被「已预领」挡住。

账本里的 `owner` 同步只在 `bind` 时记：`busyCooks` 靠它判「谁手上有活」，
不绑的请求由 `poolOf()` 实时读本体 claim 结果，不会漏判。

### 4. 验证路径

- 两主厨、三种菜、材料两人都能取到 → `/mrb diag` 应看到「已派发 2 条 + 1 条排队」，
  两条分别落到不同厨师（`cookinfo` 的按厨师段 + 日志「厨师=」）；
- 三种菜里放一份成品 → 该菜未下锅的请求立刻被撤（日志「撤销 xxx 未下锅请求」），
  已在下锅的那条保留；
- 只有一位厨师能做某道菜时 → 仍然定向绑定，不会被他做不了的同伴抢走。

---

## 七、对照上游 PR #3 的扫描修复（0.3.0，双线）

上游 `IceWolfBG/maid-restaurant-business` PR #3「完整扫描已加载女仆」针对 0.2.4-fix3 的
NeoForge 1.21.1 扫描问题，我们 0.3.0 对照结论与处理：

| PR 问题 | 0.3.0 现状 | 处理 |
| --- | --- | --- |
| fix2 无限 AABB 被 Sable 拒绝、刷堆栈 | 我们没有无限 AABB（`getCachedMaids` 用有限 AABB） | 无需处理 |
| fix3 用 `getCachedMaids` 做维护扫描 → 无激活打单机时为空、范围外漏人 | `checkAndResetIdleStuckMaids` 双线都有此问题 | 改为 `getLoadedMaids(level)`（`getAllEntities()` 当前维度快照） |
| `updateBindingsFromBaubles`（健康证绑定更新漏执行） | 0.3.0 已移除健康证/公示栏绑定，归属全由执照决定 | 不适用 |
| 遍历 `taskTracker.entrySet()` 时重置会 remove → CME | 双线都有 | 改遍历 `new ArrayList<>(entrySet())` 快照 |
| 任务超时查找遍历所有维度 | 双线都有 | 改 `level.getEntity(uuid)` 限定当前维度（外层 BusinessManager 已逐维度遍历） |
| 缺 `EntityLeaveLevelEvent` 清理瞬态引用 | 双线都没有 | 双线入口类加监听 → `MaidUtils.onMaidLeaveLevel`（只清占用/任务跟踪/自愈计时，保留物品与持久化数据） |
| 空闲/忙碌分类切换不清另一类计时 | 双线都有 | 检测1 开头清 `ghostSuspectSince`、检测2 开头清 `idleSuspectSince`，保证 200 tick 宽限连续 |

`getLoadedMaids` 与派单用的 `getCachedMaids` 是两套口径，不能混：
- **派单**（`KitchenStock.scanCooks` 等）用 `getCachedMaids`：没激活打单机就不派，是设计如此；
- **自愈维护扫描**用 `getLoadedMaids`：必须覆盖全部已加载女仆，否则卡住无人发现。

产物：双线 0.3.0 jar 重新构建并覆盖部署（18:55）。

## 八、取消闸门（P3 预留，当前无代码）

0.3.0 清理时删掉了 `CookingBridge.cleanupStaleTasks` / `cancelCookRequestsForCounter` 两个
**从未被调用过**的空占位（原来只有 `BusinessManager.cleanupExpiredOrders` 调它们，而那张订单表
从来没被写入过）。将来要恢复「撤单」能力时，按下面的口径实现，不要再留空方法：

- **对账清理**：以 `CookingLedger` 为准，把「池里有请求、账本没有记录」和「账本有记录、池里没有请求」
  两类偏差分别处理；前者按孤儿在途量扣减（见 `Pass.orphanCounts`），后者直接结清。
- **取消闸门**：只有 `GATHERING` / `APPROACHING` 且 `irreversible == false` 的请求允许取消；
  `COOKING`、`HOLDING_DISH` 一律不可取消（锅里已有半成品，撤了没人收）。
- 判据不要用 `Entry.owner`（派发时会预绑定，恒非空），要用 `request.root.getProgress() != PENDING`，
  即 `CookingDispatcher.Pass#isExecuting`。
