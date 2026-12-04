# 围城集群（Siege Cluster）实现说明

本文档依据当前仓库源码整理，记录**已完成**、**存疑**与**未完成/已知缺口**。以代码为准；设计讨论中未落地的条目会标为存疑或缺口，不虚构功能。

相关包根路径：`src/main/java/luowei/fortress_besieged/siege/`

---

## 完成情况

### 状态机 ASSEMBLE / ASSAULT / FREE

| 阶段 | 实现位置 | 行为摘要 |
|------|----------|----------|
| `ASSEMBLE` | `SiegeCluster.tickAssemble()` | **后续循环**（FREE→ASSEMBLE）：以锚点 `anchorChunk` 为中心，切比雪夫距离 **1～10** 内找最近的 `OCCUPIED`/`BORDER`（同距随机一块）作为 `targetChunk`，进入 `ASSAULT` |
| `ASSAULT` | `tickAssault()` / `enterAssault()` / `startAssaultOn()` | **不再集群分配任务**；单位 IDLE 自决策 ATTACK/DESTROY；无可破块/区块非占领→`FREE`；非地狱 `m≤2`→解散并清除剩余单位。**生成时**已通过 `startAssaultOn(最近占领/边界)` 直接进入。地狱档留在 ASSAULT，预警圈锁定仇恨，全灭才解散 |
| `FREE` | `tickFree()` / `preassignFreeTargets()` | 以 `targetChunk` 为中心 **7×7** 预分配追击；受击且攻击者仍在 7×7 内才改当前追击；目标离开 7×7 放弃该目标并重分配（默认不回血，见 `healOnTargetLeaveZone`）；**3×3** 无敌对则 IDLE 回中心，全员到位后 `anchor=target` 再进 `ASSEMBLE` |

枚举：`SiegeClusterState.java`。无补兵逻辑；单位只减不增。

### 数据结构

| 结构 | 字段 / 类型 | 文件 |
|------|-------------|------|
| 单位表 | `Map<UUID, SiegeUnitRecord> units` | `SiegeCluster.java` |
| 攻击追踪列表 | `List<UUID> attackTrackList` | 同上（主要 FREE） |
| 攻击目标→单位 | `Map<UUID, List<UUID>> attackToUnits` | 同上（主要 FREE） |
| 集群内「全局玩家映射」 | `Map<UUID, List<UUID>> globalPlayerMap` | 同上（主要 FREE；**嵌套在集群下**，非跨集群全局） |
| 单位记录 | `mode` / `trackedBlock` / chase ids / `firstTargetRollDone` / 锁定仇恨与回家快照 | `SiegeUnitRecord.java` |
| 单位定义 | `id` / `EntityType` / 盔甲与武器 `Item` | `spawn/SiegeUnitDefinition.java` |
| 配方条目 | `SiegeUnitDefinition` + 权重 | `spawn/SiegeMobSpawnEntry.java` |
| 配方 | id、`totalCount`、带权单位表 | `spawn/SiegeSpawnRecipe.java` |
| 内存管理器 | `CLUSTERS` + `MOB_TO_CLUSTER` + `PENDING_DISCARD` | `SiegeClusterManager.java` |
| 维度存档 | `SavedData` / `fortress_besieged_clusters.dat` | `SiegeClusterSavedData.java` |
| 玩家保护期（服务器级） | 主世界 `SavedData` / `fortress_besieged_player_protection.dat`：`daysInGame` + `isTimeToBesiege` | `SiegePlayerProtectionSavedData.java` |
| 血月（服务器级） | 主世界 `SavedData` / `fortress_besieged_blood_moon.dat`：`active` / `forced` / `lastRollDayIndex` | `BloodMoonSavedData.java` |
| 阶段解锁（服务器级） | 主世界 `SavedData` / `fortress_besieged_progression.dat`：sticky `hasIron` / `hasIronArmor` / `hasDiamond`（轮询目标 id） | `SiegeProgressionSavedData.java` |
| 7×7 会话票 | `addTicketWithRadius` 半径 5（实体 tick 切比雪夫 3） | `SiegeChunkTickets.java` |

### Goals（AI）

围城集群按加入顺序每 6 只编成一队（末队可以少于 6），每队随机选一名队长。只有队长运行目标决策、攻击/挖掘、回家与区块连通性寻路；队员只用 `MoveControl` 跟随队长，并读取队长当前目标，不运行路径规划或更新连通图。队长死亡后从该队幸存单位中随机补选，编队与队长 UUID 随集群存档。

| Goal | 优先级 | 文件 | 作用 |
|------|--------|------|------|
| `SiegeDestroyBlockGoal` | 1 | `goal/SiegeDestroyBlockGoal.java` | 单位自选最近 PBS 块；代价寻路接近并敲；破后回 IDLE |
| `SiegeAttackGoal` | 2 | `goal/SiegeAttackGoal.java` | 原版 `moveTo` 追打；目标无效或离开中心 7×7→IDLE。锁定仇恨不受 7×7 限制，直到绳长丢失 |
| `SiegeIdleReturnGoal` | 3 | `goal/SiegeIdleReturnGoal.java` | IDLE 且不在 `getHomeChunk()`：导航回家；已在区内不抢游荡。地狱档家是恶魔格，其余是进攻格 |
| `SiegeIdleDecideGoal` | 4 | `goal/SiegeIdleDecideGoal.java` | ASSAULT+IDLE 降频决策：统一规则见下方「单位 IDLE 决策」。地狱档每次都先找人 |
| `WaterAvoidingRandomStrollGoal` | 7 | 原版 | IDLE 游荡（DESTROY/ATTACK 更高优） |
| `WildernessChaseGoal` | 2 | `goal/WildernessChaseGoal.java` | **野外集群专用**：追白名单目标；无人则让位给游荡。不破块、不进围城状态机 |

安装：`SiegeAiHelper.install`（卸旧游荡后加回 `WaterAvoidingRandomStroll` + 无限久 Glowing；经 mixin 访问 `goalSelector`）。决策常量见 `SiegeTargetDecision`。野外集群走 `installWilderness`（无 Glowing、不绑 `SiegeCluster`）。**恶魂**不加 `SiegeDestroyBlockGoal` / `SiegeIdleReturnGoal`，不抢 MOVE/LOOK，保留原版 `Ghast.GhastShootFireballGoal`；围城/野外只 `setTarget`。僵尸猪灵在 install 后立刻 `startPersistentAngerTimer` + 长仇恨。

破块接近（`SiegeDestroyBlockGoal` + `SiegeCostPathfinder` + `SiegeBreachExecutor`）：

- 配置：`config/fortress-besieged-pathfinding.json`（启动时 `SiegePathCostConfig.load()`；缺失则写默认）
- 集群行为：`config/fortress-besieged-behavior.json`（启动时 `SiegeClusterBehaviorConfig.load()`；缺失则写默认）。`squadSize` 范围 1–32，默认 `1`（不组成小队、每只怪物独立决策）；大于 1 时每队随机选一只队长，队员跟随其目标。`healOnTargetLeaveZone` 默认 `false`。
- 默认代价：空气走 **1**；硬度 `&lt; softHardnessMax(0.6)` **2**；其余可破 **3**；`placeCost=2`；负硬度不可走；可用 `blockOverrides`（如草方块/黑曜石）
- 进盒（切比雪夫立方盒，非欧氏）：怪与 assigned 满足 `max(|dx|,|dz|) ≤ localBoxXz`(默认 16) 且 `|dy| ≤ localBoxY`(默认 16) → 约 33³
- 盒内：代价 A*（WALK / BREAK / PLACE），搜索范围钳在局部盒内；`h = 曼哈顿(dx+dy+dz) × airCost`；`f` 平手取更大 `g`；`maxNodes` 仍为上限；成功则返回完整动作队列
- 盒外：x 前沿贪心（`greedyFrontierX` 默认 2）。维护约 x 个前沿节点及其邻边 f，每次取全局最小 f 扩展并丢掉最旧前沿邻边；父指针树倒查到局部盒入口，再拼盒内 A*。**一次规划产出完整动作队列**（旧 `realtimeMemory` / `realtimeCommitSteps` 已停用）
- 敲击/规划终点为临时验证用挖掘盒（切比雪夫，非寻路局部盒）：脚格 ≠ assigned 且 `max(|dx|,|dz|) ≤ mineReachXz`(默认 2) 且 `|dy| ≤ mineReachY`(默认 2)；不走进 assigned 格拆它。旧 `reach`(1.5) 仅保留给启发
- 挖掘：按原版硬度 + 主手工具速度每 tick 累计进度（效率附魔计入；无急迫/水中/腾空修正），破块不掉落。`breakTickBase` / `assignedBreakTicks` 仍可读配置但不驱动挖掘时长
- **执行跟格**：不用原版 `PathNavigation` / `createPath` / `moveTo` 走路。对当前 WALK 格 `MoveControl.setWantedPosition(x+0.5, y, z+0.5)`；到达判定为脚格 `blockPosition` 等于目标格；目标格比脚格高 1 则跳跃
- **WALK 超时**：`walkTimeoutTicks`（默认 40）仍未到达则 STUCK / `WALK_TIMEOUT`，`failCooldownTicks`（默认 100）后对**同一** trackedBlock 再规划；**不**无限 RUNNING；**不**把 `requestDestroyReassign` 当规划失败主路径
- **破坏改队列、不重搜**：任意单位真正 `destroyBlock` 成功后 `SiegeCluster.onRouteBlockRemoved`：各 DESTROY 单位正在执行的队列里若还有 `BREAK pos` 且该格已空，把该动作 **改成 `WALK pos`**。不因此 `tryPlan` / `findGreedyThenAstar` / `findAstar` 整段重搜。assigned 被挖仍走 `onTrackedBlockDestroyed`；路上 PBS 玩家放置仍 `notifyBlockRemoved`
- 完整队列走完（FINISHED）仍够不着：立即再规划（无 `replanIntervalTicks` 惩罚）；失败/超时仍用 `failCooldownTicks`
- 路上可挖非 PBS；仅玩家放置才 `notifyBlockRemoved`；仅 tracked 才 `onTrackedBlockDestroyed`
- **怪物放块记侵蚀**：`PLACE` 成功 `setBlock` 圆石后 `notifyErosionBlockPlaced`（不计分、不改 `ChunkState`）；拆除走 `setBlockState` 时 PBS mixin 自动清坐标
- 日志：`PLAN_FAIL` / `plan ok mode=greedy|greedy_astar|astar` / `walkTo=` / `WALK_TIMEOUT`；rewrite 为 debug

### 命令

`SiegeCommands.java`（权限等级 ≥2）：

| 命令 | 作用 |
|------|------|
| `/siege spawn [recipe]` | 按比例从 PBS 轮询列表加权抽样目标（**先去掉** `isTimeToBesiege=false` 的保护期目标），对每个跑选点（Bernoulli p=0.25）并刷怪建集群 |
| `/siege spawn self [recipe]` | 以执行者玩家 UUID 为目标跑完整生成链路（OP 调试，**绕过**保护期） |
| `/siege spawn entity <uuid> [recipe]` | 指定组织或独立玩家 UUID（OP 调试，**绕过**保护期） |
| `/siege sites [uuid]` | 预览领土中心 / 最近敌对边界候选 / **E≈n×0.25** / 本次 Bernoulli 抽中站点 |
| `/siege poll` | 列出当前可选围城目标 UUID；标 `protected` / `siegeable` 与天数 |
| `/siege unprotect` / `unprotect <player>` / `unprotect entity <uuid>` | 关闭该玩家（组织则看主人）的新玩家保护，`isTimeToBesiege=true` |
| `/siege bloodmoon` / `start` / `stop` | 血月状态；`start` 开启这一轮，到 `23000` 结束；`stop` 立刻结束 |
| `/siege recipes` | 列出刷怪配方（id、总数、带权单位 id） |
| `/siege create [chunkRadius]` | **遗留调试**：收编附近自然 `MONSTER`（非正式生成路径） |
| `/siege status` | 活跃集群数量 |
| `/siege disband` | 解散本维度全部集群并清除剩余单位 |

注册于 `FortressBesieged.onInitialize()`。

### 独立刷怪生成链路（正式路径）

包：`siege/spawn/`

本模组有三条互不替代的刷怪线：

| 线路 | 调度 | 落点 | 生命周期 |
|------|------|------|----------|
| **自然围城调度** | `SiegeSpawnScheduler` | `HOSTILE_BORDER` / `HOSTILE`（距 BORDER 切比雪夫 2–4） | 7×7 票 + `setPersistenceRequired` + `SiegeClusterSavedData` |
| **地狱独立波次** | `HellSpawnScheduler` | PBS `DEMON` 恶魔区块 | 同上；票钉在恶魔格（锚点）；不走围城抽签 |
| **野外集群** | `WildernessSpawnScheduler` | 仅 PBS `NATURAL` | 无票、不持久、不入存档；卸载即消失 |

原版难度（`SiegeDifficulty`，跟世界难度走）：和平三条线都不掷。**自然围城间隔全难度 2000 tick**。野外离境计时全难度 **600 tick**。地狱波次除和平外不缩放间隔。阶段解锁全难度走普通规则。主世界亡灵/掠夺者（不含地狱）人数：`count` 为普通，`countByDifficulty` 简单 ×0.6 / 困难 ×1.4（下限 3）；下界烬军与地狱模板不缩放。野外包人数：`count` 为简单（路边 3–5、小股 6–8、一群/军团 10–15），普通 ×1.4 / 困难 ×1.9。装备掉落 = 原版 8.5% ×（简单 0.6 / 普通 0.7 / 困难 0.9）。

#### 自然围城调度

| 组件 | 文件 | 作用 |
|------|------|------|
| 单位定义 | `SiegeUnitDefinition` / `SiegeUnitDefinitions` | id、EntityType、盔甲/武器；`equip` 刷怪时装配 |
| 配方条目 | `SiegeMobSpawnEntry` | 单位定义 + 权重 |
| 配方 | `SiegeSpawnRecipe` | id、总数 `m`、带权单位；`rollUnits` 按权抽取 |
| 配方表 | `SiegeSpawnRecipes` | 内置 `default` / `light` / `heavy`（已迁到单位定义）；可 `register` |
| 选点常量 | `SiegeSpawnConfig` | BORDER 抽样 4、外扩切比雪夫 **2–4**、候选 ≤20、**p=0.25**、命令波次抽样比例、规划间隔 **2000 tick**（全难度）、每 tick 预算 1、新玩家保护天数默认 1 |
| 目标抽样 | `SiegeTargetSampler` | 仅 `/siege spawn`：从 EntityPollList **已可围城**条目抽比例数量（默认均匀权重）；保护期目标不进抽样池 |
| 玩家保护期 | `SiegePlayerProtection` | 主世界游戏日 `daysInGame` + sticky `isTimeToBesiege`；组织条目看 owner |
| 选点 | `SiegeSpawnSiteSelector` | 抽 BORDER → 切比雪夫 2–4 收 HOSTILE_BORDER / HOSTILE → ≤20 → **Bernoulli p=0.25**（可为 0） |
| 刷怪建群 | `SiegeClusterSpawner` | 每站点刷怪+装备 → `createCluster` → **最近 OCCUPIED/BORDER 作 target** → `startAssaultOn`。落点是区块中心附近的 **heightmap 地表**（`MOTION_BLOCKING_NO_LEAVES`）；恶魂再 Y+6–10 |
| 模板抽取 | `SiegeTemplateSelector` | 下界只滚 `race=nether`；主世界/末地排除烬军。自然调度还滤共用值班窗 `11000–23000`。指定 id 的 `/siege spawn` 不按维度过滤、不看值班窗 |
| 自然调度 | `SiegeSpawnScheduler` | **每个在线玩家一个槽**；间隔固定 2000 tick；窗内掷阶段 `chance`（血月跳过）；每 tick 最多 1 次 `spawnRolled`。下界用主世界 `dayTime` |
| 血月 | `BloodMoon` | 主世界日晷；窗开时按日掷 12.5%；开启则跳过 chance。`/siege bloodmoon` |
| 阶段时钟 | `SiegeDayClock` | 下界读主世界日晷；`inWindow` |
| 原版难度 | `SiegeDifficulty` | 和平停刷；围城/野外间隔不缩放；全难度普通解锁；装备掉落倍率。人数缩放在模板 `countByDifficulty` |

选点细节（**BORDER 抽样 + 外扩**，不再全半径 / 全 owned 四邻接）：

1. 自然刷新看**本维在线玩家**（旁观/死掉跳过），用 `resolvePollTargetForPlayer` 找到组织或本人；`/siege spawn` 仍从 PBS `EntityPollList` 抽样。
2. 自然刷新与 `/siege spawn` 会跳过 `isTimeToBesiege=false` 的目标（组织看 owner）；`/siege spawn self` / `entity` 不挡。
3. 无 OCCUPIED/BORDER 领土的目标跳过。
4. `PlayerBlockStatusLib.queryTerritoryCentroid` → PBS 领土区块中心（交界向上取整）。
5. `queryOrgTerritory(...).border()` 取所属 **BORDER**；随机抽最多 **4** 个（不足则全取；0 则无候选）。飞地边界被抽到是预期。
6. 对每个采样 BORDER，在切比雪夫距离 **2–4** 内查找 `HOSTILE_BORDER` 与 `HOSTILE`（同等出兵，约 O(4×(9×9−3×3)) 次状态查询），去重后按距领土中心排序，最多保留 **≤20**。**禁止**对大半径调用 `queryChunksInRadius`。
7. 对每个候选独立 `random.nextFloat() < 0.25`；期望站点数 ≈ `candidates × 0.25`，**可以为 0**。
8. 每个选中 anchor：找距离最近的占领/边界区块设为 `targetChunk`，生成后直接 `ASSAULT`。围城怪刷在该区块地表 heightmap，不抽样洞穴。

TODO（未实现）：加一个占领和边界的占比，来区分领土类型，改变集群类型和取边界区块数。

与旧版差异：

| 旧 | 新 |
|----|----|
| 对全部 owned 四邻接收集 HOSTILE_BORDER / 大半径扫描 | 抽样 BORDER → 切比雪夫 2–4 找 HOSTILE_BORDER / HOSTILE |
| 候选中随机固定抽 2～3 站 | Bernoulli p=0.25，数量浮动（含 0） |
| 集群先 `ASSEMBLE`，再从 4-邻接随机选 target | 生成时即设最近占领/边界并 `startAssaultOn` |
| `/siege spawn` 随机 1 个目标 | 命令波次按 `TARGET_SAMPLE_RATIO`（默认 20%）抽样多个目标 |
| 按轮询目标 + 阶段窗口掷 chance | 按在线玩家槽 + **共用值班窗 11000–23000**掷 chance；血月跳过 chance；围城间隔固定 2000 tick |
| 地狱档挂在终末权重里 | 独立 `HellSpawnScheduler`；围城阶段表不再含 hell 权重 |
| 配方仅 EntityType+权重 | 单位定义含盔甲/武器，刷怪时装备 |

#### 地狱独立波次

与围城抽签无关。每 **400 tick**（20 秒，不跟难度缩放）扫一次本维恶魔区块；本维至少有一个已过保护期、且阶段已到终末（钻石 + 恶魔格）的围城目标才开刷。每个恶魔格独立 Bernoulli `p=0.008`；该格已有未解散的地狱集群则跳过。抽中后 `rollHell` 只取地狱模板，锚在该恶魔格，进攻最近占领/边界，全服聊天坐标 + Seek 号角。

地狱集群行为（`SiegeCluster.isHell()`）：

- 票钉在**恶魔格**（锚点），不是进攻格。
- 一直停在 ASSAULT：`tickHellAssault` 每 10 tick 扫锚点 7×7，进圈则全队锁定追击；绳长 128 格（相对恶魔格水平距离）。
- 丢仇后先回家回满血再接回打断前的工作。
- **`m≤2` 不解散**，只在全灭时解散。
- IDLE 决策每次都先找人。

#### 野外集群

替代被关掉的原版 `MONSTER` 自然补员，**不是**自然围城调度的另一条排期。三条线共用 `END_WORLD_TICK`，互不读写对方的票 / `SavedData` / 冷却表。

| 组件 | 文件 | 作用 |
|------|------|------|
| 常量 | `WildernessSpawnConfig` | 离境 **600 tick**（全难度）、距玩家 24–96；缺省 `attemptChance` 1.0；人数简单为 `count`，普通 ×1.4 / 困难 ×1.9 |
| 调度 | `WildernessSpawnScheduler` | 主世界 / 下界 / 末地同一套：离开自家 OCCUPIED/BORDER 后计时 → 掷是否刷新 → `NATURAL` 抽格 |
| 选点+刷怪 | `WildernessSpawner` | 仅 PBS `NATURAL`；先试地表 heightmap，再最多 3 次柱内随机 Y（**可以刷进洞穴**）；模板 `rollWilderness`（地狱权重 0） |
| 内存表 | `WildernessPackTracker` | 不进 `SiegeClusterSavedData`、不上区块票；卸载/死亡从内存摘掉；同一玩家可有多包；受击锁定追击，绳长同样 128 |
| 不落盘 | `WildernessNoSaveMixin` | `shouldBeSaved=false`，区块卸载不把这批怪写回 |

行为摘要：

1. 玩家离开自己或组织的 `OCCUPIED`/`BORDER` 后开始计时（别人的领地、`NATURAL`/`HOSTILE`/`DEMON` 都算在外）。满 600 tick 后必试选点（`attemptChance` 默认 1.0），再抽格（只要 `NATURAL`，不要求够暗），最后读野外配置表抽档/种族/人数。回家或进入保护期则清计时。
2. 不碰 `OCCUPIED` / `BORDER` / `HOSTILE_BORDER` / `HOSTILE` / `DEMON`。阶段 / 模板读 `config/fortress-besieged-wilderness.json`。野外 `excludeHell=true`。下界只抽烬军，路边仍可出；**不用**围城值班窗，也不会在下界安静时段做全选。
3. 保护期：`resolvePollTargetForPlayer` → `SiegePlayerProtection.isTimeToBesiege`（组织看 owner）。
4. AI 只追 `SiegeTargeting` 白名单；没人追就游荡。友伤 / `setTarget` mixin 把野外成员与围城单位同样拦住。本模组僵尸猪灵持久敌对；凋灵骷髅不掉头颅。
5. **不** `setPersistenceRequired()`，走原版距离自然消失。无 7×7 票。
6. **全维度**：离境 600 tick 后必试选点（`attemptChance` 1.0），间隔不跟难度走。选点失败、刷成功都把离境计时重设为现在（人还在野外则再等 600 tick）。成功不锁天、不因已有活包而停刷；每维每 tick 最多成功 1 次。旁观/死亡不计时；换维或下线清掉该维计时。

### 自然触发

- 挂钩：`FortressBesieged` → `ServerTickEvents.END_WORLD_TICK` → `BloodMoon` + `SiegeSpawnScheduler` + `HellSpawnScheduler` + `WildernessSpawnScheduler`。下界围城调度读**主世界** `dayTime`（`SiegeDayClock`）；末地仍用自己的日晷。
- **原版难度**：和平直接 return。自然围城间隔全难度 **2000 tick**（不缩放）。野外离境计时全难度 **600 tick**。阶段 `chance` 全难度相同。主世界亡灵/掠夺者人数随难度（简单 ×0.6 / 普通 / 困难 ×1.4）；下界烬军、地狱不缩放人数。野外包人数简单为默认区间，普通 ×1.4 / 困难 ×1.9。
- **阶段解锁**（sticky，主世界 `fortress_besieged_progression.dat`）：
  - 进度：`story/smelt_iron`（来硬的）、`story/obtain_armor`（整装上阵 / 任意铁甲）、`story/mine_diamond`。
  - **全难度（普通规则）**：旅途始终；故土要铁锭；困难阶段要钻石；终末 = 钻石 + 本维恶魔区块。档位：路边始终、小股要铁、一群要钻石、军团要钻石 **或** 恶魔格、地狱只要本维有恶魔格（由独立调度开火）。
  - 记在轮询目标 id 上，只升不降。组织：主人或任一成员有进度即解锁。
  - JOIN 扫描在线玩家进度；`snapshot` 时再扫在线成员并把成员 sticky OR 到组织。`worldOwned` 只进日志。
- **新玩家保护期**（默认 1 个主世界游戏日）：
  - 每个**玩家**存 `daysInGame` 与 sticky `isTimeToBesiege`。首次 JOIN days=0、bool=false。退组织再入表、重复 APPENDED **不重置**。
  - 主世界跨午夜对已记录玩家 `daysInGame++`；天数 ≥ 阈值则置 true。组织看 `owner()`。
  - 保护中的 poll 目标不进自然槽、不进 `/siege spawn` 抽样；`self` / `entity` 可强制刷。
- **玩家槽**（不是轮询目标一人一次）：本维每个可围城的在线玩家一个 `Slot`。同一组织多名成员在线时各自独立掷，每次开火仍走该组织的 `spawnRolled`（每 tick 每维预算仍为 1）。
- **类型值班窗口**（主世界日晷，含 start、不含 end；地狱不走这张表）：路边 / 小股 / 一群 / 军团共用 **`11000–23000`**。自然调度只在窗口内入队；抽档按阶段权重，不再按时段拆档。阶段 json 里的 `spawn` 窗口**只提供 chance**，不再挡「能不能掷」。
- **chance** 缺省：旅途 0.275、故土 0.308、困难 0.342、终末 0.375（窗内约 6 次/天时期望约 1.7→2.3 波）。下界 `netherSpawn` 默认整天，chance 为对应主世界阶段的 **2 倍**（0.55 / 0.616 / 0.684 / 0.75）。
- **血月**：每个主世界日在值班窗第一次打开时掷 `START_CHANCE`（默认 0.125）；中则持续到 `23000`。血月期间自然围城**跳过**阶段 chance，到期必出一波（落点仍是站点 `p=0.25`）。升起/结束为全服血红色聊天（`#BB0A1E`），保留凋灵生成音；客户端对当前月亮贴图做红色滤镜（月相与材质包图集不变）。`/siege bloodmoon start` 开启这一轮，同样持续到 `23000`（窗前执行则留到这次窗口结束）；`stop` 立刻结束。状态在主世界 `fortress_besieged_blood_moon.dat`。
- **下界自然围城**：同样用值班窗 + 清零路边。命令 `/siege spawn` 在下界、且落在该阶段主世界窗口外时，仍做「已解锁阶段权重全选」。
- **不预抽到期时刻**。规划/开火间隔 = **2000 tick**（全难度）。掷 miss、无领土、`spawnRolled` 失败都只等这个间隔，**没有**额外失败冷却。
- 睡觉跳夜 / `/time set` 只要有值班档就会开始掷。
- 成功刷出时只向所属玩家发聊天（「在「地区」的某方位生成了集群」）并在生成区块吹 Seek 号角。地狱波次改为全服聊天坐标。集群全灭或（非地狱）`m≤2` 解散时播钟声 + 挑战完成音，并清除剩余单位；`/siege disband` 不播胜利但同样清怪。解散一律打 INFO `[siege] disbanded`。

### PBS 集成（依赖 `player-block-status` ≥0.3.2）

`pbs/PbsTerritoryAdapter.java`：

| 用途 | 调用的 API |
|------|------------|
| 围城目标列表 | `getEntityPollOrder` / `getEntityPollList` / `indexOfEntityInPollList` |
| 保护期玩家解析 | `queryOrganization` → `owner()`（组织）；否则目标 UUID 自身 |
| 阶段解锁成员 | `queryOrganization` → `owner()` + `members()`，并并上在线 `queryPlayerOrganization` 匹配 |
| 野外在场玩家 → 轮询目标 | `queryPlayerOrganization`；空则玩家 UUID，或 poll 里 `queryOrganization.owner()` 匹配 |
| 占领区 | `PlayerBlockStatusLib.queryOrgTerritory` |
| **领土区块中心** | **`queryTerritoryCentroid`**（不再本地算术均值） |
| **持有区块计数** | **`queryEntityTerritoryCounts`**（`owned` 仅日志/快照，不挡阶段） |
| **恶魔区块** | **`queryDemonChunks`**（终末门槛 / 地狱档选点） |
| 敌对落点候选 | `queryOrgTerritory.border()` 抽样 → 切比雪夫 2–4 收集 `HOSTILE_BORDER` 与 `HOSTILE`（避免全半径 / 全 owned 扫描） |
| 占领归属 | `queryChunkView` → `getOccupyingOrg` |
| 查区块状态 | `queryChunkState`（0.3.x 含 `DEMON` / `HOSTILE`） |
| 玩家放置方块 | `ChunkTerritoryAccess.getIfPresent` → `getPlacedBlockGlobalPositions`（公开 `queryChunk` 只返回只读 View，不含坐标） |
| 最近可进攻区块 | 锚点切比雪夫环扩（半径 10）+ `OCCUPIED`/`BORDER`（后续 ASSEMBLE） |
| 最近占领区块 | 本地对 `allOwned()` 切比雪夫最近（生成时初始 target，无半径上限） |
| 怪物破块后同步 | **`PlayerBlockStatusLib.notifyTrackedBlockRemoved`**（`setBlockState` 路径 mixin 也会自动通知，本调用幂等） |
| 怪物放块后同步 | **`PlayerBlockStatusLib.notifyErosionBlockPlaced`**（`setBlock` 不走玩家放置 mixin，必须手动上报） |

### 敌对判定（玩家友善白名单）

`targeting/SiegeTargeting.java`：

- `Player`
- `IronGolem` / `SnowGolem` / `Villager`
- 已驯服且主人是玩家的 `Wolf`
- 其他 `OwnableEntity` 且主人是玩家
- `MobCategory.MONSTER` **永不**视为友善目标

### 生命周期挂钩

`FortressBesieged.java`：

- `ServerPlayConnectionEvents.JOIN` → `SiegePlayerProtection.ensurePlayer`（建档，不重置）+ `SiegeProgressionFlags.onPlayerJoin`（扫描铁/铁甲/钻石进度）
- `ServerTickEvents.END_WORLD_TICK` → `SiegeClusterManager.tickLevel` + `SiegeSpawnScheduler` + `HellSpawnScheduler` + `WildernessSpawnScheduler`
- `ServerLivingEntityEvents.AFTER_DAMAGE` → FREE 阶段受击改追击；围城/野外锁定仇恨
- `ServerLivingEntityEvents.AFTER_DEATH` → 确认死亡后从单位表移除（未加载 ≠ 死亡）；野外成员同步从 `WildernessPackTracker` 摘掉
- `ServerEntityEvents.ENTITY_LOAD` → 读档后把已进世界的怪重新 `SiegeAiHelper.install`
- `ServerEntityEvents.ENTITY_UNLOAD` → 野外成员从内存表摘掉（它们不落盘，卸载即消失）
- `ServerWorldEvents.LOAD` → 读 `SavedData`、恢复集群、按 target/地狱锚点重新上 7×7 票
- `ServerWorldEvents.UNLOAD` / `SERVER_STOPPING` → 先把当前快照写入存档，再**摘会话票**并清内存；**不** `forceDisband`（避免把存档抹空）；同时清空野外内存表与地狱扫描状态
- `BEFORE_SAVE` → `syncSave`

原版刷怪抑制（不改 `doMobSpawning`）：mixin 取消 `NaturalSpawner` 的 `MONSTER` 类别（含要塞烈焰人等结构 `spawn_overrides`）、`PhantomSpawner`、`VillageSiege`，以及 `EntitySpawnReason.REINFORCEMENT`。围城 `EVENT`、监守者 `TRIGGERED`、袭击、巡逻、刷怪笼、转化等仍可用。

### 7×7 临时区块票（不是 `/forceload`）

集群活着时，围城以 `targetChunk`（尚无 target 则用 `anchorChunk`）为中心、地狱档以 **恶魔格锚点** 为中心，保持 **7×7 实体 tick**，玩家不在附近怪也继续拆/搭/走。

| 项 | 实现 |
|----|------|
| API | 1.21.5 `ServerChunkCache.addTicketWithRadius` / `removeTicketWithRadius` |
| 票类型 | 自建 `TicketType`：`timeout=0`、**`persist=false`**、`LOADING_AND_SIMULATION`。**禁止** `TicketType.FORCED` / `setChunkForced` / `/forceload`（那些会写入 `chunks.dat`，漏卸会永久加载） |
| 半径换算 | `addTicketWithRadius` 的票等级 = `33 - radius`。实体 tick 要求等级 `<= 31`，且按切比雪夫 +1 扩散，故实体 tick 半径 = `radius - 2`。盖住切比雪夫 3（7×7）须 **`radius = 5`**。外围会多圈方块 tick / 弱加载，可接受 |
| 重叠 | 按中心区块引用计数；多个集群钉同一中心时，卸一个不会拆另一个的票 |
| 挪票 | `targetChunk` / `anchorChunk` 变化时卸旧中心、钉新中心（ASSEMBLE 换最近目标、FREE 结束改锚、`startAssaultOn`） |
| 摘票 | 解散、`forceDisband`、`/siege disband`、维度卸载、停服。崩溃路径票不落盘 |

### 集群持久化

随维度 `SavedData` 走世界存档，路径：

- 主世界：`saves/<world>/data/fortress_besieged_clusters.dat`
- 下界/末地：对应维度 `data/fortress_besieged_clusters.dat`

玩家保护期是**服务器级**一份，存在主世界 `saves/<world>/data/fortress_besieged_player_protection.dat`（不要每维度各存，否则下界会再加一天或丢数据）。阶段解锁同样服务器级一份：`fortress_besieged_progression.dat`。无老档迁移。

每个集群写入：UUID、维度、`state`、`anchorChunk` / `targetChunk`、模板 id/name/race/tier、单位（怪 UUID、mode、trackedBlock、chase ids、`firstTargetRollDone`【已停用，仅存档兼容】、`miningDeadlineTick`）、FREE 用的 `attackTrackList` / `attackToUnits` / `globalPlayerMap`。**不**保存破块动作队列；加载后 DESTROY 单位按 trackedBlock 再规划。同文件根上另存 `pendingDiscard`（解散时未加载、待 `discard` 的单位 UUID）。

**尚未写入存档**（已确认要补，当前关服会丢）：`siegeTargetId`；单位 `lockedAggro` / `returningHome` / 恢复用的 mode 与 trackedBlock。读档后胜利音可能找不到所属；锁定追击会掉成普通 IDLE。

加载：

1. 维度就绪后读档，重建 `SiegeCluster` 并按 `targetChunk` 上 7×7 票。
2. 单位 UUID 预先记入 `MOB_TO_CLUSTER`。实体已在世界则立刻 `install`；否则等 `ENTITY_LOAD` 或 tick 里 `getEntity` 再绑 Goal。
3. `pruneDeadUnits`：**不再**把 `getEntity==null` 当死亡。读档宽限（400 tick）内跳过；宽限结束仍从未出现则视为离线已死；曾经出现过、现在 null 视为走出加载区，保留 UUID 等重绑。确认死亡走 `!isAlive()` / `AFTER_DEATH`。
4. 怪刷出时已有 `setPersistenceRequired()`。
5. 解散时从快照删除该集群，剩余已加载单位立刻 `discard`；当时未加载的单位 UUID 写入同文件的 `pendingDiscard`，加载后再 `discard`。世界保存时写出。

### 单位 IDLE 决策（ASSAULT）

统一规则（`SiegeTargetDecision.tryDecideFromIdle`）：

1. 自身所在区块 3×3（`GUARD_NEAR_CHUNK_RADIUS`=1，9 区块）内有守卫（铁傀儡，或手持剑/斧的村民）→ 总是打最近那个（ATTACK，不同区块先 TRAVEL）。
2. 附近没有守卫：集群追击中心 13×13（`SiegeCluster.FREE_CHASE_RADIUS`）内若有更远处守卫，就按距离衰减抽样一个作为目标（越远权重越低，`weight = 1/(1+(dist/16)^2)`，不再进行 80% 抽签）；没有可追击守卫时保持 IDLE，不会因为附近有可破块而自动进入 DESTROY。连续 30 秒找不到目标后进入 `RECOVERY_WANDER`，优先锁定搜索范围内最近的有效目标并用原版寻路靠近。
3. 两者都没有 → 保持 IDLE（游荡）。
4. ATTACK/DESTROY 目标失效、挖完、或限时到点 → IDLE 再决策。
5. 受击或地狱预警会 `beginLockedAggro`：打断当前工作，追出 7×7 直到绳长 128；丢失后非地狱立刻接回，地狱先回家回血。

**地狱档**：预警命中后直接 `beginLockedAggro`，不走上面的掷骰流程。

**隔墙不挖的修复**：`SiegeAttackGoal` 近战追击若原版 `moveTo` 寻路一直走不近（贴墙站着，水平距离 ≤6 格且持续 `STUCK_TIMEOUT_TICKS`=20 tick 没有缩短距离），会用 `Level#clip` 做视线射线，找到挡路的那一格就地挖穿（挖法与 `SiegeDestroyBlockGoal` 共用 `SiegeMining`；只有玩家放置的块才 `notifyBlockRemoved` 通知 PBS），挖穿后继续原来的 ATTACK，不再永远贴墙对视。

### FREE 容量公式（仍用）

- \( x = \lfloor \log_2 m \rfloor \)；预分配目标数 `max(1, m / (2 * x))`
- ASSAULT **不再**做破坏/攻击人数帽与半再平衡分配表

### 编译状态

- 请在有 Gradle 缓存/网络的环境执行 `.\gradlew.bat compileJava` 复验。

---

## 状态机说明（简要）

以下为用户已拍板、且与当前代码基本一致的规则：

1. **无补兵**：集群只循环，不生成新单位加入。
2. **循环**：`ASSEMBLE → ASSAULT → FREE → ASSEMBLE …`；非地狱 `m ≤ 2`（且非仅卡在 ASSEMBLE 等待）时解散并清除剩余单位。生成入口可直接 `ASSAULT`。地狱档只在全灭时解散。
3. **ASSEMBLE**（循环内）：看锚点切比雪夫 **≤10** 的最近 `BORDER`/`OCCUPIED`（同距随机一块）作进攻目标。地狱档不走这步。
4. **ASSAULT**：集群只维护 `targetChunk`；单位自行 IDLE→ATTACK/DESTROY；搜敌与追击都限制在中心 **7×7**（锁定仇恨除外）；破块后单位回 IDLE；目标区块无（含邻接）可破块或非占领/边界 → FREE。地狱档留在 ASSAULT，用恶魔格预警圈拉锁定仇恨。
5. **转 FREE**：
   - （1）`targetChunk`+邻接无可破 PBS 块；
   - （2）目标区块状态变为非 `OCCUPIED`/`BORDER`（每 tick 轮询）。
6. **FREE**：中心 **7×7** 预分配；仅当攻击者仍在 7×7 内才因受击改追击；目标离开 7×7 → 放弃该目标并重分配（默认不回血；`healOnTargetLeaveZone=true` 才回满血）；中心 **3×3** 无敌对 → 全员 IDLE 回 `targetChunk`，到位后再集结。
7. **IDLE** = 游荡；若在区外则 `SiegeIdleReturnGoal` 回 `getHomeChunk()`（地狱是恶魔格，其余是进攻格）。
8. **敌对** = 对玩家友善的单位（白名单见上）。区外玩家即使在打怪，围城单位也不 `setTarget` / 还手（锁定仇恨除外）。
9. **发光**：入集群时无限久 Glowing。解散时 `discard` 剩余已加载单位（不掉落）；未加载的 UUID 记入 `pendingDiscard`，`ENTITY_LOAD` / 读档后再清。解散打 INFO `[siege] disbanded`。

### 与规格的已知偏差（详见「存疑」）

- ASSEMBLE 阶段 `m ≤ 2` **不会**解散，会一直空转等待半径 10 内的可进攻区块。
- 「日更脏页主动注入」未接 PBS 事件，仅为轮询。
- OverCapacity 超容量仇恨策略 **v1 未做**（只随机截取容器容量个目标）。
- 生成时的初始 target 仍是无半径的「最近占领/边界」；后续 FREE→ASSEMBLE 在切比雪夫半径 10 内取最近可进攻区块。

---

## 存疑

1. **`globalPlayerMap` 作用域命名** — 挂在单个集群下，字段名易误解为跨集群全局。
2. **友善实体白名单是否完备** — 显式白名单 + OwnableEntity。
3. **OverCapacity 仇恨分配（v1 跳过）**。
4. **公式边界** — 整数除法、半再平衡仅一次。
5. **ASSEMBLE 与 `m≤2`**。
6. **破块时长与掉落** — 已按原版硬度 + 主手工具速度累计挖掘进度，破坏不掉落。
7. **目标抽样权重** — 当前均匀；可按领土规模加权（`SiegeTargetSampler.weightOf` 预留）。
8. **每站点是否共用同一配方总数** — 仍各自刷满 `recipe.totalCount()`。
9. **「宽度适合」约束** — 落点在玩家 `BORDER` 外侧切比雪夫 2–4 的 `HOSTILE_BORDER` / `HOSTILE`。

---

## 未完成 / 已知缺口

| 项 | 现状 |
|----|------|
| **日更/脏页注入** | ASSAULT 每 tick 轮询状态。 |
| **持久化** | 集群/保护期/阶段旗帜会落盘。`siegeTargetId` 与锁定仇恨快照尚未写入，关服会丢。 |
| **阶段解锁** | 铁 / 钻石 sticky + 本维恶魔区块；全难度同一套档位门槛；`worldOwned` 不挡阶段。 |
| **配方外部配置** | 围城 `config/fortress-besieged-clusters.json`，野外 `config/fortress-besieged-wilderness.json`（各自含阶段表；缺则写默认）。旧 `default`/`light`/`heavy` 仍走围城表。编制见 [siege-cluster-templates.md](siege-cluster-templates.md)。 |
| **围城单位友伤/怪物仇恨** | mixin 拦 `setTarget` / `hurtServer`：围城单位不打其他怪物，也不被怪物攻击拉仇恨。区外 7×7 的玩家友善目标同样拦 `setTarget`（锁定仇恨除外）。 |
| **测试** | 无自动化测试。 |
| **OverCapacity AI** | 未实现。 |
| **补兵** | 按设计不做。 |
| **原版 Goal 冲突** | 已恢复 `WaterAvoidingRandomStroll`（优先级低于围城 Goal）。 |
| **模板残留** | `ExampleMixin` 等与围城无关。 |

---

## 测试用法

### 前置（正式生成路径）

1. 加载本模组与 **player-block-status** ≥0.3.2。
2. 目标须有 `OCCUPIED`/`BORDER` 领土，且外侧切比雪夫 2–4 已有 `HOSTILE_BORDER` 或 `HOSTILE`。
3. 执行者权限 ≥2。

### 推荐调试命令

```text
/siege poll
/siege recipes
/siege sites
/siege spawn self
/siege spawn self light
/siege spawn entity <uuid> default
/siege spawn
/siege status
/siege disband
```

- `sites`：确认 `center`、候选数、**E≈n×0.25**、本次 Bernoulli 选中站，以及各候选的 `nearestOwned`。
- `spawn self`：对当前玩家领土跑完整链路（装备单位、初始 ASSAULT）。
- `spawn`：按比例抽样多个**已可围城**目标（命令即时波次，不是自然调度）；仍在 1 日保护期内的不进抽样。
- `spawn self` / `spawn entity`：OP 调试，可对保护中的目标强制刷。
- 自然刷新：在线玩家槽在有值班档时每 2000 tick 掷 chance（可 `/time set` 到值班窗内验证）；聊天给所属玩家。地狱波次另扫恶魔格。保护中的不掷。
- 生成/状态机监控：logger 名 `fortress-besieged`。INFO 记刷出集群、状态转换、**解散** `[siege] disbanded`；DEBUG 记选点失败与各阶段耗时。
- `create`：仅遗留「收编附近怪」；正式玩法请用 `spawn`。

### 代码入口

```java
SiegeClusterSpawner.spawnForTarget(level, targetUuid, SiegeSpawnRecipes.getDefault(), random);
SiegeSpawnSiteSelector.select(level, targetUuid, random);
SiegeTargetSampler.sampleWaveTargets(server, level, random); // 仅命令波次
SiegeSpawnScheduler.onWorldTick(level); // 自然：玩家槽 + 值班窗 + 难度间隔 + 预算 1
HellSpawnScheduler.onWorldTick(level);  // 地狱：恶魔格独立 Bernoulli
SiegeClusterManager.createCluster(level, anchorChunk, mobList); // 底层
```

### 预期观察

1. `spawn` 后在敌对边界站点出现带装备的持久化怪物，集群多为 `ASSAULT`（已设 target）；以 target 为中心 7×7 无玩家也会继续实体 tick。
2. 可破块耗尽或区块不再占领/边界 → `FREE`。
3. 目标跑出中心 7×7 → 停止追踪/还手并换目标（默认不回血）。
4. 非地狱存活 ≤2 → 解散并清除剩余怪（打 INFO `[siege] disbanded`）。地狱档只在全灭时解散。
5. 自然刷新在值班窗内掷中 chance（血月则跳过 chance）且选到站后，所属玩家聊天出现「在「地区」的某方位生成了集群」（每 tick 最多处理一个玩家槽；未中下次间隔再掷）。
6. 关服 / 退出单人 / 换维度再进：集群从 `fortress_besieged_clusters.dat` 恢复，怪重新安装围城 Goal；`/forceload query` 不应留下永久票。锁定仇恨与 `siegeTargetId` 目前不恢复。

---

## 主要源文件索引

```
src/main/java/luowei/fortress_besieged/
  FortressBesieged.java
  mixin/MobGoalSelectorAccessor.java
  mixin/WildernessNoSaveMixin.java
  siege/
    SiegeCluster.java
    SiegeClusterManager.java
    SiegeClusterSavedData.java
    SiegePlayerProtection.java
    SiegePlayerProtectionSavedData.java
    BloodMoonSavedData.java
    SiegeProgressionFlags.java
    SiegeProgressionSavedData.java
    SiegeChunkTickets.java
    SiegeClusterState.java
    SiegeUnitMode.java
    SiegeUnitRecord.java
    SiegeCommands.java
    SiegeSounds.java
    net/BloodMoonS2CPayload.java
    targeting/SiegeTargeting.java
    pbs/PbsTerritoryAdapter.java
    spawn/
      SiegeSpawnConfig.java
      SiegeUnitDefinition.java
      SiegeUnitDefinitions.java
      SiegeMobSpawnEntry.java
      SiegeSpawnRecipe.java
      SiegeSpawnRecipes.java
      SiegeSpawnSiteSelector.java
      SiegeTargetSampler.java
      SiegeClusterSpawner.java
      SiegeSpawnScheduler.java
      HellSpawnScheduler.java
      HellSpawnConfig.java
      SiegeDifficulty.java
      SiegeDayClock.java
      BloodMoon.java
      SiegeProgression.java
      SiegeClusterConfig.java
      WildernessSpawnConfig.java
      WildernessSpawnScheduler.java
      WildernessSpawner.java
      WildernessPackTracker.java
    goal/SiegeAiHelper.java
    goal/WildernessChaseGoal.java
    goal/SiegeTargetDecision.java
    goal/SiegeIdleDecideGoal.java
    goal/SiegeDestroyBlockGoal.java
    goal/SiegeApproachPlanner.java
    goal/SiegeBreachExecutor.java
    goal/BreachAction.java
    goal/SiegeAttackGoal.java
    goal/SiegeIdleReturnGoal.java
```
