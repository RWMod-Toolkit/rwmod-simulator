# rwmod-simulator

`rwmod-simulator` 是 [RWMod Toolkit](https://github.com/RWMod-Toolkit/rwmod-toolkit) 的本地仿真扩展，基于 [yomi2539/RWX](https://github.com/yomi2539/RWX) 的还原工作适配《铁锈战争》1.15。作者可打开 Advanced 沙盒观察模组，Agent 可在无窗口会话中逐 Tick 检查条件、行动与状态变化，或用场景断言复现问题。

**直接使用请选已构建的 Windows x64 桌面便携包。** 解压后用工具包的 `sim link` 登记即可，无需编译或另取模拟器源码。仓库和源码包包含 Java 引擎、逻辑观测点、模拟器及原生桥源码。游戏素材与第三方运行库按各自授权分发。请先阅读[构建输入](#从源码构建)与[许可说明](#项目边界与许可)。

工具包负责扫描、诊断、知识查询、变更计划和受控写入。模拟器负责运行模组，让作者和 Agent 观察单位、行动、队列、投射物与资源变化。只做静态分析或编辑时，单独安装工具包即可。

## 当前支持范围

| 项目 | 支持情况 |
| --- | --- |
| 游戏版本 | 《铁锈战争》1.15 行为还原 |
| 首发平台 | Windows x64 |
| 推荐安装 | 自带 JRE 和原生 DLL 的便携 ZIP |
| 运行方式 | Advanced 有头沙盒、headless 本地服务、场景运行 |
| 模组来源 | 工具包源码项目、工作目录、`.rwmod` 或 `.zip` 归档 |

便携包自带 Java 运行环境。源码构建需要 JDK 17，见[从源码构建](#从源码构建)。

## Agent 能观察哪些逻辑

**用工具包与模拟器便携包即可复现和检查游戏行为，无需下载模拟器源码。** 例如要查某个单位的行动为什么没有完成，可以在暂停的 headless 会话里分步核对。

| 要回答的问题 | 观察入口 |
| --- | --- |
| 当前控制的是哪个单位，行动是否可见、锁定，价格是多少 | `sim units`、`sim unit-actions` |
| 前置条件此刻是否成立，资源和记忆值是什么 | `sim query` 查询指定 LogicBoolean，`sim resource`、`sim memory` 读取数值 |
| 步进后发生了什么，目标、队列、挂载或动画是否变化 | `sim control step`、`sim unit-runtime`，再用 `sim events` 按 Tick 和参与者过滤事件 |
| 行动产生的对象与结果能否对应 | `sim projectiles`、`sim effects` 结合事件中的对象 ID、来源、目标和时刻 |
| 修改前后的行为能否稳定复现 | `sim run` 执行场景与断言，`sim run-read` 读取证据，工具包 0.7.0 的 `sim run-compare` 对照同一引擎下两次运行 |

配合支持战斗观测的工具包，可在暂停的无头会话运行 `sim profile` 查看单位、自动条件和行动开销，或用 `sim break` 在目标死亡、资源变化、行动执行或指定事件发生的 Tick 结束时暂停。观测期间不要并发修改状态。嵌套调用耗时不能相加。

`sim balance --left tank --right heavyTank --rounds 2 --record` 使用两个独立会话，同种子交换站位。`sim replay <录制名> --against <另一录制名> --html` 可离线核对事件、状态和首个差异。工具包入口 `rwmod mcp simulator --project <项目>` 提供对应的 `sim_profile`、`sim_break`、`sim_balance` 与 `sim_replay`。

把需要验证的数值写进场景断言。只查询或绑定一个数值，场景通过也不能证明该值符合预期。要核对因果关系，可固定地图、种子和房间设置，只改变一个前置条件，再对照两次运行。

### 连续读取长局事件

首次运行 `sim events --limit 100`，后续用返回的 `nextCursor` 作为 `--cursor`。使用 `--event-type`、`--actor` 或 `--from-tick` 等筛选条件时，游标会越过未命中的事件。切换条件查看历史时，从所需的起始游标重新读取。

可靠事件和追踪事件的序号会交错，两条流分别保存自己的游标。每页同时受条数和协议帧字节上限约束。即使返回条数少于 limit，也要检查 `hasMore`。收到 `cursor_expired` 表示早期事件已经移出内存，可省略游标从最早可用位置恢复，缺失部分应查已有录制。

### 为什么没有触发行动

使用支持逻辑追踪的工具包和模拟器，在暂停的 headless 会话中开始追踪，再推进时间。将下面的会话 ID 和单位 ID 替换为 `sim list`、`sim units` 返回的实际值。`$mod` 指向已配置的项目。首次使用请先完成[安装](#五分钟安装)和[会话准备](#headless-会话)，在停止会话前执行下列命令。

```powershell
$sessionId = "<会话 ID>"
$unitId = "<数字单位 ID>"
node .\rwmod.mjs sim trace start --project $mod --session $sessionId --unit-id $unitId --limit 512 --json
node .\rwmod.mjs sim control step 60 --project $mod --session $sessionId --json
node .\rwmod.mjs sim trace status --project $mod --session $sessionId --json
node .\rwmod.mjs sim trace read --project $mod --session $sessionId --limit 100 --json
node .\rwmod.mjs sim trace stop --project $mod --session $sessionId --json
```

- `start` 可用 `--action-id` 限定内部 ID 或声明名。先只按单位筛选更容易看到关联行动。`--limit` 限制采集量，`read` 的 `--offset` 与 `--limit` 控制分页。
- 对照同一个 Tick 的条件结果、跳过原因和行动记录，沿 `rootCauseId` 与 `parentCauseId` 检查显式关联。`--root-cause-id` 可聚焦一条链。相近时刻的状态变化只作为线索。事后执行 `sim query` 得到的是查询时刻的值。
- 开始追踪后调用 `sim unit-actions` 或 `sim queue-action`，`logic.check` 标明查询、入队或取消，`logic.condition` 记录实际执行的可见性、启用、锁定、冷却、价格与队列限制判断。`isLocked` 及两个备用锁为真表示被阻止。`logic.queue.result` 保留接口返回值，具体阻断原因请按同一根事件回查，未求值的条件不会补算。
- 场景中已绑定 `actor` 时，可在目标步骤前插入 `{"type":"logicTrace","action":"start","unitId":{"alias":"actor"}}`。运行后用 `sim trace run <runId> --project <项目> --json` 查看该次记录。`runId` 是 `run-*.json` 格式的记录文件名。

MCP 通过 `sim_trace` 的 `trace` 对象传参。实时示例为 `{"sessionId":"<会话 ID>","trace":{"kind":"logic","action":"read","limit":40}}`，把 `read` 换为 `start`、`status` 或 `stop` 可控制采集。离线回看只传 `{"trace":{"kind":"logic","action":"run","runId":"run-example.json"}}`，用真实记录名替换示例。

`sourceVerified` 为真时，工具包已核验当前项目与追踪记录的哈希。能定位唯一声明时，`effectiveSource` 给出继承后实际生效的文件和节。`aliases` 对应场景绑定，`sameTick` 仅列出同一时刻观察到的单位或队伍变化。若 `truncated` 为真或 `status` 报告 `exhausted`，请缩小目标或时间范围后重新采集。

追踪只涵盖接入观测的引擎路径。未记录的内部判断、采集范围外的事件和完整 Java 调用栈无法从时间顺序还原。没有记录时先检查采集是否已开始、筛选范围和版本支持。

### 沿事件查因果和音效

在场景中开启短窗口 `logicTrace`，先用 `rwmod sim run-read <runId> --view timeline --compact` 取事件编号，再用 `rwmod sim run-read <runId> --view chain --event-id <id> --direction both --depth 8 --compact` 查看上游和下游。追踪涵盖队列、资源、运输、消息、路径点、特效和声音等关系。只有明确的父事件或操作才会连线。窗口外和未记录的环节可能缺失。

无头会话可查 `logic.sound` 的请求和抑制原因。GUI 中执行 `rwmod sim audio start --session <id>`，触发目标动作，再用同一会话的 `audio read`、`audio stop`、`audio export` 查提交结果和导出试听文件。当前 OpenAL 后端不支持会话混音回读。WAV 按已提交的音效、音量、音高和采样时钟重建，不含音乐和设备后处理。没有可重建音源时只返回原因。

批量回归可用新版工具包的 `sim run --brief` 和 `sim batch-read <batchId>`。会话内按协商复用连接和事件页状态。实验选项 `--prewarm` 最多额外启动一个 JVM 提前加载下一场，每场仍独立建图和退出。内存或磁盘紧张时建议保留默认设置。

## 五分钟安装

### 1. 准备 rwmod-toolkit

已有工具包时直接进入其根目录。若发布包已包含 `extensions/rwmod-simulator`，在 PowerShell 执行 `$simulatorHome = (Resolve-Path -LiteralPath .\extensions\rwmod-simulator).Path`，跳转到[登记步骤](#3-让工具包找到仿真器)。从源码准备工具包需要 Node.js 22.13 或更高的 22.x 版本和 Git。GitHub CLI 只在使用命令行下载 Release 时需要。

```powershell
git clone --recurse-submodules https://github.com/RWMod-Toolkit/rwmod-toolkit.git
Set-Location .\rwmod-toolkit
node --version
node .\rwmod.mjs install
node .\rwmod.mjs --help
```

源码使用显式 `install` 准备依赖、构建 CLI 和同步技能，之后正常命令复用构建产物。

### 2. 下载并解压仿真器

在 [Releases](https://github.com/RWMod-Toolkit/rwmod-simulator/releases) 检查与工具包兼容的正式版是否提供 `windows-x64-desktop.zip`。若只有源码，请按[从源码构建](#从源码构建)准备输入。已有独立桌面包时可直接核验 SHA-256 并解压，将 `$simulatorHome` 设为包含启动器的目录。下面的自动下载示例仅适用于工具包源码目录，要求发布锁所列的桌面包已可用。

```powershell
$lock = Get-Content -LiteralPath .\release\extensions.lock.json -Raw | ConvertFrom-Json
$sim = @($lock.extensions | Where-Object name -EQ 'rwmod-simulator')
if ($sim.Count -ne 1) { throw '发布锁缺少唯一的模拟器条目' }
$tag = $sim[0].tag
$version = $tag -replace '^v', ''
$asset = "rwmod-simulator-$version-windows-x64-desktop.zip"
$installRoot = Join-Path (Split-Path -Parent $PWD.Path) "rwmod-tools\simulator\$version"
New-Item -ItemType Directory -Force -Path $installRoot | Out-Null

gh release download $tag `
  --repo $sim[0].repository `
  --pattern $asset --pattern SHA256SUMS.txt `
  --dir $installRoot `
  --clobber
if ($LASTEXITCODE -ne 0) { throw '下载失败' }

$archive = Join-Path $installRoot $asset
$checksum = (Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash
$sums = Get-Content -LiteralPath (Join-Path $installRoot 'SHA256SUMS.txt')
if ($sums -notcontains "$checksum  $asset") { throw '桌面包 SHA-256 校验失败' }
Expand-Archive -LiteralPath $archive -DestinationPath $installRoot -Force
$simulatorHome = Join-Path $installRoot "rwmod-simulator"
Test-Path -LiteralPath (Join-Path $simulatorHome "rwmod-simulator.exe")
```

最后一条命令必须返回 `True`。`$simulatorHome` 应直接包含 `rwmod-simulator.exe`、`app` 和 `runtime`，不要指向 ZIP 或它的上级目录。

### 3. 让工具包找到仿真器

在 `rwmod-toolkit` 根目录执行：

```powershell
node .\rwmod.mjs sim link $simulatorHome --json
node .\rwmod.mjs sim status --json
```

成功时，`sim status` 中的 `simulatorHomeExists` 为 `true`。登记结果保存在 `%LOCALAPPDATA%\rwmod-toolkit\local.json`，不会把本机绝对路径写入模组仓库。

## 第一次加载模组

下面使用一个尚未接入工具包的模组目录。`projectId` 只能包含英文字母、数字、点、下划线和连字符。

```powershell
$toolkit = "D:\path\to\rwmod-toolkit"
$mod = "D:\path\to\my-mod"
$modId = "my-mod"

Set-Location -LiteralPath $toolkit
node .\rwmod.mjs sim init --project $mod --id $modId --json
```

`sim init` 创建或检查 `$mod\rwmod.config.json`，并自动把当前项目登记为可编辑来源、加入 `simulator.mods`。配置中的仿真段会包含当前项目：

```json
{
  "permissions": {
    "write": false
  },
  "simulator": {
    "mods": [
      { "id": "my-mod", "enabled": true }
    ],
    "defaultMap": "maps/skirmish/[p2]Small_Island (2p).tmx",
    "seed": 1,
    "logQuotaBytes": 2147483648
  }
}
```

这里只展示需要检查的字段，不要用这段片段覆盖完整配置。`simulator.mods` 的顺序就是加载顺序；依赖模组放前面，当前项目放最后。

先做只读检查：

```powershell
node .\rwmod.mjs project scan --project "$mod\rwmod.config.json" --json
node .\rwmod.mjs project diagnose --project "$mod\rwmod.config.json" --json
```

### 有头沙盒

```powershell
node .\rwmod.mjs sim gui `
  --project "$mod\rwmod.config.json" `
  --mod $modId `
  --ai-difficulty impossible `
  --width 1280 `
  --height 720 `
  --json
```

命令在窗口、地图和协议会话就绪后返回 `sessionId`、`pid` 与 `logPath`。该会话会出现在 `sim list` 中，可用 `sim spawn` 放置单位、`sim unit` 读取实时数值。修改单位配置后，使用工具包的 `sim reload-units` 刷新输入并完整重载，或用 `sim quick-reload` 只更新地图上的活动单位。关闭窗口或执行 `sim stop` 都会结束窗口、声音和后台进程。

加载完成后的首屏就是原版“沙盒编辑器 → Advanced”界面，不显示普通主菜单。点击胜负结算页的 `Finish game`、齿轮菜单中的“退出游戏”或窗口关闭按钮都会直接结束模拟器，不会进入多人游戏、战役、遭遇战、挑战任务、无尽生存或帮助页面。

### 识别操作完成时间

使用同版本源码工具包时，`sim gui --start-paused` 在会话登记前暂停游戏逻辑，窗口继续绘制。无头和有头会话都可用 `sim control step 60` 提交固定步长的推进。回执的 `acceptedTick` 是接受时刻，`targetTick` 包含尚未完成的步数，`completed: false` 表示这次请求刚被接受。

直接使用协议时，在握手 payload 中传入 `"stepStatus": true, "liveStatus": true`，即可在该连接的状态回执中读取 `stepRemaining`、`liveGuards` 和 GUI 的 `renderedTick`。截图的 `frame.camera` 提供世界坐标下的镜头中心 `x`、`y` 和实际 `zoom`。若 `liveGuards` 缺失，请先检查握手和引擎版本。

在同一会话、同一 `epoch` 的 `status` 中检查 `tick` 和剩余步数 `stepRemaining`。到达目标后保持暂停，游戏时间以 `gameTimeMillis` 为准。等待超时可继续查同一目标，重复提交会追加步数。`resume` 会取消剩余步数并恢复运行。GUI 步进期间请等到完成后再切换快进档位。

GUI 的 `renderedTick` 记录最近一次完成游戏画面绘制的逻辑 Tick，首帧完成前省略。多步推进可以合并绘制，若要观察每一步，请逐步提交并核对截图的 `frame.tick`。截图还记录渲染帧号、暂停状态和选中单位 ID。帧号只在当前进程内比较。GUI 暂停启动与逻辑步进可配合模拟器 v0.7.0 和工具包 v0.8.0 使用。旧组合 v0.6.5 与 v0.7.5 只支持无头步进。

### 核对同一时刻的操作与结果

当 `liveGuards` 为真时，以下请求在游戏线程内完成。若条件已变化，重新查询当前状态和对象后再决定下一步。

| 请求 | 参数和行为 |
| --- | --- |
| `guarded_control` | `action=step`、`count`、`expectedEpoch` 和 `expectedTick`。仅在同一时刻、已暂停且没有在途步进时才接受。 |
| `guarded_mutate` | `kind=queueAction`，传入 `unitId`、`actionId`、`operation` 及 `expectedEpoch`。可核对 `expectedType`、`expectedTeamId`、`expectedTags`、`hostId` 与 `slot`、`expectedActionSection`。指定 `expectedTick` 时还要求暂停且没有在途步进。 |
| `inspect` | 传入 `unitId`、`resources` 和 `memory` 名称列表，每类最多 128 项。返回 `unit`、`runtime` 和 `fields`，时间以 `runtime.epoch` 和 `runtime.tick` 为准。缺失或不支持的字段附 `unavailable`。读取资源和 Memory 不再额外写入状态变化事件。 |

正常入队和位置行动会区分重复排队 `action_already_queued`、未激活 `action_inactive`、冷却中 `action_cooldown` 和资源不足 `insufficient_resources`。没有明确阻断条件时返回 `action_rejected`。旧字段 `actionCooldowns[].remainingTicks` 取自引擎的游戏毫秒差值，勿按逻辑 Tick 换算。

### Agent 后台窗口控制

GUI 会话通过已有的本机握手通道接受 `gui` 请求。截图直接读取本会话的渲染目标，点击与滚轮使用游戏内部事件。无需向操作系统发送鼠标事件。窗口最小化时需要显卡支持离屏帧缓冲区。启动新窗口时系统仍可能激活窗口。

| 请求 payload | 用途 |
| --- | --- |
| `{"action":"screenshot"}` | 返回画面宽高及 Base64 PNG。CLI 为 `sim screenshot`，MCP 为 `sim_screenshot`。 |
| `{"action":"click","x":100,"y":80}` | 在两个渲染帧中依次按下和释放左键。 |
| `{"action":"scroll","x":100,"y":80,"steps":-2}` | 在指定位置向下滚动两步，正数向上。每次最多 30 步。 |

坐标为游戏帧左上角起算的像素。窗口尺寸变化后需重新截图。每个会话同时处理一个窗口操作，冲突返回 `gui_busy`。输入成功表示事件已送达，操作结果需再从新帧或状态查询确认。截图超过协议大小时请调小窗口。

要读单位列表或行动菜单，优先用 `units`、`unit_actions` 的 `offset` 和 `limit`。单位按对象 ID 排序，行动按引擎可见顺序分页，`buildableUnits` 仅包含该页对应的生产项。无头与 GUI 会话均可使用。以下命令可在 GUI 加载完成后运行。

```powershell
node .\rwmod.mjs sim list --project $mod --json
node .\rwmod.mjs sim spawn tank --project $mod --session "<sessionId>" --team 0 --x 700 --y 400 --json
node .\rwmod.mjs sim unit "<unitId>" --project $mod --session "<sessionId>" --json
node .\rwmod.mjs sim units --type tank --team 0 --alive true --project $mod --session "<sessionId>" --json
node .\rwmod.mjs sim unit-actions "<unitId>" --project $mod --session "<sessionId>" --json
node .\rwmod.mjs sim stop --project $mod --session "<sessionId>" --json
```

`sim units` 可重复并混用 `--id/--name/--type/--tag/--team` 与 `--alive/--selected/--custom`。不同类别为 AND，同类多个值为 OR，多个标签要求全部命中；名称、类型和标签不区分大小写。`sim unit-actions` 只返回引擎当前判定可见的行动，并汇总其可建造单位、锁定和支付状态。

下列命令是独立示例，请保持 GUI 会话开启，按需选择一条并替换尖括号内的标识。部分操作会改变沙盒中的单位、资源或队伍状态。这些操作无需启用 `unsafe-dev`。

```powershell
node .\rwmod.mjs sim select-unit "<unitId>" --project $mod --session "<sessionId>" --json
node .\rwmod.mjs sim center-camera "<unitId>" --project $mod --session "<sessionId>" --json
node .\rwmod.mjs sim position-action "<unitId>" action "<actionId>" 700 400 --project $mod --session "<sessionId>" --json
node .\rwmod.mjs sim position-action "<unitId>" build "<unitType>" 720 420 --project $mod --session "<sessionId>" --json
node .\rwmod.mjs sim complete-action "<unitId>" --project $mod --session "<sessionId>" --json
node .\rwmod.mjs sim kill "<unitId>" --project $mod --session "<sessionId>" --json
node .\rwmod.mjs sim set-unit "<unitId>" health 500 --project $mod --session "<sessionId>" --json
node .\rwmod.mjs sim trigger-action "<unitId>" deploy --project $mod --session "<sessionId>" --json
node .\rwmod.mjs sim resource "<unitId>" credits add 1000 --project $mod --session "<sessionId>" --json
node .\rwmod.mjs sim team-tag 0 add alerted --project $mod --session "<sessionId>" --json
node .\rwmod.mjs sim unit-tag "<unitId>" add damaged --project $mod --session "<sessionId>" --json
node .\rwmod.mjs sim freeze-ai on --project $mod --session "<sessionId>" --json
```

`select-unit` 会清空现有选择并按对象 ID 模拟单选，`center-camera` 将镜头居中到指定存活单位。`position-action` 的 `action` 目标使用 `unit-actions` 返回的 `actionId`；`build` 目标可使用 `unitType` 或无歧义的 `actionId`，并沿用原版行动可见性、锁定、资源、距离、地形和碰撞判定。资源操作支持 `add`、`subtract`、`set`；队伍全局标签和单位本体标签支持 `add`、`remove`、`set`。`set-unit` 仅开放 `x`、`y`、`z`、`direction`、`health`、`maxHealth`、`armor`、`shield`、`maxShield`、`energy`、`maxEnergy`、`buildProgress`、`experience`、`moveSpeed`、`maxTurnSpeed`、`attackRange`、`shootDamageMultiplier`，不会按任意 Java 字段名写入。选择单位和移动镜头需要有头沙盒。headless 支持读取和修改资源、记忆值、行动队列等状态。验证真实扣费、可用条件或队列行为时，请走正常行动路径。调试触发只适合隔离效果。

`trigger-action` 的行动名是配置节名去掉 `action_` 或 `hiddenAction_` 后的部分；默认 `--mode direct` 跳过顶层 `requireConditional`，`--mode conditional` 按原版求值后决定是否执行。两种调试方式均跳过价格、队列、可见性和锁定。回执提供 `triggered`、`hasCondition` 和 `bypassed`。连锁子行动按引擎条件执行。

使用同版本源码工具包可通过 `sim control fastForward 5` 直接调用 GUI 编辑器的快进动作。支持 1、2、3、4、5、10 倍，回执包含游戏时钟和实际档位。退出前使用 `sim control restoreSpeed` 恢复本轮第一次切换前的速度及暂停状态。`sim opening` 可比较两局登记时的开局摘要，包括逻辑 Tick、游戏时钟和队伍、单位及随机状态哈希。

多个模组可重复传入 `--mod`，顺序就是加载顺序：

```powershell
node .\rwmod.mjs sim gui --project $mod --mod dependency-mod --mod $modId --json
```

### Headless 会话

```powershell
node .\rwmod.mjs sim start --project $mod --start-paused --ai-difficulty impossible --json
node .\rwmod.mjs sim list --project $mod --json
node .\rwmod.mjs sim status --project $mod --session "<sessionId>" --json
# 在这里执行上文的追踪命令。完成后只停止本次会话。
node .\rwmod.mjs sim stop --project $mod --session "<sessionId>" --json
```

所有协议会话只监听 `127.0.0.1`，由随机令牌认证。`sim start/gui/run` 的 AI 强度统一接受 `very-easy`、`easy`、`medium`、`hard`、`very-hard`、`impossible`，默认 `impossible`；会话仍默认 Freeze AI，显式解除后该强度生效。`sim stop` 可以结束有头或 headless 会话。

## Agent 编辑闭环

仅观察和复现时可直接使用已有可运行项目。以下示例适用于用户明确要求编辑且改动影响游戏行为的场景。通过 `rwmod change apply` 写入已接管的源码项目，保留原始归档。

1. 运行 `project scan` 和 `project diagnose`，从结果中确认目标文件、节名、键名以及现有错误。
2. 保持 `permissions.write=false` 也可以生成计划。生成计划后到应用前不要改动项目文件，否则基线哈希会失效。
3. 在示例项目根目录创建 `.rwmod/agent/`，将操作保存为 `operations.json`。下面演示在用户已明确要求编辑时首次开启持续写入，并将 `[core]` 的 `maxHp` 改为 `1200`。请替换为实际文件和目标值。已开启写入时去掉第一项和应用命令的 `--authorize-write` 参数。

```json
[
  { "kind": "enableWritePermission" },
  {
    "kind": "setProperty",
    "path": "units/tank.ini",
    "section": "core",
    "key": "maxHp",
    "value": "1200",
    "occurrence": 1
  }
]
```

4. 生成计划、检查计划内容，再显式应用。示例使用 `modRoot` 为项目根的配置，使用子目录时请把计划文件放到该子目录的 `.rwmod/plans/` 下。

```powershell
$agentWork = Join-Path $mod ".rwmod\agent"
New-Item -ItemType Directory -Force -Path $agentWork | Out-Null
$operations = Join-Path $agentWork "operations.json"
$plan = Join-Path $mod ".rwmod\plans\unit-hp.json"

$summary = node .\rwmod.mjs change plan `
  --project "$mod\rwmod.config.json" `
  --operations $operations `
  --intent "调整单位生命值" `
  --output $plan `
  --json

if ($LASTEXITCODE -ne 0) { throw "计划生成失败" }
$planHash = ($summary | ConvertFrom-Json).data.planHash
Get-Content -LiteralPath $plan -Raw -Encoding UTF8
node .\rwmod.mjs change apply `
  --project "$mod\rwmod.config.json" `
  --plan $plan `
  --authorize-write $planHash `
  --json
```

5. 重新诊断并同步到 headless。没有活动会话时，`sim sync` 会自动启动一个暂停的会话；有多个会话时必须指定 `--session` 或 `--all`。

```powershell
node .\rwmod.mjs project diagnose --project "$mod\rwmod.config.json" --json
node .\rwmod.mjs sim sync --project "$mod\rwmod.config.json" --json
node .\rwmod.mjs sim list --project "$mod\rwmod.config.json" --json
```

6. 有头会话可用 `sim reload-units` 刷新源码，再用 `sim spawn` 和 `sim unit` 验证。任务结束后停止会话。

每次成功应用都会创建历史快照。用 `history list` 查看记录，仅在确实需要回退时替换事务 ID 并执行 `history restore`。

```powershell
node .\rwmod.mjs history list --project "$mod\rwmod.config.json" --json
node .\rwmod.mjs history restore `
  --project "$mod\rwmod.config.json" `
  --transaction-id "<transactionId>" `
  --json
```

历史恢复要求 `permissions.write=true`。如果只需撤销个别字段，可根据当前值生成反向计划，保留后续无关修改。

## 模组来源规则

| 来源 | 登记命令 | 工具包能否受控编辑 |
| --- | --- | --- |
| 当前源码项目 | `sim init --project <目录>`（自动登记） | 可以 |
| 额外的源码项目 | `sim source-link <目录>` | 可以 |
| 普通工作目录 | `sim source-link <目录> --dependency-id <id>` | 不可以，只读加载 |
| `.rwmod` 或 `.zip` | `sim source-link <归档> --dependency-id <id>` | 不可以，只读副本 |

缺少 ID 到路径的映射时，启动会明确报错并停止，不会猜测相邻目录。要编辑普通工作目录，对它运行 `sim init` 即可自动登记。

工具包 0.7.0 为会话准备隔离输入。源码项目遵循项目打包规则，目录中的嵌套发布包不会隐式加载。显式登记的归档仍可独立使用。外部编辑器保存后需通过工具包刷新输入，直接点击沙盒内的重载按钮只能读取当前副本。热更新适合调试，正式回归请重新冷启动。

## 常用命令

| 命令 | 用途 |
| --- | --- |
| `sim init` | 初始化项目、登记当前来源并加入加载列表 |
| `sim link` | 登记便携仿真器目录 |
| `sim source-link` | 登记源码目录、工作目录或归档 |
| `sim status` | 检查本机安装或查询指定会话状态 |
| `sim gui` | 启动只包含 Advanced 编辑界面的有头沙盒 |
| `sim spawn/unit` | 放置单位并读取实时数值 |
| `sim units/unit-actions` | 混合筛选单位并读取可见行动、可建造单位 |
| `sim unit-runtime` | 读取当前目标、挂载、运输、行动队列和动画状态 |
| `sim trace` | 在无窗口会话中按需记录和查看条件与行动链，或查看已保存的场景追踪 |
| `sim events` | 分页查看 headless 事件，按事件类型、参与者和 Tick 筛选 |
| `sim projectiles/effects` | 查询当前投射物与效果对象 |
| `sim center-camera/position-action` | 定位单位并按原版规则执行坐标行动或建造 |
| `sim start/list/stop` | 启动、列出、停止有头或 headless 会话 |
| `sim reload-units/quick-reload` | 完整重载全部自定义单位，或快速重载地图上的活动单位 |
| `sim sync` | 将当前模组集合同步到 headless 会话 |
| `sim run` | 运行 `modRoot/tests/simulator/*.rwsim.json` 场景，输出全部结果和摘要 |
| `sim control/state/query` | 会话暂停、步进、状态及 LogicBoolean 查询 |
| `sim run-read` | 读取运行摘要或 `--full` 完整压缩证据 |
| `sim run-compare` | 对照两份已保存的运行记录，检查输入、初态、断言与选定绑定 |
| `sim run-pin/run-clean` | 固定运行证据及清理到期与超额项目记录 |
| `sim verify` | 比较两个不同引擎构建的外部会话 |

无头、有头及场景运行均支持 `--map`、`--seed`、`--ai-difficulty`、`--no-nukes true|false`。地图可以是原版 `maps/...tmx`，也可以是已启用模组的 TMX 相对路径或 `MOD|<模组ID>/<路径>`。CLI 选项覆盖场景文件的 `map/seed/aiDifficulty/noNukes`，场景设置覆盖项目默认值；会话和 status 记录实际加载地图及房间设置。引擎构建身份从实际类路径内容计算，`sim verify` 核验项目、依赖、实际房间和初始态。

无头会话的 JSONL `tick_metrics` 用 `{"action":"start"}` 从当前世界代次和 Tick 开始测量，`read` 获取快照，`stop` 停止并返回结果。结果包括 `tickCount`、起止代次和 Tick，以及 `updateWallNanos`、`maxUpdateWallNanos` 与 `updateCpuNanos`。CPU 计时依赖 JVM 当前线程计时能力，可能为 `null`。Windows 的线程 CPU 计时粒度较粗，短样本优先比较 `updateWallNanos`。测量范围是 `SimulatorEngine.tick()`，包含引擎更新中同步产生的事件处理，外层状态快照、哈希、事件提交与压缩录像保持原有行为并且位于计时窗口之外。测量默认关闭。

场景 `bindUnit` 根据类型、队伍、标签绑定唯一单位，普通及位置行动可用 `actionSection: "action_名称"` 解析当前运行期 ID。可靠事件 `projectile.created`、`projectile.hit` 提供 `sourceUnitId`、`targetUnitId`、`name`，可用场景 `eventIntervals` 断言射出间隔。

所有命令都可加 `--json`，便于 Agent 稳定解析。完整命令列表可运行 `node .\rwmod.mjs sim --help`，单个命令可运行 `node .\rwmod.mjs sim run --help`。

## 排错

| 错误或现象 | 处理方式 |
| --- | --- |
| `找不到 pnpm` | 源码开发建议安装 Node.js 22.13 或以上的 22.x，并确认 `corepack pnpm --version` 可运行 |
| `找不到启动器` | `sim link` 必须指向直接包含 `rwmod-simulator.exe` 的便携目录 |
| `缺少 GUI 原生依赖` | 重新核验并解压完整桌面包，避免从其他机器零散复制 DLL |
| `缺少模组 ID 路径映射` | 运行 `sim source-link`，并检查 ID 与 `simulator.mods` 完全一致 |
| `permissions.write=false` | 首次写入在同一计划中加入 `enableWritePermission` 与实际编辑，并把精确 `planHash` 传给 `--authorize-write` |
| `变更计划基线哈希失效` | 项目在计划后发生变化，重新扫描并重新生成计划 |
| GUI 启动失败 | 打开命令返回或错误消息中的 `logPath`，先看最后一个异常 |
| `sim sync` 无法唯一选择会话 | 使用 `--session <id>` 或明确使用 `--all` |

日志、会话登记和场景结果位于模组项目的 `.rwmod/simulator`，默认不会被打包进模组。场景成功记录最多保留 30 天并受配置配额限制；失败记录不会自动删除。

`--unsafe-dev` 允许调用 JVM 任意构造器、方法和字段，等同本机任意代码执行，并会使一致性证明失效。普通编辑、测试和排错都不要启用它。

## 发布包

下载时请区分公开接入源码和可执行的桌面包。

- `rwmod-simulator-<版本>-windows-x64-desktop.zip` 是已经构建的便携包，包含启动器、JRE 和运行依赖。解压后把直接包含 `rwmod-simulator.exe` 的目录传给 `rwmod sim link`。
- `SHA256SUMS.txt` 和 `release.json` 可用于核对版本、构建提交、能力、协议、字节数和 SHA-256。
- GitHub 的源码归档只反映该次公开提交的内容。自行构建还需下文列出的输入。

仿真 MCP 默认不注册 unsafe 工具，也拒绝 MCP 调用者自行开启 `unsafeDev`。只有本机操作者以 `rwmod-sim-mcp --allow-unsafe-dev` 启动服务时才开放。

## 从源码构建

请使用与桌面包同一标签的源码。可从同版 Windows 便携包取得运行资源和本地 JAR，按下表放入工作目录。

```powershell
git clone https://github.com/RWMod-Toolkit/rwmod-simulator.git
Set-Location .\rwmod-simulator
```

| 本地相对目录 | 构建前需补齐的内容 |
| --- | --- |
| `assets/`、`res/`、`font/` | 已获授权的地图、贴图、界面、音频和字体等运行资源 |
| `libs/` | 从便携包 app/ 复制 android.jar、android-platform-lib.jar、slick.jar、jogg-0.0.7.jar 和 jorbis-0.0.15.jar |

逻辑追踪依赖配套的引擎接入点。自行适配时，在配置解析阶段登记分区与键名，在自动触发和事件分派处向 `SimulatorLogicTrace.trigger` 传递本次实际结果或跳过原因，在行动执行期间维护 `action` 作用域。条件分支使用当前已算出的布尔值。延后执行时按真实入队对象保留父记录，出队后恢复关联。请勿为追踪重复执行条件。自测时用同一个种子、房间和场景，确认开关追踪前后状态哈希一致。

公开 CI 只检查可公开的文件和独立协议。请在本地补齐上述输入后使用 JDK 17 执行协议与无窗口自检。Gradle Wrapper 首次运行会获取 Gradle 和所需的 Java 依赖。请勿将本地补充的输入、构建缓存或未核验的产物推送到公开仓库。

```powershell
java -version
.\gradlew.bat :desktop:simulatorProtocolSelfCheck :desktop:simulatorSelfCheck
```

构建完整 Windows 便携包还需要 CMake、MSVC C++ 工具链，以及已经构建的 libRocket 源码目录：

```powershell
$env:LIBROCKET_ROOT = "D:\path\to\libRocket"
.\gradlew.bat :desktop:packageDesktopDistribution
```

如不改动原生桥，可复用同版本便携包中的 app/natives，设置 RWMOD_GUI_NATIVES 为该目录的绝对路径，并在 Gradle 命令中追加 -x :desktop:copyLibRocketRuntimeLibraries。仍需执行原生加载及协议自检。修改桥接源码时必须重建 connector。

Windows x64 DLL 的唯一发布契约位于 `native/windows-x64-runtime.txt`。打包前会运行 `:desktop:simulatorNativeLoadSelfCheck`，真实加载本次源码构建的 connector 及其动态链接依赖；不得因某次干净构建未产出旧文件名就直接删减契约，必须再以隔离副本执行 `rwmod-simulator.exe --gui` 实机验证。

产物位于 `desktop\build\distributions\rwmod-simulator-<版本>-windows-x64-desktop.zip`，版本取自 `gradle.properties`。最终 staging 会剔除缓存、存档、日志、用户模组和未列入运行清单的字体。在具备完整输入的本地工作区运行 `node scripts/release.mjs` 可执行打包验收。对外分发前逐项核对归档内容和对应源码，尤其要检查另行生成的源码包与桌面包。

## 项目边界与许可

仿真器保留 Advanced 沙盒依赖的原版引擎路径，以便结果尽量贴近原版 1.15；工具包通过版本化本地协议编排它，两边没有源码级运行时耦合。发布包只携带引擎实际加载的字体。网络服务只绑定回环地址，不提供普通主菜单、多人联机、Steam、创意工坊、战役进度、回放或存档功能。

本项目是非官方适配，与《铁锈战争》开发者无隶属或背书关系。感谢 [RWX](https://github.com/yomi2539/RWX) 的还原工作。请分别阅读[上游许可](https://github.com/yomi2539/RWX/blob/main/LICENSE)和[上游资产声明](https://github.com/yomi2539/RWX#disclaimer)。游戏名称、商标与相关素材归各自权利人所有。

本项目基于 RWX 恢复和修改的代码按 [AGPL-3.0-only](LICENSE) 提供。变更包括本地模拟器接口、条件与队列观测、资源加载及桌面打包。发行版的对应源码见同一版本的源码 ZIP 和 Git 标签。游戏素材、字体、第三方 JAR、原生依赖及 JRE 的权利和许可各自独立。
