# TaskPilot

支持多步工具调用和来源追溯的 Java 通用 Agent 运行时。

**从多份资料中找到依据，调用计算器得到结果，继续追问上一步的答案。每轮都可以展开工具参数、执行结果和原文。**

[English](README.md) | 中文 · [快速开始](#快速开始) · [系统架构](#系统架构) · [审批流程](#审批流程)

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

网页通过 SSE 接收开始、步骤完成和结束事件。通用入口每轮最多执行 6 次工具调用，时间预算为 120 秒。引用校验能确认段落存在，重要结论仍需对照原文。

## 审批流程

切换到「工单审批」进入独立的 Spring AI 工具调用示例。发送 `给 IT 建一张 demo-42 工单`，在[提议卡片](assets/approval.png)中核对参数。用户单独确认后才能发送。开启回执丢失模拟时，可查证原操作。无法确定唯一回执就暂停，留待人工核对。

[GuardedWrite](src/main/java/dev/taskpilot/GuardedWrite.java) 按租户、操作者、任务和步骤绑定操作。[Ledger](src/main/java/dev/taskpilot/Ledger.java) 用附带前置状态的数据库更新争取执行权。下游是独立的 H2 模拟工单库。工单进度和历史读取真实的本机记录，另外五个工单查询工具返回带标记的样例。

## 适用范围与来源

当前为单用户本机应用，通用入口一次接受一个运行任务。各会话共享本机资料库，请只导入适合该范围的内容。临时模式退出后清空数据库。持久化模式在 Windows 下保存到 `%LOCALAPPDATA%/TaskPilot`，其他系统保存到 `~/.taskpilot`。

离线构建可使用 `python build.py`。脚本使用 JDK 21 和本地 Maven 缓存中锁定版本的 13 个运行依赖，生成 `standalone/app/taskpilot.jar` 与同目录的 `lib`。[配套脚本](checks/agent_test.py)使用合成任务。

TaskPilot 起于对 JobClaw（求职派）业务 Agent 接口的学习。本仓库包含独立实现的运行时、工具注册表、资料检索、前端和审批账本。仓库不包含 JobClaw 源码及课程资料。

在工具模式输入 `D3|hours`，内置样例会显示中位数 12 小时、P90 为 19 小时，共 3 个不同数值。记录数为偶数时，中位数取中间两项的精确平均值。P90 按升序取第 ⌈记录数 × 90%⌉ 项。`1` 和 `1.00` 在去重计数中算同一个值，计算分布时仍各占一条记录。
