# 配方选择 / 烹饪派发：0.2.4-fix3 与当前 0.3.0 对照 + 可改进项

> 用途：列出「旧版（女仆餐厅 0.2.x，我们自己的烹饪桥）」与「当前（女仆餐厅 0.5.x 本体烹饪层 + 我们的派发器）」
> 在**配方选择**和**烹饪派发**上的差异，并给出可直接实施的改进项。
> 状态（2026-11-29）：A1 / A1-c / A2 / D2 / E1 / A3 已落地；B1 / C1 / D1 核实后**不必做**；E2 不做；F1 待实测触发。

---

## 一、旧版与当前的结构性差异（不是 bug，是架构不同）

| 维度 | 0.2.4-fix3（旧） | 0.3.0（当前） |
| --- | --- | --- |
| 谁决定"做什么" | 我们：`processCounter` 读操作台订单 → 自写配方匹配 | 我们：`CookingDispatcher` 读操作台/挂单夹订单 → `CookingTreeBuilder` 建单层配方树 |
| 谁决定"怎么做" | 我们：`CookRequest(id, type, remain, targets)` 直接下发 | 本体：`CookingRequest(RecipeNode)`，本体 NodePlanner 负责取料/开火 |
| 烹饪次数 | 我们算：`ceil(产出量 / resultCount)` 写进 `remain` | 本体算：`ICookCapability.getIngredientCount` 内部就是 `ceil(count / resultCount)` |
| 配方筛选顺序 | 先按 `resultCount` 排序（见下），再逐个试厨具/材料 | `hasTool > canCraft > 不过量 > craftTimes > waste > readyInputs > inputs.size()`（见 A1，已对齐旧版第一条） |
| 厨师选定 | 我们按任务数/距离排序后定向分配（`assignSpecificTask`） | 请求入池，本体厨师自己认领 |
| 台级优先级 | `scoreCounterMissingIngredientKinds`：优先"能立刻开火"的台 | 顺序遍历，先遇到先派 |

**旧版的配方排序规则**（`CookingBridge.findAllRecipes`，可复用）：

```
① 产出 ≤ 需求 的配方排在"产出 > 需求"的前面；
② 同为"不过量"：产出越大越优先（少做几次）；
③ 同为"过量"：产出越小越优先（少浪费）。
```

**当时的问题（已修）**：`CookingTreeBuilder.pickRecipe` 起初没有 resultCount 相关档位，
「需求 2 份熟猪排」时 `resultCount=1` 的配方只要"输入种类更少/材料更足"就会压过 `resultCount=2`。
后来补了 `craftTimes`（A1-b）修好了 2 份的问题，但**只比次数会把「一次产 9 份」推到第一**
（需求 3 → `ceil(3/9)=1` 次），于是出现「需求 3 份却一次做 9 个」。最终按 A1 的七档比较修好。

---

## 二、可改进项（按价值排序；标题 ★ = 落地状态，2026-11-29 复核）

### A. 配方选择（核心，用户点名）

**A1｜引入 resultCount 维度，改用旧版三段规则** ★已实施（0.3.0 内更新）
- 在 `CookingTreeBuilder.better()` 里，`hasTool`/`canCraft` 之后插入三档：
  `不过量产出（resultCount <= 需求）` → `开火次数少` → `多出的份数少（waste）`。
- **踩过的坑**：先只加了 `craftTimes`（A1-b），结果需求 3 份时「一次产 9 份」的配方
  `ceil(3/9)=1` 次，压过产 1 份的 3 次 → 女仆一次做 9 个。**只比次数不看是否过量是错的**。
  旧版 `findAllRecipes` 的第一条「产出 ≤ 需求优先」才是防过量产出的关键，必须保留。
- 最终比较顺序（`CookingTreeBuilder.better`）：
  1. `hasTool`（工作区真有这种厨具）
  2. `canCraft`（每样输入都够这一单）
  3. `!overproduce`（配方单次产出 ≤ 需求）
  4. `craftTimes` 少
  5. `waste`（`craftTimes*resultCount - 需求`）少
  6. `readyInputs` 多
  7. `inputs.size()` 少
- 效果对照（需求 3 份）：
  | 可选用配方 | 旧行为（只看次数） | 现在 |
  | --- | --- | --- |
  | 产出 9 / 1 | 选 9，一次产 9（多 6） | 选 1，开火 3 次（正好 3） |
  | 产出 2 / 1 | 选 2，2 次产 4（多 1） | 选 2，2 次产 4（多 1）——不变 |
  | 产出 3 / 2 / 1 | 选 3，1 次 | 选 3，1 次——不变 |
  | 只有产出 9 | 选 9（唯一） | 选 9（唯一），`cookinfo` 会标「单次产出超过缺口」 |
- `Plan` 新增 `overproduce / totalOutput / waste / demand`，`/mrb cookinfo` 与 debug 日志会打印
  `开火N次×产出M=总T份（多W）`，可直接看出这单会不会多做。

**A1-c｜零头拆分（余数留给下一轮）** ★已实施
- 问题：需求 3 份、配方一次产 2 份时，一次请求 count=3 会让本体 `ceil(3/2)=2` 次产 **4 份**（多 1）。
  旧版是「按剩余量逐轮派发」，天然拼成 3 份；新版一次建整棵树，拿不到这个效果。
- 做法：`CookingTreeBuilder.alignedServe()` —— 当 `count % resultCount != 0`，且候选里**确有**
  产出 ≤ 零头、有厨具、**材料也够零头**的配方时，本轮只请求 `count - 零头`（整份），零头下一轮再选小配方。
- 三条保守约束（避免「拆了却补不上，订单少交付一份」）：
  1. 没有更小的配方 → 不拆（分轮只会多走一趟，还少交一份）；
  2. 有小配方但材料不够零头 → 不拆；
  3. `count <= resultCount`（一次就够/超量）→ 不拆。
- 记账口径同步：`enqueue` 的账本 / 在途量改用 **node 里的实际请求份数**（不是缺口），
  否则 `pendingOf` 会一直认为零头已在途、永不补派。
- 效果：需求 3 + 配方 2/1 → 先做 2（1 次），下一轮缺 1 做 1（1 次），共 2 次、正好 3 份。
  需求 12 + 配方 9/2/1 → 9 → 余 3 → 2 → 余 1 → 1，共 3 次、零浪费。

**A2｜"材料够"从种类数改为"能否凑齐一份"** ★推荐
- 现在 `readyInputs` 是"够的种类数"，`3 种里够 2 种` 与 `2 种里够 2 种` 分不清谁能开火，可能选到永远做不出来的配方。
- 改为布尔 `canCraft`（每样输入都够 1 次的量）作为第一档，`readyInputs` 降为第二档做细分。
- 成本：低。风险：低。

**A3｜材料估算把"同一容器里被多份共用"算错的风险** ★已实施（0.3.0，2026-11-29）
- 问题：`KitchenStock.count` 逐样独立统计，一份材料被同单多道菜共用时会各算一遍 → 多派、派了做不了。
- 实际场景比原描述更常见：一位厨师被 `busy` 占住后，同单其余菜仍会**排队挂到同一人名下**
  （`pickDish` 的 `queuePlan` 分支），三道菜共用一种料时后两条注定做不出来。
- 实现：`CookingTreeBuilder.plan(..., StockQuery query)` 在算 `avail` 时问调用方「这位厨师现在还能拿到多少」；
  `CookingDispatcher` 维护两层账本：
  1. `COMMITTED`（静态，维度@打单机 → 请求 id → 占用记录）：**派出时就自己记账**，不依赖池里的 owner。
     请求从池里消失（完成/撤销/过期）才丢。这样「全店都能做 → owner=null 交本体 claim」的空窗期
     也不会丢账——实测 1.21.1 14:20:48 的三条请求就是这么漏的。
  2. `reservedOutstanding`（本轮，逐条列表）：供 `query` 扣减；同批后续菜立刻能看到前面的占用。
- **最终口径：按容器分桶记账**（`Reserved.byBucket`，桶键 = `c<容器坐标>` / `h<厨师uuid>`）。
  - 为什么放弃前两版：
    - 按厨师分表 → 两人共用储存区时各算一遍；
    - 按「容器集合完全相同」分组 → 储存区**部分重合**时仍各算一遍；
    - 按「有交集就全额扣」→ A 用冰箱1 的料，B 哪怕只有冰箱2、冰箱3（里面一个猪肉都没有）
      也会被凭空扣掉，**可算成负数**；补了新料仍抵不过旧账，一直派不出去。
  - 现在：派出时用 `allocate()` 按本体取料顺序（`SupplyTarget` 的 target 顺序）把这份料
    **落到具体容器**上；判定时厨师只查自己看得见的容器，每个容器取 `max(0, 现有 − 已占)` 再求和。
    A 用冰箱1 → 只有冰箱1 的账变；A 用冰箱2（真共用）→ B 才扣；补料给冰箱3 → 立刻生效；永不为负。
  - 数据源是本体现成的 `MaidSupplySource.find(ingredient, cap)`：它返回
    `SupplyTarget(pos, available)`，本来就是「每个容器有多少」，`KitchenStock.count` 只是把它们加掉了。
- 两个必须踩准的细节：
  - `find` 的 `cap` 是**按每个容器** `min(available, cap)` 截断的。传 `cap = need` 会把有料的容器
    截成 need，再扣掉占用就变 0 → 误判缺料。所以 `countAvailable` 传 `cap + 已占总量`，
    `allocate` 传 `需求 + 已占总量`。
  - 标签型原料只记 `getItems()[0]`（与查询端按 `Ingredient` 求和配套），否则标签里有 3 个物品就 3 倍扣减。
- 派发日志的 `材料=` 现在打成 `猪肉 6->3/4`（现有 → 扣除在途后可用 / 需要），
  与判定同一口径（打印时排除本条自己的占用）；另加 `/mrb diag` 的请求明细
  （菜品×份数 / 本体进度 / 认领者），下次再出现「派了做不出来」可直接定案是缺料、抢厨具还是没人认领。
- 顺手修的 bug：入池失败时原来只 `busy.remove` 释放厨师，**材料占用没回滚**（注释写着「还回去」但没做），
  现在 `releaseLocal` 按引用精确撤掉这一条。

### B. 一次任务的份数（效率）

**B1｜单请求份数上限** ★不必做（2026-11-29 代码核实）
- 口径本来就是「按订单的一种成品」：`publishForCounters` 里 `need = foodList.getInt(id)`，一种菜一条请求。
- 但 OTC 侧已经把上界卡死了：`OrderGenerator.generateFoodList` 的 `maxCount = 2/3/4/5/6`
  （type 0–4），`count = random.nextInt(maxCount)+1`；一台操作台槽 0 只放一张单，
  所以 `need ≤ 6`、`missing ≤ need - covered - pending ≤ 6`。
- 结论：设上限 6 **永远不会触发**，加配置项就是死代码（刚清过一批）。
  真正让一条请求变长的是「配方产 1、需求 6」→ 6 次开火，那是本体多槽的正常用法，不是过快。

**B2｜多槽厨具批量（旧版 `BatchCookingConfig`）——先不移植**
- 旧版是我们自己发 `requested=N` 填满蒸笼/烤箱的多槽。0.5.x 里"份数"由本体 `RecipeNode.count` 表达，
  本体按 `ceil(count/resultCount)` 决定做几次，**预期已经天然支持"一次任务多份"**。
- 待验证：用 `/mrb cookinfo` 看树 + 实测蒸笼放 4 份是否一个任务就填满。确认不支持再考虑加机制。

### C. 并发与厨具占用

**C1｜同一厨具同时只留 1 条未认领请求** ★不必做（2026-11-29 代码核实）
- 原假设「多厨师会抢同一口锅」不成立：`pickDish` 先用 `busy`（池里 owner + 账本 owner）排除已占用的厨师，
  同一轮一位厨师只拿一条，其余走 `queuePlan` 排队；抢不到工作方块的本体会在 `searchWorkBlock`
  返回 null 时等待重试，这是本体自己的排队语义，不是 bug。
- 另：`MAX_REQUESTS_PER_MACHINE=4` 已经封顶，机器不会堆几十条。
- 要做也只能做到「按 capability 数 vs 实际空闲工作方块数」，而空闲方块要等 claim 时才知道，
  算不准会卡住整店派发。收益不抵风险。

### D. 台级 / 库存口径

**D1｜多操作台优先级** ★不必做（2026-11-29 代码核实）
- 原假设「按坐标顺序遍历、缺料的台把配额占掉」不成立：`counters.sort(distSqr(machine))` 按**距打单机距离**排序，
  而且 `published` 只在 `enqueue` 成功时才 +1，缺料/没人能做的台**不消耗配额**。
- 唯一会「先来先占」的是厨师（`busy`），但那道菜是真实存在的任务，占住厨师是正确行为。

**D2｜库存统计跨台串味（可能是隐性 bug）**
- `OrderBridge.availableFoodCounts(level, machine)` 以**打单机**为中心扫描，把范围内所有操作台 + 冰箱的成品合并成一个总数。
- 两台操作台各有一张要 1 份熟猪排的单、冰箱只有 1 份时，两台都会认为"已有 1 份" → 都不派；反之也可能重复派。
- 建议：按操作台分别统计（自身槽 1–12 + 冰箱），共享库存按台顺序贪心扣减。
- 成本：中。风险：中。

### E. 玩家可见的反馈（体验）

**E1｜缺料 / 缺厨具的气泡** ★已实施（0.3.0）
- 实现：`CookingDispatcher.Pass#complain` → `ChatBubbleUtil.setTextChatBubble`，文案直接复用本体的
  `message.maid_restaurant.no_free_block`（参数 = 厨具图标显示名）与 `message.maid_restaurant.missing_item`
  （参数 = 材料第一个候选物品显示名），与本体 `MaidApproachWorkBlockTask` / `MaidGatherMaterialTask.complainMissing`
  的参数格式完全一致；没有可用配方时另有 `message.business.cook.no_recipe` 兜底。
- 只对「最接近能做的那位厨师」发；同一厨师 + 同一道菜 10 秒内不重复（`COMPLAIN_UNTIL`）。
- 原因同时记入 `lastSkipReason`（缺料 / 缺厨具 / 没划工作区），`/mrb diag` 可见。
- **注意**：不叫 `MaidChatBubbleHelper`，所以按类名 grep 找不到——查 `complain(` / `ChatBubbleUtil`。

**E2｜失败冷却** ★价值降级，暂不做
- 气泡侧已有 10 秒去重，`KitchenStock` 有 100 tick 缓存，配方遍历 + 材料估算只在缓存失效后做。
- 再加一层「跳过该菜 100–200 tick」的收益只剩省 CPU，且材料刚补上时要多等 5–10 秒才派单，性价比低。

### F. 落点与"台满"处理

**F1｜操作台 12 格满 → 成品先进附近冰箱**
- 旧版有 `tryStartPrep` + `depositMaidFoodToNearbyFridges`：操作台放不下时，先让厨师把成品存进 24 格内的冰箱，避免拿着菜原地卡住/掉地上。
- 当前落点固定（操作台自身），台满时依赖本体 `MaidStoreDishTask` 行为（记忆里已记：厨师需玩家划仓储/备餐区，否则可能就地处理成品）。
- 建议：先观察实际表现（`/mrb diag` 看是否出现"请求完成但台上没有菜"），再决定是否补。

### G. 打单机订单的库存来源（本轮改动带来的连带问题）

**G1｜已付款单要"成品齐才接"，就需要备货来源** ★需你确认
- 0.3.0 已按要求恢复：打单机（已付款/外送）订单**成品齐才搬上操作台**；挂单夹（到店）单仍然"有空台就占、现做"。
- 副作用：如果店里没有库存、也没有预烹饪，打单机单会一直留在机器里直到过期（顾客流失）。
- 可选方案（三选一，需你定）：
  1. **菜单板驱动闲时备货**：按菜单板上的菜品，在厨师空闲时预做 N 份放进冰箱（相当于"备菜台"）。新增功能，价值最高。
  2. **放宽为"缺料可做"即接**：只要缺的菜"有配方且材料齐"，就允许搬台让主厨现做（回到"看得到就做"）。
  3. **维持现状**：只接成品齐的单，缺货由玩家/预烹饪补。过期是设计代价。

---

## 三、建议的落地顺序

> 2026-11-29 复核：逐项对代码看过一遍，列表已大幅收缩——很多「待做」的前提在 0.3.0 架构里本来就不成立。

1. ~~**A1 + A2 + B1 + E2**~~ → A1 / A1-c / A2 已实施；**B1 核实后不必做**（OTC 每单每种最多 6 份，上限永不触发）；E2 不做
2. ~~**E1**~~（气泡反馈）→ 已实施，见 §二 E1（走 `CookingDispatcher.complain`，不是 `MaidChatBubbleHelper`）
3. ~~**D1 + D2**~~ → **D2 已实施**（`StockPool` 按台顺序扣减）；**D1 核实后不必做**（配额只在入池成功时消耗）
4. **G1** 选定方案后再做（当前维持"成品齐才接"）→ 价值最高的未做项其实是「闲时备货」
5. ~~**C1 / A3 / F1**~~ → **A3 已实施**（按厨师的材料预约）；**C1 核实后不必做**；**F1 待实测**（出现"请求完成但台上没菜"再补）

→ 0.3.0 之后真正剩下的：**F1（待实测触发）**、**G1/闲时备货**，以及玩法层的经营日报/口碑/中控台。

---

## 四、附：旧版关键代码位置（对照用）

- 配方排序：`CookingBridge.findAllRecipes`（0.2.4-fix3，约 2374 行）
- 任务份数/次数：`processCounter` ④「计算本次任务次数/产出」（约 1091–1098 行）
- 多操作台优先级：`scoreCounterMissingIngredientKinds`（约 1244 行）
- 批量厨具：`config/BatchCookingConfig.java`（蒸笼 8 / 烤箱 6 / 烤面包机 2 / 搅拌机 4）
- 备菜与冰箱落货：`tryStartPrep` / `depositMaidFoodToNearbyFridges`

当前实现位置（0.3.0，双线同构）：
- `core/CookingTreeBuilder.java`：`pickRecipe` / `better` / `countReadyInputs`
- `core/CookingDispatcher.java`：`fillRequests` / `publishForCounters` / `publishForClips`
- `core/KitchenStock.java`：`countMaterial` / `hasCapability`
