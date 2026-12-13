# AGENTS.md — 给 AI 的入口说明

女仆餐厅附属（Touhou Little Maid × Maid Restaurant × Order to Cook）双加载器工程。
**动手前先读**：`C:\Users\26529\Desktop\模组开发提醒.md`（人工长版，含发版网络与历史事故）、`C:\Users\26529\Desktop\女仆餐厅附属·AI开发交接手册.md`（执行摘要 + 代码地图 + 排障表）。

## 目录

| 目录 | MC / 加载器 | 说明 |
|---|---|---|
| `forge-1.20.1/` | 1.20.1 / Forge 47 | 稳定主线 |
| `neoforge-1.21.1/` | 1.21.1 / NeoForge 21.1 | 并行移植，功能对齐、分别维护 |
| `releases/` | — | 本地 jar 归档（.gitignore，不进 git） |
| `docs/` | — | 设计与移植记录，改功能前先读对应篇 |

代码包前缀：`com.icewolf.maidrestaurant.business`

## 构建（版本号只改两处 `gradle.properties` 的 `mod_version`）

```bash
# 1.20.1
cd forge-1.20.1
export JAVA_HOME="D:/DoubaoWork/jdk17/jdk-17.0.20.1+1"
GRADLE_USER_HOME=D:/DoubaoWork/gradle_cache ./gradlew build --no-daemon --offline --console=plain -x test 2>&1 | iconv -f GBK -t UTF-8 | grep -E "error|BUILD"

# 1.21.1
cd ../neoforge-1.21.1
export JAVA_HOME="C:/Users/26529/AppData/Roaming/.minecraft/runtime/java-runtime-delta"
GRADLE_USER_HOME=D:/DoubaoWork/gradle_cache ./gradlew build --no-daemon --offline --console=plain -x test 2>&1 | iconv -f GBK -t UTF-8 | grep -E "error|BUILD"
```

编译不校验资源：发布前务必解包 jar 确认 `lang / patchouli_books / textures / recipe` 齐全。

## 红线（违反必出事故）

1. **双线同步**：改一处必须改另一处，两边都编译通过。
2. **1.21.1 物品 NBT 是数据组件**：`ItemStackUtils.getTag/getOrCreateTag` 返回**副本**，改完必须 `setTag` 回写（0.3.6-fix1 的店名/倍率存不住就是漏了回写）。
3. **决策期与执行期门控同源**（黑名单/白名单/厨具/流体），否则女仆取不到料会卡死。
4. **建树只做静态判断，不查库存**；现成材料交给本体 `NodePlanner.fetch` / `MaidSupplySource.find`。
5. **本体 API 只经 `MaidRestaurantCompat` 反射调用**，找不到就降级，不直接 import 本体类。
6. **时间用 `TaskManager.getCurrentTick()`**，不用 `level.getGameTime()`。
7. **日志只走 `Diag`**（`flow` 默认静默 / `warn` 节流 / `error` 带堆栈）；热路径禁止 INFO。
8. **工具/载体（锅铲、菜刀、面粉筛、雪克杯、玻璃瓶）不随份数放大**，判据问本体 `getIngredientCount` 是否随份数增长。
9. **`MaidSupplySource.find(ingredient, want)` 的 `want` 是每容器上限**，查询上限要放大，否则会被在途占用抵成 0。
10. **1.21.1 自绘 Screen 结尾不要调 `super.render`**（会再跑一次模糊背景，整屏发虚）。
11. **jar 文件名纯 ASCII**，中文/全角会导致 1.21.1 内部类加载失败。
12. **未经用户确认：不改版本号、不自行发版、不改 `ShopConfig` 键格式或存档结构。**

## 改完的自检

- [ ] 两条线 `BUILD SUCCESSFUL`
- [ ] 解包 jar：toml 版本、新增资源都在
- [ ] 三实例部署（1.20.1测试 / 香草纪元：食旅纪行 / 1.21.1测试），旧同名 jar 已删
- [ ] 游戏内跑目标场景：无新 `warn`/`error`，气泡与数量符合预期

## 发版

用户说「上传 github」＝**发版上传**（tag + Release + jar），不是单纯 push。
SOP 与网络细节见桌面 `模组开发提醒.md` 第一、九节；发布脚本 `D:\DoubaoWork\gh_release.ps1`，元数据 `releases/relmeta_<ver>.json`，发布后必须回下载比对 SHA256。
