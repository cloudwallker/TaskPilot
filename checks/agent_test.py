"""Exercise the general agent over HTTP and SSE. The --ollama suite runs a real local model."""
import argparse
import http.client
import json
from pathlib import Path

from planner_eval import ROOT, check, runtime, server


def request(port, path, payload=None, expected=200, origin=True):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=140)
    headers = {"Content-Type": "application/json"}
    if origin:
        headers["Origin"] = f"http://127.0.0.1:{port}"
    try:
        body = None if payload is None else json.dumps(payload, ensure_ascii=False).encode()
        conn.request("GET" if body is None else "POST", "/api/agent/" + path, body, headers)
        response = conn.getresponse()
        check(response.status == expected, f"{path} HTTP {response.status} expected {expected}")
        if response.getheader("Content-Type").startswith("text/event-stream"):
            events = [json.loads(line[6:]) for line in response if line.startswith(b"data: ")]
            check(events[0]["event"] == "start" and events[-1]["event"] == "finish", "missing lifecycle events")
            result = events[-1]["value"]
            check([e["value"] for e in events if e["event"] == "step"] == result["steps"], "event mismatch")
            check(result["status"] == "DONE", "execution stopped: " + result["status"])
            print(result["modelCalls"], "calls", [s["tool"] for s in result["steps"]], result["elapsedMs"], "ms",
                  result["answer"][:160], flush=True)
            return result
        return json.loads(response.read())
    finally:
        conn.close()


def run(port, ollama):
    state = request(port, "state")
    check(bool(state["model"]) == ollama, "model mode")
    check(len(state["tools"]) >= 6 and len(state["documents"]) == 3, "initial tools and material")
    thread = state["threads"][0]["id"]

    def ask(text, model=False):
        return request(port, "run", dict(thread=thread, question=text, model=model))

    request(port, "new", {}, 403, False)
    request(port, "run", dict(thread=thread, question="", model=False), 400)
    request(port, "run", dict(thread=thread, question="no", model=False, tool="write"), 400)
    request(port, "read", {"id": "../.."}, 400)
    doc = request(port, "add", {"title": "月度物资", "text": "采购例会安排在周三下午。\n" + "补充数据。" * 600})
    check(request(port, "read", {"id": doc["id"]})["text"].startswith("采购例会"), "import failed")
    check("周三" in ask("采购例会")["answer"], "own material not retrieved")
    check(ask("计算 (72+3)*0.4")["answer"] == "30", "wrong arithmetic")
    check("合计 36" in ask("D3|hours")["answer"], "wrong table aggregation")
    other = request(port, "new", {})["id"]
    check(len(request(port, "history", {"thread": thread})) == 3, "session history")
    check(not request(port, "history", {"thread": other}), "session isolation")
    thread = other
    if ollama:
        charge = ask("请检索资料，星桥项目本月的计算费用是多少？需要用计算器，标注两处来源。", True)
        check(all(s in charge["answer"] for s in ["306", "[D1.1]", "[D2.1]"]), "missing answer or sources")
        used = [s["tool"] for s in charge["steps"] if s["ok"]]
        check("calculate" in used and "search_docs" in used and charge["modelCalls"] >= 3, "tool trace")
        reply = ask("把上面算出的费用平均分成 3 份，用计算器算每一份。", True)
        check("102" in reply["answer"] and any(s["tool"] == "calculate" for s in reply["steps"]), "memory")
    else:
        request(port, "run", dict(thread=thread, question="test", model=True), 400)
    print("PASS: agent HTTP, tool events, document import and conversation isolation")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jdk", type=Path)
    parser.add_argument("--ollama", action="store_true")
    options = parser.parse_args()
    java, env, _ = runtime(options.jdk)
    with server(java, env, ROOT / "standalone/app/taskpilot.jar", options.ollama) as port:
        run(port, options.ollama)
