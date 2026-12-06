# 点单界面 0.3.5 改版备份 / 回退说明

改版前（PANEL 196×252、带翻页箭头、文字有描边虚影）的点单界面与语言文件原样保存在本目录。

## 改了什么

| 项 | 改前 | 改后 |
|---|---|---|
| 面板尺寸 | 196×252 | 214×274（右侧 +18、下方 +22） |
| 文字 | 标题/按钮/页码走 `drawCenteredString`，**强制阴影**，浅米色纸上糊成重影 | 全部改走 `text()/textCenter()`，浅色纸面 `shadow=false`，只有深色背景才开阴影 |
| 翻页 | 一行 `‹ 1/2 ›` 按钮占掉一条横向通道 | 去掉箭头，**只留右下角 `1/2`**（多页才显示，悬停提示「滚轮翻页」），翻页只走滚轮 |
| 底部档位区 | 行距 20、按钮高 16、四行挤在一起 | 行距 25、按钮高 18，「配送时限 / 小费 / 就餐方式」三行等距，结算区独立成块并加分隔线 |
| 定价倍率 | 「定价 ×16.00」右对齐硬挤，长倍率会压住「堂食」按钮 | 改成行尾独立小片 `×1.00`（宽度随文字自适应），悬停出说明 |
| 菜品格 | 80×28，图标/份数/加减挤在 80px 内 | 93×26，加减按钮 16×16、列间距 6 |
| 交互 | 无悬停反馈 | 档位/加减/设置/下单都有悬停高光 |
| 设置面板 | 按主面板居中（比主面板高，会顶出屏幕） | 按屏幕居中 |

## 怎么回退

```
cp docs/ui-backup-0.3.5/RestaurantOrderScreen.forge-1.20.1.java.bak \
   forge-1.20.1/src/main/java/com/icewolf/maidrestaurant/business/client/screen/RestaurantOrderScreen.java

cp docs/ui-backup-0.3.5/RestaurantOrderScreen.neoforge-1.21.1.java.bak \
   neoforge-1.21.1/src/main/java/com/icewolf/maidrestaurant/business/client/screen/RestaurantOrderScreen.java

cp docs/ui-backup-0.3.5/zh_cn.forge.json.bak forge-1.20.1/src/main/resources/assets/maid_restaurant_business/lang/zh_cn.json
cp docs/ui-backup-0.3.5/zh_cn.neo.json.bak   neoforge-1.21.1/src/main/resources/assets/maid_restaurant_business/lang/zh_cn.json
```

回退后 `mult_tip` / `page_tip` 两个语言键会变成无引用的孤儿键，可顺手删；其余语言键未改动（`mult_badge` 由「定价 ×%s」改为「×%s」，回退时记得改回）。
