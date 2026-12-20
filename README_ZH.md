# TaskPilot

支持多会话并行、请求去重、断流续收和只读工具断点续跑的 Java 通用 Agent 运行时。

**从多份资料中找到依据，调用计算器得到结果，继续追问上一步的答案。每轮都可以展开工具参数、执行结果和原文。**

[English](README.md) | 中文 · [快速开始](#快速开始) · [系统架构](#系统架构) · [断点继续](#断点继续) · [多会话演示](#多会话调度) · [审批流程](#审批流程)

![TaskPilot 使用本机模型查找两段资料并计算本月费用](assets/agent.png)

图中为模拟数据。Agent 从两份资料取到 36 小时的用量和每小时 8.5 元的单价，调用计算器得到 306 元。右栏分开统计模型请求和工具调用。

## 快速开始

准备 JDK 21 和 Maven 3.9，首次构建需要下载依赖。使用多步规划时，请启动本机 Ollama 并安装 `qwen3:1.7b` 模型。

```sh
mvn package
java -jar target/taskpilot.jar --ollama --temporary --port 0
```

打开终端打印的本机地址。移除 `--ollama` 可使用不请求模型的本地工具模式。

1. 选择「跨资料计算」并发送问题，点击回答下的来源标签核对原文。
2. 追问 `把上面算出的费用平均分成 3 份，用计算器算每一份。` 预期每份为 102 元。
3. 可导入自己的 UTF-8 编码 TXT、Markdown 或 CSV 文件。在工具模式输入 `D3|hours`，可以汇总内置表格的工时列。

统计 CSV 时，双引号内的多行备注只算一条记录。工具可以读取带 BOM 的 UTF-8 文件，支持引号内的逗号和成对双引号，并跳过记录之间的空白行。遇到无效数值或列数不符时，报错会指出该记录在导入文本中的起始行。

## 系统架构

| 组件 | 负责的工作 |
| --- | --- |
| [AgentWorkspace](src/main/java/dev/taskpilot/AgentWorkspace.java) | 用 H2 保存会话和步骤，处理取消，为模型提供最近四轮成功问答的截断内容及来源。 |
| [AgentLoop](src/main/java/dev/taskpilot/AgentLoop.java) | 每轮决定一个动作，把执行结果交回模型，控制重复调用、引用、步数和时间预算。 |
| [OllamaAgent](src/main/java/dev/taskpilot/OllamaAgent.java) | 使用 JSON Schema 约束动作和字符串参数。无需工具的写作问题可以直接回答。 |
| [AgentTools](src/main/java/dev/taskpilot/AgentTools.java) | 注册六个只读工具，支持检索、段落读取、资料目录、小数计算、时区查询和 CSV 统计。 |
| [KnowledgeIndex](src/main/java/dev/taskpilot/KnowledgeIndex.java) | 中文按相邻双字切分，英文按词切分，使用 BM25 排序。最多返回三个带文档号和段号的片段。 |

网页通过 SSE 接收接纳、开始执行、步骤完成和结束事件。通用入口每轮最多执行 6 次工具调用，时间预算为 120 秒。引用校验能确认段落存在，重要结论仍需对照原文。

## 断点继续

问题已经送达，浏览器却没收到回执，如何知道是否需要重发？用原请求号查回同一轮。事件流断开时从已读序号继续接收。进程中断后，可以先核对保存的步骤，再决定是否继续执行。

![上方保留中断记录，下方复用资料检索并算出 306 元](assets/recovery.png)

**现场演示。** 在 Windows 上完成 `mvn package` 后运行下方命令。macOS 和 Linux 请将类路径分隔符 `;` 换成 `:`。

```sh
java -cp "target/taskpilot.jar;target/test-classes" dev.taskpilot.RecoveryDemo --demo
```

打开终端打印的地址，选择「从这里继续」和「确认继续」。展开右栏，核对复用的检索步骤和新增的计算步骤。回到终端按 Enter 退出。[手机确认界面](assets/recovery-mobile.png)会提示哪些动作可能再次执行。演示使用固定模型和临时数据。需要用本机 Ollama 实测重启时，移除 `--temporary`，重启时使用同一数据目录和模型。

以下接口均在 `/api/agent/` 下，使用 POST 发送 JSON，每次都传 `thread`。请求号由 1 至 80 个英文字母、数字、连字符或下划线组成。

| 接口 | 其他字段 | 行为 |
| --- | --- | --- |
| `submit` | `requestId`、`question`、可选布尔值 `model` | 同会话同号只接纳一轮，换参数返回 409。 |
| `lookup` | `requestId` | 即使已超出最近 40 轮，也能按号查回执。未找到返回 404。 |
| `events` | `id`、可选的 `after` | 从最后完整接收的序号之后补发 SSE 事件，首次从 0 开始。超前返回 409。 |
| `resume` | 中断记录的 `id`、新的 `requestId` | 每个父任务只创建一个子任务。同号重试取回原回执，换号竞争返回 409。 |

H2 在同一事务内保存任务和请求号。服务端用排队耗时、已保存步骤和结果重建事件，回放不会调用模型。最多同时开放 16 条订阅，超出返回 429。支持 Web Locks 的浏览器可跨标签协调同一任务的订阅。

续跑保留父记录，沿用原资料范围、当时的对话和已保存计数。缺少兼容快照、模型不一致或预算用尽时拒绝继续。已保存步骤和后续执行共享 6 次工具调用与 120 秒预算。中断前尚未保存的模型调用可能再次发生。该机制只适用于通用助手的只读工具。首次排队还没执行的请求没有执行快照。

### 复现实验

先构建当前版本。浏览器用例需要 Python、Playwright 和 Chromium，进程中断测试只依赖 Python 标准库和构建产物。

```sh
git worktree add --detach ../taskpilot-original 53aca1f
mvn -f ../taskpilot-original/pom.xml -DskipTests package
python checks/recovery_probe.py --baseline ../taskpilot-original
python checks/recovery_browser.py
```

固定模型下，对 12 个问题分别丢弃首次响应并重试一次。旧 `run` 接口执行 24 轮、请求模型 48 次、计算 24 次。新接口执行 12 轮、请求模型 24 次、计算 12 次。另一组实验在 `search_docs` 后强制终止 JVM，重启后并发发出 8 次同号续跑请求。只生成一个子任务，复用检索结果，新增一次 `calculate`，得到 306 元和两条引用。统计仅适用于上述注入故障。

## 多会话调度

![使用测试模型并行运行两个对话，并在第一个对话排队追问](assets/conversations.png)

左侧两个对话同时运行。第一个对话正在处理 `10+1`，下一轮 `20+2` 等待执行。第二个对话可以独立处理 `30+3`。切换对话时各自保留草稿，每轮都可以单独停止。

### 90 秒演示

运行 `mvn package` 后，在仓库根目录启动测试程序。它使用临时数据库，模拟模型在屏障处最多等待两分钟，方便手动操作。正式应用包不包含该测试程序。

```powershell
java -cp "target/taskpilot.jar;target/test-classes" dev.taskpilot.ConversationTest --demo
```

Linux 或 macOS 请将类路径分隔符 `;` 换为 `:`。

1. 打开打印的本机地址，依次发送 `10+1` 和 `20+2`。第二轮会排队。
2. 点击「新对话」并发送 `30+3`。此时两个执行槽位都在使用。
3. 回到第一个对话，对第二轮点「取消排队」，再对第一轮点「停止」。切换到另一个对话并刷新网页。
4. 在终端按回车放行。只有第二个对话收到 `33`。再按一次回车退出。

### 执行与恢复

- 工作区最多接纳 4 个未结束的任务，每个会话最多 2 个。最多 2 个会话并行执行，每个会话按提交顺序执行，调度器优先选择最早可运行的队首。超限时返回 HTTP 429，拒绝的请求不写入历史。
- 接纳时固定资料库快照，到执行时才读取本会话最近 4 条已成功提交的问答。120 秒执行预算从开始运行时计算，排队时间单独记录。
- `GET /api/agent/state` 返回容量限制 `limits` 和在途任务 `activeRuns`。`POST /api/agent/run` 的每条 SSE 事件都带 `thread` 和 `id`。通常依次收到 `start`、含 `waitMs` 的 `running`、零至六条 `step`、`finish`。排队时取消可从 `start` 直接进入 `finish`。
- `POST /api/agent/cancel` 必须同时匹配对话和任务编号。取消与完成只有一个终态可以提交。运行中的任务被取消后，执行线程退出才释放槽位，迟到的步骤不会覆盖终态。
- 网页断开后任务继续运行。刷新页面从 H2 恢复进度。服务重启后，排队和执行中的任务标为 `INTERRUPTED`，不会自动重试。调度仅限单进程，本地模型服务仍可能串行计算。

### 复跑对照

```sh
git worktree add --detach ../taskpilot-before 5575262
mvn -f ../taskpilot-before/pom.xml -DskipTests package
python checks/compare_conversations.py --baseline ../taskpilot-before/target/taskpilot.jar
python checks/conversation_browser.py
```

请将 JDK 21 加入 PATH。可选的浏览器测试依赖 Python Playwright 和 Chromium。[对照程序](checks/ConversationProbe.java)向四个会话提交 20 组突发请求，每组 6 个，最先进入模型的任务在屏障处等待。隔组取消第一轮，共主动取消 10 次。逐条记录保存在 `checks/evidence`。

| 本机实测 | 接纳 | 拒绝 | 完成 | 取消 | 同时调用模型的峰值 | 等待 P95 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 单任务版本（5575262） | 20 | 100 | 10 | 10 | 1 | 0.208 毫秒 |
| 有界调度版本 | 80 | 40 | 70 | 10 | 2 | 6.864 毫秒 |

两组均未观察到事件串流或误取消。等待时间从接纳后计至首次调用模拟模型，包含调度与读取历史的时间，已拒绝的请求不计入分位数。新版接纳了一部分旧版直接拒绝的任务，因此两个版本的延迟样本组成不同。环境为本机 H2 和模型替身，数据不能用于推断 Ollama 推理性能。

### 重放并发事件

完成 `mvn package` 后运行以下命令。生成脚本时需要使用新文件名。Linux 或 macOS 请将类路径分隔符换为 `:`。

```powershell
java -cp "target/taskpilot.jar;target/test-classes" dev.taskpilot.ScheduleReplay --seed 20261220 --steps 240 --out target/turns.trace
java -cp "target/taskpilot.jar;target/test-classes" dev.taskpilot.ScheduleReplay --replay target/turns.trace
```

[ScheduleReplay](src/test/java/dev/taskpilot/ScheduleReplay.java)用独立屏障控制并发模型调用。四个会话使用 `submit A`、`disconnect C`、`cancel A 1`（队列下标从 0 开始）、`finish B`、`restart` 表示提交、断开事件读取、取消、放行和重启。先运行固定场景，随后按种子生成事件，最后放行剩余任务。脚本会记下收尾事件。每步对照独立的排队规则，核对最早可执行的会话、问答上下文、占用槽位、事件归属和持久历史。失败时输出截至出错位置的事件序列。重放控制事件顺序，操作系统的线程时序仍会变化。

## 审批流程

切换到「工单审批」进入独立的 Spring AI 工具调用示例。发送 `给 IT 建一张 demo-42 工单`，在[提议卡片](assets/approval.png)中核对参数。用户单独确认后才能发送。开启回执丢失模拟时，可查证原操作。无法确定唯一回执就暂停，留待人工核对。

[GuardedWrite](src/main/java/dev/taskpilot/GuardedWrite.java) 按租户、操作者、任务和步骤绑定操作。[Ledger](src/main/java/dev/taskpilot/Ledger.java) 用附带前置状态的数据库更新争取执行权。下游是独立的 H2 模拟工单库。工单进度和历史读取真实的本机记录，另外五个工单查询工具返回带标记的样例。

## 适用范围与来源

当前为单用户本机应用。各会话共享本机资料库，请只导入适合该范围的内容。临时模式退出后清空数据库。持久化模式在 Windows 下保存到 `%LOCALAPPDATA%/TaskPilot`，其他系统保存到 `~/.taskpilot`。

离线构建可使用 `python build.py`。脚本使用 JDK 21 和本地 Maven 缓存中锁定版本的 13 个运行依赖，生成 `standalone/app/taskpilot.jar` 与同目录的 `lib`。[配套脚本](checks/agent_test.py)使用合成任务。

TaskPilot 起于对 JobClaw（求职派）业务 Agent 接口的学习。本仓库包含独立实现的运行时、工具注册表、资料检索、前端和审批账本。仓库不包含 JobClaw 源码及课程资料。

在工具模式输入 `D3|hours`，内置样例会显示中位数 12 小时、P90 为 19 小时，共 3 个不同数值。记录数为偶数时，中位数取中间两项的精确平均值。P90 按升序取第 ⌈记录数 × 90%⌉ 项。`1` 和 `1.00` 在去重计数中算同一个值，计算分布时仍各占一条记录。
