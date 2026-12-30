# 项目结构与验证

[首页](../README.md) · [命令参考](commands.md) · [操作示例](../examples/README.md)

## 代码入口

```text
machine-state/
├── src/main/
│   ├── java/dev/machinestate/     Fabric 服务端模组
│   └── resources/                 模组元数据与 access widener
├── mcdr/machine_state.py          可直接安装的 MCDR 插件
├── tools/
│   ├── test_commands.py           临时世界、指令与任务测试
│   ├── prepare_bench.py           隔离服准备脚本
│   └── fixture.py                 投影转测试用 NBT
├── docs/                          命令参考与开发说明
├── examples/                      中英文操作示例
├── gradle/wrapper/                Gradle Wrapper
├── build.gradle                   依赖、Java 目标和开发服任务
└── settings.gradle                插件仓库与项目名
```

## 一次回档经过哪些模块

1. [MCDR 插件](../mcdr/machine_state.py) 注册 `!!ms`，检查权限、查目录、等待确认并处理倒计时。自动任务和通知也由插件调度。在线操作通过服务端的 `mslive` 命令交给模组。
2. [MachineState](../src/main/java/dev/machinestate/MachineState.java) 初始化 [Control](../src/main/java/dev/machinestate/Control.java)。控制器在服务端游戏刻末处理待执行请求。[SelectionManager](../src/main/java/dev/machinestate/SelectionManager.java) 保存粘液球选点，[Region](../src/main/java/dev/machinestate/Region.java) 检查边界和区块就绪状态。
3. [Archive](../src/main/java/dev/machinestate/Archive.java) 负责区域快照、压缩 NBT 和校验。[GlobalArchive](../src/main/java/dev/machinestate/GlobalArchive.java) 管理跨维度区块清单和按内容去重的数据块。在线回档先校验目标并保存受影响范围的 Undo，写入异常时尝试从 Undo 回填。
4. [Snapshot](../src/main/java/dev/machinestate/Snapshot.java) 读写方块调色板、方块实体、计划刻、方块事件和可保存实体。[CarpetState](../src/main/java/dev/machinestate/CarpetState.java) 处理可选的 Carpet 假人状态。使用 TIS 时要留意假人刻规则是否一致。

完全备份单独走文件流程。MCDR 请求刷盘，读取世界文件并按内容去重。完全回档时先检查备份数据，再停服、还原世界目录并启动服务端。磁盘需为临时目录和旧世界留出空间。

## 数据放在哪里

默认布局下，`machine-state/` 和世界目录同级。确保 MCDR 的服务端工作目录与 Minecraft 实际工作目录一致。插件和模组需要访问同一份目录。

```text
machine-state/
├── region/  global/  all/        手动区域、全局、完全备份
├── undo/
│   ├── region/                   区域回档前的保护快照
│   └── global/                   全局回档前的保护快照
└── auto/
    ├── region/  global/  all/    定时任务产生的备份
    ├── schedules.json            调度与清理策略
    └── notifications.json        广播开关
```

全局与完全备份的多份清单可能引用同一数据块。删除请使用插件命令，迁移时保留相应目录的完整内容。运行数据、第三方模组和测试投影均不进入版本库。

## 构建与命令测试

使用 JDK 25 运行 Gradle 9.9.4 和 Loom 1.20.2，编译目标为 Java 21。首次构建需要联网。建议在 Python 虚拟环境中运行以下命令。

```powershell
.\gradlew.bat build
python -m pip install -r requirements-dev.txt
python -m unittest tools.test_commands
```

Linux 和 macOS 使用 `./gradlew`。仅运行命令测试时，Python 依赖只需 MCDReforged 2.12.0 或更高版本。测试使用临时目录和模拟的服务端，覆盖选区、权限、确认与取消、Undo 列表、定时任务、广播、清理和完全备份恢复。

## 可选的隔离服回放

[Bench](../src/main/java/dev/machinestate/Bench.java) 需要与测试机器匹配的原始投影及自备模组。请在专用工作副本中运行，避免指向正式服。下例假设文件放在已忽略的 `local/` 目录，并已按 Minecraft 的要求在 `run/` 中配置 EULA。

```powershell
python tools/prepare_bench.py --bed "local/6gtBedrockBreakingEngine.litematic" --ilm "local/世吞 by ilmango.litematic" --carpet local/carpet.jar --tis local/tis.jar
.\gradlew.bat runServer -Pbench
.\gradlew.bat runServer -Pbench -Ptis -PrealTicks
```

只测 Carpet 时可省略 `--tis local/tis.jar` 和最后一条命令。

转换器只导出稀疏方块状态，测试代码单独重建矿车、基岩地板和触发装置，仅适用于这里的测试装置。测试仅在 Loom 开发环境且显式指定 -Pbench 时启动。每轮分配新的 ms-bench- 开头的世界，结束后自动停服。保留测试世界和快照以便排查。结果写入 run/bench-result.txt。未出现 PASS 时 Gradle 任务失败。

## 如何读结果

- 两台试验装置同时运行。第 16、19、25 刻在活塞运动及 TNT 已点燃时分别写盘。正常运行到第 175 刻后，依次从三个时间点恢复，每次跟未回档轨迹比较 150 个游戏刻。
- 方块、方块实体、计划刻、方块事件、假人动作包及矿车对比完整记录。快照里已有的 TNT 比较包含 UUID、引信、位置和速度的实体数据。新产生的 TNT 按左右投弹通道、数量、年龄和引信比较。破岩区掉落物按物品与组件统计总数。随机初速度、掉落位置、物品合并和新 UUID 会不同。rawItemDiffTicks 和 rawNewTntDiffTicks 保留发生原始实体数据差异的刻数。
- 假人独立操作测试拉杆，未让它直接操控破岩。检查动作节奏、拉杆变化、实际基岩减少、双矿车前进和持续投弹。两个轰炸单元取自投影，去掉停靠端的活塞头，将两处 TNT 上移一格以装配复制头，并在虚空上方测试。没有验证地形爆破效果、整机往返、扫水、下降以及多层换行。
- 测试另含区外控制台标记块、损坏文件拒绝、单独回退破基岩机并继续跟踪另一区域 60 刻。试跑失败会在日志中标出首个差异。这里只验证给定机器和环境的一段轨迹。
