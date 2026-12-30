# 操作示例 / Examples

[安装 / Installation](../README.md) · [命令参考 / Commands](../docs/commands.md)

在测试世界逐条执行，等上一条完成后再继续。带尖括号的内容需要替换为列表中的实际名称。默认所有玩家均可查看帮助、使用粘液球和创建手动区域备份。完成整套示例需要 MCDR admin 及以上或 OP 等级 ≥ 2。详见[权限说明](../docs/commands.md#命令权限)。

Use a test world and run one command at a time. Wait for each operation to finish. Replace angle brackets and their contents with a name from the matching list. All players can use help, the selection wand and manual region saves by default. The full walkthrough requires MCDR admin or higher, or Minecraft OP level 2 or higher.

## 1. 粘液球选区 / Select a region

```text
!!ms wand on
```

手持粘液球，左键点击机器一角，右键点击对角。选区覆盖全部高度，记得框进相连的红石线路和移动部件。

Hold a slimeball. Left-click one corner and right-click the opposite corner. Include wiring and moving parts. The selection spans the full world height.

```text
!!ms wand info
!!ms jmake drill_01
!!ms listj
!!ms showj drill_01
```

在选区内放一块容易识别的方块，发起区域回档。

Place a marker block inside the saved area, then request a restore.

```text
!!ms backj drill_01
```

核对提示后，在 60 秒内单独输入 `!!ms confirm`。10 秒倒计时内可用 `!!ms abort` 取消。完成后标记方块应消失。用 `!!ms listu` 查找刚生成的保护快照。输入 `!!ms backu <Undo名称>` 并确认，标记方块应恢复。

Check the target and enter `!!ms confirm` within 60 seconds. Use `!!ms abort` during the 10-second countdown to cancel. The marker should disappear after the restore. Find the new entry in `!!ms listu` and confirm `!!ms backu <undo_id>` to bring the marker back.

## 2. 坐标与定时选区 / Coordinates and scheduling

以下两条命令选中同一个主世界区域，X 从 20 到 40，Z 从 10 到 30，包含边界。手动命令按 **X Z X Z** 输入，自动命令按 **Z X Z X** 输入。维度编号为主世界 `0`、下界 `-1`、末地 `1`。

Both commands select X 20–40 and Z 10–30 inclusive. Manual input starts with **X** and scheduled input starts with **Z**. Use `0` for the Overworld, `-1` for the Nether or `1` for the End.

```text
!!ms pmake 20 10 40 30 in 0 drill_02
!!ms auto jmake 10 20 30 40 in 0 b_1 5h
!!ms auto status
```

也可以沿用第一节选区。保存后更改选区不会移动任务。每次执行时，该区域的区块和实体数据都要就绪。

To reuse the slimeball selection, run the commands below in game. Later selections do not change the saved job. Chunks and entity data must be ready when each backup runs.

```text
!!ms auto jmake b_2 5h
!!ms wand off
```

`!!ms auto jmake b_1 off` 仅停用 b_1。`!!ms auto jmake off` 停用全部区域任务，保留已有快照。

Stop only b_1 with `!!ms auto jmake b_1 off` or stop all region jobs with `!!ms auto jmake off`. Existing snapshots remain available.

## 3. 全局与完全备份 / Global and full backups

```text
!!ms make base_01
!!ms list
!!ms amake full_01
!!ms lista
```

用 `!!ms backg base_01` 在线恢复全局清单里的区块。用 `!!ms backa full_01` 恢复世界及玩家数据，确认后会停服重启，没有在线 Undo。

Use `!!ms backg base_01` for an online restore of the recorded chunks. Confirming `!!ms backa full_01` stops the server, restores the world including player data and restarts it. Full restores have no online Undo.

## 4. 自动任务和广播 / Schedules and chat alerts

每小时全局备份，每两小时完全备份。首次执行需等一个间隔。广播默认开启，用 `!!ms auto notify off` 关闭。

Schedule hourly global backups and full backups every two hours. The first run follows one interval. Chat alerts are on by default. Use `!!ms auto notify off` to mute them.

```text
!!ms auto make 1h
!!ms auto amake 2h
!!ms auto notify on
!!ms auto status
```

任务执行后查看对应列表。自动区域回档用 `!!ms auto backj <备份名称>`，从列表选取具体快照。任务名 b_1 用于管理计划。

After a run, check the matching list. Use the snapshot name from the list for `!!ms auto backj <snapshot_name>`. The job name b_1 controls scheduling.

```text
!!ms auto list
!!ms auto listj
!!ms auto lista
```

停止全局和完全任务 / Stop global and full jobs

```text
!!ms auto make off
!!ms auto amake off
```

## 5. 保留期限与手动删除 / Retention and manual deletion

| 命令 / Command | 生效范围 / Effect |
|---|---|
| `!!ms auto del 3d` | 全部自动备份保留 72 小时 / Keep 72 hours of all scheduled backups |
| `!!ms auto delj 12h` | 单独调整区域保留时间 / Keep 12 hours of scheduled region backups |
| `!!ms auto del off` | 停用三种自动清理 / Disable all retention policies |
| `!!ms delgp 1-15` | 手动全局列表第 1 至 15 号 / Manual global entries 1–15 |
| `!!ms delj 1-15` | 手动区域列表第 1 至 15 号 / Manual region entries 1–15 |
| `!!ms dela 1-15` | 手动完全列表第 1 至 15 号 / Manual full entries 1–15 |
| `!!ms delp 1-15` | 三个手动列表各选 1 至 15 号，最多 45 项 / Up to 45 entries across all three manual lists |

> [!CAUTION]
> 启用清理策略并确认后会立即检查，此后每小时检查。只清理过期的自动备份。停止备份任务后，清理策略仍会运行。删除手动备份前请核对序号和数量，试用时输入 `!!ms abort` 取消。
>
> Confirming a retention policy triggers an immediate check followed by hourly checks. Only expired scheduled backups are removed. Retention stays active when backup jobs stop. Check the indices and count before confirming a manual deletion. Use `!!ms abort` to cancel a rehearsal.
