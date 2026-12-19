# TaskPilot

面向企业工单的审批式工作流 Agent。

**把一句工作请求整理成可核对的工单。提交后即使回执丢失，也能查回原记录，避免重复建单。**

[English](README.md) | 中文 · [快速开始](#快速开始) · [执行机制](#执行机制) · [验证方法](#验证方法)

![TaskPilot 展示工单提议、入选工具与零次写入](assets/approval.png)

审批卡片列出队列和主题。右侧面板显示本轮候选工具、工具定义占用的字节数，以及工单服务收到的写入次数。

## 快速开始

准备 JDK 21 和 Maven 3.9。首次构建需要下载依赖。

```sh
mvn package
java -jar target/taskpilot.jar --temporary --port 0
```

打开终端打印的本机地址。JAR 已内置网页，界面和示例请求均为中文。

1. 输入 `给 IT 建一张 demo-42 工单`，检查写入次数仍为 0。
2. 保留“模拟提交后回执丢失”，点击确认。此时工单总数变为 1，操作状态进入 `UNKNOWN`。
3. 点击查证回执。在空库里应取回 `T-1`。再次查询或刷新页面，确认工单总数仍为 1。

## 执行机制

| 组件 | 职责 |
| --- | --- |
| [ToolCatalog](src/main/java/dev/taskpilot/ToolCatalog.java) | 按权限过滤工具，排序后最多选取 2 个，工具定义的 UTF-8 JSON 合计不超过 640 字节。 |
| [AgentPlanner](src/main/java/dev/taskpilot/AgentPlanner.java) | 校验单次调用的工具名，并将队列、主题与原文中的明确参数逐项比对。 |
| [GuardedWrite](src/main/java/dev/taskpilot/GuardedWrite.java) | 用租户、操作者、任务和步骤绑定审批参数，通过原子状态更新让一次确认取得写入权。 |
| [Ledger](src/main/java/dev/taskpilot/Ledger.java) | 使用 H2 持久化操作状态，模拟工单服务使用独立数据库。 |

模型可以提出建单请求，用户通过单独的操作完成审批。提交中断后，系统依据操作号和参数查证原记录。无法确定唯一回执时暂停，留待人工核对。这样可以减少重复写入，代价是部分失败需人工处理。

## 验证方法

```sh
python checks/package_test.py
python build.py --test
python checks/planner_eval.py --acceptance
python checks/durability.py
```

第一个检查将 Maven 产物单独放到空目录启动。Python 构建脚本使用 JDK 21，按[校验清单](standalone/dependencies.sha256)核验本机 Maven 缓存中的 13 个运行依赖，生成 `standalone/app/taskpilot.jar` 和同目录下的 `lib`。请使用 Python 3.9 以上版本，并让 `JAVA_HOME` 指向 JDK。

Java 测试覆盖中途撤权、12 线程并发确认、进程中断和 111 条路由样例。规划评测有三组固定合成请求，每组 56 条。分别以默认参数、`--holdout` 和 `--acceptance` 运行，在 `reports/` 查看通过数。评测不会确认提议。安装 Playwright 和 Chromium 后可运行 `python checks/browser_test.py` 检查界面。

## 运行模式

默认采用规则规划。追加 `--ollama` 后，写提议和多候选选择交给本机已安装的 `qwen3:1.7b`，单个只读候选直接执行。工单进度和操作历史查询当前任务，另外五个只读工具返回带标记的固定样例。

`--temporary` 使用内存库。持久化模式在 Windows 下保存到 `%LOCALAPPDATA%/TaskPilot`，其他系统保存到 `~/.taskpilot`。切换身份会影响所有标签页中的同一模拟用户。服务仅供本机使用，请输入虚构数据。

## 项目来源

TaskPilot 起于对 JobClaw（求职派）业务 Agent 接口的学习。本仓库维护独立的 Java 运行时、审批账本、模拟工单服务、工作台和回归测试。仓库不包含 JobClaw 源码及课程资料。
