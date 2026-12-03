# 0.3.2 配方展开（叶子加工）设计方案

> 状态：设计定稿（含 2026-11-30 细化），待实现。版本号固定 `0.3.2`，未收到明确指示前不升版。
> 目标：打单机发出的烹饪请求支持**多层树** —— 顶层菜的叶子原料，如果排班表里放了对应食谱，
> 就按需求**递归展开**成子配方，由厨师先做中间产物再做成品；没放书则行为与 0.3.1 完全一致。

---

## 一、为什么现在只有一层

`CookingTreeBuilder.plan()` 第 150-157 行，把所有配方输入一律建成叶子：

```java
for (IngredientStack input : best.inputs) {
    int need = ingredientCount(best.capability, best.recipe, input, serve, level);
    node.addChild(new RecipeNode(input.getIngredient(), need, null));   // step = null
}
```

`step == null` ⇒ 本体 `NodePlanner` 判成 `Resolution.Impossible(NO_SUPPLY)` ⇒ 厨师只会去储存区
找「米饭」这个成品，找不到就报缺料。

## 二、本体能力核实（执行端零改动）

逐条读 0.5.3 源码确认：

| 结论 | 依据 |
|---|---|
| 本体支持任意深度树，按「子节点先做、父节点后做」递归 | `ChefScheduler.search()` 在 `Craft` 未 ready 时下钻 `children`，递归返回第一个可执行节点 |
| 每个节点按**自己的** `capability` 找工作方块 | `MaidApproachWorkBlockTask.onReached()` 用 `node.getCapability().isValidWorkBlock()` |
| 「要做几份中间产物」由本体递归折算 | `RecipeNode.required(world, parentCount, inPlace)` 逐层调 `capability.getIngredientCount(recipe, parentCount, ...)` |
| 中间产物落在女仆**随身背包**，父节点能读到 | `cookTick` 产物 `insertItemStacked(maid.getAvailableInv(false), ...)`；`MaidWorldView.held()` 读同一背包 |
| 进度是**节点级**的 | `Progress{PENDING, EXECUTING, DONE}` + `RecipeNode.progress` |
| **「有成品先用成品」是原生行为** | `NodePlanner.resolve()` 顺序固定：`required<=0 → Satisfied` → `fetch(need, supply)` → `Craft` → `Impossible` |

⇒ **执行、寻路、取料、落盘、就近取货全部由本体负责，我们只需要在建树时把叶子换成带 `RecipeStep` 的子树。**

### 2.1 推论：「按需展开」不需要我们实现

`NodePlanner.resolve()` 对任何一个挂了 `step` 的节点，**第一步就是 `fetch` 供给源**。所以
「米饭有现成就不做」是免费的：

| 米饭库存 | 本体行为 |
|---|---|
| ≥ 需求 | `fetch` 取走，锅一次不开 |
| 只有一部分 | 取走现有份，下轮 `required = 缺口` → 开火补齐 |
| 0 | 直接 `Craft`，去拿米 |

因此建树时**不必先查库存决定展不展开**，条件只有三条：
**找到匹配的书 + 厨房有这种厨具 + 未超深度**。

这样也就不需要「运行时发现没米饭 → 重建树」的机制，避免请求 id 变化导致账本对不上。

## 三、已拍板的产品决定

| 项 | 决定 |
|---|---|
| 食谱载体 | 本体的**烹饪指南**（`CookingGuideItem` + `recipe_root` NBT），一本 = 一个配方 |
| 多层书 | **拒绝放入**（书里不许再有自己的展开层，只收「根 + 第一层叶子」） |
| 槽位数量 | **27 格全开**，不按经营等级解锁 |
| 部分展开 | **允许**：只放了米饭的书就只展开米饭，辣椒炒肉仍是找成品的叶子 |
| 递归深度 | **最多 4 层**（从成品的直接子节点算第 1 层） |
| 做不出来时的反馈 | **不派单 + 女仆头顶气泡**（沿用 0.3.1 现有 `complain()` 链路，见 §6.3） |
| 份数限流 | **先不限**，实测观察到产物塞不下再按背包余量限 |
| 物品 capability | 不注册，27 格只能经 GUI 放取（防漏斗抽走导致配方静默失效） |
| 界面形态 | 独立配方管理 Menu（点按钮打开新界面），不做同界面分页 |
| 同产物多本书 | 逐格扫描，取**第一个可用**的（厨具不满足/配方失效就继续找下一格），不是无脑取最小槽位 |
| 书的产出份数 | 从 `recipe.getResultItem()` 取，**不读书自身的 count**（玩家可能在指南 GUI 里改过） |

## 四、数据结构

### 4.1 排班表方块实体

```java
public static final int RECIPE_SLOTS = 27;

/** 27 本食谱（烹饪指南）。只能经 GUI 放取，不注册 item capability。 */
private final NonNullList<ItemStack> recipeBooks = NonNullList.withSize(RECIPE_SLOTS, ItemStack.EMPTY);
/** 内容版本号：任何格变化 ++，用于派单侧缓存失效。 */
private int recipeVersion;
```

- NBT：`recipe_books`（`ListTag`，每项 `ItemStack` 序列化）+ `recipe_version`
- `setChanged()` 时 `++recipeVersion` 并 `syncToClient()`
- 方块破坏时逐格 `Containers.dropContents` 掉落（沿用现有 block 的 `onRemove`）

### 4.2 合法食谱校验（服务端，`Slot.mayPlace` + BE 二次校验）

一本书算合法，必须同时满足：

1. `stack.is(ModItems.COOKING_GUIDE.get())`
2. `CookingGuideItem.hasRecipe(stack)`（有 `recipe_root`）
3. 根节点有 `step`（`RecipeNode.fromNBT(getRecipeRoot(stack)).getStep() != null`）
4. **根节点的所有子节点 `getStep() == null`**（书里没有自己的展开层）→ 这就是「必须是基础配方」
5. 根节点的 step 指向的 recipeId 仍能在配方管理器里找到（配方包被移除后书作废）

NBT 层级已核实：`CookingGuideItem.getRecipeRoot(stack)` 返回的 CompoundTag 就是
`RecipeNode.serializeNBT()` 的产物（含 `ingredient` / `count` / `step` / `children`），
可直接 `RecipeNode.fromNBT(...)`，不需要再剥一层。

**GUI 拒绝提示（玩家不一定懂配方制，文案必须自解释）**：

- 无 step → 「这本书没有配方，请先在烹饪指南里选一道菜」
- 子节点有 step → 「这本书里还有展开的子配方。本系统只认最基础的配方（一道菜 + 它的直接原料），
  子配方请不要在书里展开——放到排班表后由系统按需展开。请先在烹饪指南里把子配方收掉」
- 配方失效 → 「这本书对应的配方在当前存档里找不到，请重新制作」
- 非指南物品 → 「这里只能放烹饪指南」

**服务端二次校验是必须的**：`Slot.mayPlace` 只在客户端/交互路径生效，
直接改 NBT 或用发包塞进来的书必须被 BE 的 `setItem` 再挡一次，否则会读到病态树。

## 五、展开算法

### 5.1 建树（`CookingTreeBuilder`）

新增重载，多一个 `RecipeBooks books` 参数（可为 `null`，等价于 0.3.1 行为）：

```java
/** 递归建一棵子树；返回的节点一律可能是叶子。 */
private static RecipeNode buildSubtree(ServerLevel level, Ingredient ingredient, int need,
                                       int depth, RecipeBooks books,
                                       KitchenStock.CookStock stock, Set<Item> path) {
    RecipeNode node = new RecipeNode(ingredient, need, null);
    if (depth > GameplayConfig.getRecipeMaxDepth() || books == null) return node;

    RecipeBooks.Expansion ex = books.find(level, ingredient, stock);   // 含厨具门控
    if (ex == null) return node;                                        // 无书 → 叶子
    Item out = ex.outputItem();
    if (out == null || path.contains(out)) return node;                 // 环 → 叶子
    if (ex.recipe() == null) return node;                               // 配方已失效 → 叶子

    node.setStep(new RecipeStep(ex.capabilityId(), ex.recipeId()));
    path.add(out);
    for (IngredientStack sub : RecipeCacheBuilder.getIngredientStacks(ex.recipeId())) {
        int subNeed = ex.capability().getIngredientCount(ex.recipe(), need, sub, level.registryAccess());
        if (subNeed <= 0) continue;
        node.addChild(buildSubtree(level, sub.getIngredient(), subNeed, depth + 1, books, stock, path));
    }
    path.remove(out);
    return node;
}
```

调用点替换第 156 行：

```java
for (IngredientStack input : best.inputs) {
    int need = ingredientCount(best.capability, best.recipe, input, serve, level);
    node.addChild(buildSubtree(level, input.getIngredient(), need, 1, books, stock,
            new HashSet<>() {{ add(output.getItem()); }}));
}
```

**关键细节 1：孙节点必须用 `RecipeCacheBuilder.getIngredientStacks(recipeId)` 返回的原始 `Ingredient` 实例**
（`IngredientStack.getIngredient()`），不能自己写 `Ingredient.of(item)`。

已核实 `findStack` 的实现：遍历缓存里的 `IngredientStack`，用 `IngredientUtil.equals()` 比较。
`equals` 是**内容比较**而非实例身份：先比 `getItems().length`，再逐项 `ItemStack.isSameItemSameTags`。
所以「必须用原始实例」的准确理由是——父配方若用 tag 原料（`#forge:cooked_rice`），
缓存里的实例展开成 N 个物品，而自造的 `Ingredient.of(单物品)` 只有 1 个，长度不等 →
`equals` 失败 → `getCachedIngredient()` 返回 null → `required()` 直接返回 0 →
**本体静默少做料，不报错**。（若内容恰好一致，自造实例也能匹配；但我们不能赌这个。）

另已核实缓存构建在服务端有调用：`WorldRecipeLoaderMixin` 与 `RecipeCacheSync` 都会
`buildCache(server.getRecipeManager(), server.registryAccess())`，所以服务端 `getIngredientStacks` 有数据。

**关键细节 2：深度口径**。上限由 `gameplay.toml -> recipeMaxDepth` 决定（1-10，默认 6），从成品的直接子节点算第 1 层：
成品 → 米饭(1) → 米(2) → …(3) → …(4) → …(5) → …(6)。最末层节点仍可带 `step`，但不再往下建孙节点。

**关键细节 3：环检测用「路径上的物品」而不是全局 visited**。A 需要 B、B 需要 A 时，
路径集合能在第 2 层命中并停下；全局 visited 会让「两个叶子都需要米饭」的合法情况误判。

### 5.2 匹配规则（`RecipeBooks.find`）

1. 取书的根节点产物 `ItemStack production`，判 `leafIngredient.test(production)`
   —— **不要用 `IngredientUtil.equals`**：父配方的叶子经常是 tag 原料，
   而书根节点是单物品，两者集合长度不等 → equals 恒 false，永远匹配不上。
2. **配方仍存在**：`level.getRecipeManager().byKey(recipeId)` 为空 → **跳过这一本，继续找下一格**
3. **厨具门控**：`stock != null && !stock.unknown() && !stock.hasCapability(capabilityId)` →
   **跳过这一本，继续找下一格**（不能立即返回「不展开」！）
4. 返回**第一个通过全部检查**的候选（即槽位最小的可用书）
5. 书产物与 `dish` 成品同物品 → 由 §5.1 的 `path` 拦截

第 2、3 条必须是「继续找」而不是「放弃」。反例：玩家放了两本米饭书，
槽 0 是汤锅做法、槽 1 是电饭煲做法，而厨师只有电饭煲 —— 若在第一格就放弃，
玩家会看到「放了书却完全没反应」。**校验失败要记一条诊断，但不要终止查找。**

### 5.3 按厨具门控（关键，否则会派注定卡死的单）

书里的 `capabilityID` 决定要用哪种厨具。如果厨师工作区里没有（书是锅、她只有工作台），
本体 `MaidApproachWorkBlockTask.start` 会直接 return（`workZone == null` 或找不到方块），
表现是「女仆来回走、菜永远做不完」，且**本体不会报错**。

所以 `find` 必须带 `CookStock`：
- `stock == null`（纯诊断/GUI 预览）→ 放行，只做展示
- `stock.unknown()`（API 读不到工作区）→ 放行，交给运行时
- 否则 `!hasCapability` → 不展开，退回叶子，诊断记一条 `[配方] 厨师缺厨具 xxx，跳过展开`

### 5.4 缓存

```
key   = boardPos.asLong()
value = { version, Map<Item, Expansion> byOutput, List<Expansion> all }
```

- 按「书产物首个物品」索引，`find` 先按物品取候选再做 `test`，避免 27 次全量比对
- `version` 与 `board.getRecipeVersion()` 不等 → 重建
- 重建成本：27 次 `RecipeNode.fromNBT` + 27 次 `byKey`，只在改书时发生

**版本号不能只用「格内容 hash」**：玩家把书全部拿出来再放回原样，内容相同但解析缓存仍有效，
这没问题；但**排班表被破坏后原位置又放一张新表**，`recipeVersion` 从 NBT 读回可能是同一个值，
旧缓存会被误用。所以：

- `recipeVersion` 用**世界内单调递增的计数器**（`SavedData` 里存一个 `long`，每次 ++），
  不随方块 NBT 重置；或
- BE 的 `onRemove` 主动调 `RecipeBooks.invalidate(pos)`；两者至少做一个。
- 另加 200 tick 兜底过期，防止版本号因异常没归零。

## 六、必须同步改的四处（否则功能等于没做）

### 6.0 打单机坐标传递（`pickDish` 加参数）

**已核实的代码事实**：`pickDish(counter, ...)`（`CookingDispatcher.java:1311`）收到的是
**操作台坐标**（L1062）或**挂单夹坐标**（L1242），**不是打单机坐标**。
而 `getNearbyScheduleBoard(level, machinePos)` 必须传打单机坐标才拿得到绑定的那张排班表。

改法：`pickDish` 增加 `BlockPos machine` 参数，两个调用点从外层已有的 `machine` 传入
（`publishForCounters(machine)` / `publishForClips(machine)` 的形参现成可用）。
在 `pickDish` 内部：

```java
ScheduleBoardBlockEntity board = MaidUtils.getNearbyScheduleBoard(level, machine);
RecipeBooks books = board == null ? null : recipeBooksOf(board);   // 走 §5.4 缓存
```

**如果漏了这一步**：`books` 恒为 null，整个配方展开功能静默失效，且日志什么都不报 ——
这是开工时最容易犯、也最难查的错。两个调用点都要改，不能只改操作台那条。

### 6.1 产能核算（`pickRecipe`）——递归到基础材料

现状：`maxCraft = min(maxCraft, avail(米饭) / need)`。
如果有米、有锅、没有现成米饭，这条会把 `maxCraft` 压到 0 → `canCraft = false` → **根本不派单**，
展开逻辑永远走不到（这是最容易被漏掉的一步）。

改成递归折算。新增：

```java
/**
 * 这份材料「最多能凑出多少份」，已扣在途占用。
 * have 不够时按书递归下钻，用最紧缺的那一样材料折算能自制多少。
 */
private static int capacity(ServerLevel level, Ingredient ing, int need, int depth,
                            RecipeBooks books, KitchenStock.CookStock stock, EntityMaid cook,
                            StockQuery query, Set<Item> path, List<Missing> out) {
    // 返回「最多能凑到 need 个 ing」，need 同时是提前停止的 cap
    int have = Math.min(need, availOf(level, cook, stock, ing, need, query));
    if (have >= need) return need;
    if (depth > GameplayConfig.getRecipeMaxDepth()) { recordMissing(out, ing, need, have, path); return have; }
    if (books == null) { recordMissing(out, ing, need, have, path); return have; }

    RecipeBooks.Expansion ex = books.find(level, ing, stock);
    if (ex == null || ex.outputItem() == null || path.contains(ex.outputItem())
            || ex.recipe() == null) {
        recordMissing(out, ing, need, have, path);   // 没书/环/配方失效 → 玩家该补的是「这个」本身
        return have;
    }

    int rest = need - have;                       // 还差多少个
    int perCraft = Math.max(1, ex.resultCount()); // 这本书的配方一次产几个
    int timesNeeded = (rest + perCraft - 1) / perCraft;

    path.add(ex.outputItem());
    int affordable = timesNeeded;
    for (IngredientStack in : ex.inputs()) {
        int per = ex.capability().getIngredientCount(ex.recipe(), 1, in, level.registryAccess());
        if (per <= 0) continue;                   // 工具/无消耗项
        int got = capacity(level, in.getIngredient(), per * timesNeeded, depth + 1,
                books, stock, cook, query, path, out);
        affordable = Math.min(affordable, got / per);
    }
    path.remove(ex.outputItem());

    return Math.min(need, have + affordable * perCraft);
}
```

`recordMissing` 只在「递归真的走不下去」时记一条，路径信息从 `path` 的当前快照生成。
因为 `have >= need` 时直接返回，所以 `missing` 里不会有「其实够用」的假警报。
同一材料在多个分支都缺时按 ingredient 去重，保留最短 path 的那条。

- **`capacity` 的返回单位是「材料个数」，不是「开火次数」**，这点必须在实现时写进注释。
  `pickRecipe` 里对每个可消耗 input 这样用：

  ```java
  int per = ingredientCount(cap, recipe, input, 1, level);   // 每次开火用量
  int got = capacity(level, input.getIngredient(), per * craftTimes, 0,
                     books, stock, cook, query, new HashSet<>(), missing);
  maxCraft = Math.min(maxCraft, got / per);                  // 个数 → 次数
  ```

  `serveCap = maxCraft * resultCount` 沿用现有逻辑。
  初始 `depth = 0` 表示「正在审的是成品本身」，递归到它的原料时变 1 —— 与
  `buildSubtree` 从成品的直接子节点传 1 是同一个口径（米饭在两边都是 depth 1）。
- **口径必须与 §5.1 建树用同一个 `books.find`**（含厨具门控），否则会出现
  「产能判定能派单、建树时又因缺厨具退回叶子」的错位
- `alignedServe` 的零头判断（`countReadyInputs`）同样改为按基础材料口径
- **工具类**（锅铲/菜刀/面粉筛，有耐久）继续「只判凑得到 1 个」，不进 `maxCraft`、不进账本
- `better()` 建议加一档「**展开出的额外开火次数更少**优先」，让多层菜排在直出菜之后，
  避免长期占着唯一会做那道菜的厨师

**`missing` 气泡清单必须来自 `capacity` 的递归终点，而不是重新遍历一层**：
让 `capacity` 多带一个 `List<Missing> out`，在「`depth` 超限 / 无书 / 无厨具 / 配方失效」
这几种**递归终止且 `have < need`**的地方记一条 `Missing(终止处的 ingredient, need, have, path)`。
这样「能不能做」和「缺什么」天然用同一套判定，不会出现「日志说能做、气泡喊缺米」的错位。

**缺料该报哪一样，按「玩家能不能立刻行动」分两种**：

| 情形 | 气泡报什么 | 理由 |
|---|---|---|
| 叶子**没有书**（或厨具不对 / 深度到顶） | 报这个叶子本身（「米饭」） | 玩家要做的动作是「去排班表放一本米饭书」或「补个锅」 |
| 叶子**有书且展开了**，但底层材料不足 | 递归报最底层（「米」） | 玩家要做的动作是「补米」 |

`Missing.path` 只用于诊断（`米饭 ← 米`），气泡仍只传 `displayName()`，
和本体 `message.maid_restaurant.missing_item` 的格式保持一致。

性能：`capacity` 每层都会走 `query.available`（遍历容器）。在单次 `plan()` 内按
`(物品, need)` 做局部缓存，避免同一材料被多个分支重复盘。

### 6.2 材料占用账本（`CookingDispatcher.demandsOf`）——递归收集叶子

现状（`CookingDispatcher.java:733`）**只取一层** `node.getChildren()`。
展开后如果还只记第一层，会记成「占了 9 份米饭」，而实际消耗的是 9 份米 →
另一单直接要米饭时以为库存还在 → **超发**（与 0.3.0 踩过的是同一类坑）。

改成递归收集所有「没有子节点的节点」：

```java
private static void collectLeaves(RecipeNode node, List<Demand> out) {
    if (node == null) return;
    if (CookingTreeBuilder.isReusableTool(node.getIngredient())) return;  // 工具不记账
    if (node.getChildren().isEmpty()) {
        out.add(new Demand(node.getIngredient(), node.getCount()));
        return;
    }
    for (RecipeNode child : node.getChildren()) collectLeaves(child, out);
}
```

`demandsOf` 从 `node.getChildren()` 的每个节点开始递归（根节点自身不算需求）。

- 中间产物（米饭）不占账本 —— 它是自制的，不消耗库存
- 判据用 `getChildren().isEmpty()` 而不是 `getStep() == null`：
  书解析失败导致「有 step 但没子节点」时，那本身就是一个要向外界索取的材料

**账本记基础材料是「保守」口径，不是「精确」口径，不要后续再「优化」回去**：
如果储存区本来就有现成米饭，本体 `fetch` 会直接取走米饭、根本不消耗米，
而账本仍然记着「这单占了 9 份米」。后果是下一单会少派一点（保守），
**但绝不会超发**。反过来若改成「有现成就记米饭、没现成才记米」，
就又回到「两单都以为米饭还在」的超发老路。宁可少派，不可多派。

### 6.3 失败反馈（基本不用改）

`pickDish` 在没人能做时已经会调 `complain(reporter, report, itemId, ...)` 弹本体原生气泡
（`CookingDispatcher.java:1420`），文案是 `message.maid_restaurant.missing_item`，
同一厨师同一道菜 200 tick 内不重复。**「不派单 + 气泡」是 0.3.1 的现有行为，不需要新通道。**

唯一要改的是气泡内容的口径：`Plan.missing` 要报**最底层缺的材料**（米），而不是中间产物（米饭）。

- `Missing` 增加 `path` 字段（如 `米饭 ← 米`），仅供日志/诊断展示
- 气泡仍只传 `displayName()`（本体语言键只接受一个材料名），保证格式与本体一致
- `plan.missing` 的排序按 §6.1 表格：**按 `path.size()` 升序**（path 越短 = 越靠近根 =
  越是「没书/没厨具」这种玩家该去排班表处理的情况），同类内 `have == 0` 的排在前，
  这样第一条气泡就是「玩家现在最该做的事」（放书 or 补料）

## 七、界面

### 7.1 入口

排班表主界面（220×248，为放按钮加高了 38）底部加按钮「配方管理」，点击 → 关闭当前 Screen、
`player.openMenu` 打开配方管理界面。用**独立 MenuType**，不做同界面分页：

- 槽位只在配方页存在，主界面无法误操作
- 不需要在菜单里同步「当前第几页」，两端状态天然一致
- 物品交互路径最短，`quickMoveStack` 只在「27 格 ↔ 玩家背包」之间搬

### 7.2 布局

标准容器界面 176×196：

- 27 格 → 3 行 × 9 列，从 `(8, 24)` 起，槽距 18
- 玩家背包 3×9 + 快捷栏 9，常规位置
- 标题「§6配方管理」，下方一行灰字：「放入烹饪指南，厨师就会先做这本食谱的产物」
- 空格 tooltip：「空（可放入烹饪指南）」；有书 tooltip：产物名 + 配方 id 的 mod 名
- 顶部显示一行状态：「已启用 N / 27」+ 解析失败的书数量（便于玩家发现放错）

### 7.3 交互限制

- `Slot.mayPlace` 只接受合法食谱（§4.2）；`Slot.mayPickup` 恒 true
- 不注册 `Capabilities.ItemHandler`：漏斗/管道取不到书
- `stillValid` 沿用现有排班表判定（方块还在、距离够）

## 八、隔离与生效范围

- 排班表 → 打单机是**绑定关系**（`boundMachinePos`），一台打单机最多被一张排班表绑定
- 派单侧取配方库用现成的 `MaidUtils.getNearbyScheduleBoard(level, machinePos)`
  （搜索范围 ±16/±8/±16，只返回 `hasBoundMachine() && machinePos.equals(getBoundMachinePos())` 的那张）
  → **按打单机隔离 / 只服务这家店**天然成立
- 没有排班表、或排班表没绑这台机器 → `books = null` → 行为与 0.3.1 完全一致
- 已知限制：同一台打单机周围放两张排班表时只能读到第一张（现有函数返回单张），正常玩法不会出现

## 九、双线差异

| 点 | Forge 1.20.1 | NeoForge 1.21.1 |
|---|---|---|
| 物品读写 NBT | `stack.save(tag)` / `ItemStack.of(tag)` | `ItemStack.parse(registries, tag)` / `stack.save(registries, tag)`，走 `ItemStackUtils` |
| Menu 注册 | `IForgeMenuType.create(RecipeManageMenu::new)`（构造器带 `FriendlyByteBuf`） | `new MenuType<>(RecipeManageMenu::create, …)` + 客户端静态 `pendingBlockPos`（同 `ScheduleBoardMenu` 做法） |
| Screen 基类 | `AbstractContainerScreen`（正常调 `super.render`） | 同上；**只有自绘 Screen 才禁止结尾 `super.render`** |
| 能力注册 | 不涉及（不注册 item capability） | 不涉及 |

## 十、实施顺序

1. `ScheduleBoardBlockEntity`：27 格 + NBT + 单调 `recipeVersion` + 掉落 + `onRemove` 失效缓存
2. `RecipeBooks`（工具类）：解析 + 校验 + 缓存 + `find`（逐格找可用书，非首格命中即止）
3. `RecipeManageMenu` + `RecipeManageScreen`（双线）+ 入口按钮 + §4.2 的拒绝文案
4. `CookingTreeBuilder`：`plan(..., books)` 重载 + `buildSubtree` 递归 + `capacity`（带 `missing` 输出）
5. `CookingDispatcher`：**`pickDish` 加 `machine` 参数并改两个调用点** → 传 `books`；
   `demandsOf` 改递归收集叶子
6. 双线编译 → 部署 → 实测（先不限流，看背包/掉落物再定阈值）

## 十一、验收清单

- [ ] 不放书：行为与 0.3.1 完全一致（回归）
- [ ] 放「米饭」书：拌饭任务变成两层，日志能看到米饭节点 `EXECUTING → DONE` 后接着做拌饭
- [ ] 只有米、没有现成米饭：能派单（0.3.1 会判「做不了」）
- [ ] 有现成米饭：展开后仍是 `fetch` 直取，锅不开（验证 §2.1）
- [ ] 米饭只有 3 份、要 5 份：先取 3 份，下一轮开火补 2 份
- [ ] 缺米：不派单，女仆气泡喊「缺少 米」而不是「缺少 米饭」
- [ ] 书是锅配方但厨师只有工作台：不展开，退回叶子，日志有跳过原因
- [ ] **同产物两本书（槽 0 锅 / 槽 1 电饭煲），厨师只有电饭煲：用槽 1 展开**（不能在第一格放弃）
- [ ] 环：A→B→A 的书，建树停止，不卡死
- [ ] 4 层以上：第 5 层不再展开，退化为叶子
- [ ] 放多层书：GUI 拒绝，提示文案能让不懂配方制的玩家看懂（§4.2）
- [ ] 放没有 step 的空书 / 配方已失效的书 / 非指南物品：均拒绝
- [ ] 改包塞 NBT 绕过 `Slot.mayPlace`：BE 二次校验仍能挡住
- [ ] 两个打单机各放不同的书：互不影响（验证 `machine` 坐标传对了）
- [ ] 破坏排班表后原位置再放一张：缓存不复用旧配方库（版本号单调 / onRemove 失效）
- [ ] 气泡：没放米饭书时喊「米饭」，放了书但没米时喊「米」
- [ ] 破坏排班表：27 本书全部掉落
- [ ] 账本：一单用 9 份米做米饭，另一单直接要米饭时不会被承诺
- [ ] 中间产物塞不下时观察掉落物位置，记录实测数据供后续限流用

## 十二、已知风险

1. **女仆背包容量**：中间产物（米饭 ×N）与基础材料（米 ×N）同时占随身格。已核实本体
   `CraftingTableCapability.cookTick` 的产物若塞不下会 `spawnAtLocation` 掉在地上（不是凭空消失，
   但女仆不会再捡回）。本轮决定**先不限流**，实测记录掉落情况再定阈值。
2. **`pickDish` 坐标传错**（§6.0）：传成操作台/挂单夹坐标 → 排班表找不到 → 功能静默失效。
   这是开工时最需要先验证的一处。
3. **一本书只有一种做法**：同一原料多做法时玩家必须选一本。这是「配方管理」的本意，但放错就永远不做那个做法。
4. **切厨具的开销**：多层树在锅与工作台之间来回走，每次切换 `WorkBlockCache` 失效、重新搜方块 + 寻路。
   属于本体设计行为，不是 bug；排序里优先「同厨具、少开火」的配方可缓解。
5. **性能**：递归 `capacity` 每层都遍历容器。若实测派单 tick 变长，优先给 `capacity` 加局部缓存，
   而不是降低判定精度（精度一降就会超发）。
6. **工作量**：BE + Menu + Screen + 树构建 + 产能核算 + 账本，双线各一套，改动面明显大于 0.3.1 的瘦身。

## 十三、实现记录（0.3.2，2026-11-30）

按第十节顺序全部落地，双线 `BUILD SUCCESSFUL` 并部署。落地时与设计稿的差异、以及写代码时抓到的两个真 bug：

### 13.1 落地的类

| 文件 | 双线 | 说明 |
|---|---|---|
| `block/entity/ScheduleBoardBlockEntity` | ✓ | 27 格 `NonNullList`、`RecipeBooks` NBT、单调 `recipeVersion`、`getRecipeBook/setRecipeBook/touchRecipes` |
| `block/ScheduleBoardBlock` | ✓ | `onRemove` 掉落 27 本书 |
| `core/RecipeBooks` | ✓ | 深度上限改由 `GameplayConfig.recipeMaxDepth`（默认 6）控制、`validate`、解析缓存（按 `维度+pos` 键控 + 版本号 + 1200 tick 兜底）、`find`（厨具门控 + 逐格找第一个可用） |
| `menu/RecipeManageMenu` | ✓ | 27 格代理 BE；Forge 用 `IForgeMenuType` 带 buf，Neo 用两参静态坐标（与 `ScheduleBoardMenu` 同做法） |
| `client/screen/RecipeManageScreen` | ✓ | 纯自绘羊皮纸面板，不新增贴图 |
| `client/screen/ScheduleBoardScreen` | ✓ | 高度 210→236，底部加「配方管理」按钮与区域标签 |
| `network/OpenRecipeMenuPacket` | ✓ | 客户端请求 → 服务端 `openMenu`（距离 >8 格直接丢弃） |
| `core/CookingTreeBuilder` | ✓ | `plan(..., books)`、`buildChild`、`capacityOf`、`mergeMissing`、`Choice.expanded` |
| `core/CookingDispatcher` | ✓ | `booksFor`、`pickDish(machine, …)`、`demandsOf` 递归、`anyStarted`、诊断同口径 |

### 13.2 写代码时抓到的两个 bug（都会静默少做料）

1. **`getIngredientCount(recipe, X, stack, access)` 的 X 是「产出件数」不是「开火次数」**
   （本体默认实现 `ceil(output / resultCount) * stack.getCount()`）。
   展开子节点时若传开火次数，「一次产 3 份、要 3 份」会只算 1 份的料 → 本体不报错、菜永远做不完。
   已改成传 `need`（要做出几份），与本体 `recalculateSubtree` 完全一致。
2. **产能递归的单位**：`capacityOf` 必须以「开一次火要多少料」为单位除，不能用「1 份成品要多少料」，
   否则 2 份米会被算成能做 3 份米饭。

### 13.3 设计之外的补充

- **`anyStarted(root)`**：多层树下「开工」最先发生在叶子（先做米饭），根节点仍是 `PENDING`。
  原来 `isExecuting` 只看根，会把正在做的请求判成「还没开工」→ 撤单逻辑撤掉做到一半的请求、账本提前释放占用。
  现在递归看整棵树。
- **配方缓存缺条目时不做展开**：退回 `getRequiredIngredients` 会拿到非缓存 `Ingredient` 实例，
  本体 `findStack` 内容比对失败 → `required()` 返回 0。宁可等同「没放这本书」。
- **`RecipeBooks` 缓存键带维度**：`BlockPos#asLong` 不含维度，跨维度同坐标会撞键。
- **皮肤/文案**：拒绝放入的提示写成自解释的三句话（只认基础配方 / 子配方别在书里展开 / 先收掉）。

### 13.4 还没验证的（等实测）

第十一节清单全部待实测。重点看三条：有米没米饭能不能派单、气泡喊的是「米」还是「米饭」、账本有没有超发。
限流按 12.1 的结论仍然没做。

### 13.5 GUI 改版（2026-11-30 晚，实测反馈）

第一版是纯 `fill` 画的：27 个 `0x60A98C63` 半透明方块紧贴 18px 步进，相邻两格叠成一片，
加上面板高 196 而内容只到 160，物品和数量直接浮在浅色底上看不出哪是格子。

改成一张 **176×184 的 1:1 贴图** `textures/gui/recipe_manage_bg.png`（自己画，非素材复用）：
木框 + 羊皮纸底，槽位用原版容器同一套像素规格 —— `18×18` 外框 + `16×16` 内底 +
左上 1px 内阴影 + 右下 1px 高光（这是原版/农夫乐事/烘焙坊共用的画法，只是通用像素规格，不涉及贴图版权）。
布局同步收成标准容器排布：标题 7、27 格 24/42/60、说明 84、分隔线 94、背包 98/116/134、快捷栏 158。

`RecipeManageMenu` 的背包槽位随之从 `84/142` 挪到 `98/158`（双线同步，两端必须一致）。

第二次修正（实测）：

- **格子整体偏右下 1px**：`Slot` 的 `x/y` 是 **16×16 内区**左上角，18×18 外框必须画在 `(x-1, y-1)`。
  第一版把外框左上角对齐到 slot 坐标，导致物品与 hover 高亮（画在 slot 坐标上的 16×16）整体偏移、高亮露到边框外。
- **字体阴影**：`drawCenteredString` 硬编码开阴影，金字 + 黑阴影压在浅色羊皮纸上发脏。改为贴图内置深棕木牌标题带
  `(5,4)-(170,18)`，标题浅金 `0xF7D98C`、说明暖棕 `0x7A5638`，都走 `drawString(..., dropShadow=false)`，居中自己算宽度。

