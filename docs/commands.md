# 命令与备份范围

[首页](../README.md) · [操作示例 / Examples](../examples/README.md) · [实现与测试](development.md)

在游戏聊天框或 MCDR 控制台逐条输入命令。选区操作需要在线玩家。用 `!!ms help`、`!!ms auto help` 查看帮助。备份名使用 1 至 48 个英文字母、数字、下划线或连字符。建议使用 `drill_01` 这样的名称，避开删除区间的写法。

## 命令权限

插件 `0.6.2-alpha` 起，`!!ms` 默认按两级权限分配。管理员也能执行基础命令。

| 使用者 | 默认可用命令 |
|---|---|
| 所有玩家，含 guest、user 和 helper | `!!ms help`、`!!ms wand`、`!!ms jmake`、`!!ms pmake` |
| MCDR admin（3）及以上，或 Minecraft OP 等级 ≥ 2 | 另可查看列表和详情、创建全局或完全备份、管理自动任务、回档、Undo、删除、确认及取消 |
| MCDR 控制台 | 全部管理命令。粘液球选区需由游戏内玩家操作 |

`!!ms confirm` 只能由发起操作的同一玩家或原控制台执行。管理员可用 `!!ms abort` 取消待确认或倒计时中的操作。OP 等级按服务端 `ops.json` 中的玩家名匹配，忽略大小写，不校验 UUID。若服务器无法可靠验证玩家名，建议关闭 OP 授权并限制区域备份权限。

首次加载插件会生成 `config/machine_state/config.json`。修改后在 MCDR 控制台执行 `!!MCDR plugin reload machine_state`。权限配置读取或校验失败时，插件仅接受控制台命令。检查日志并修复后重新加载。

### 自定义权限示例

以下配置允许所有玩家查看帮助、使用粘液球和新建区域备份，并额外开放区域列表。管理命令仅允许 MCDR admin 及以上和控制台使用。

```json
{
  "permissions": {
    "basic_mcdr_level": "guest",
    "admin_mcdr_level": "admin",
    "allow_mc_op": false,
    "mc_op_level": 2,
    "basic_commands": ["help", "wand", "jmake", "pmake", "listj"]
  }
}
```

- MCDR 等级接受名称或数字，依次为 guest（0）、user（1）、helper（2）、admin（3）、owner（4）。希望限制大范围备份时，可将 `basic_mcdr_level` 提高到 `helper`，或把 `pmake` 从基础命令移出。
- `allow_mc_op` 默认开启，`mc_op_level` 可设为 1 至 4。关闭后只看 MCDR 权限。
- `basic_commands` 填写不带 `!!ms` 的命令名，未列入的命令默认需要管理权限。显式填写的 `admin_commands` 优先。编辑自动生成的配置时，将命令放入基础列表也要从管理列表移除。
- `auto` 控制整组自动命令，包含回档、删除和清理策略。别名单独判断。不要把整组管理命令开放给不可信的玩家。
- 此权限表适用于 MCDR 的 `!!ms` 入口。服务端控制台的 `mslive` 独立运行。

## 手动备份和 Undo

| 类型 | 创建 | 列表 | 详情 | 回档 | 删除 |
|---|---|---|---|---|---|
| 区域 | `!!ms jmake <名称>` | `!!ms listj` | `showj` | `backj` | `delj` |
| 全局 | `!!ms make <名称>` | `!!ms list` | `showg` | `backg` | `delg` |
| 自动保护 | 区域和全局回档前自动生成 | `!!ms listu` | `showu` | `backu` | `delu` |
| 完全 | `!!ms amake <名称>` | `!!ms lista` | `showa` | `backa` | `dela` |

列表可加页码。详情、回档和删除用 `!!ms 子命令 名称`，例如 `!!ms backu undo-g-…`。可从列表点击填入实际 ID。发起回档或删除后，由发起人在 60 秒内使用 `!!ms confirm`。回档有 10 秒倒计时，期间可用 `!!ms abort` 取消。直接使用服务端控制台的 `mslive` 命令不经过 MCDR 倒计时。只有旧版 `mslive restore <id> CONFIRM` 需要 experimental 开关。

## 自动备份与清理

自动备份默认关闭。设置后从下一个间隔开始执行，任务保存在 `machine-state/auto/schedules.json`，重启后继续。停服期间错过的周期最多补做一次。任务串行执行，失败后最多等 5 分钟重试。`!!ms auto status` 显示时间和最近的错误。时间单位支持正整数加 `m`、`h` 或 `d`。

| 设置示例 | 停止 | 自动列表 |
|---|---|---|
| `!!ms auto make 1h` | `!!ms auto make off` | `!!ms auto list` |
| `!!ms auto amake 2h` | `!!ms auto amake off` | `!!ms auto lista` |
| `!!ms auto jmake 10 20 30 40 in 0 b_1 5h` | `!!ms auto jmake b_1 off` | `!!ms auto listj` |
| `!!ms auto jmake b_2 5h` | `!!ms auto jmake b_2 off` | `!!ms auto listj` |

使用 `!!ms auto jmake off` 一次停止全部自动区域任务，或用 `!!ms auto jmake b_1 off` 停止单个任务。停止后保留已有备份，已开始的写入会执行完毕，自动清理策略仍然有效。

游戏内全服广播默认开启。`!!ms auto notify` 查看开关，`!!ms auto notify off` 关闭，`!!ms auto notify on` 开启。设置保存在 `machine-state/auto/notifications.json`，重新加载后继续生效。自动备份会提前 10 秒预告，开始、完成或失败时通知玩家。成功时显示耗时，能读取备份目录时还显示新增大小或区域快照大小。自动清理只在实际删除或发生错误时广播。开关不影响任务调度、后台日志和手动回档提醒。

自动区域命令使用 **Z1 X1 Z2 X2** 顺序。上例在主世界选取 X 20 至 40、Z 10 至 30。省略坐标时使用玩家当时的粘液球选区，后续换选区不会改变任务。每个区域名称对应一条任务，同名重新设置会更新范围和间隔。区块需在任务执行时加载完成。

自动备份在 `auto/global`、`auto/region`、`auto/all` 中独立存储。自动列表的详情、回档和单项删除使用 `!!ms auto showg`、`!!ms auto backg`、`!!ms auto removeg` 加备份名，区域和完全备份分别用 j 和 a 后缀。自动区域和全局回档的保护快照仍在 `!!ms listu` 中。

- `!!ms auto del`、`delg`、`delj`、`dela` 只接受保留时长或停用参数。时长用正整数加 `h`（小时）或 `d`（天），例如 `!!ms auto delj 12h` 仅清理超过 12 小时的自动区域备份。
- `!!ms auto del 3d` 经 `!!ms confirm` 确认后对三类自动备份启用保留策略。服务器运行时立即检查一次，此后每小时清理已超过 72 小时的自动备份。用 `delg`、`delj`、`dela` 分别设置全局、区域和完全备份。用 `off` 替换 `3d` 停用对应策略。停止备份不会停止已设置的清理策略。

## 按序号删除手动备份

- `!!ms delp 1-15` 同时选中三个手动列表各自第 1 至 15 号，最多 45 项，编号从 1 开始，跨页连续。只删某类使用 `!!ms delgp 1-15`、`!!ms delj 1-15`、`!!ms dela 1-15`。支持 `deljp` 和 `delap` 别名。只有已有的槽位会被选中。范围语法优先于同名注释。用 `!!ms del <注释>` 可按唯一注释删除单项。
- 批量删除按发起时的名称及创建时间锁定，发起人用 `!!ms confirm` 确认，或用 `!!ms abort` 取消。各类依次删除，中途失败时请核对已完成的列表。此操作不会删除自动备份或 Undo。

## 范围和恢复保护

- 区域备份使用粘液球选区或 `!!ms pmake 0 0 63 63 in 0 test`，覆盖指定 XZ 范围的全部高度。区块和实体数据都须就绪，允许弱加载。单边最多 4096 格，体积最多 268,435,456 格。跨重启恢复使用版本 2 方块调色板快照，开发测试会话单独存放。
- 全局备份采集各维度已加载完成且实体数据就绪的区块，包括无人强加载和弱加载区块。未就绪或已卸载的区块沿用上次清单中已有的记录。此前未收录且当前未加载的区块不在范围内。全局回档会按目标清单加载对应区块。
- 在线回档恢复方块、方块实体、活塞进度、计划刻、方块事件、可保存的非玩家实体和 Carpet 假人。真人玩家、世界时间和区外物资不随之回退。跨区移动的实体和物资可能受影响。备份及回档在主线程执行，大范围操作可能卡顿。
- 区域及全局回档前会保存 Undo，包括回档 Undo 本身。全局 Undo 只保存本次目标清单涉及的区块，独立去重。先校验目标和保护数据再写入世界。写入抛错时尝试自动回填，二次失败时冻结运算。区域回档另有写后重读比较。这些机制无法防止进程中断或断电。
- 备份位于世界目录旁的 `machine-state/`。手动区域和全局备份分别在 `region/` 和 `global/`。自动保护快照在 `undo/region/` 和 `undo/global/`，由插件按时间合并显示。首次启动时，能正常读取的 `region/snapshots/undo-<UUID v4>.nbt.gz` 会迁移至区域 Undo 目录。旧版会话目录保持原样。
- 完全备份在 `all/`，由 MCDR 负责文件级备份，包含玩家数据。完全回档会停服和重启，不属于上述两类在线 Undo 的范围。
