# 配方自动展开 + 精确指定（0.3.4 起）

## 一句话

**有书按书，没书自动展开。二者互斥，一道菜只走一条。**

## 规则表

| 这道菜 | 走什么 | 深度 | 数据来源 |
|---|---|---|---|
| 储存区已有成品 | 直取，不开火 | — | 本体 `NodePlanner` 的 `fetch` |
| 27 格里有这本书 | **整棵树按书** | **不受限**（书多深就多深） | `CookingGuideItem.recipe_root` 的完整 `RecipeNode` |
| 没有书 | 每层自动挑 | `recipeMaxDepth`（默认 6） | `AutoRecipes` 索引 |

## 为什么是「书管整条路线」

本体的书里本来就存着完整的一棵 `RecipeNode`（`deserializeNBT` 会读 `children`）。
0.3.3 及以前我们只取根节点的 `step`，把玩家在指南里展开的子配方主动丢弃了
（`RecipeBooks.quickValidate` 还会直接拒绝带子配方的书）。0.3.4 起整棵树保留并原样使用。

## 展开与回归的分工（不要混）

- **展开**：建树时（静态），只看**设备 + 深度 + 环 + 预算**，**绝不看库存**。
- **回归**：运行时（动态），本体 `NodePlanner.resolve` 对**每个节点**第一步就是 `fetch(supply)`，
  储存区有现成就直接取、不往下做。

建树时一旦因为「料不够」退回叶子，本体的 `fetch` 就永远拿不到机会，玩家囤的半成品会失效。
这条是硬约束，改 `buildChild` / `capacityOf` 时必须遵守。

## 自动选择的确定性规则

`AutoRecipes.pick(level, leaf, stock, path)`：

1. **硬过滤**：这位厨师的工作区里真有该 `capabilityId` 的厨具（`CookStock.hasCapability`）；
   `path` 里已有的产物跳过（防 A→B→A）。
2. **排序**（与根节点 `pickRecipe.better()` 同口径，只是去掉「查库存」那两档）：
   1. **不过量**：单次产出 **>** 这一层需要的份数 → 排后。
      这是最关键的一档：要 1 份米饭时，产出 9 份的配方必须让位给产出 1 份的，
      否则白烧 8 份料（0.3.4 初版曾按「产出多优先」写反，已修）。
   2. 开火次数 `ceil(need / resultCount)` 少优先；
   3. 浪费 `craftTimes × resultCount − need` 少优先（次数打平时比真正多出来的）；
   4. 同命名空间优先；
   5. `recipeId` 字典序兜底，保证同存档每次结果一致。

> 子层**不做** `alignedServe` 那种「零头留给下一轮」的对齐：子层是「父配方要多少就做多少」，
> 没有下一轮。只有一种产出 9 的配方时，做 9 份是配方本身的限制，不是选择问题。

## 索引

- `AutoRecipes.INDEX`：`Item → List<Candidate>`，内容是所有已注册 capability 的配方。
- 重建时机：`RecipeManager` 实例变化（配方 reload 会换实例）或
  `MATCHED_RECIPE_MAP.size()` 变化。
- **原子替换**：先在局部 Map 里建完再 `clear + putAll`，成功后才更新 `indexOwner`。
  中途抛异常时索引保持旧值/空，下次 `pick` 会重试——否则一次失败会让整店永远不展开。
- `pick` 整体包 try-catch：选配方失败退化为「这一层不展开」，绝不能打挂派单。
- **必须用 `RecipeCacheBuilder.getIngredientStacks(recipeId)`** 拿输入清单，
  不能用 `ICookCapability.getRequiredIngredients`：后者是新建实例，本体
  `RecipeNode.getCachedIngredient()` 走 `findStack` 匹配缓存实例，拿新实例会匹配失败
  → `required()` 返回 0 → 本体静默少放料。

## 可复用工具（锅铲 / 菜刀 / 面粉筛）

判定：`CookingTreeBuilder.isReusableTool(Ingredient)` —— 原料里只要有一个**可损坏物品**
（`isDamageableItem`，即有耐久的工具），就当工具处理。三条规则：

| 位置 | 行为 | 理由 |
|---|---|---|
| `buildChild`（自动展开） | 工具节点**直接当叶子**，份数固定 1，不递归展开 | 工具不随份数增长；而且某些模组里「铁锅铲可合成」，允许展开会让女仆先去打一把锅铲，白跑还占工作区 |
| `capacityOf`（产能折算） | 跳过，**不限制开火次数** | 锅铲只有 1 把、每次「要 1 把」，算进产能会把 maxCraft 钉死成 1 |
| `pickRecipe`（根配方） | 单独用 `stock.count` 检查「凑不凑得到 1 个」，不计入消耗 | 工具不消耗，同批多道菜不该抢同一把锅铲 |

0.3.4 初版**漏了第一条**（自动展开没有工具分支），已补。

## 预算与保护

| 项 | 值 | 位置 | 作用 |
|---|---|---|---|
| 自动展开深度 | `GameplayConfig.getRecipeMaxDepth()`（默认 6，1-10） | `buildChild` / `capacityOf` | 只约束自动展开，书不受影响 |
| 单树节点预算 | 512 | `CookingTreeBuilder.NODE_BUDGET` | 防超深链指数膨胀 |
| 书树深度上限 | 64 | `RecipeBooks.MAX_BOOK_DEPTH` | 防伪造 NBT 打爆递归 |

## 书路径的材料预检

`planByBook` 会沿书树逐层核算，**书展开到哪里就检查到哪里**：

- 节点**有子节点** → 按 `getIngredientCount` 算出每个子节点需要多少，递归往下；
- 节点**是叶子**（玩家没在指南里展开这一层）→ 按「要现成」用 `stock.count` 检查，不够记 `Missing`。

所以书里只画到「成品 → 米饭」、储存区又没有米饭时，直接判缺料并弹气泡，
**不会自动替它做米饭**——这就是「书没展开就不自动补」。

子节点份数用 `RecipeCacheBuilder.findStack(recipeId, ingredient)` 拿缓存实例再折算，
和本体 `RecipeNode.required()` 完全一致；自己 `new Ingredient` 会匹配失败导致算 0。

**单层书的兼容**：`parseBook` 时如果根节点没有 `children`（玩家只选了一道菜、没展开），
会按配方缓存补一层直接原料。这一层是配方自身的输入，不是「自动展开」，
补上之后才等价于本体要求的「带 step 且 children 非空」——否则这本书根本不会开火。

## 缺设备时的行为

书里任何一层要求的厨具这位厨师没有 → `Plan.hasTool=false` + `Plan.capability=缺的那台`，
上层 `complain()` 会用本体 `message.maid_restaurant.no_free_block` 弹「缺厨具」气泡。

**不会退回自动展开**：玩家写书就是为了指定做法，偷换等于剥夺控制权。

## 与旧版的行为差异

| 场景 | 0.3.3 | 0.3.4 |
|---|---|---|
| 没放书，缺中间产物 | 只找现成，没有就缺料 | **自动做**（6 层内） |
| 放了单层书 | 该层按书，更深层继续找书 | 整条链按书（书里几层就是几层） |
| 放了多层书 | 子配方被 GUI 拒绝 | **合法且生效** |
| 一种菜吃几本书 | 每层各吃一本 | **一本书管整条路线** |

## 文件清单（双线同名）

- `core/AutoRecipes.java`（新增）：自动索引与选择
- `core/RecipeBooks.java`：`Book` / `bookFor` / `copyOf`，删 `Expansion` / `find`
- `core/CookingTreeBuilder.java`：`planByBook` / `firstMissingTool` / `hasRecipe`，`buildChild` / `capacityOf` 改自动
- `config/GameplayConfig.java`：`recipeMaxDepth` 注释改为「自动展开」
