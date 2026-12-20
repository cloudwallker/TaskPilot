# TaskPilot

A Java agent runtime for concurrent conversations, multi-step tasks and verifiable tool use.

Java 通用 Agent 运行时，支持多会话并行、按轮取消和可追溯的工具调用。

**Ask a question that spans documents, inspect the calculation, then ask a follow-up. TaskPilot keeps the supporting passages and tool results together.**

English | [中文](README_ZH.md) · [Quick start](#quick-start) · [Architecture](#architecture) · [Conversation demo](#concurrent-conversations) · [Approval workflow](#approval-workflow)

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

The browser consumes server-sent events for admission, dispatch, completed steps and finish. Each general run has a six-tool limit and a 120-second budget. A valid citation establishes that a passage exists. Check important conclusions against the original text.

## Concurrent conversations

![Two active conversations and one queued follow-up, using a test model](assets/conversations.png)

The first conversation is waiting for `10+1` and has queued `20+2`. Meanwhile the second can process `30+3`. Drafts stay in their own conversation. Each pending turn has its own stop button.

### 90-second demo

After `mvn package`, run the test fixture from the repository root. It opens a temporary local server and holds its simulated model at a barrier for up to two minutes. Only this fixture uses a controlled delay. The application jar does not include the fixture.

```powershell
java -cp "target/taskpilot.jar;target/test-classes" dev.taskpilot.ConversationTest --demo
```

On Linux or macOS, replace the classpath separator `;` with `:`.

1. Open the printed URL. Send `10+1` and then `20+2`. The second turn waits.
2. Choose **新对话** and send `30+3`. Both execution slots are now occupied.
3. Return to the first conversation. Choose **取消排队** on the second turn, then **停止** on the first. Select the other conversation and reload.
4. Press Enter in the terminal. Only the second conversation receives `33`. Press Enter again to stop.

### Scheduling and recovery

- One workspace admits four unfinished turns, at most two per conversation. Two workers can run concurrently. The oldest eligible head goes first. Full queues return HTTP 429 before writing history.
- Each turn uses the document snapshot from admission. At dispatch it reads the last four committed successes from its own conversation. The 120-second execution budget excludes time waiting for a worker.
- `GET /api/agent/state` returns `limits` and `activeRuns`. Every event from `POST /api/agent/run` carries `thread` and `id`. A normal stream sends `start`, `running` with `waitMs`, zero to six `step` events and `finish`. A queued cancellation can go straight from `start` to `finish`.
- `POST /api/agent/cancel` requires both identifiers. Cancellation and completion compete for one terminal transition. A cancelled worker retains its slot until it exits. Late steps cannot overwrite a terminal record.
- Disconnecting the reader leaves the accepted turn running. Reloading reads checkpoints from H2. On restart, queued and running turns become `INTERRUPTED` without automatic retries. This is a single-process scheduler. A local model server may still serialize computation.

### Repeat the comparison

```sh
git worktree add --detach ../taskpilot-before 5575262
mvn -f ../taskpilot-before/pom.xml -DskipTests package
python checks/compare_conversations.py --baseline ../taskpilot-before/target/taskpilot.jar
python checks/conversation_browser.py
```

Use JDK 21 on PATH. The optional browser check needs Python Playwright and Chromium. The [probe](checks/ConversationProbe.java) submits 20 bursts of six turns across four conversations, holding initial model calls behind a barrier. It deliberately cancels the first turn in ten bursts. Per-offer CSVs go to `checks/evidence`.

| Local sample | Accepted | Rejected | Completed | Cancelled | Peak model calls in flight | Wait P95 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Single slot (5575262) | 20 | 100 | 10 | 10 | 1 | 0.208 ms |
| Bounded scheduler | 80 | 40 | 70 | 10 | 2 | 6.864 ms |

Neither sample observed a misrouted event or unintended cancellation. Wait is measured from admission until the first simulated model call, including scheduling and history reads. Rejected turns have no wait sample. The new scheduler admits work the old implementation immediately refused, so their latency populations differ. These are local H2 and fixture measurements, independent of Ollama performance.

### Replay exact interleavings

The following JDK 21 commands run after `mvn package`. Pick an unused filename for each generation. For Unix shells, replace the classpath separator with `:`.

```powershell
java -cp "target/taskpilot.jar;target/test-classes" dev.taskpilot.ScheduleReplay --seed 20261220 --steps 240 --out target/turns.trace
java -cp "target/taskpilot.jar;target/test-classes" dev.taskpilot.ScheduleReplay --replay target/turns.trace
```

[ScheduleReplay](src/test/java/dev/taskpilot/ScheduleReplay.java) holds concurrent model calls behind individual gates. Four logical conversations use `submit A`, `disconnect C`, `cancel A 1` (zero-based queue position), `finish B` or `restart`. A fixed prefix exercises queue order, a dropped event reader and database reopen. Seeded events follow, then any remaining workers drain. The script includes those drain events. Replay checks the earliest eligible conversation, context, active slots, stream identities and durable history after each transition. On failure, stderr shows the prefix through the failing event. These gates reproduce event order, not OS thread timing.

## Approval workflow

Open **工单审批** to try a separate Spring AI tool path. Send `给 IT 建一张 demo-42 工单` and review the [proposal](assets/approval.png). Only a separate confirmation may send it. With reply loss enabled, use receipt lookup to reconcile the original operation. If no unique receipt is available, the operation pauses for review.

[GuardedWrite](src/main/java/dev/taskpilot/GuardedWrite.java) binds each operation to tenant, actor, task and step. [Ledger](src/main/java/dev/taskpilot/Ledger.java) uses a conditional database update to claim the write. Ticket records live in a separate simulated H2 service. Ticket status and history read current records. The other five ticket queries return labeled examples.

## Scope and source

This loopback application is designed for one local user. Conversations share an in-process knowledge index. Import only material suited to that boundary. Temporary mode discards the database on exit. Persistent mode uses `%LOCALAPPDATA%/TaskPilot` on Windows or `~/.taskpilot` elsewhere.

For an offline build, `python build.py` uses JDK 21 and 13 pinned runtime libraries from the local Maven cache. It produces `standalone/app/taskpilot.jar` and its adjacent `lib` directory. The optional checks in [checks](checks/agent_test.py) cover synthetic workloads.

TaskPilot grew out of studying the business-agent interface in JobClaw (求职派). This repository contains a standalone implementation of the runtime, tool registry, retrieval, UI and approval ledger. It excludes JobClaw source and course materials.

In direct tool mode, `D3|hours` reports a median of 12 hours and a P90 of 19 across three distinct values in the sample. The median averages the middle pair for even record counts. P90 uses the nearest rank (round 90% of the count up). Numerically equal values such as `1` and `1.00` count once toward the distinct total and keep their full weight in the distribution.
