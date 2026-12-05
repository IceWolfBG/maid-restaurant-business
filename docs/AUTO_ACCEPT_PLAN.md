# 自动接单链路评审与优化方案 v2

> 基线：`0.3.3`（Forge 1.20.1 / NeoForge 1.21.1，两条线调度逻辑一致）
> 涉及：`OrderFetchBridge` / `OrderBridge` / `CookingDispatcher` / `WalkInGreetBridge` / `BusinessManager` / `ProgressionManager`
> 参照：OTC `ordertocook-1.3.6-fabric1.20.1` 反编译源码 + 香草纪元实机配置
> 本文只做分析与方案，**不改代码**。

---

## 0. 相对 v1 的修订

v1 只写了「厨师把打单机订单搬上操作台」这一条链，漏掉了**侍者接待到店顾客**这条独立链，并且有一条判断建立在错误前提上。本轮按 OTC 源码重新核对后修订如下：

| v1 判断 | v2 结论 | 依据 |
|---|---|---|
| P0-2 `acceptDelay` 整机计时，高峰每 3~5 秒来一单 → 永远凑不出 10 秒空窗 | **撤回。** 打单机订单不是随机流，是**每 240 秒刷一整批**，一批只触发一次重置 | OTC `refreshOrders()` 清空后按槽位一次性补满；`ordertocook.json5: orderMachineRefreshSeconds = 240` |
| 只分析厨师取单链 | **补齐**侍者到店接待链（`WalkInGreetBridge`），并发现两处 P0 | 见 §3 / §5 |
| 未区分「打单机单」与「到店单」的责任边界 | 明确：到店单**不卡成品**、直接占台；打单机单卡成品 | `OrderFetchBridge:315` vs `:348` |

---

## 1. OTC 侧事实（先把地基钉死）

这些数字直接决定我们的闸门是否合理，全部来自源码/实例配置：

| 事实 | 值 | 出处 |
|---|---|---|
| 打单机刷新周期（**实例实际值**） | **240 秒 / 4 分钟**（默认 600 秒） | `config/ordertocook/ordertocook.json5` |
| 刷新方式 | `inventory.clear()` 后按 `getUnlockedSlots(level)` **一次性补满**，未处理的旧订单直接被覆盖 | `OrderMachineBlockEntity:334` |
| 每级槽位 | Lv0=1、Lv1=2、Lv2=3、**Lv3=3**、Lv4=4、Lv5+=5 | `OrderMachineBlockEntity:514` |
| 外卖单占比 | **30%**（`deliveryRate`） | 实例配置 |
| 加急单占比 | 10%（`urgentRate`），送达时限 12000t = 10 分钟 | 实例配置 / `ModConstants` |
| 普通单时限 | 36000t = 30 分钟（但打单机内 240s 就会被刷新覆盖） | `ModConstants:33` |
| 到店顾客生成 | 每 **60 秒**尝试一次，按等级概率放行 | `OrderMachineBlockEntity:324` |
| 到店概率（实例） | Lv3=**0.2**、Lv4=0.3、Lv5~7=0.5、Lv8=0.7 | 实例配置 |
| 到店顾客生成前提 | **必须有一把空椅子**（`findEmptyChair` 返回 null 就放弃本次尝试） | `WalkInNpcManager:32` |
| 到店顾客存活 | 生成后 12000t（10 分钟）无条件下场 | `WalkInNpcManager:72` |
| 接待后标签变化 | `tagNpc()` 先 `stripWalkInTags()`，剥掉 `otc_walkin` / `otc_walkin_spawn_*` / `otc_walkin_machine_pos:`，再打 `otc_npc` + `otc_order:<id>` | `OrderNpcManager:1144 / :1387` |
| 剥标签的副作用 | 接待后顾客**不再自动下场**（despawn 只认 `otc_walkin`），会一直等到订单完成或超时 | 同上 |

**核心结论**：4 级以下每 4 分钟只来 3 张单，其中期望 1 张是外卖；到店顾客在 Lv3 期望 5 分钟一位。所以「订单来得太密把延迟重置了」这种情况在这套配置下不存在，瓶颈只可能在**单张订单能不能被处理**上。

---

## 2. 链路 A：厨师把打单机订单搬上操作台

### 2.1 时间轴

| # | 触发 | 动作 | 代码 |
|---|---|---|---|
| 1 | 每 240s | OTC 清空并重建本机全部订单槽 | OTC |
| 2 | 每 10t | 轮询订单号集合，发现新 id → 记 `orderRefreshTimes`、让候选缓存失效 | `OrderBridge.pollOrderRefresh` |
| 3 | 每 10t | 推进在途取单女仆 → 再逐机尝试派单 | `OrderFetchBridge.tickFetch` |
| 4 | 派单 | 打单机单：两段寻路（机器取单进背包 → 走操作台 → 写入槽 0）；夹单：一段（夹 → 台） | `processFetchingMaid` |
| 5 | 每 10t | `publishForCounters` 只认**操作台槽 0 里的订单**；`publishForClips` 只认挂单夹 | `CookingDispatcher:278` |
| 6 | 本体 0.5.3 | 厨师认领请求 → 走位 → 开火（可树状展开）→ 成品进冰箱/操作台 | — |

### 2.2 闸门与真实开销

| # | 闸门 | 值 | 代码 |
|---|---|---|---|
| 1 | `automation.autoAccept` | `true` | `BusinessManager:103` |
| 2 | 排班表「自动接单」 | 开 | `OrderFetchBridge:178` |
| 3 | 等级 ≥ 3 | `LEVEL_AUTO_ORDER=3` | `ProgressionManager:17` |
| 4 | **该机在途取单 = 0** | 硬编码 | `OrderFetchBridge:195` |
| 5 | `acceptDelay` | 200t（10s），**每批重置一次** | `OrderBridge:121` |
| 6 | **打单机单必须成品齐** | `hasReadyFood` 扫操作台+冰箱 | `OrderFetchBridge:222/:315` |
| 7 | 有空操作台（槽 0 空 且 上方是空气） | — | `OrderBridge.isCounterFree:616` |
| 8 | 有空闲厨师（职业/店名/背包空槽/24 格工作半径） | 员工人数上限**已移除**，女仆可任意多；原 `min(等级+1,10)` 与 `MaidUtils.canAcceptWorker` 已删除 | — |
| 9 | 外卖单需 `acceptDelivery` | **默认 `false`** | `AutomationConfig:40` |

延迟账（Lv3、3 张单、成品齐全的理想情况）：
`10s（acceptDelay）` + `每单 10~20s 走位×3 张串行` ≈ **40~70 秒全部上台**，再叠加做菜与送餐。这是正常值，不属于 bug。

---

## 3. 链路 B：侍者接待到店顾客（v1 漏掉的一条）

这条链**完全不经过打单机槽位**，也不看成品库存：侍者从顾客身上生成订单 → 直接放上空操作台 → 由烹饪链现做。所以它和链路 A 是两套独立闸门，必须分开看。

### 3.1 时间轴

| # | 阶段 | 动作 | 代码 |
|---|---|---|---|
| 1 | 每 10t | `tickGreet`：先推进在途接待，再给空闲侍者派单 | `WalkInGreetBridge:98` |
| 2 | 派单 | 逐台激活打单机核闸门 → 挑最近的一个未被认领的 walk-in 顾客 → 打 `business_greet_claimed` 标记 | `:171 / :262` |
| 3 | STAGE 0 | 走到顾客旁 2.25×2.5 格内 → `doGreet`：生成订单物品、`tagNpc` 打正式订单标签、订单塞进**女仆随身背包** | `:415` |
| 4 | STAGE 1 | 走到锁定的操作台；到台后再判一次：槽 0 空就直接放；被占就找同机另一台空台（近的直接放、远的改走）；再不行夹进空挂单夹；**台夹都满 → 订单放回背包，原地每轮重试** | `:541` |
| 5 | 结束 | `finishGreet` → `completeTask`/`failTask` + `resetMaidState` | `:649` |

### 3.2 闸门与超时

| # | 闸门 | 值 | 代码 |
|---|---|---|---|
| 1 | `automation.autoAccept` | `true` | `BusinessManager:99` |
| 2 | 排班表「自动接单」 | 开 | `:201` |
| 3 | 等级 ≥ 3 | 同 A | `:205` |
| 4 | 店名归属 / 员工名额 | Lv3 = 4 人 | `:209 / :213` |
| 5 | 该机必须有操作台 | — | `:217` |
| 6 | **可落单名额 = 空台数 + 空挂单夹数**，扣在途与本轮已派 | — | `:159 / :224` |
| 7 | 女仆背包至少 1 个空槽 | — | `:187` |
| 8 | 顾客、操作台、兜底挂单夹都在女仆 24 格工作半径内 | `RANGE_H=24 / RANGE_V=8` | `:246` |
| 9 | 等待空台/空夹超时 | 200t = 10s | `:80` |
| 10 | **接待总时长超时** | 600t = **30s**（两段路 + 等待共用） | `:82 / :308` |

---

## 4. 逐条复核：v1 的判断哪些站得住

| v1 条目 | 复核 | 说明 |
|---|---|---|
| P0-1 成品门槛没有补货出口 | **成立，且是主因** | `publishForCounters` 只认操作台槽 0，`publishForClips` 只认挂单夹且 4 级解锁。Lv3 遇到"店里没这道菜"的单，永远不会开火；订单在机器里躺满 240s 被下一批覆盖 |
| P0-2 `acceptDelay` 被任意新单重置 | **撤回** | 订单 240s 一批，一批只重置一次，损失 10s/4min，可忽略 |
| P0-3 空候选列表也被缓存 200t | **成立但降级为 P2** | 空列表确实被写入 `readyCache`（`:287`）；但 `availableFoodCounts` 自身有 20t 缓存，真正多等的上限就是 10s，不是分钟级 |
| P0-4 `maxPendingOrders` 是死代码 | **成立，降级 P1** | `:195` 已 `inFlight > 0` 直接 return，`:198` 永远为假；实际每机硬串行。3 张单串行约 40~70s，能忍但不是设计意图 |
| P0-5 孤儿取单状态永久锁机 | **部分成立，降级 P2** | `processFetchingMaid` 有 600t 总超时会自愈；真正永久的是「取单途中把厨师改成侍者」——`isCookMaid` 变 false 后不再进推进循环，`BusinessFetchMachine` 留在身上，`inFlight` 恒 1 |
| P1-2 `acceptDelivery` 默认关 | **升级为 P0** | 30% 的订单是外卖，默认开关关闭时**静默跳过、无任何提示**；4 张单里约 1 张永远不动 |
| 未覆盖侍者链路 | **补齐，发现两处 P0** | 见 §5-B1 / B2 |

---

## 5. 真实问题清单

### P0-A1｜打单机单「没有成品就永远不做」

- 现状：`:222` 与 `:315` 两道 `hasReadyFood` 把订单挡在打单机里；`:222` 的注释写「缺的菜由挂单夹预烹饪线补齐」，但那条线**只读挂单夹**（`CookingDispatcher:1166`），且 4 级才解锁。
- 后果：Lv3 且店里没有这道菜 → 搬不上台 → 不开火 → 库存永远不变。订单 240s 后被下一批覆盖，玩家看到的是"单子在那儿，女仆不理"。
- 修正方向（比 v1 更准）：**把闸门从「已有成品」放宽成「做得出来」**——
  - 有配方且原料账上够 → 允许搬台，占台现做；
  - 没配方 / 原料不够 → 留在机器里（此时搬上台也只是空占台位，和现在的死锁等价，但至少不浪费台）；
  - 已有成品的单保持排前，先出餐。
- 为什么不直接全放行：操作台槽 0 同时是**订单位**和**成品位**，无脑占台会让能出货的单排不上台。

### P0-A2｜外卖单静默跳过

- 现状：`AutomationConfig:40` 默认 `false`；`:315` 与 `:347` 遇到 `Delivery=true` 直接 `continue`，日志零输出。
- 后果：实例 30% 订单是外卖，玩家开了"自动接单"却看着单子不动；激活播报里也没写外卖没开。
- 修正方向：激活播报列出「外卖：关」，并在 `Diag` 里记一条跳过原因（每机 60s 节流）。

### P0-B1｜到店接待失败后 `business_greet_claimed` 泄漏，顾客永久无人接待

- 现状：标记在 `:262` 打上，只在三处显式 `removeTag`（顾客消失 / 已被玩家接待 / `doGreet` 失败）。**`:308` 的总时长超时路径直接 `finishGreet(false)`，没有摘标记**；而 `resetMaidState` 只清女仆身上的 `BusinessGreet*` 字段，不动顾客身上的标记。
- 后果：该顾客在本次生命周期内再不会被任何侍者选中（`findWalkInNpcs:696` 直接跳过），表现为"顾客坐那儿半天没人招呼"。
- 修正方向：把摘标记收口进 `finishGreet`——按 `TAG_NPC` 反查实体、摘 `business_greet_claimed`，所有退出路径统一走这里。

### P0-B2｜放弃接待时订单留在女仆背包，顾客已经带着订单标签

- 现状：`:308 / :401` 放弃时 `finishGreet(false)`，注释写「订单始终留在女仆背包，玩家可取」。但此时顾客已经被 `tagNpc` 打过 `otc_order:<id>`，并且 walk-in 标签已被剥掉——**顾客不会下场，会一直等一张永远不会被做的单**。
- 后果：
  1. 顾客白等（占椅子、占位）；
  2. 订单物品永久占女仆 1 格背包，多次失败后 `hasFreeInventorySlot` 变 false，**这位侍者彻底接不了新顾客**；
  3. 女仆被调走/解散时订单直接丢失。
- 修正方向：放弃前先尝试塞进任意空挂单夹；仍失败则把订单**退回顾客位置掉落**，并把顾客标签回滚（摘 `otc_npc` / `otc_order:*`，恢复 `otc_walkin` 系列）让它重新可被接待——回滚不走 OTC 的私有 API，只用 `addTag/removeTag`。

### P1-B3｜30 秒接待总时长偏紧

- 两段路（女仆 → 顾客 → 操作台）+ 到台后最多 10s 等空台，共用 600t。24 格半径的大餐厅、顾客在角落、操作台在另一头时，正常走位就可能吃满。
- 建议：总时长 600 → 1200（60s）；等待空台/空夹 200 → 300（15s）。配合 B1/B2 的清理，超时也不会再有副作用。

### P1-A3｜每机在途硬串行 + `maxPendingOrders` 失效

- `:195` 直接 return，`:198` 永远为假。默认配置 `maxPendingOrders=3` 没有任何效果。
- 建议：改成 `inFlight >= min(maxPendingOrders, 空闲台数)` 才停；并让 `dispatchForMachine` 一轮内可以连续派多单（每次派完重新计数），而不是派一单就退出。

### P2-A4｜空候选缓存与孤儿取单状态

- 空候选列表写缓存 → 最多多等 10s；改成「空表不缓存」即可。
- 「取单途中改成侍者」会让 `BusinessFetchMachine` 永久残留 → 在 `tickFetch` 里对「非厨师但带 `BusinessFetchMachine`」的女仆直接 `resetMaidState` 并 warn 一次。

### P2-B4｜可观测性

- 两条链的失败分支**几乎全是静默 return**（取单 9 道闸门、接待 10 道闸门）。玩家只会说"没反应"，我们拿不到任何现场。
- 建议：给两条链各加一张 verdict 表（机位 → 最近一次判定 + 原因），接进已有的 `/mrb diag`；`B1/B2` 类异常用 `Diag.warnEvery` 出告警。

---

## 6. 方案分批

> 本节是最初建议；**实际执行以 §8「实施记录」的用户裁定为准**。

### 批次 A｜P0（改动小，先把"没反应"堵掉）

| 项 | 改动 | 风险 |
|---|---|---|
| A1 | `hasReadyFood` 门改为「有成品 **或** 有配方且原料够」；排序保持成品优先。三处调用要同时改：`:222`（派单前）、`:315`（建候选）、`:469`（放台前复核），否则会在半路被挡回 | 中：会改变出餐台占用策略，需要单独实测 |
| A2 | 外卖开关纳入激活播报 + 跳过原因日志 | 低 |
| B1 | `finishGreet` 统一摘 `business_greet_claimed` | 低 |
| B2 | 放弃时订单进空夹 → 退回顾客 → 回滚顾客标签 | 中：涉及 OTC 标签增删，需实测 |

### 批次 B｜P1（吞吐与容错）

| 项 | 改动 |
|---|---|
| B3 | 接待总时长 1200t、等待 300t |
| A3 | `maxPendingOrders` 生效 + 一轮多派 |

### 批次 C｜P2（可观测与清理）

| 项 | 改动 |
|---|---|
| A4 | 空候选不缓存；非厨师残留 `BusinessFetchMachine` 自清 |
| B4 | 两条链 verdict 表接 `/mrb diag` |

### 不做

- **不改 `acceptDelay` 语义**（批量刷新下无问题，改了反而增加与玩家抢单的概率）；
- 不做全局订单队列、不做「跳过打单机直接夹→台」（丢沉浸感，且 OTC 的取单动作是玩家可感知的）；
- 不给烹饪加看门狗（0.3.1 已裁定：烹饪异常归本体）。

---

## 7. 验收

| 场景 | 期望 |
|---|---|
| Lv3，3 张单其中 1 张外卖、1 张店里没库存 | 有库存的两张在 1 分钟内上台；没库存的那张也会上台现做（A1）；外卖单仍被跳过（A2 不做） |
| Lv3，把操作台全部占满后到店顾客 | 侍者夹进挂单夹；台夹都满则订单留女仆背包（B2 不做标签回滚，玩家自取） |
| 接待途中把厨师改成侍者 | 取单状态在 1 轮内被清理，机器能继续派单 |
| 大餐厅（顾客与操作台相距 >20 格） | 60s 内完成接待，不再因 30s 天花板中途放弃 |
| `/mrb diag` | 维持现状（B4 verdict 表不做） |

---

## 8. 实施记录（用户裁定后落地）

用户逐条裁定，**只做下面四项**，其余全部不做。代码已双线落地（版本已升至 `0.3.3`，未提交、未发版）。

| 条目 | 裁定 | 落地内容 |
|---|---|---|
| A1 | 做，但**不做闸门** | 打单机单不再要求成品齐：有空操作台就搬台、占台等菜，与侍者接待同一口径；`hasReadyFood` 只用于排序，成品齐的排前 |
| A1 追加 | 「有空位操作台**和挂单夹**就接」 | 操作台全满时，打单机单改夹进该机器的空挂单夹（`STAGE_TO_CLIP`）；之后由夹单转台分支在有台时搬上台 |
| A2 | **不做** | 外卖单默认仍不接：做出来会打包成外卖袋，现有自动化不能配送外卖袋；酒狐速递站不是每家都有、也不是每个玩家都愿意用 |
| A3 | **改法改变**：直接删除 `maxPendingOrders` | 不做"一次接多单"改造；该参数只有一处读取且不可达，实际每机硬串行。删字段、配置项、`/mrb set` 子命令与状态显示 |
| A4 | **只做空表不缓存** | 候选为空时不写 `readyCache`，避免刚刷新的订单白等一个冷却周期；孤儿取单自愈不做 |
| B1 | 做 | `CLAIMED_TAG` 收口进 `finishGreet`（先摘标记再清 `TAG_NPC`）；建任务失败的回滚也补摘标记并清 `TAG_NPC` / `TAG_MACHINE` |
| B2 | **不做** | 用户裁定：订单留在女仆背包玩家可以取出，不会永久占格；退回顾客位置掉落，NPC 顾客不会吸收；回滚标签能引出"同一顾客两张单"的重复订单问题，若回滚后又不能接单则回滚没有意义 |
| B3 | 做 | 接待总时长 600→1200t（60s）、等待空台/空夹 200→300t（15s） |
| B4 | **不做** | — |

### 8.1 A1 为什么不再拿成品当闸门

原逻辑：打单机单缺成品 → 不搬台 → 操作台槽 0 没单 → `publishForCounters` 不认 → 永远不开火 → 库存永远不变。

关键在**刷新会覆盖**：OTC `refreshOrders()` 是 `inventory.clear()` 后按槽位补满，订单在机器里最多活 240 秒（实例配置）。所以"等库存出现"这条路径根本等不到东西，位置已经被新一批单占了。

改成"有空台就接"之后：
- 缺成品的单同样占台等菜，由烹饪主链现做（`publishForCounters` 只认操作台槽 0）；
- 成品齐的单排前面（`ready` 降序优先级），先出餐；
- 操作台槽 0 同时是订单位与成品位，所以**不无脑堆单**——受空台数量天然限流。

实现细节：`hasReadyFood` 新增 `(Map<String,Integer> available, CompoundTag)` 重载，一轮里所有候选共用一次 `availableFoodCounts` 快照（原本每个候选各扫一次 33³ 方块实体）。

### 8.2 A3 为什么可以直接删

`OrderFetchBridge.dispatchForMachine` 里原本连着两句：

```java
if (inFlight > 0) { return; }
if (inFlight >= GameplayConfig.maxPendingOrders) { return; }   // 永不可达
```

能走到第二句时 `inFlight` 必为 0，`0 >= 3` 恒假。全库只有这一处读取（配置项 + `/mrb set` 显示属于同一参数的其它入口）。

「好几个侍者能同时接单」与它无关：侍者链的容量是 `WalkInGreetBridge.countCapacity` = 空操作台数 + 空挂单夹数，按机器扣掉在途与本 tick 已派，跟 `maxPendingOrders` 没有关系。

### 8.3 B1 的泄漏路径（实证）

`CLAIMED_TAG` 在 `assignGreetTask` 里 `best.npc.addTag(CLAIMED_TAG)` 打上，原先只在三处显式摘：玩家已接待、`doGreet` 失败、`doGreet` 成功。以下三条路径漏摘：

1. **总时长超时**：`processGreetingMaid` 顶部 `> TOTAL_TIMEOUT_TICKS` → `finishGreet(false)`；
2. **等待超时**：`waitOrGiveUp` 超时 → `finishGreet(false)`；
3. **建任务失败**：`createTask` 返回 null 的回滚只清 `TAG_COUNTER/STAGE/START`，`TAG_NPC` 与 `TAG_MACHINE` 都留着（该女仆下一轮会被当成"在途接待"），标记自然也没摘。

`finishGreet` 原本第一件事就是 `data.remove(TAG_NPC)`，清完就查不到顾客实体了，所以 `releaseClaimed(level, data)` 必须放在它之前。修好后所有退出路径统一走 `finishGreet`，摘标记是幂等的（原处已摘也不受影响）。

### 8.4 验收关注点

| 场景 | 期望 |
|---|---|
| Lv3（预烹饪未解锁）、店里没有订单要的菜 | 订单仍会被搬上操作台，厨师现做，不再原地等到被刷新覆盖 |
| 操作台全满、有空的挂单夹 | 打单机单先夹进夹（`[取单入台] 操作台已满，订单 x 先夹进挂单夹` 走 `Diag.flow`，默认静默），台空出来后被转台 |
| 台、夹都满 | 不派单，订单留在机器里（此时确实无处可放） |
| 顾客坐在角落、操作台在另一头（>20 格） | 60s 内能完成接待，不再因 30s 天花板中途放弃 |
| 接待中途超时 / 等待超时 | 顾客身上的 `business_greet_claimed` 被摘掉，下一次仍可被任何侍者接待 |

## 9. 1.20.1 实测两处修复（0.3.3 未发版改动，双线已落地）

### 9.1 接单延迟偶尔失效：刚刷新就取单

**现象**：`acceptDelay=200tick` 下，偶尔打单机刚刷新（伴随 `ORDER_REFRESH` 音效）厨师就把单取走了。

**根因（两处叠加）**：

1. **刷新时间账本与取单桥调度相位错开。** `OrderBridge.pollOrderRefresh()` 只由 `TaskManager.tick()` 的 10tick 节流调用（`dimCache.checkTick`），而 `OrderFetchBridge.getOrComputeReady()` 由 `BusinessManager.tick()` 的 10tick 节流调用（`lastFetchTick`）。两个"上次执行 tick"是独立维护的，相位可能差 1 tick 以上。`getOrComputeReady` 又会在 200tick 缓存命中时直接返回，连 `isPastAcceptDelay()` 都不调。于是 OTC 已经 `inventory.clear()` + 按槽重填出一批新单，而 `orderRefreshTimes` 还停留在上一批的时间（早已过了 10s），延迟判定被直接跳过。
2. **兜底抽取把新一批单当成旧单取走。** 旧候选里记着 `machineSlot`（`F_SLOT`）。女仆走到机器后主循环按 `orderId` 匹配不到（旧 id 已被 OTC clear 掉），`takeOrderFromMachine()` 的 `fallbackSlot` 分支**不校验订单号**直接 `extractItem(fallbackSlot, 1, false)` —— 抽到的正是同一槽位上刚刷新的新一批订单。日志上看起来就是"刷新瞬间被接单"，而且接的是本不该接的新单。

**修复**：
- `pollOrderRefresh` 改 public；`isPastAcceptDelay()` 内部即时轮询一次（幂等，同一批新 id 只会触发一次 `onOrderMachineRefreshed`），`getOrComputeReady()` 在**读缓存之前**也即时轮询一次——检测到新 id 时 `onOrderMachineRefreshed` 会顺带 `OrderFetchBridge.invalidate()` 清掉旧候选缓存。
- `takeOrderFromMachine()` 到达机器后再次 `isPastAcceptDelay()`：寻路这几秒里若机器又刷新了，旧单失效，本单作废。
- `fallbackSlot` 兜底抽取补上 `orderId` 校验（空 id 才允许盲抽），旧 id 对不上就不抽。

### 9.2 订单夹进挂单夹后不刷顾客

**现象**：订单从打单机放进操作台会正常刷一个顾客；台满时把同一张单夹进挂单夹，顾客不刷，做好的菜没有可交付对象。

**对齐 OTC 源码**：`OrderMachineScreenHandler.OrderSlot#onTake` 在**玩家从打单机拿走订单的那一刻**调 `NormalOrderNpcManager.spawn(...)`（条件 `!Delivery`），并不是等订单放上操作台才刷。OTC 的 `onOrderAccepted()` 只负责清空本批订单并把机器动画复位 IDLE，不生成顾客。

**根因**：我们把生成顾客挂在了"订单成功放入操作台槽 0"之后，而且只在 `!fromClip && !delivery` 时执行。台满时订单先夹进挂单夹（`STAGE_TO_CLIP`），`placeIntoClip()` 不刷顾客；等台空出来由夹→台分支（`fromClip=true`）转台时，为避免 walk-in 单重复生成顾客又不会再刷——这批单的顾客就永久缺失。

**修复**：把 `OrderBridge.spawnCustomerForOrder(level, machine, extracted.getTag())` 移到 `takeOrderFromMachine()` 里、和 OTC `onTake` 同一时刻（补完 NBT 之后、`onOrderAccepted()` 之前）；删除入台成功处的生成。外卖单仍由 `spawnCustomerForOrder` 内部的 `if (delivery) return` 跳过；挂单夹的 walk-in 单不经过 `takeOrderFromMachine`，不会重复生成。

**验收关注点**：
- 刷新后立刻看机器：在 `acceptDelay` 内不应有厨师走向打单机；满 10s 后才开始取单。
- 台满 + 有空夹：订单夹进去的同时机器旁就刷出顾客（`DD` 订单号对应 `OrderId` 标签），之后夹→台不会再刷第二个。
- 正常入台路径：仍然只刷一个顾客，不重复。

### 9.3 烹饪中的厨师被自动接单抢走

**现象**：厨师正在厨具前烹饪（`MaidExecuteCookStepTask` 运行中）就被派去自动接单，烹饪被打断。

**根因**：烹饪由本体驱动，不会写本模组的 `isOccupied` / `taskTracker` / `TaskManager` 任务（`CookingBridge` 全库没有 `setOccupied`/`startTask`，`BusinessCookCounter` 这个 NBT 键只有读没有写）。取单桥 `findFreeCook` 原来只查这三样，于是把真正在做饭的厨师当成空闲；派单时写入的 `WALK_TARGET` 还会顶掉本体靠 `TARGET_POS` 每 10tick 续约的烹饪导航。

**修复**：`findFreeCook` 在 `TaskManager.hasMaidTask` 之后加 `MaidUtils.hasActualWorkSignal(maid, level, true)` 现场核对——`TARGET_POS` / `TARGET_TYPE` / `EXECUTE_COOK_STEP` / 导航 / 各 PersistentData 在制标记任一为真即跳过（`includeTaskFlags=true` 已覆盖 `taskTracker`）。只有「标记忙碌但没有任何真实信号」的幽灵才 `setOccupied(false)` 复用。判据与 `PlayerOrderBellBridge.findCandidate` 已统一，避免两处对「在制」口径不一致。

**验收关注点**：厨师在炒锅/烤箱前干活时不会被派去取单；真空闲（无目标、无导航、无任务标记）的厨师仍能正常接单。

## 10. 打单机接单要求 OTC 空椅（0.3.3 未发版改动，双线已落地）

**需求**：厨师从打单机抽单那一刻给订单刷顾客（对齐 OTC `OrderSlot#onTake`），没有空椅顾客无处落座，做好的菜没有交付对象。派单前要求机器附近有空 OTC 椅子；侍者自动接单不需要此检查（到店顾客刷新由 OTC 自己判空椅）。

**没有可直接调用的 API**：OTC 没有 public 的空椅查询。`OrderMachineBlockEntity.hasChairAround(ServerPlayer)` 是 private、只判"有椅子"不判"空椅"，还带 200t 缓存；`OrderNpcManager.findEmptyChair(ServerLevel, BlockPos)` 是包私有，但正是 OTC 到店顾客刷新的同款判定（纯读、无副作用）。三个 jar（Forge / NeoForge / Connector-Fabric）方法名均保留明文，参数个数一致。

**实现**（新增 `core/EmptyChairCompat`，双线）：
- 反射按「方法名 `findEmptyChair` + static + 2 参数」匹配，不写死参数类型（Fabric 版是 intermediary 名、Connector 运行时重映射）；返回值只判 `null`，不做类型强转。
- 按机器 200tick（10s）缓存，对齐 OTC `hasChairAround` 的缓存节奏；`findEmptyChair` 扫半径 24、垂直 ±8，不能每 0.5s 跑一次。
- OTC 未安装 / 反射失败 → 返回 `true`（不拦），只写节流日志，避免锁死自动接单。
- `OrderFetchBridge.dispatchForMachine` 只对 `!cand.fromClip`（打单机来源）候选检查，无空椅 `continue`；挂单夹夹→台只是搬单，不检查。侍者链不动。
- `clearRuntimeState()` 一并清空空椅缓存。

**为什么不把 `DELAY_FETCH` 从 10t 改成 200t**：它同时驱动 `tickFetch` 里的在途取单状态机（走到机器 → 抽单 → 去台/去夹）和派单，改成 200t 会让每段各等最多 10s，还把 `acceptDelay=200t` 的实际语义变成 10~20s，且容易撞 600t 总超时。真正重的活已有 200t 的 `READY_CACHE_INTERVAL` 缓存，空椅检查也按 200t 缓存，降频并不省什么。

**验收关注点**：椅子全坐满时厨师不去打单机取单；腾出空椅后 10s 内开始取单；挂单夹转台不受影响；有空椅时接单照常。

## 11. 移除打单机营业保活（0.3.3 未发版改动，双线已落地）

**现象**：在 OTC 打单机上点「休息」后 4~5 秒就被自动改回营业，玩家无法手动停业。

**根因**：`CookingDispatcher.ensureMachineOpen()` 每轮派发（10tick）检查打单机 `active`，停业就用反射写回 `true` 并调 `refreshOrders()`，由 `automation.keepMachineOpen=true`（默认）驱动。OTC 的 `active=false` 时 `tick()` 不再刷新订单/生成到店顾客，本来就是「没有订单来源 → 女仆正常闲着」的预期行为，不是故障。保活无法区分误关与有意休息，且配置说明承诺的「排班表歇业可真正停业」在实现里根本没检查排班表开关。

**用户裁定**：保活是完全不必要的功能，整体移除——尊重玩家在 OTC 打单机上的手动休息决定；停业导致没活干是正常行为，不再代为开机、也不加停业告警。

**删除清单**（双线）：
- `AutomationConfig`：`KEEP_MACHINE_OPEN` 定义、`keepMachineOpen` 字段、默认值与加载赋值，`automation.toml` 不再生成该项。
- `CookingDispatcher`：派发循环里的 `ensureMachineOpen()` 调用、方法本体；只服务于它的 `activateMachine()` / `callMachineMethod()` / `MACHINE_METHODS` 反射缓存一并删除。诊断用的 `isMachineActive()` / `ACTIVE_FIELD` 保留，`/mrb diag` 仍能显示打单机营业状态。
- `PipelineDiagnostics`：开关摘要里删掉「维持营业=…」。
- 三个测试实例已有的 `automation.toml` 中旧 `keepMachineOpen` 段落也已清理，避免残留误导。

**验收关注点**：打单机点休息后保持停业，不再出现「已按 automation.keepMachineOpen 代为开启」日志；重新开张后订单刷新与自动接单照常；`/mrb diag` 仍能显示该机营业状态为关。
