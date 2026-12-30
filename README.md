# Machine State

**Minecraft 1.21.11 · Fabric 服务端 · MCDReforged · 实验版**

为运行中的红石机器保存快照。可以只回退一台机器、恢复多个维度的已收录区块，或停服还原包含玩家数据的世界存档。客户端无需安装模组。

[操作示例 / Examples](examples/README.md) · [完整命令](docs/commands.md) · [项目结构与测试](docs/development.md) · [MITNC-1.0](LICENSE)

> [!WARNING]
> 首次使用请在世界副本上演练，并保留独立的整服备份。在线回档会覆盖目标范围，真人玩家背包和区外物资不会跟着回退。大型快照可能造成主线程卡顿。

## 选择备份方式

| 需要恢复的内容 | 创建 | 查看 | 回档影响 |
|---|---|---|---|
| 一台机器所在的矩形区域 | `!!ms jmake drill_01` | `!!ms listj` | 在线，覆盖选区全部高度，生成 Undo |
| 各维度已收录的区块 | `!!ms make base_01` | `!!ms list` | 在线，按清单加载并还原区块，生成 Undo |
| 整个世界目录和玩家数据 | `!!ms amake full_01` | `!!ms lista` | 停服还原并重启，无在线 Undo |

全局快照包含已就绪的无人加载和弱加载区块。已卸载的区块沿用之前清单中的记录，从未收录且当前未加载的区块没有快照。需要覆盖整个世界时请用完全备份。

## 下载与权限

[下载 JAR 和插件，查看安装步骤](https://github.com/yhaa233/machine-state/releases/tag/v0.1.0-alpha%2B1.21.11)。已安装该版本 JAR 时，只需更新 `machine_state.py` 并重载插件。

插件 `0.6.2-alpha` 默认允许所有玩家查看帮助、使用粘液球、创建区域备份。查看列表、回档、删除、全局与完全备份、自动任务等需要 MCDR admin 及以上、Minecraft OP 等级 ≥ 2 或控制台权限。详见[权限配置与示例](docs/commands.md#命令权限)。

## 构建与安装

1. 使用 JDK 25 在仓库根目录构建，编译目标为 Java 21。首次构建需要下载依赖。
   - Windows PowerShell 运行 `.\gradlew.bat build`。
   - Linux 或 macOS 运行 `./gradlew build`。
2. 为 Minecraft 1.21.11 服务端安装 Fabric Loader 和 Fabric API。将 `build/libs/machine-state-0.1.0-alpha+1.21.11.jar` 放入服务端的 `mods/`。
3. 将 [machine_state.py](mcdr/machine_state.py) 放入 MCDReforged 2.12.0 或更高版本的 `plugins/`。检查 MCDR 工作目录，确保插件和模组都能读写世界目录旁的 `machine-state/`。
4. 启动或重启服务端并加载插件。进入游戏后用管理员账号输入 `!!ms help` 和 `!!ms auto help`。更新已加载的 Python 插件时可用 `!!MCDR plugin reload machine_state`，更新模组需重启服务端。

开发环境使用 Fabric Loader 0.20.1、Fabric API 0.141.7+1.21.11。可选的假人功能使用 Carpet，测试版本为 1.4.194。

## 第一次备份

用管理员账号在测试世界靠近机器，输入 `!!ms wand on`，手持粘液球左键、右键各选一个对角点。用 `!!ms wand info` 检查范围，确认区块已加载后逐条执行。

```text
!!ms jmake drill_01
!!ms listj
!!ms showj drill_01
```

等到备份完成再查看列表。要恢复这份快照，输入 `!!ms backj drill_01`，核对提示后在 60 秒内单独输入 `!!ms confirm`。10 秒倒计时结束前可用 `!!ms abort` 取消。完成后，`!!ms listu` 会显示回档前的状态。

## 自动备份

```text
!!ms auto make 1h
!!ms auto amake 2h
!!ms auto status
```

这会每小时做一次全局备份，每两小时做一次完全备份。广播默认开启。用 `!!ms auto make off` 和 `!!ms auto amake off` 分别停止任务。自动备份、手动备份和 Undo 分开存放。

参见[定时选区、自动清理和批量删除示例](examples/README.md)。源码入口、存储格式与隔离服测试见[开发说明](docs/development.md)。

## 许可

Copyright (c) 2026 yhaa233. 本项目采用 [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE)，标识为 `LicenseRef-MITNC-1.0`。Gradle Wrapper 等第三方组件按各自的许可分发。
