# 自动洗碗：女仆爬上洗碗机的优化方案（P0 + 半径 2.5 已实施，0.3.3）

## 1. 现象

侍者女仆执行自动洗碗时，经常爬到洗碗机方块**顶上**站着；等洗涤结束取走干净盘子、转去盘子架时才下来。视觉上像"卡在机器上"，实际流程能跑完，但观感很差，偶尔还会因此拖慢后续送餐。

## 2. 根因：残留的 `WALK_TARGET` 在洗涤等待期继续把女仆往方块中心拉

链路逐段核对（以下行号为 Forge 1.20.1 线，Neo 线同构）：

1. **`moveToSide` 的目标就是方块本身，到达距离 0。** `MaidUtils.java:212-233` 写的是
   `new WalkTarget(target, speed, 0)`。这是刻意对齐本体 `BehaviorUtils.setWalkTargetMemory` 的做法——让 navigation 自己挑最近可达点，否则对高 1 格的厨房站会算不出侧面而原地不动。**不能全局改成 1**，否则会牵连取单桥、送餐桥等所有调用方。

2. **洗碗机是完整高度的实心方块，最近可达点就是顶上。** OTC `DishwasherBlock.java:37-40` 的 `BASE_SHAPE` 主体为 `0..16, 0..16, 3..16`（y 占满一格），门板只是附加形状。方块内部不可站立，navigation 找"离 `(x+0.5, y, z+0.5)` 最近的可站立节点"时，顶部 `(x+0.5, y+1, z+0.5)` 就是候选之一。

3. **到达判定过宽，且切换状态时没擦目标。** `DishwashingBridge.java:287` 用
   `MaidUtils.isNear(maid, dishwasherPos, 3.0)`——`isNear` 是球形距离（`MaidUtils.java:188-193`），水平 2.9 格、或已经站到顶上（dy=1）都算"到了"。一旦判定到达就直接 `task.state = 3; break;`，**没有擦 `WALK_TARGET`、没有停导航**。

4. **state 3 插入脏盘子后进入 state 4 等待，目标继续残留。** `:303-313` 调用 `insertDirtyPlatesToDishwasher` 成功后切 state 4；`:315-325` 在 state 4 里最多等 **200tick（10s）**，等洗碗机出干净盘子。这 10 秒里 `WALK_TARGET` 仍在，车万 Brain 的 `WalkToTarget` 每 tick 续约 navigation，女仆就沿着残留目标一直走，最终爬上洗碗机顶部。

5. **直到 state 6 才被新目标覆盖。** `:328-331` 取走干净盘子后，`:333-358` 的 state 6 才 `moveToSide(rackPos, 0.3)` 把 `WALK_TARGET` 改掉，女仆这才离开顶部。任务正常结束时 `DishTask.cleanup()` 会调 `MaidUtils.resetMaidState()` 彻底清记忆，所以不会永久卡死。

## 3. 排除项（不是这些原因）

- **不是"必须贴脸操作"**：`insertDirtyPlatesToDishwasher` / `takeCleanPlatesFromDishwasher`（`:572-659`）都是造一个 `FakePlayer` 站在方块中心 `(x+0.5, y, z+0.5)` 调 OTC 的 `insertDirtyPlates` / `takeCleanPlates`，女仆本人站在旁边 2~3 格完全够用。
- **不是等待超时**：OTC `DishwasherBlockEntity.java:39-44` 全流程 `EMPTY_IN 14 + DIRTY_IN 30 + WASHING 40~80 + CLEAR_OUT 24 = 108~148tick`（5.4~7.4s），state 4 的 200tick 足以等到干净盘子。
- **不是本体抢目标**：本体 0.5.3 源码里没有洗碗机相关任务（`dishwasher` 零命中），洗碗全程由本模组桥驱动。
- **收盘子任务不是主因**：`CollectPlateTask` state 0 也用 `moveToSide`（`:190`），但 state 1 收取后立即 `cleanup()`，没有洗涤等待期，残留目标只活几 tick。

## 4. 修复方案

### P0（必做）：到达洗碗机后擦目标，且不再续约

在两处清移动记忆，**只擦 `WALK_TARGET` + `navigation.stop()`，不调 `resetMaidState`**（后者会清占用/任务标记，把正在跑的洗碗任务打断）：

1. `tickDishTasks` state 2 的到达分支（`:287-290`）：判定到达、切 state 3 之前擦掉 `WALK_TARGET` 并停导航，结束本 tick 的续约。
2. state 3 插入脏盘成功、切 state 4 之前（`:304-307`）：再擦一次。这是双保险——即使中途有别的逻辑重写了目标，进入 10 秒等待前也会被清干净。

小车万女仆的 `WalkToTarget` 行为在没有 `WALK_TARGET` 时不会自己写导航目标，女仆会停在洗碗机旁；取干净盘子靠 FakePlayer，不需要她贴在机器上。

### P1（已做，0.3.3）：收紧到达半径到 2.5

`DishwashingBridge` 的到达半径由 `3.0` 改为 `2.5`（用户裁定值，不是方案最初的 2.2），让"到达"更接近真正站在机器旁，减少隔空开盖的违和感。state 2 另有 200tick 移动超时，地形复杂的洗碗机需在实测中留意是否会超时。

### P2（可选，暂不做）：已经站上顶部后的主动下架

若想处理"女仆已经爬上去了"的存量情况，可在 state 3/4 检测 `maid.blockPosition().equals(dwPos.above())`，写一个指向旁边有支撑地面的 `WalkTarget(..., closeDistance=1)` 让她下来。但这会引入新的目标写入，且需要挑相邻可站立格，复杂度和风险都高于收益。P0 做完后再看实测是否还有站顶现象，需要再补。

### 明确不做

- 不改 `MaidUtils.moveToSide` 的 `closeDistance=0`：它是所有"靠近实心方块"任务的共同基础，改了会连带影响取单入台、送餐、收盘子。
- 不改 `CollectPlateTask`：它没有等待期，不是本现象来源。
- 不动 OTC 洗碗机形状和碰撞箱（第三方模组，且改了会影响玩家使用）。

## 5. 影响范围与风险

- 双线（`forge-1.20.1` / `neoforge-1.21.1`）同构改动，各自编译 + 部署三实例。
- 清掉 `WALK_TARGET` 后，state 4 等待的 10 秒里女仆可能执行本体空闲行为（原地待机/小幅 wander），但**不影响取盘子**（FakePlayer 远程操作），也不影响 `TaskManager` 心跳。
- 不动 PersistentData 流程标记、不动 `isOccupied` / `TaskManager` 任务状态，洗碗任务状态机照常推进。
- 版本已升至 0.3.3，本地改动不提交、不发布。

## 6. 验收点

1. 侍者从背包取出脏盘子走向洗碗机后，会停在机器**旁边**（门外侧 1~2 格）等待，不再爬上顶部。
2. 洗涤结束（约 5~8 秒）后自动取走干净盘子并走向盘子架，流程不中断。
3. 台面/地形复杂的厨房里，洗碗任务不会因到达判定收紧到 2.5 而频繁超时（P1 已做，重点看这条）。
4. 收盘子、送餐、取单入台等其他女仆行走行为没有回归。

---

## 7. 实施记录（用户裁定：P0 + 到达半径 2.5）

- 双线 `DishwashingBridge` 新增 `stopNavigation(EntityMaid)`：只 `eraseMemory(WALK_TARGET)` + `navigation.stop()`，不动占用标记 / TaskManager / PersistentData，**不调 `resetMaidState`**（会清掉正在跑的洗碗流程标记）。
- 调用点两处：state 2 判定到达切 state 3 之前、state 3 插脏盘成功切 state 4 之前。
- P1 后续追加：到达半径 `3.0 → 2.5`（用户裁定值），与 P0 一起收录在 0.3.3。
- Forge / NeoForge 均 BUILD SUCCESSFUL（668,157B / 679,313B），已部署 `1.20.1测试`、`1.21.1测试用1`、`香草纪元`（旧 0.3.2 jar 已删除），md5 `dbb4cdc8` / `e6af3de7`。版本已升至 **0.3.3**，未提交未发版。
