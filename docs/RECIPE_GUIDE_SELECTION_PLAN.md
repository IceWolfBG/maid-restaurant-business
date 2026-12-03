# 烹饪配方选择优化方案（暂缓，未改代码）

> 状态：**暂缓实施（用户裁定，保留原烹饪逻辑）**。版本基线 0.3.3，双线（Forge 1.20.1 / NeoForge 1.21.1）。
> 目标：① 排班表接受「展开好的」烹饪指南；② 成品的配方也能由烹饪指南指定；③ 同一产品只允许一本不同的指南，放入时给出提示。

---

## 一、当前实现与三条限制

| 位置 | 现状 | 造成的限制 |
|---|---|---|
| `RecipeBooks.quickValidate()` | 显式拒绝「根节点子节点带 step」的书 | 玩家在本体指南里展开好的树放不进排班表 |
| `RecipeBooks.parseBook()` | 只读根节点的 step，直接子节点一律用 `RecipeCacheBuilder.getIngredientStacks(recipeId)` 重建 | 即使书里写了子配方也不生效；中间产物只能靠**另外放一本对应的书**来展开 |
| `CookingTreeBuilder.pickRecipe()` | 遍历全局配方表，按「有厨具 > 能做 > 不过量 > 开火少 > …」启发式挑 | 成品用哪条配方玩家说了不算；同一产物有多条配方时可能选到玩家不想要的那条 |
| `RecipeBooks.find()` | 逐格找第一个匹配且厨具满足的书 | 两本同产物书共存时语义含糊（现在靠「逐格找可用」兜底） |

实体链路（不需要改的部分）：`plan()` → `pickRecipe()` 选配方 → `buildChild()` 递归展开叶子 → `capacityOf()` 递归折算产能 → `CookingDispatcher.demandsOf()` 递归收叶子记账。本体 `NodePlanner` 自带「有成品先直取」，所以展开不改变「现成优先」。

---

## 二、核心设计：把展开的指南「摊平」成配方库

**不采用「把书里的 `RecipeNode` 树直接当计划树」的做法。** 原因：本体 `RecipeNode.serializeNBT()` 把 `Ingredient` 存成网络字节流，`fromNBT` 反序列化出来的是**新实例**；本体自己的 `CookingGuideScreen.rebindIngredient()` 专门把它们逐个换回 `RecipeCacheBuilder` 里的原始实例。我们若直接拿这棵树，`getCachedIngredient()` 的 `IngredientUtil.equals()` 对 tag 原料会因为集合长度不等而匹配失败 → `required()=0` → 静默少做料。这与 0.3.2 已经踩过的坑是同一个。

**采用摊平（flatten）：**

```
一本指南 = 一棵 RecipeNode 树
   └─ 递归遍历所有带 step 的节点
        ├─ 根 step                    → 一条 Expansion（产物 = 成品）
        ├─ 子 step（展开的中间产物）   → 一条 Expansion（产物 = 中间产物）
        └─ ...
每条 Expansion 的 inputs 仍然从 RecipeCacheBuilder.getIngredientStacks(recipeId) 取原始实例
```

改动集中在 `RecipeBooks`：

1. `parseBook(int slot, ...)` 改成递归：对**每个带合法 step 的节点**生成一条 `Expansion`，`slot` 都记为这本书所在的格。
2. `Expansion` 增加一个 `signature`（见 §5）用于同产品互斥判定。
3. 子节点 step 失效（配方被移除 / 缓存缺条目 / 厨具不存在）时**只跳过那一条 Expansion**，根配方仍可用；记一条节流诊断。根节点 step 失效才整本拒绝（沿用现有 `validate`）。
4. 深度超过配方展开上限的层级不生成 Expansion——与现有 `buildChild` 的深度上限一致，静默截断，不拒绝整本书。上限现在由 `gameplay.toml -> recipeMaxDepth` 决定（默认 6）。

这样带来一个关键好处：**`buildChild()` / `capacityOf()` / `countReadyInputs()` / `demandsOf()` 一行都不用改**。它们已经通过 `books.find()` 递归找书；摊平后，书里展开的中间产物自然会被找到，产能核算也自然走到基础材料。

> 语义副作用（需要玩家知道）：一本「拌饭菜谱」（里面展开了米饭）放进排班表后，**米饭的配方对整张排班表的所有菜都生效**，不需要再单独放一本米饭书。

---

## 三、成品也走指南配方

在 `CookingTreeBuilder.pickRecipe()` 开头加一次查询：

```java
RecipeBooks.Expansion productBook = books == null ? null
        : books.find(level, Ingredient.of(output), stock);
```

若 `productBook != null`，`pickRecipe` 的候选循环只保留 `recipeId == productBook.recipeId && capabilityId == productBook.capabilityId` 的那一条：**书里指定的成品配方是权威的，不再回退到全局启发式**。

- `fetchable()` 仍在最前面：储存区有成品就直取，不开火、不看书。
- 拿掉这本书后，自动回到当前全局挑选逻辑（回归路径）。
- 这本书要求的厨具当前厨师没有时，该厨师 `canCraft=false`，派发器会换有厨具的厨师；不会因为「全局还有别的配方」而偷偷换做法。

> 这是**推荐口径**：玩家特意在指南里选了做法，就不该被"更省事的另一条配方"覆盖。如你希望"书优先但做不了时回退全局"，告诉我改一档。

---

## 四、同产品互斥（不能放两本不同的指南）

### 4.1 冲突判定

- **产品集合**：一本书里**所有带 step 的节点**的产物物品（`Ingredient.getItems()` 的 `Item`）并集。展开过的书会同时占用成品和中间产物。
- **签名**：根节点 recipeId + capabilityId，加上所有 step 的 `(recipeId, capabilityId)` 排序后拼接。用来区分「同一本书的移动」与「另一本不同的指南」。
- **规则**：待放入的书与**其它格**上的书，若产品集合有交集且签名不同 → 拒绝。
- **签名相同视为同一本**：在格之间移动/Shift+挪位照常可用；也不会因为把同一本书复制一份而卡死（是否符合预期见 §8 待裁定）。
- **换书**：想换做法时先取出旧书再放新书；直接盖到旧书格上会提示拒绝（因为那一格是"其它格"里唯一的冲突源）。

### 4.2 校验入口（两端都要做）

`RecipeBooks` 新增一个纯 NBT + 排班表槽位就能算的 `conflictReason(stack, targetSlot, board)`，供：

| 入口 | 作用 |
|---|---|
| `Slot.mayPlace` | 客户端/交互路径先挡一次，返回 false |
| `RecipeManageMenu.clicked` | 拦在 `super.clicked` 前，`ServerPlayer.sendSystemMessage` 发红色提示（沿用现有"点了没反应就给文案"的做法） |
| `RecipeManageMenu.quickMoveStack` | Shift+点击从背包进 27 格时同样提示 |
| `RecipeContainer.setItem` | 服务端最后一道闸，防发包绕过（背包→槽、拖拽） |

客户端的排班表槽位由 `getUpdateTag()` 同步，已有数据，`conflictReason` 两端结论一致。

### 4.3 提示文案

- 冲突：`§c这本书的产物「米饭」已经在第 3 格有了。同一产品只能放一本不同的烹饪指南，请先取出原来那本。`
- 无展开的书也照旧拒绝（非指南 / 空书 / 配方失效 / 厨具缺失）。

---

## 五、校验规则调整

`RecipeBooks.quickValidate()`：

- 删除「子节点有 step 就拒绝」的整段；
- 改为递归检查**所有** step 的 `capabilityID` / `recipeId` 非空（客户端可判的部分）。

`RecipeBooks.validate(ServerLevel)`：

- 递归检查每个 step 的厨具存在、配方存在；
- 根节点失效仍整本拒绝；子节点失效只跳过该 Expansion（见 §2.3）。

展开上限沿用 `GameplayConfig.getRecipeMaxDepth()`（默认 6，可在 `gameplay.toml` 调整）：超过上限的层不生成 Expansion，展开时自然退化为叶子。

---

## 六、GUI 文案

`RecipeManageScreen` 的说明行由「放入烹饪指南书，派单时按需展开」改成类似：

> `可放展开好的指南；成品也按书里的配方做，同一产物只认一本`

（一行放不下时拆成两行，或只保留前半句 + tooltip 补充。）

---

## 七、双线差异

| 点 | Forge 1.20.1 | NeoForge 1.21.1 |
|---|---|---|
| `ResourceLocation` | 构造器 | `fromNamespaceAndPath` |
| `recipeOf` | `byKey(id).orElse(null)` | `byKey(id).map(RecipeHolder::value).orElse(null)` |
| `RecipeManageMenu` 构造 | `IForgeMenuType` + `FriendlyByteBuf` | 两参工厂 + `pendingBlockPos` |

本次改动只涉及 NBT 遍历、槽位校验、配方 id 比对，**不新增跨 loader API**，两边逻辑同构、分别照抄即可。

---

## 八、实施顺序

1. `RecipeBooks`：`Expansion.signature` + `parseBook` 递归摊平 + 校验规则调整 + `conflictReason`。
2. `CookingTreeBuilder.pickRecipe`：成品书优先且唯一。
3. `RecipeManageMenu` / `RecipeContainer`：四个入口接冲突校验与提示。
4. `RecipeManageScreen`：说明行文案。
5. 双线编译 → 部署三实例 → 按 §9 验收。

---

## 九、验收清单

- [ ] 不放书：行为与 0.3.2/0.3.3 完全一致（回归）。
- [ ] 放「只有根配方」的米饭书：与现在一样展开（回归）。
- [ ] 放一本**展开好**的拌饭书（内含米饭 step）：不再需要单独放米饭书，厨师先做米饭再做拌饭。
- [ ] 展开书里的米饭做法与另放的米饭书不同时：以**拌饭书里写的**为准。
- [ ] 成品书指定的是全局启发式不会选的配方：厨师仍按书做；取出书后回退全局选择。
- [ ] 储存区有成品：仍然直取，不开火（本体 fetch 优先未被破坏）。
- [ ] 放入同一产品的第二本**不同**指南：被拒绝并出现红色提示，原书不受影响。
- [ ] 同一本书在格之间移动 / Shift+挪位：正常。
- [ ] Shift+点击从背包放冲突书：被拒绝且有提示。
- [ ] 发包绕过 `mayPlace` 直接塞冲突书：服务端 `setItem` 仍挡住。
- [ ] 书里某个子配方失效（配方包移除）：整本书仍可用于根配方，失效子配方退回叶子（气泡喊缺那个中间产物）。
- [ ] 书深度 5 层：只展开到第 4 层，不卡死。
- [ ] 缺料气泡仍报最底层材料；账本仍按最底层叶子记账，不超发。
- [ ] Forge / NeoForge 双线均编译通过，三实例部署正常。

---

## 十、风险与待裁定

1. **书优先是否绝对**（§3）：推荐"绝对优先、不回退"。若你想要"做不了时回退全局配方"，需要给 `Choice` 加一档优先级而不是过滤候选。
2. **互斥粒度**（§4.1）：推荐按"书里所有 step 的产物"判重，这样一本展开书同时占用成品和中间产物，避免出现两个来源定义同一中间产物。若只按**根产物**判重，则允许拌饭书与另一本米饭书共存，但同一中间产物会有两种做法，`find()` 取槽位靠前的一本（语义仍确定，只是不那么直观）。
3. **相同指南的副本**（§4.2）：推荐放行（签名相同）。若你希望"同一产品连一模一样的副本也只能有一本"，把签名条件去掉即可。
4. **换书体验**：需要先取出旧书再放新书；直接覆盖会提示拒绝。若希望"盖到同一格视为替换"，冲突检查需额外知道来源格（要在 Menu 里记 `lastPickedSlot`），实现复杂度略高。
5. **摊平的全局影响**：展开书里的中间产物配方对同一排班表所有菜生效。这是设计意图，但玩家可能没意识到"我在拌饭书里改了米饭，别的菜也跟着变"。GUI 文案要提醒。
