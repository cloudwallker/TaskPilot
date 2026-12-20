"""Run local HTTP and process-failure probes against packaged TaskPilot classes."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, ExitStack
from http.client import HTTPConnection
import json
import os
from pathlib import Path
from queue import Queue
import re
import socket
import subprocess
import tempfile
from threading import Thread
from time import monotonic, sleep

ROOT = Path(__file__).resolve().parents[1]


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


class Client:
    def __init__(self, port, process, lines):
        self.port, self.process, self.lines = port, process, lines

    @contextmanager
    def post(self, endpoint, payload, expected=200):
        http = HTTPConnection("127.0.0.1", self.port, timeout=12)
        try:
            http.request("POST", "/api/agent/" + endpoint, json.dumps(payload),
                         {"Origin": f"http://127.0.0.1:{self.port}", "Content-Type": "application/json"})
            response = http.getresponse()
            check(response.status == expected, f"{endpoint} expected {expected}, got {response.status}")
            yield response
        finally:
            http.close()

    def request(self, route, expected=200, **body):
        with self.post(route, body, expected) as response:
            return json.load(response)

    def history(self):
        return self.request("history", thread="inbox")

    def completed(self, n):
        until = monotonic() + 8
        while monotonic() < until:
            records = self.history()
            if len(records) == n and all(m["result"]["status"] == "DONE" for m in records):
                return records
            sleep(.02)
        raise TimeoutError("missing final result")

    def release(self):
        self.process.stdin.write(b"\n")
        self.process.stdin.flush()


@contextmanager
def fixture(repo, mode="--demo", folder=None):
    cls = "RecoveryDemo" if folder else "ConversationTest"
    paths = [repo/"target/taskpilot.jar", repo/"target/test-classes"]
    check(all(p.exists() for p in paths), "Run mvn package in both checkouts first")
    args = ["java", "-XX:ActiveProcessorCount=2", "-Xmx192m", "-cp", os.pathsep.join(map(str, paths)),
            "dev.taskpilot." + cls, mode]
    if folder:
        args.append(str(folder))
    p = subprocess.Popen(args, cwd=repo, stdout=subprocess.PIPE, stdin=subprocess.PIPE,
                         stderr=subprocess.STDOUT,
                         creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    lines = Queue()

    def read():
        for line in p.stdout:
            lines.put(line)
        lines.put(b"")

    thread = Thread(target=read, daemon=True)
    thread.start()
    port = None
    try:
        match = None
        for _ in range(12):
            line = lines.get(timeout=25)
            match = re.search(rb"http://127\.0\.0\.1:(\d+)/", line)
            if match or not line:
                break
        check(match, "fixture did not report a loopback port")
        port = int(match[1])
        yield Client(port, p, lines)
    finally:
        if mode == "--hold":
            check(p.poll() is None, "fixture stopped before forced termination")
            p.kill()
        p.stdin.close()
        try:
            p.wait(timeout=10)
        except subprocess.TimeoutExpired:
            p.kill()
            p.wait()
            raise
        thread.join(timeout=3)
        p.stdout.close()
        check((p.returncode != 0) == (mode == "--hold"), "unexpected fixture exit")
        if port:
            with socket.socket() as sock:
                sock.settimeout(.5)
                check(sock.connect_ex(("127.0.0.1", port)) != 0, "fixture port still open")


def lost_replies(repo, keyed):
    records = []
    with fixture(repo) as c:
        for i in range(12):
            payload = dict(thread="inbox", question=f"{20+i}+2", model=True)
            if keyed:
                payload["requestId"] = f"calculation-{i}"
            with c.post("submit" if keyed else "run", payload):
                pass  # Connection closed after headers. No application frame read.
            if keyed:
                recovered = c.request("submit", **payload)
                check(recovered["replayed"], "second POST was not an idempotent lookup")
                check(c.request("lookup", thread="inbox", requestId=payload["requestId"]) == recovered,
                      "request lookup differs from replay")
            else:
                with c.post("run", payload):
                    pass
            if i == 0:
                c.release()
            n = 1 if keyed else 2
            batch = c.completed((i+1)*n)[-n:]
            check(all(item["result"]["answer"] == str(22+i) for item in batch), "wrong result")
            check(len(set(r["id"] for r in batch)) == n, "duplicate run identity")
            records.append(dict(question=payload["question"], runs=len(batch),
                                model_calls=sum(r["result"]["modelCalls"] for r in batch),
                                calculations=sum(len(r["result"]["steps"]) for r in batch)))
    totals = {field: sum(r[field] for r in records) for field in ["runs", "model_calls", "calculations"]}
    count = 12 if keyed else 24
    check(totals == dict(runs=count, model_calls=2*count, calculations=count), "unexpected effect counts")
    return dict(posts=24, logical_questions=12, **totals, records=records)


def read_event(response, seq, run_id):
    line = response.readline()
    while line.startswith(b":"):
        check(response.readline() == b"\n", "broken heartbeat")
        line = response.readline()
    check(line.strip() == f"id: {seq}".encode(), f"expected frame {seq}, got {line[:32]!r}")
    event = response.readline().decode().strip()
    data = response.readline()
    check(data.startswith(b"data: ") and response.readline() == b"\n", "broken frame")
    parsed = json.loads(data[6:])
    check((parsed["seq"], parsed["id"], parsed["thread"]) == (seq, run_id, "inbox")
          and event == "event: " + parsed["event"], "wrong stream identity")
    return parsed


def listeners():
    with fixture(ROOT) as c, ExitStack() as streams:
        accepted = c.request("submit", thread="inbox", question="9+5", model=True, requestId="hold")
        args = dict(thread="inbox", id=accepted["id"])
        readers = [streams.enter_context(c.post("events", args)) for _ in range(16)]
        for r in readers:
            check(read_event(r, 1, args["id"])["event"] == "start", "missing start")
            check(read_event(r, 2, args["id"])["event"] == "running", "missing running")
        c.request("events", 429, **args)
        check(c.request("cancel", **args)["cancelled"], "reader starvation")
        for r in readers:
            check(read_event(r, 3, args["id"])["value"]["status"] == "CANCELLED" and not r.read(),
                  "cancel not delivered")
        c.request("events", 409, **args, after=4)
        c.request("events", 400, **args, after=-1)
        c.request("events", 400, **args, after=0.0)
        c.request("events", 404, thread="another", id=args["id"])
        c.request("submit", 409, thread="inbox", question="9+6", model=True, requestId="hold")
        with c.post("events", dict(args, after=3)) as done:
            check(not done.read(), "repeated terminal")
    return dict(listeners=16, excess_http=429, cancellations_delivered=16)


def restart():
    with tempfile.TemporaryDirectory(prefix="pilot-crash-") as directory:
        with fixture(ROOT, "--hold", directory) as first:
            original = first.request("submit", thread="inbox", question="星桥项目本月费用是多少？",
                                     model=True, requestId="original")
            args = dict(thread="inbox", id=original["id"])
            with first.post("events", args) as stream:
                prefix = [read_event(stream, n, args["id"]) for n in (1, 2, 3)]
            check(prefix[-1]["value"]["tool"] == "search_docs", "search not checkpointed")
            # The model has already requested its second decision. Kill this JVM without hooks.
            check(any(first.lines.get(timeout=10).strip() == b"CHECKPOINT" for _ in range(2)), "wrong kill point")
        with fixture(ROOT, "--continue", directory) as c:
            parent = c.history()[0]
            check(parent["result"]["status"] == "INTERRUPTED" and parent["resumable"], "no resume")
            with c.post("events", dict(args, after=3)) as stream:
                tail = read_event(stream, 4, args["id"])
                check(tail["value"]["status"] == "INTERRUPTED" and not stream.read(), "broken cursor")
            with c.post("events", args) as stream:
                check(prefix+[tail] == [read_event(stream, n, args["id"]) for n in range(1, 5)],
                      "replayed prefix changed")
            with ThreadPoolExecutor(8) as workers:
                replies = list(workers.map(lambda _: c.request("resume", **args, requestId="resume"), range(8)))
            child_id = replies[0]["id"]
            check(len({r["id"] for r in replies}) == 1 and sum(not r["replayed"] for r in replies) == 1,
                  "resume race")
            c.request("resume", 409, **args, requestId="competing")
            with c.post("events", dict(thread="inbox", id=child_id, after=3)) as stream:
                step = read_event(stream, 4, child_id)
                result = read_event(stream, 5, child_id)["value"]
                check(step["value"]["tool"] == "calculate" and not stream.read(), "changed suffix")
            history = c.history()
            check(len(history) == 2 and history[0]["resumedBy"] == child_id and
                  history[1]["resumedFrom"] == args["id"] and history[1]["reusedSteps"] == 1, "missing lineage")
            check(result["status"] == "DONE" and "306" in result["answer"] and result["references"]
                  and result["steps"][0] == prefix[-1]["value"], "missing evidence")
            check(result["modelCalls"] == 3 and result["inputTokens"] == 96, "committed accounting lost")
        with fixture(ROOT, "--continue", directory) as c:
            check(c.request("resume", **args, requestId="resume")["id"] == child_id
                  and len(c.history()) == 2, "lost receipt on second restart")
    return dict(
        killed_after="search_docs", parent_events=4, resume_requests=8, child_runs=1,
        reused_steps=1, new_tools=["calculate"], answer=result["answer"],
        committed_model_decisions=result["modelCalls"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", type=Path, help="older checkout containing packaged ConversationTest")
    parser.add_argument("--output", type=Path, default=ROOT/"checks/evidence/recovery.json")
    args = parser.parse_args()
    evidence = {}
    if args.baseline:
        evidence["legacy"] = lost_replies(args.baseline.resolve(), False)
    evidence["keyed"] = lost_replies(ROOT, True)
    evidence["listeners"] = listeners()
    evidence["restart"] = restart()
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(evidence, indent=2, ensure_ascii=False)+"\n", encoding="utf8")
    print(json.dumps({k: {a: b for a, b in v.items() if a != "records"} for k, v in evidence.items()},
                     ensure_ascii=False))


if __name__ == "__main__":
    main()
