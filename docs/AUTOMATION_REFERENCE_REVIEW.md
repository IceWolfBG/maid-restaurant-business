# 参考 `MaidRestaurantAutomation`（第三方 0.2.4-fix3 改造版）的可借鉴点与落地方案

> 对象：`D:/Download/MaidRestaurantAutomation-main.zip`，作者 Yiva-1693，MIT。
> 声明基于我们的 `forge-1.20.1` 分支改造，保留原始版权。**MIT 允许复用，但本方案一律走「借鉴思路、自己重写」**，
> 只在「机制怎么设计」层面参考，不复制其源码；引用其代码仅用于说明问题，落地方案都按我们现有架构重写。
> 本轮只讨论，不动代码。

## 0. 背景差异（先说清，避免照搬）

| | 他们（Automation 1.0.3） | 我们（Business 0.3.2） |
|---|---|---|
| 基线 | 我们的 0.2.4-fix3 | 0.3.2（0.5.3 本体） |
| 路线 | 删掉排班表，新建「餐厅调度显示器」当控制中心；只做堂食 | 保留排班表并加配方制；对接 OTC 打单机 |
| 与本体交互 | **12 个 Mixin** 直接注入本体任务类 | **0 个 Mixin**，全反射 + 公开 API |
| 测试 | `RegressionChecks` 离线断言，`build` 强制跑 | 无，靠双线编译 + 实测 |
| 树状烹饪 | 无（0.2.x 时代没有） | 有，配方制叶子展开 |

**结论先行**：值得学的是「故障判定与恢复」和「工程约束」这两块，不是他们的产品形态；他们的 Mixin 策略我们**不跟**
（零 Mixin 是我们的跨版本资产），只有「产物交接」这一处可能需要重新权衡。

## 1. P0：进展看门狗，替掉「只看位移」的自愈

### 他们的做法

`WorkProgressWatchdog`（60 行）：把「有进展」定义成**四个信号任一成立**——

1. 工作对象变了（换了请求/换了目标）；
2. `revision` 变了（外部传入的单调量：可用背包内容哈希、`request.remain`、目标相位）；
3. 位移平方 ≥ 0.0625（0.25 格）；
4. `executing`（**只有真实任务 tick 才上报**）。

四者都不成立且持续超过 graceTicks 才判停滞；恢复后进入 cooldown，避免反复恢复。
注释里两句关键话：

- 「任务存在、忙碌标记和合成心跳本身不算进展」——心跳是自己写的，永远在续期，等于没有；
- 背包哈希**故意排除时间类 NBT**（保鲜/腐坏计时会持续变，会被误当成进展而掩盖停滞）。

`MaidWorkRecovery` 里 `isCookingBehaviorActive` 只认 `MaidCookingTask.tick` 的注入上报（60 tick 窗口），
明确不回读 `TaskManager` 的心跳。`canWorkNow` 排掉坐下、睡觉、非 WORK 班次、无 AI、普通骑乘。

### 我们的现状（`core/MaidUtils.java:400` `checkAndResetStuckMaids`）

- 只比对「起点位移 < 1.0 格 + 超时」；
- 两个续期口会**永久掩盖停滞**：`maid.isPassenger()`（坐在厨凳/骑乘一直续期）和
  `MemoryUtil.isTarget(EXECUTE_COOK_STEP)`（行为树卡在这个相位也一直续期）；
- 起点固定在 `startTask` 时，中途移动又绕回来会被当成「没动」；
- 超时后直接 `resetMaidState`，而它第 2 步就 `releaseRequests` —— **把正在做的烹饪请求清掉**。

### 落地方案

1. 新增 `core/WorkWatchdog`（与他们的结构同构，但字段按我们的语义写）：
   `graceTicks=200`（10 秒）、`cooldownTicks=600`（30 秒）。
2. 判「有进展」的信号换成我们读得到的：
   - 请求 UUID / `root` 身份变化；
   - `anyStarted(root)` 的节点集合变化、`root.getProgress()` 变化；
   - **可用背包哈希**（`Item.getId` + `count`，**跳过时间 NBT**）；
   - 位移 ≥ 0.25；
   - 「真实在工作」：我们没有 Mixin，退化为「`isTarget(EXECUTE_COOK_STEP)` 且（位移或背包或节点进度在变）」
     —— 即**相位本身不再单独作为续期理由**。
3. 恢复动作从 `resetMaidState` 换成 `resumeCooking`（见第 2 条）。

**风险**：本体在「等锅空出来 / 排队等工位」时不推进任何信号，10 秒后会触发一次恢复。
恢复是幂等的且保留请求，代价只是重走一遍流程，可接受；若日志显示刷恢复，把 grace 提到 400。

## 2. P0：恢复 ≠ 重置——卡住的是行为树，不是请求

### 他们的做法

`MaidWorkRecovery.resume()` 明确写：**「不能调用 `resetMaidState`：它会删除烹饪请求和锅内输入缓存」**。
改为：`brain.stopAll` → 释放 `BlockUsage` 里本请求占的 targets → 清 `WALK_TARGET/PATH/CANT_REACH/LOOK_TARGET`
→ 下坐骑 → `maid.refreshBrain(level)` → **把缓存的锅（`CACHED_WORK_BLOCK`）放回去** → 重置本体的
`CheckRateManager` 节流键（`ApproachCookBlock`/`GetFromStorage`/`SearchCookBlock` 设为 5），让它立刻重试而不是等冷却。

另外区分了两类状态：有请求的「行为树停滞」和无请求但还坐在椅子上/还留着 `TARGET_POS` 的**孤儿状态**。

### 我们的现状

`resetMaidState` 是唯一的收尾手段，它 `releaseRequests` + `releaseBlockUsage` + 清全部大脑记忆 + 重置 AI。
对「配送/挂单/收餐」这类我们自己造的流程是对的；对**本体的烹饪请求**就是误杀。

### 落地方案

新增 `MaidUtils.resumeMaidWork(level, maid)`（不动 `resetMaidState`）：

```
brain.stopAll(level, maid)
BehaviorUtils.eraseTargetPos(maid)                  // 已有兼容封装
只释放 request.targets 里的 BlockUsage              // 不要全量 release
清 WALK_TARGET / PATH / CANT_REACH / LOOK_TARGET
若是 SitEntity 且空 → stopRiding + discard
maid.refreshBrain(level)
回填 CACHED_WORK_BLOCK（通过反射读，读不到就算了）
CheckRateManager 三个键重置                       // 反射，失败静默
```

`checkAndResetStuckMaids` 改成：**有烹饪请求 → `resumeMaidWork`；无请求的残留态 → `resetMaidState`**。

**风险**：`refreshBrain` 会重建职业行为，若我们有自己的常驻任务挂在脑中，需要确认它们能被重建（我们的
`MaidServeMealTask` 是本体常驻任务，属本体 brain，`refreshBrain` 会一并重建）。这一点要在 1.20.1 实测。

## 3. P0/P1：产物暂存 + 背包限流（对应我们一直没做的 12.1 限流）

### 他们的做法

`CookOutputBuffer extends ItemStackHandler`：

- 槽位从 0 开始**动态扩容**，随女仆 `PersistentData` 持久化（`MraCookOutputs`），有内容才写、清空即删键；
- `receive(inv, output)`：先 `insertItemStacked` 塞背包，塞不下才存缓冲；
- **存在未清空的缓冲时，不再给该女仆追加制作**（自然限流，不会满包越堆越多）；
- 空位出现后回填；正常死亡参与掉落。

### 我们的现状

- 树状烹饪的中间产物由本体 `cookTick` 直接进 `maid.getAvailableInv(false)`；
- 背包满时本体走 `ItemUtils.getItemToLivingEntity`，主手占用就**生成掉落物** → 父节点 `MaidWorldView.held()` 看不到
  → 静默卡住 / 重复做料；
- 设计稿 12.1 的限流一直没做（等实测）。

### 落地方案（三选一，建议先做 A）

**A. 派单前预检（无侵入，推荐先做）**
`pickDish` 选中厨师后，估算本次请求的**中间产物峰值占用格数**：取树里所有非叶子节点的产物物品集合
（同一物品不重复计），与 `maid.getAvailableInv(false)` 的空槽数对比，不够就跳过这位厨师（记一条诊断原因）。
纯读，不改任何人的行为，能挡住绝大多数「做到一半满包」。

**B. 掉落物捡回（无 Mixin）**
每 20 tick 扫女仆周围 2 格内的 `ItemEntity`，若物品属于本次请求的产物集合且 `age < 100` → 收回背包；
收不下就存到 per-maid 的 NBT 缓冲（结构参考他们，但字段自己定），空位出现再回填。
风险：可能误捡玩家丢的东西 → 只认「本请求产物 + 短时间内生成 + 女仆站在锅/操作台 3 格内」。

**C. Mixin 注入交接点（最准，但破坏零 Mixin）**
挂 `ItemUtils.getItemToLivingEntity`：产物交给女仆时先试塞背包，失败进缓冲。
只此一处，代价是引入 mixin 基础设施与版本脆弱性。**建议放最后，除非 A+B 都不够。**

## 4. P1：守恒转移（抽出后插不回就丢）

### 他们的做法

`SafeItemTransfer.move()`：**模拟抽取 → 按目标实际接受量反算 → 才实际抽取** → 若适配器多给了，多出的先退回来源；
插入失败余量按「原槽 → 全容器 → overflow 回调」三级回退。注释点明动机：「模拟整份请求、却按来源单格数量算实际
取出数，可能得到负数」。

### 我们的现状

我们没有统一工具。`CookingDispatcher` 里的成品直取只**计数**不搬（安全），但凡是「先 `extract` 再 `insert`」的
自写路径都有同样的隐患（备餐、配送、挂单夹落单）。

### 落地方案

新增 `core/ItemMove`（名字自定），照「模拟→反算→实取→余量三级回退」实现，然后把我们所有
`extractItem` + `insertItem` 组合的调用点逐个换过去。**这一步是纯收益，风险最低，建议排在最前面做。**

## 5. P1：取料前退多余原料（背包被多组料堵死）

### 他们的做法

`IngredientReturnRecovery.beforeAttempt`：实际到达容器、真正取料前，按当前配方剩余批次算出「该保留多少」，
**锅内已有的输入当作虚拟负槽位排在前面优先抵扣**（避免锅里有油还再取一份油），再把多余的食物原料退回该容器；
工具/厨具/餐盘不碰；持续 10 秒无进展才触发，最多 60 秒一次。

### 我们的现状

账本（`CookingLedger`）只管「我承诺了多少料」，不管女仆背包里实际拿多了多少——本体一次抓一把，
多取的部分留在背包里，会挡住后续取料，也是「锅里有一份油、背包又摸出一份」这类现象的温床。

### 落地方案

暂不做全量。先加一条**诊断**：在 `[派单]` 日志里输出「本请求需求 vs 该女仆背包里该原料实际持有量」，
跑一局看有没有明显多取。确认有再按他们的思路做退料（退料要小心：只退食物原料，工具/耐久/带 NBT 的一律不碰）。

## 6. P1：寻路让行

### 他们的做法

`MaidNavigationRecovery`：每秒检查一次「有任务、未到达 `closeEnoughDist`、3 秒无进展」；沿朝向扩展 AABB 找挡路同伴；
让行规则明确（**对方没 WALK_TARGET（在干活/静止）我让；双向相遇按 UUID 大者让**，避免两人同时左右摇摆）；
让行点是 5 个候选（左、右、左后、右后、正后），要求已加载、在工作范围、非流体、下方实心、无碰撞、无其他女仆、
`createPath` 可达；让行 40 tick 后恢复原 `WALK_TARGET`。全程不改实体坐标。

### 我们的现状

我们的自愈直接 `resetMaidState`，在窄厨房里两名女仆相遇时容易互相卡死 → 双双被重置 → 双双丢任务。

### 落地方案

新增 `core/NavYield`，只做「让行」不做「重置」：每秒检查，满足条件时临时写 `WALK_TARGET` 到侧方可达点，
40 tick 后精确还原原目标，且**每 tick 续约**（符合我们的 WALK_TARGET 铁律）。
注意我们已有的 `MaidAwaitTask` 会抹限制外目标——让行点必须落在 `isWithinMaidRange` 内（他们也是这么做的）。

## 7. P2：激活缓存 + 维度作用域

- **`ActivationCache`**：维度 → 已激活打单机集合，`onLoad` 注册、卸载移除。我们现在每轮遍历/扫描打单机，
  可以加一层「有玩家的打单机才进主循环」的过滤。
- **`DimensionScope.LocalMap`**：`ThreadLocal` 记录当前世界，静态缓存自动按世界隔离，`release(world)` 一次清干净。
  我们已经两次在「`BlockPos.asLong` 不含维度」上栽过（`RecipeBooks`、`BOARD_CACHE`），这类缓存还会继续加，
  值得一次性换成作用域缓存，而不是继续手拼 `dim@pos` 字符串。

## 8. P1（工程收益最大）：离线回归测试

### 他们的做法

`src/test/java/.../RegressionChecks.java`：一个 `main()`，`check(条件, 说明)` 累加计数，`build.gradle` 里
`tasks.register('regressionTest', JavaExec)` 并 `check.dependsOn(regressionTest)` → **`build` 自动跑**。
断言数上万（循环展开）。关键是他们把判定逻辑抽成了**不依赖运行时的静态方法**
（`DispatcherData.matchesCookingStation`、`SafeItemTransfer`、`CookOutputBuffer`），所以能在无客户端/服务端时跑。
另有 `tools/check_mixins.ps1` 校验 jar 内 mixin 配置与 class 一一对应（我们没有 mixin，可换成校验
lang key / 贴图引用 / 配方书 NBT 往返）。

### 我们的现状

零测试。历史上「`getIngredientCount` 单位搞错」「`capacityOf` 单位搞错」「`anyStarted` 只看根」这类
**静默少做料**的 bug 全是实测才发现，成本极高。

### 落地方案

1. 先给三个纯逻辑类补 `RegressionChecks`：`CookingTreeBuilder`（展开深度/环检测/数量折算/产能）、
   `CookingLedger`（占用/释放/桶隔离）、`RecipeBooks`（`validate` 的各拒绝分支）。
2. 加 `regressionTest` 任务并挂到 `check`，`-x test` 时仍会跳过（我们现有构建命令不用改）。
3. 每条断言用中文说明，失败信息直接可读。

**这是我建议的第二优先做的事**——它不修 bug，但它让后面每一条改动都变便宜。

## 9. P2：工位绑定（厨师不能借别人的锅）

他们让厨师显式认领炒锅/汤锅/蒸笼，未认领不能接单，且**删掉了「工位不匹配就换一口锅」的兜底**
（文档里记录：那两层兜底导致「炒锅厨师收到汤锅请求 → 工具不足」）。

我们的派单是「按节点 capability 找工作方块」，多厨师共用厨房时可能抢同一口锅。要不要做绑定是**产品决策**：
- 好处：多厨师并行更可预测，不会互相抢锅导致反复重来；
- 代价：玩家必须手工绑定，且我们 0.3.2 的配方制是多层树（可能同时要锅 + 案板 + 灶），绑一个工位可能不够。

**建议先不做**，等实测出现「两名厨师抢锅」的实际现象再议。

## 10. 不建议跟的

1. **删排班表改显示器**：他们整套 GUI/配置/绑定都围绕新方块重写，我们 0.3.2 刚把配方制挂在排班表上，
   路线冲突，改了等于推翻 0.3.x。
2. **12 个 Mixin**：零 Mixin 让我们 1.20.1/1.21.1 双线共用一套逻辑、跟着本体升级不炸。只有第 3 条 C 方案
   有可能值得破例，且要单独评估。
3. **玩家直接下单 / 托管退款 / 营业额**：那是另一条产品线（他们不做外卖、只做堂食），我们可以后面作为玩法扩展单独评估，
   与本次稳定性议题无关。
4. **菜单背景上传**：我们已有 `menu_bg_builtin` 机制，他们的分片上传 + PNG 校验可以留作参考实现，优先级低。

## 11. 建议顺序

| 序 | 事项 | 依赖 | 改动面 |
|---|---|---|---|
| 1 | 守恒转移工具 + 替换现有 `extract`/`insert` 组合 | 无 | 小，纯收益 |
| 2 | 离线回归测试（先覆盖树构建 / 账本 / 书校验） | 无 | 中，只加不改 |
| 3 | 进展看门狗 + `resumeMaidWork`（恢复不重置） | 1、2 完成后更安全 | 中，动自愈主链路 |
| 4 | 派单前背包预检（限流 A 方案） | 无 | 小 |
| 5 | 寻路让行 | 3 | 中 |
| 6 | 激活缓存 / 维度作用域缓存收口 | 无 | 小～中 |
| 7 | 取料多取诊断 → 视结果决定是否退料 | 需实测数据 | 小（诊断） |
| 8 | 产物暂存（B 或 C） | 4 的实测结果 | 中～大 |
| 9 | 工位绑定 / Jade / 玩家下单 | 产品决策 | — |

## 12. 待用户确认

1. 第 1、2 条（守恒转移 + 回归测试）是否现在就做？它们不影响现有行为，但会占一轮工作量。
2. 第 3 条要动自愈主链路，建议等 0.3.2 配方制实测结论出来再做，避免两件事的现场混在一起。
3. 「产物暂存」走 A（预检限流）还是直接上 B/C？

---

## 13. 落地前的核实结论（2026-11-30 晚，0.3.2 实测后）

用户要求「确定真值得且对本项目有益再吸收」。核实代码后，**上面第 1、2 条的原始判断有误**，
这里完整记录反证，避免以后又照方案重做一遍。

### 13.1 三条反证

**反证一：烹饪根本不进 `taskTracker`。**
`MaidUtils.startTask` 的调用点只有五个：`delivery` / `fetch_order` / `packaging` / `bell_order` / `greet`。
`MaidTaskInfo.taskType` 的注释里写着 `"cooking"`，但**没有任何一处登记烹饪**。
所以 `checkAndResetStuckMaids` 永远不会看到烹饪女仆，「超时 reset → 释放烹饪请求」在这条路径上不存在。

**反证二：幽灵自愈对烹饪是「放行」而不是「误杀」。**
`checkAndResetIdleStuckMaids` 的判据是 `hasActualWorkSignal`，其中第 7 条
「大脑里有 `TARGET_POS` / `TARGET_TYPE` 就算在工作」，而本体烹饪全程持有这两个记忆。
第 3 条的 `BusinessCookCounter` 是历史遗留键（**只有读，没有写**），本条对烹饪恒为 false，靠第 7 条兜住。

**反证三：本项目已经有一层「看门狗雏形」。**
`checkAndResetIdleStuckMaids` 自带 `SELF_HEAL_GRACE_TICKS = 200` 宽限、分类切换清零、
「忙碌但无信号」与「不忙但残留导航」两种检测。方案第 1 条说的「只看位移」只对
`checkAndResetStuckMaids` 成立，而那个函数管的是我们自己的流程，那些流程用 reset 是**对的**（请求该退）。

### 13.2 于是真正的问题反过来了

现有体系对烹饪是「只保护、不检测」：只要本体还挂着 `TARGET_POS`，自愈一律放行——
**真卡住时也放行**。0.3.2 把烹饪从「一步」变成「多层树」，任何一步卡住都是永久卡住，
玩家只能手动拆锅/重开。这才是缺口。

### 13.3 本轮实际吸收（3 项）

| 吸收项 | 形态 | 为什么这个形态 |
|---|---|---|
| 烹饪看门狗 | 新增 `core/CookingWatchdog`（独立判据，不动三层自愈） | 判据换成本项目读得到的：位置(0.25 格) + 背包指纹(物品+数量，**不读 NBT**，避免保鲜计时冒充进展) + 坐姿。45 秒（坐着 90 秒）三样全静 = 卡住。零回归风险 |
| 保留式恢复 | 新增 `MaidUtils.resumeCookingMaid` | 必须有：看门狗若直接 `resetMaidState` 就变成自己制造误杀。连续 3 次恢复无效才降级为 reset，防死循环 |
| 搬运算术修正 | `DishwashingBridge` / `RestockBridge` 各一处「先记账后取物」改「先取后记账」 | 这是方案第 4 条在本项目**唯一真实对应**的隐患：`extractItem` 返回空也会把 BlockState 计数加上去（凭空多出干净盘子/皮革） |

两处**没有照抄**的细节：

- 他们恢复后要回填 `CACHED_WORK_BLOCK`（自己维护的静态缓存）；我们的锅存在女仆 TaskData
  （`ModTaskDataKeys.WORK_BLOCK_CACHE`）里，清大脑记忆不会丢，**不需要回填**。
- 他们要「重置 `CheckRateManager` 三个键」；我们本体 0.5.3 的类叫 `CheckRateHelper`，
  有 `clear(UUID)` 一次全清（本体 `MaidTracker` 自己就这么用），比逐键重置更彻底。

顺带补了一条**始终输出**的 `Diag.info`：0.3.2 实测日志里配方展开链路零输出，
「展开没生效」和「展开了但没派单」在日志上无法区分。现在每次展开打
`[配方展开] 目标=… 需求=…份 层深=… 子节点=… 配方=…`（INFO 级，按物品 5 秒节流）。

### 13.4 本轮明确不吸收（含理由）

| 方案条目 | 决定 | 理由 |
|---|---|---|
| 守恒转移通用工具（`SafeItemTransfer`） | 不做 | 本项目 46 处 `extract/insert` 绝大多数是「已知数量的定点搬运」，不存在他们那种「模拟整份请求、按单格数量反算得到负数」的写法。造抽象层要双线改 46 处，风险 > 收益。只做 13.3 那两处顺序修正 |
| 离线回归测试（`RegressionChecks`） | 不做 | 他们的前提是「判定逻辑已抽成不依赖运行时的静态方法」。我们的 `CookingTreeBuilder` 直接吃 `RecipeNode` / `Ingredient` / `ServerLevel` / `RecipeCacheBuilder`，纯 JVM 起不来；要离线测必须先做「算法与 MC 类型解耦」的大重构（双线两遍）。用 `Diag.info` 的可复盘日志替代 |
| 派单前背包预检 / 限流（方案 3-A） | 不做 | 用户此前明确「先不做限流，等实测」；本轮两侧实测（Forge 9 元、Neo 7 元订单闭环）也没出现满包掉地 |
| 寻路让行（`NavYield`） | 不做 | 两实例实测 `卡住自愈` 与 `幽灵忙碌自愈` 均 **0 次**，没有撞车现象；而让行要越权写 `WALK_TARGET` 并在 40 tick 后精确还原，是对「移动铁律」的高风险操作 |
| 产物暂存（`CookOutputBuffer`） | 不做 | 依赖限流的实测结论；且需要 per-maid 持久化缓冲，属中大型改动 |
| 激活缓存 / 维度作用域缓存 | 不做 | 现有 `RecipeBooks`、`BOARD_CACHE` 的 key 都已带维度，没有实际 bug；等新加缓存时再按作用域写，不为「可能的将来」先造框架 |
| 工位绑定 | 不做 | 产品决策，且多层树可能同时要锅 + 案板 + 灶，绑单工位会挡路 |

### 13.5 实测基线（本轮日志，作为回归参照）

| | Forge 1.20.1 | Neo 1.21.1 |
|---|---|---|
| 本模组 ERROR | 0 | 0 |
| 卡住自愈 / 幽灵自愈 | 0 | 0 |
| 订单闭环 | 下单 9 元 → 收入 9 元（含小费 1） | 下单 7 元 → 收入 7 元（含小费 1） |
| 配方 GUI 拒绝提示 | — | 6 次（4 次非烹饪指南、2 次书里有展开子配方），提示文案正确 |
| 配方展开日志 | 无（当时没有） | 无（当时没有） |

结论：**没有崩溃和异常，业务闭环正常**；但「配方成功入槽 → 派单展开」这条链路当时没有日志证据，
下一轮实测要靠新加的 `[配方展开]` 行确认。

### 13.6 下一轮要验证的三件事

1. 放入一本合法基础配方书 → 日志出现 `[配方展开]`，层深 ≥1；
2. 只有米没有米饭时能否派单、气泡喊的是「米」还是「米饭」；
3. 一单用米做米饭、另一单直接要米饭，是否超发（账本按叶子递归后应不超发）。

### 13.7 第二轮实测（带看门狗 + 展开日志，2026-11-30 20:34~20:41）

**结论：配方制链路已确认生效，#1、#2 通过；#3 无证据；看门狗未被验证。**

| 项 | Forge 1.20.1 | Neo 1.21.1 |
|---|---|---|
| 本模组 ERROR / WARN | 0 / 0 | 0 / 0 |
| `[配方展开]` | 9 行（辣椒炒肉 ×5、米饭 ×4） | 6 行（各 ×3） |
| 展开结果 | 辣椒炒肉 需求2份 → 5 子节点（`pot/stir_fried_pork_with_peppers`）；米饭 需求2份 → 4 子节点（`stockpot/rice_1`） | 需求3份，同上 |
| 层深 | 1（子节点是叶子，未再展开） | 1 |
| 卡住自愈 / 看门狗恢复 / 放弃 | 0 / 0 / 0 | 0 / 0 / 0 |
| 订单闭环 | 下单 14 元 → 收入 14 元（含小费 2），约 90 秒 | 订单完成 11 收益，约 2 分钟 |

**关键证据（Neo）**：20:34:26 订单检查报「青椒炒肉盖饭 需要 3、现有 0」，20:34:56 起出现
`目标=cooked_rice 需求=3份 层深=1 子节点=4 配方=stockpot/rice_1`——即**只有米、没有米饭时，
按书把米饭展开成 `rice_1` 配方并派单成功**，20:36:27 订单完成。这就是 #2 的正例。
`层深=1` 说明树是「盖饭 → (辣椒炒肉, 米饭) → 叶子」，即当前只验证了**一层展开**。

**未验证的部分**：

- **看门狗整条路径**（`resumeCookingMaid` / 降级 reset）一次都没执行。0 次既可能是「没卡住」，
  也可能是「压根没武装」（`hasCookingRequest` 反射读不到时静默返回 false，不会报错）。当前日志无法区分。
- **层深 ≥2** 没出现：需要「中间产物本身还能被书展开」的配方（如米饭的原料可烹饪），本轮没有这种书。
- **超发（#3）** 没有量化手段：占用账本只在 `[RS去重]` 告警时输出，正常路径完全静默。

### 13.8 决策（2026-11-30 21:00，用户裁定）

> 「烹饪出异常这个事是本体的问题，我们不负责；方案还可以，可以记下来，我们只做修 bug，不看门狗。」

因此：**`CookingWatchdog` 与 `MaidUtils.resumeCookingMaid` 全部删除**（双线），
只保留两个确定的 bug 修复（见 13.9）。下面 13.10 是原方案的完整留档，将来若本体自己
不修、玩家又反复遇到卡死，可以照它重做——但**不要按 v1 的「45 秒无动静」判据**。

### 13.9 ✅ 实际修的两个 bug（双线）

**bug 1：`releaseBlockUsage` 在 1.20.1 上静默空转。**
原实现 `BlockUsageUtil.class.getDeclaredField("map")` 写死字段名，但两线字段名不同：

| | 1.20.1（0.5.3） | 1.21.1 |
|---|---|---|
| 字段 | `private static final ConcurrentHashMap<Long, UUID> OCCUPIED` | `private static final ConcurrentHashMap<Long, PooledStringHashSet> map` |
| 值 | 单个 UUID | UUID 字符串集合（多女仆可共用一格） |

Forge 侧直接抛 `NoSuchFieldException`，被 `catch (Throwable) {}` 吞掉 → 占用永远释放不掉。
后果：`getCachedPos` / `searchWorkBlock` / `onReached` 三处都判 `isUsed(pos)`，
残留一条占用就让那口锅**连她自己都再用不了**（永久报废）。

修法：**不按名字取表**——遍历 `BlockUsageUtil` 的静态 `Map` 字段，对每个 `Long` 坐标调公开的
`remove(pos, uuid)`。`remove` 对不属于自己的坐标是空操作，所以全量扫一遍既安全又跟字段名无关，
双线同一份代码。

**bug 2（顺带核实，未改）：`EXECUTING` 节点不会自己回退。**
`MaidExecuteCookStepTask.stop()` 才把节点打回 `PENDING`；任务没在跑时没人调它。
因为不再做自动恢复，所以本轮不动——但记在这里：将来任何「外部干预烹饪」的实现都必须补这一步，
否则干预完节点仍是 `EXECUTING`，等于没干预。

### 13.10 留档：若将来要重做，判据必须换

**v1（已废弃）为什么不能用：45 秒阈值会误杀正常烹饪。**

本体各厨具的被动等待时长（取自 mod jar 内真实配方 JSON）：

| 厨具 | 最长 | 备注 |
|---|---|---|
| 炒锅 `pot/*` | 200t = 10s | |
| 烤箱 `oven/*` | 600t = 30s | `mould_basque_cake` |
| 汤锅 `stockpot/rice_9` | **900t = 45s** | 正好等于 v1 阈值 |
| 蒸笼 `steamer/*` | **1200t = 60s** | `mantou` / `baozi` / `qingtuan` |

等锅期间行为树什么都不做（`cookTick` 只反复挥锅铲），背包与位置都不变 → v1 必判停滞，
三次「恢复」后直接放弃订单。另外「坐着放宽到 90 秒」是死代码：本体全库没有
`startRiding` / `isPassenger` / 任何 seat 调用，0.5.3 起不再坐椅子。

**v2 判据（记录，未实现）**——不猜时长，只看「有活却不动」：

1. 有烹饪请求；
2. 大脑里**既无 `TARGET_POS`（不在工作方块执行）也无 `WALK_TARGET`（没在走路）**；
3. 位置 + 背包 200t 无变化；
4. 候选时做一次贵检查：`capability.searchWorkBlock(level, zone, maid)` 找得到**空闲**工作方块
   → 说明「有锅却不去」，判卡；找不到 → 在等锅（本体有 `no_free_block` 气泡），不干预。

关键：等锅时 `TARGET_POS` 一直在（`onReached` 设置、`stop()` 才清），所以 60 秒蒸笼天然豁免。

配套恢复动作（若重做）：用 `WORK_BLOCK_CACHE` 的坐标调 `remove(pos, uuid)` → 把 `EXECUTING`
节点打回 `PENDING` → 清 brain 记忆 + `CheckRateHelper.clear(uuid)` → **保留请求**。
不再需要 `stopRiding()`。

