# TaskPilot

A Java agent runtime for multi-step tasks and verifiable tool use.

**Ask a question that spans documents, inspect the calculation, then ask a follow-up. TaskPilot keeps the supporting passages and tool results together.**

English | [中文](README_ZH.md) · [Quick start](#quick-start) · [Architecture](#architecture) · [Approval workflow](#approval-workflow)

![A local model retrieves two passages and calculates a monthly charge in TaskPilot](assets/agent.png)

The example uses synthetic data. The agent retrieves 36 hours of usage and an hourly rate of 8.5, then calls the calculator to get 306. The trace separates model requests from tool invocations.

## Quick start

Use JDK 21 and Maven 3.9. The first build downloads dependencies. Enable multi-step planning with a running local Ollama instance and an installed `qwen3:1.7b` model.

```sh
mvn package
java -jar target/taskpilot.jar --ollama --temporary --port 0
```

Open the printed loopback URL. The UI and built-in materials are in Chinese. Omit `--ollama` for direct tool mode without model inference.

1. Pick **跨资料计算** and send the suggested question. Open a source chip to inspect the original paragraph.
2. Ask `把上面算出的费用平均分成 3 份，用计算器算每一份。` The expected share is 102.
3. Add your own UTF-8 TXT, Markdown or CSV file. In tool mode, `D3|hours` summarizes the hours column of the included table.

CSV statistics count records, so a quoted note spanning several lines contributes one row. The parser accepts a UTF-8 BOM, commas and doubled quotes inside quoted fields. It skips blank lines between records. If a number or column count is invalid, the error points to the first line of that record in the imported text.

## Architecture

| Component | What it owns |
| --- | --- |
| [AgentWorkspace](src/main/java/dev/taskpilot/AgentWorkspace.java) | H2 conversations, persisted steps, cancellation, up to four recent successful exchanges and their source references. |
| [AgentLoop](src/main/java/dev/taskpilot/AgentLoop.java) | Repeats one decision and observation at a time. Enforces duplicate, citation, tool-count and time limits. |
| [OllamaAgent](src/main/java/dev/taskpilot/OllamaAgent.java) | Requests an action and a string argument via a constrained JSON schema. The model can finish without calling a tool. |
| [AgentTools](src/main/java/dev/taskpilot/AgentTools.java) | Six read-only tools for search, passage lookup, listing, decimal arithmetic, time zones and CSV statistics. |
| [KnowledgeIndex](src/main/java/dev/taskpilot/KnowledgeIndex.java) | BM25 over Chinese character pairs and Latin terms. Returns up to three passages with stable document and paragraph IDs. |

The browser consumes server-sent events for start, completed steps and finish. Each general run has a six-tool limit and a 120-second budget. A valid citation establishes that a passage exists. Check important conclusions against the original text.

## Approval workflow

Open **工单审批** to try a separate Spring AI tool path. Send `给 IT 建一张 demo-42 工单` and review the [proposal](assets/approval.png). Only a separate confirmation may send it. With reply loss enabled, use receipt lookup to reconcile the original operation. If no unique receipt is available, the operation pauses for review.

[GuardedWrite](src/main/java/dev/taskpilot/GuardedWrite.java) binds each operation to tenant, actor, task and step. [Ledger](src/main/java/dev/taskpilot/Ledger.java) uses a conditional database update to claim the write. Ticket records live in a separate simulated H2 service. Ticket status and history read current records. The other five ticket queries return labeled examples.

## Scope and source

This is a single-user, loopback application with one active general run. Conversations share an in-process knowledge index. Import only material suited to that boundary. Temporary mode discards the database on exit. Persistent mode uses `%LOCALAPPDATA%/TaskPilot` on Windows or `~/.taskpilot` elsewhere.

For an offline build, `python build.py` uses JDK 21 and 13 pinned runtime libraries from the local Maven cache. It produces `standalone/app/taskpilot.jar` and its adjacent `lib` directory. The optional checks in [checks](checks/agent_test.py) cover synthetic workloads.

TaskPilot grew out of studying the business-agent interface in JobClaw (求职派). This repository contains a standalone implementation of the runtime, tool registry, retrieval, UI and approval ledger. It excludes JobClaw source and course materials.

In direct tool mode, `D3|hours` reports a median of 12 hours and a P90 of 19 across three distinct values in the sample. The median averages the middle pair for even record counts. P90 uses the nearest rank (round 90% of the count up). Numerically equal values such as `1` and `1.00` count once toward the distinct total and keep their full weight in the distribution.
