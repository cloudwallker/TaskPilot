# TaskPilot

An approval-driven workflow agent for internal service tickets.

**Turn a request into a reviewable proposal. If the response disappears after submission, recover the original receipt without sending a second ticket.**

English | [中文](README_ZH.md) · [Quick start](#quick-start) · [Execution model](#execution-model) · [Verification](#verification)

![TaskPilot showing a ticket proposal, selected tool and zero writes](assets/approval.png)

The approval card shows the queue and subject. The inspector shows which tools were available and how many writes reached the ticket service.

## Quick start

Use JDK 21 and Maven 3.9. The first build downloads dependencies.

```sh
mvn package
java -jar target/taskpilot.jar --temporary --port 0
```

Open the loopback URL printed in the terminal. The JAR includes the web UI. The interface and example requests are in Chinese.

1. Send `给 IT 建一张 demo-42 工单`. Check that the write count stays at zero.
2. Leave simulated reply loss enabled. Confirm once. The ledger enters `UNKNOWN` while the ticket count becomes one.
3. Use the receipt lookup action. It should recover `T-1` in a fresh database. Repeat the lookup or refresh and verify that the count stays at one.

## Execution model

| Component | Responsibility |
| --- | --- |
| [ToolCatalog](src/main/java/dev/taskpilot/ToolCatalog.java) | Filters by permission and ranks up to two definitions within a 640-byte UTF-8 JSON budget. |
| [AgentPlanner](src/main/java/dev/taskpilot/AgentPlanner.java) | Checks one proposed call against allowed tools and explicit queue and subject values. |
| [GuardedWrite](src/main/java/dev/taskpilot/GuardedWrite.java) | Binds the approved payload to a tenant, actor, task and step. An atomic state transition claims the write. |
| [Ledger](src/main/java/dev/taskpilot/Ledger.java) | Stores operation state in H2. The simulated ticket service has a separate database. |

The model can propose a ticket. A separate user action approves it. An interrupted send triggers a lookup by operation ID and payload. If a unique receipt cannot be established, the operation pauses for review. This deliberately trades automatic retries for fewer duplicate writes.

## Verification

```sh
python checks/package_test.py
python build.py --test
python checks/planner_eval.py --acceptance
python checks/durability.py
```

The first check moves a copy of the Maven JAR into an empty directory. The Python build uses JDK 21 and verifies 13 runtime dependencies against [the checksum list](standalone/dependencies.sha256) in the local Maven cache. It produces `standalone/app/taskpilot.jar` and its adjacent `lib` directory. Use Python 3.9+ and set `JAVA_HOME` to the JDK.

The Java suites exercise permission changes, 12 concurrent confirmations, interrupted processes and 111 routing cases. The evaluator uses three fixed sets of 56 synthetic prompts. Run it without flags, with `--holdout`, and with `--acceptance`. Inspect the success counts in `reports/`. The evaluator never approves proposals. Optional UI checks use `python checks/browser_test.py` with Playwright and Chromium installed.

## Operating modes

The default planner uses rules. Add `--ollama` to use an installed local `qwen3:1.7b` for writes and multi-candidate decisions. Single read candidates run directly. Ticket status and history query the active task. Five other read tools return labeled examples.

Use `--temporary` for an in-memory session. Persistent mode stores H2 files under `%LOCALAPPDATA%/TaskPilot` on Windows or `~/.taskpilot` elsewhere. Role switches simulate one user's permissions across all tabs. Keep the server on loopback and enter only synthetic data.

## Background

TaskPilot grew out of studying the business-agent interface in JobClaw (求职派). Its standalone Java runtime, approval ledger, simulated connector, UI and regression suites are maintained here. JobClaw source code and course materials are excluded.
