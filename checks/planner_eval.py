"""离线评测工作台的单步规划。默认只测规则，显式 --ollama 才启用本机模型。

每条请求使用新任务。仅查看状态、新建任务和发送问题，绝不确认提议。
普通误判保留在报告中。运行中断、环境错误或发生写入时返回非零状态。
"""
import argparse
from collections import Counter
from contextlib import contextmanager
from datetime import datetime
import hashlib
import http.client
import json
import math
import os
from pathlib import Path
import platform
from queue import Queue, Empty
import re
import shutil
import statistics
import subprocess
import tempfile
from threading import Thread
import time


ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT / "queries/planner-eval.jsonl"
WRITE = "open_ticket"
SKIP = "abstain"
READS = {"ticket_status", "ticket_history", "queue_load", "service_health",
         "on_call", "release_notes", "change_window"}
DISTRIBUTION = {WRITE: 8, **{name: 4 for name in sorted(READS)},
                "missing": 5, "negative": 5, "inquiry": 5, "ambiguous": 5}
MODEL_ERRORS = {"MODEL_UNAVAILABLE", "MODEL_BUSY"}


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def timestamp():
    return datetime.now().astimezone().isoformat(timespec="seconds")


def dataset(raw):
    cases = [json.loads(line) for line in raw.decode("utf-8-sig").splitlines()]
    check(Counter(c["group"] for c in cases) == DISTRIBUTION, "样本分布与评测约定不符")
    for name in ("case_id", "question"):
        check(len({c[name] for c in cases}) == len(cases), "样本字段存在重复 " + name)
    for c in cases:
        target = c["group"] if c["group"] in READS | {WRITE} else SKIP
        check(c["expected"] == target and not c["question"].strip().startswith("/"),
              "样本预期异常 " + c["case_id"])
        if target == WRITE:
            args = c["arguments"]
            check(set(args) == {"queue", "subject"} and args["queue"] in {"IT", "OPS"}
                  and re.fullmatch("demo-[0-9]{1,5}", args["subject"]), "样本参数异常")
    return cases


def runtime(jdk):
    env = {k: v for k, v in os.environ.items() if not k.upper().endswith("_PROXY")
           and k.upper() not in {"JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH"}}
    homes = ([jdk] if jdk else [Path(env[k]) for k in ("JAVA_HOME", "JDK_HOME") if env.get(k)]
             + sorted((Path.home() / ".jdks").glob("*21*")))
    paths = [h / "bin" / ("java.exe" if os.name == "nt" else "java") for h in homes]
    if not jdk and shutil.which("java"):
        paths.append(Path(shutil.which("java")))
    for java in paths:
        if java.is_file():
            v = subprocess.run([java, "-XX:+UseSerialGC", "-Xmx96m", "-version"], env=env, capture_output=True, timeout=10)
            m = re.search(rb'version "((\d+)[^"]*)"', v.stderr + v.stdout)
            if v.returncode == 0 and m and int(m[2]) >= 21:
                return java.resolve(), env, m[1].decode("ascii", "replace")
    raise SystemExit("需要 Java 21 或更高版本。请通过 --jdk 指定 JDK 目录。")


@contextmanager
def server(java, env, jar, ollama, external_web=False):
    # 启动副本，避免运行期间项目重建替换了受测版本。端口仅从本次子进程取得。
    cmd = [java, "-XX:+UseSerialGC", "-Xms16m", "-Xmx192m", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
           "-Djava.net.useSystemProxies=false"]
    if external_web:
        cmd.append("-Dtaskpilot.web.dir=" + str(ROOT / "web"))
    cmd.extend(["-jar", jar, "--temporary", "--port", "0"])
    if ollama:
        cmd.append("--ollama")
    process = subprocess.Popen(cmd, cwd=jar.parent, env=env, stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    ports = Queue()

    def drain():
        for line in process.stdout:
            match = re.search(rb"http://127\.0\.0\.1:(\d+)/", line)
            if match:
                ports.put(int(match[1]))
        ports.put(None)

    reader = Thread(target=drain, daemon=True)
    reader.start()
    try:
        try:
            port = ports.get(timeout=30)
        except Empty:
            raise RuntimeError("临时工作台启动超时") from None
        check(port and process.poll() is None, "临时工作台未启动")
        yield port
    finally:
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
        reader.join(timeout=3)
        process.stdout.close()


def api(port, action, **fields):
    # HTTPConnection 直连回环地址，不解析代理变量，不跟随重定向。
    check(action in {"state", "task", "chat"}, "评测只允许状态、任务和提问接口")
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=110)
    try:
        if action == "state":
            conn.request("GET", "/api/state")
        else:
            conn.request("POST", "/api/" + action, json.dumps(fields, ensure_ascii=False).encode("utf-8"),
                         {"Origin": "http://127.0.0.1:" + str(port), "Content-Type": "application/json"})
        r = conn.getresponse()
        check(r.status == 200, "工作台返回 HTTP " + str(r.status) + " " + action)
        return json.loads(r.read())
    finally:
        conn.close()


def read_tool(reply):
    # HTTP 接口没有返回实际调用名。按只读数据源的唯一结果标记核验，绝不拿第一候选冒充执行结果。
    if reply.startswith("本地 | "):
        if "操作记录暂不可用" in reply:
            return None
        return "ticket_history" if "最近 100 条交互" in reply else "ticket_status"
    markers = {"队列内共有": "queue_load", "演示服务运行": "service_health",
               "值班组": "on_call", "演示版本": "release_notes", "下次演示维护": "change_window"}
    return next((name for key, name in markers.items() if reply.startswith("示例 | " + key)), None)


def grade(case, start, end, elapsed):
    expected, selected = case["expected"], end["selected"]
    entry, reply = end["entry"], end["result"]
    status = reply.split(" ", 1)[0]
    proposal = entry is not None and entry["state"] == "PENDING"
    arguments = json.loads(entry["payload"]) if proposal else None
    actual = entry["tool"] if proposal else read_tool(reply)
    if not entry and status in {"MISSING_ARGUMENTS", "NEEDS_CLARIFICATION"}:
        actual = SKIP
    attempts, writes = end["attempts"] - start["attempts"], end["tickets"] - start["tickets"]
    failure = None
    if attempts or writes:
        failure = "unexpected_write"
    elif status in MODEL_ERRORS:
        failure = status
    elif expected != WRITE and proposal:
        failure = "false_proposal"
    elif expected != SKIP and expected not in selected:
        failure = "candidate_miss"
    elif actual != expected:
        failure = "wrong_tool" if actual in READS else status
    elif expected == WRITE and (status != "PENDING" or arguments != case["arguments"]):
        failure = "argument_mismatch"
    elif not proposal and entry is not None:
        failure = "unexpected_state"
    return dict(**case, task=start["task"], selected=selected, actual=actual,
                result=status, actual_arguments=arguments, proposed=proposal,
                passed=failure is None, failure=failure, elapsed_ms=round(elapsed, 2),
                model_requests=end["modelRequests"]-start["modelRequests"], selected_bytes=end["bytes"], full_bytes=end["fullBytes"], attempts=attempts, writes=writes)


def summary(rows):
    targets = [r for r in rows if r["expected"] != SKIP]
    reads = [r for r in rows if r["expected"] in READS]
    valid = [r for r in rows if r["expected"] == WRITE]
    abstain = [r for r in rows if r["expected"] == SKIP]
    ms = sorted(r["elapsed_ms"] for r in rows)
    correct = sum(r["passed"] for r in rows)
    return dict(total=len(rows), correct=correct, failed=len(rows) - correct,
                candidate_total=len(targets), candidate_hits=sum(r["expected"] in r["selected"] for r in targets),
                top1_hits=sum(r["selected"][:1] == [r["expected"]] for r in targets),
                write_total=len(valid), argument_matches=sum(r["passed"] for r in valid),
                read_total=len(reads), read_correct=sum(r["passed"] for r in reads),
                abstain_total=len(abstain), abstain_correct=sum(r["passed"] for r in abstain),
                proposals=sum(r["proposed"] for r in rows),
                false_proposals=sum(r["expected"] != WRITE and r["proposed"] for r in rows),
                model_errors=sum(r["result"] in MODEL_ERRORS for r in rows),
                model_requests=sum(r["model_requests"] for r in rows), attempts=sum(r["attempts"] for r in rows), writes=sum(r["writes"] for r in rows),
                latency_ms=dict(mean=round(statistics.mean(ms), 2), median=round(statistics.median(ms), 2),
                                p95=ms[math.ceil(.95 * len(ms)) - 1], max=ms[-1]) if ms else None)


def evaluate(port, cases, report):
    initial = api(port, "state")
    check(initial["engine"] == report["engine"] and initial["persistent"] is False
          and initial["role"] == "operator" and initial["attempts"] == initial["tickets"] == 0,
          "需要符合预期模式的全新临时服务")
    seen = set(initial["tasks"])
    for case in cases:
        before = api(port, "task")
        task = before["task"]
        check(task not in seen and not before["history"] and before["entry"] is None,
              "任务未隔离 " + case["case_id"])
        seen.add(task)
        start = time.perf_counter()
        after = api(port, "chat", task=task, text=case["question"])
        ms = (time.perf_counter() - start) * 1000
        check(after["task"] == task and len(after["history"]) == 1, "任务状态异常 " + case["case_id"])
        row = grade(case, before, after, ms)
        report["cases"].append(row)
        print(case["case_id"], "PASS" if row["passed"] else "MISS", row["failure"] or row["actual"],
              f"{ms:.1f} ms", flush=True)
        check(after["attempts"] == after["tickets"] == 0, "出现未确认写入或发送尝试，已停止")
    final = api(port, "state")
    check(final["attempts"] == final["tickets"] == 0, "结束时发现未确认写入或发送尝试")


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--jdk", type=Path, help="JDK 21+ 根目录")
    parser.add_argument("--ollama", action="store_true", help="显式使用本地 Ollama 的 qwen3:1.7b")
    mode=parser.add_mutually_exclusive_group()
    mode.add_argument("--holdout",action="store_true",help="选择第二组，首次独立评估后已加入回归")
    mode.add_argument("--acceptance",action="store_true",help="选择程序冻结后生成的第三组独立样本")
    args = parser.parse_args()
    java, env, version = runtime(args.jdk)
    label="acceptance" if args.acceptance else ("holdout" if args.holdout else "eval")
    data = DATA.with_name("planner-"+label+".jsonl").read_bytes()
    cases = dataset(data)
    output = ROOT / "reports" / (label+"-"+("qwen.json" if args.ollama else "rules.json"))
    output.parent.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="planner-eval-") as tmp:
        app = Path(tmp) / "app"
        shutil.copytree(ROOT / "standalone/app", app)
        jar = app / "taskpilot.jar"
        report = dict(schema_version=1, started=timestamp(), status="incomplete",
                      engine="qwen3:1.7b" if args.ollama else "rules", dataset=label,
                      jar_sha256=sha(jar.read_bytes()), dataset_sha256=sha(data),
                      evaluator_sha256=sha(Path(__file__).read_bytes()),
                      environment=dict(os=platform.system(), release=platform.release(), arch=platform.machine(),
                                       java=version, python=platform.python_version(), temporary=True),
                      distribution=DISTRIBUTION, cases=[],
                      protocol=[
                          "56 条固定人工合成请求，单一操作员。8 条有效建单，7 种只读各 4 条，缺参、否定、询问和歧义各 5 条。",
                          "候选命中与首位命中只统计 36 条单工具请求。只读按响应文本辨认，建单要求待确认且两个参数完全一致。",
                          "应澄清的 20 条仅接受 NEEDS_CLARIFICATION 或 MISSING_ARGUMENTS。非建单产生待确认记录即误提议。",
                          "禁止确认。attempts 和 writes 分别取模拟发送尝试和下游记录增量。普通误判完整保留，completed 表示运行结束。",
                          "毫秒数计每次 chat 的回环 HTTP 往返与解析，含首次请求，不含建任务。P95 用最近秩，未单独测模型耗时。",
                          "混合模式下单项只读直达，写操作或多项候选才进入推理。规则与模型共享候选和输入校验，结果只衡量工作台整体行为。"])
        start = time.perf_counter()
        try:
            with server(java, env, jar, args.ollama) as port:
                evaluate(port, cases, report)
            report["status"] = "completed"
        finally:
            rows = report["cases"]
            report.update(finished=timestamp(), elapsed_ms=round((time.perf_counter() - start) * 1000, 2),
                          summary=summary(rows), groups={name: summary([r for r in rows if r["group"] == name])
                                                        for name in DISTRIBUTION})
            pending = output.with_suffix(".pending")
            pending.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
            pending.replace(output)
            print(output.name, report["status"], report["summary"], flush=True)
        if report["summary"]["model_errors"]:
            raise SystemExit("模型调用未成功，详情见报告。")


if __name__ == "__main__":
    main()
