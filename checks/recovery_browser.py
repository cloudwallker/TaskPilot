"""Exercise the real workbench against isolated local services after mvn package."""
import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import queue
import re
import subprocess
import tempfile
import threading

from playwright.sync_api import expect, sync_playwright

from browser_test import ENV, HIDDEN, REPORT, ROOT, java_runtime, require
from conversation_browser import fixture


@contextmanager
def recovery(java, mode, data=None):
    """Only the child process and test-owned database participate in these restarts."""
    if mode == "tools":
        command = [java, "-Dtaskpilot.web.dir=web", "-Dtaskpilot.data.dir=" + str(data),
                   "-jar", "target/taskpilot.jar", "--port", "0"]
    else:
        command = [java, "-cp", os.pathsep.join(["target/taskpilot.jar", "target/test-classes"]),
                   "dev.taskpilot.RecoveryDemo", mode]
        if data:
            command.append(str(data))
    proc = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, cwd=ROOT, env=ENV, creationflags=HIDDEN)
    origins = queue.Queue()

    def read_origin():
        for line in proc.stdout:
            found = re.search(rb"http://127\.0\.0\.1:\d+/", line)
            if found:
                origins.put(found.group().decode("ascii"))
        origins.put(None)

    threading.Thread(target=read_origin, daemon=True).start()
    try:
        origin = origins.get(timeout=25)
        require(origin, "Unable to start test service. Build the Maven package first.")
        yield origin
    finally:
        if proc.poll() is None:
            if mode in ("--hold", "tools"):
                proc.kill()
            else:
                proc.stdin.close()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()


@contextmanager
def workbench(browser, origin, mobile=False):
    viewport = dict(width=390, height=844) if mobile else dict(width=1440, height=900)
    context = browser.new_context(viewport=viewport, locale="zh-CN", service_workers="block")
    context.route("**/*", lambda r: r.continue_() if r.request.url.startswith(origin) else r.abort())
    page = context.new_page()
    errors = []
    page.on("pageerror", lambda error: errors.append(str(error)))
    try:
        page.goto(origin)
        expect(page.locator("#compose")).to_be_enabled()
        yield page
        require(page.evaluate("document.documentElement.scrollWidth<=innerWidth && "
                              "document.body.scrollWidth<=innerWidth"), "horizontal overflow")
        require(not errors, str(errors))
    finally:
        context.close()


def post(page, path, **data):
    response = page.request.post(page.url + "api/agent/" + path, data=json.dumps(data),
                                 headers={"Origin": page.url.rstrip("/"), "Content-Type": "application/json"})
    require(response.ok, f"{path} failed ({response.status})")
    return response.json()


def history(page):
    return post(page, "history", thread="inbox")


def send(page, question):
    page.locator("#compose").fill(question)
    page.locator("#go").click()


def storage(page):
    return page.evaluate("JSON.stringify([localStorage,sessionStorage])")


def drop_reply(page, path):
    """Drop the HTTP acknowledgement only after upstream has committed."""
    data = []

    def commit(route):
        response = route.fetch()
        require(response.ok, f"unexpected {response.status} before lost acknowledgement")
        data.append((route.request.post_data_json, response.json()))
        route.abort("connectionreset")

    page.route("**/api/agent/" + path, commit, times=1)
    return data


def receipts(browser, java):
    with fixture(java) as (origin, release), workbench(browser, origin) as p:
        # First request: lose the reply, look up the same key, never submit a second question.
        submits, lookups = [], []
        p.on("request", lambda r: submits.append(r.post_data_json) if r.url.endswith("/submit") else None)
        p.on("request", lambda r: lookups.append(r.post_data_json) if r.url.endswith("/lookup") else None)
        lost = drop_reply(p, "submit")
        send(p, "10+1")
        expect(p.locator(".pending")).to_contain_text("正在处理")
        expect(p.locator("#outbox")).to_be_hidden()
        first = history(p)
        require(len(first) == len(submits) == len(lookups) == 1 and first[0]["id"] == lost[0][1]["id"]
                and first[0]["requestId"] == lookups[0]["requestId"], "lookup lost the original task")

        # Second request: neither submission nor lookup returns a usable response.
        lost = drop_reply(p, "submit")
        p.route("**/api/agent/lookup", lambda r: r.abort("connectionreset"), times=1)
        send(p, "20+2")
        expect(p.locator("#outbox")).to_contain_text("原编号重试")
        pending = json.loads(p.evaluate("sessionStorage.getItem('taskpilot.outbox')"))
        require(pending == [{"thread": "inbox", "requestId": lost[0][0]["requestId"]}],
                "browser should only keep the request identity")
        require("20+2" not in storage(p) and "10+1" not in storage(p), "prompt stored in browser")
        p.locator("#compose").fill("99+1")
        expect(p.locator("#go")).to_be_disabled()
        # The lane is already full. Retrying the same key must still retrieve this run.
        with p.expect_response("**/api/agent/submit") as ack:
            p.get_by_role("button", name="原编号重试").click()
        require(ack.value.status == 200 and ack.value.json()["replayed"], "retry was not recognized")
        expect(p.locator("#outbox")).to_be_hidden()
        expect(p.locator(".pending")).to_have_count(2)
        expect(p.locator("#compose")).to_have_value("99+1")
        require(len(submits) == 3 and submits[-2] == submits[-1], "retry changed the payload")
        require(len(history(p)) == 2 and not p.evaluate("sessionStorage.getItem('taskpilot.outbox')"),
                "duplicate or stale request")
        release()
        expect(p.locator(".answer")).to_have_text(["11", "22"])
        require(sum(r["result"]["modelCalls"] for r in history(p)) == 4, "unexpected extra model work")

    # An explicit page reload loses the draft but can still resolve an unknown acknowledgement.
    with fixture(java) as (origin, release), workbench(browser, origin, True) as p:
        lost = drop_reply(p, "submit")
        p.route("**/api/agent/lookup", lambda r: r.abort("connectionreset"), times=1)
        send(p, "30+3")
        expect(p.locator("#outbox")).to_contain_text("原编号重试")
        with p.expect_response("**/api/agent/lookup") as lookup:
            p.reload()
        require(lookup.value.json()["id"] == lost[0][1]["id"], "refresh did not recover original ID")
        expect(p.locator("#outbox")).to_be_hidden()
        expect(p.locator("#compose")).to_be_empty()
        release()
        expect(p.locator(".answer")).to_have_text("33")
        require(len(history(p)) == 1, "reload triggered another task")
    print("PASS lost acknowledgements, manual retry under load, tab reload, browser storage")


def absent_and_busy(browser, java):
    with fixture(java) as (origin, _), workbench(browser, origin, True) as p:
        p.route("**/api/agent/submit", lambda r: r.abort("connectionreset"), times=1)
        send(p, "50+5")
        expect(p.locator("#outbox")).to_contain_text("暂未查到原请求")
        original = p.evaluate("sessionStorage.getItem('taskpilot.outbox')")
        with p.expect_response("**/api/agent/lookup") as lookup:
            p.reload()
        require(lookup.value.status == 404, "unknown request unexpectedly existed")
        expect(p.locator("#outbox")).to_contain_text("无法直接重发")
        expect(p.get_by_role("button", name="原编号重试")).to_have_count(0)
        expect(p.locator("#compose")).to_be_empty()
        p.once("dialog", lambda dialog: dialog.dismiss())
        p.get_by_role("button", name="放弃核对").click()
        require(original == p.evaluate("sessionStorage.getItem('taskpilot.outbox')"),
                "declining to forget an unknown request lost the key")
        p.once("dialog", lambda dialog: dialog.accept())
        p.get_by_role("button", name="放弃核对").click()
        expect(p.locator("#outbox")).to_be_hidden()
        require(not history(p) and not p.evaluate("sessionStorage.getItem('taskpilot.outbox')"),
                "forgetting the receipt created work or left a stale key")

    with fixture(java) as (origin, release), workbench(browser, origin) as p:
        # If the original request never reached the server, a lookup is allowed to miss.
        p.route("**/api/agent/submit", lambda r: r.abort("connectionreset"), times=1)
        send(p, "19+4")
        expect(p.locator("#outbox")).to_contain_text("暂未查到原请求")
        require(not history(p), "missing lookup silently launched work")
        key = json.loads(p.evaluate("sessionStorage.getItem('taskpilot.outbox')"))[0]["requestId"]
        p.get_by_role("button", name="原编号重试").click()
        expect(p.locator(".pending")).to_contain_text("正在处理")
        require(history(p)[0]["requestId"] == key, "retry changed key after a 404")

        # Fill the other three positions without changing the selected conversation.
        for i in range(3):
            lane = post(p, "new")["id"]
            post(p, "submit", thread=lane, question="1+1", requestId="extra", model=True)
        with p.expect_response("**/api/agent/submit") as ack:
            send(p, "30+3")
        require(ack.value.status == 429, "overload not reported")
        expect(p.locator("#compose")).to_have_value("30+3")
        expect(p.locator("#outbox")).to_be_hidden()
        require(len(history(p)) == 1, "rejection entered history")
        release()
        expect(p.locator(".answer")).to_have_text("23")
    print("PASS lookup miss, explicit same-key retry, capacity rejection and draft restoration")


# Test-only network adapter. Forward real frames until 'running', then provide a
# truncated frame or a corrupt envelope. No synthetic result should be displayed.
CUT_STREAM = r"""fault=>{
  const original=window.fetch;
  let once=true;
  window.fetch=async(url, options)=>{
    const response=await original(url, options);
    if(!once || !url.endsWith('/events')) return response;
    once=false;
    const reader=response.body.pipeThrough(new TextDecoderStream()).getReader();
    let data='';
    while(!data.includes('event: running') || !data.endsWith('\n\n')) {
      const chunk=await reader.read();
      if(chunk.done) throw Error('missing controlled running event');
      data+=chunk.value;
    }
    await reader.cancel();
    if(fault==='silent') {
      // A network path that stops delivering bytes without a close or error.
      return new Response(new ReadableStream({start(controller) {
        controller.enqueue(new TextEncoder().encode(data));
        options.signal.addEventListener('abort',()=>controller.error(options.signal.reason));
      }}), {headers:{'Content-Type':'text/event-stream'}});
    }
    const row=JSON.parse(data.split('\n').find(s=>s.startsWith('data: ')).slice(6));
    const seq=fault==='gap'?4:3;
    const forged={id:row.id,thread:fault==='foreign'?'other':row.thread,event:'finish',seq,
      value:{answer:'WRONG TASK',steps:[],status:'DONE'}};
    const extra='id: '+seq+'\nevent: finish\ndata: '+JSON.stringify(forged);
    return new Response(data+extra+(fault==='partial'?'':'\n\n'),
      {headers:{'Content-Type':'text/event-stream'}});
  };
}"""


def cursor(browser, java):
    for fault in ("partial", "foreign", "gap", "silent"):
        with fixture(java) as (origin, release), workbench(browser, origin) as p:
            p.evaluate(CUT_STREAM, fault)
            calls = []
            p.on("request", lambda r: calls.append(r.post_data_json)
                 if r.url.endswith("/api/agent/events") else None)
            with p.expect_request(lambda r: r.url.endswith("/events") and r.post_data_json["after"] == 2,
                                  timeout=35000 if fault == "silent" else 10000):
                send(p, "40+4")
            require(len(calls) == 2 and [r["after"] for r in calls] == [0, 2] and
                    calls[0]["id"] == calls[1]["id"], "reader changed identity or cursor")
            expect(p.locator(".answer")).to_have_count(0)
            expect(p.locator(".pending")).to_have_count(1)
            if fault == "partial":
                # A second, independent reader should begin at the saved high-water mark.
                with p.expect_request("**/api/agent/events") as stream:
                    p.reload()
                require(stream.value.post_data_json == calls[1], "refresh ignored the committed cursor")
                release()
                expect(p.locator(".answer")).to_have_text("44")
                expect(p.locator("#trace details")).to_have_count(1)
            else:
                p.locator(".cancel-run").click()
                expect(p.locator(".answer")).to_have_text("已停止本轮运行。")
                release()
            require(len(history(p)) == 1, "a reconnect created a new run")
    print("PASS partial frame, foreign task, sequence gap, silent disconnect, resume after 2, cancellation")


def fallback(browser, java):
    with fixture(java) as (origin, release), workbench(browser, origin, True) as p:
        p.route("**/api/agent/events", lambda r: r.fulfill(status=429, json={"error": "连接已满"}))
        send(p, "20+5")
        expect(p.locator(".pending .sync-tag")).to_have_text("正在核对历史", timeout=10000)
        release()
        expect(p.locator(".answer")).to_have_text("25")
        expect(p.locator("#trace details")).to_have_count(1)
        require(len(history(p)) == 1, "polling created another task")
    print("PASS bounded reconnect, history fallback when stream slots are occupied")


def shared_connection_pool(browser, java):
    # Three independent pages watching two runs must leave room on loopback
    # HTTP/1.1 for cancellation. Chromium pools six connections per origin.
    with fixture(java) as (origin, release), workbench(browser, origin) as p:
        pages = [p, p.context.new_page(), p.context.new_page()]
        streams = []
        p.context.on("request", lambda r: streams.append(r.post_data_json["id"])
                     if r.url.endswith("/api/agent/events") else None)
        for page in pages[1:]:
            page.goto(origin)
            expect(page.locator("#compose")).to_be_enabled()
        first = post(p, "submit", question="10+1", thread="inbox", requestId="first", model=True)
        second = post(p, "submit", question="20+2", thread="inbox", requestId="second", model=True)
        with p.expect_request(lambda r: r.url.endswith("/events") and r.post_data_json["id"] == second["id"]):
            p.evaluate("window.dispatchEvent(new Event('focus'))")
        for page in pages[1:]:
            page.evaluate("window.dispatchEvent(new Event('focus'))")
        for page in pages:
            expect(page.locator(".pending")).to_have_count(2)
        expect(pages[-1].locator(".pending").last).to_contain_text("等待执行")
        with pages[-1].expect_response("**/api/agent/cancel", timeout=5000):
            pages[-1].locator(".cancel-run").last.click()
        require(sorted(streams) == sorted([first["id"], second["id"]]), "duplicate event readers")
        for page in pages:
            expect(page.locator(".answer")).to_have_text("已停止本轮运行。")

        def takeover(request):
            return request.url.endswith("/events") and request.post_data_json == {
                "thread": "inbox", "id": first["id"], "after": 2}

        with p.context.expect_event("request", predicate=takeover, timeout=6000) as moved:
            p.locator("#newChat").click()
        successor = moved.value.frame.page
        require(successor != p, "previous reader retained the lock after switching")
        with p.context.expect_event("request", predicate=takeover, timeout=6000) as final:
            successor.close()
        last = final.value.frame.page
        require(last not in (p, successor), "last tab did not take over")
        release()
        expect(last.locator(".answer")).to_have_text(["11", "已停止本轮运行。"])
        expect(p.locator("#welcome")).to_be_visible()
    print("PASS three tabs, one stream per run, cancellation and takeover on switch or close")


def manual_resume(browser, java, mobile, output):
    with recovery(java, "--demo") as origin, workbench(browser, origin, mobile) as p:
        before = history(p)
        require(len(before) == 1 and before[0]["resumable"], "no interrupted run")
        p.locator(".resume-run").click()
        expect(p.locator("#resumeDialog")).to_be_visible()
        expect(p.locator("#resumeSteps")).to_contain_text("search_docs")
        require(p.locator("#resumeDialog").evaluate("d=>d.scrollWidth<=d.clientWidth"), "dialog overflow")
        kind = "mobile" if mobile else "desktop"
        p.screenshot(path=output / f"resume-confirm-{kind}.png")
        p.keyboard.press("Escape")
        require(history(p) == before, "dismissing the prompt changed the run")
        p.reload()
        expect(p.locator(".resume-run")).to_have_count(1)
        require(history(p) == before, "a refresh restarted the model")
        p.locator(".resume-run").click()
        p.locator("#confirmResume").click()
        expect(p.locator(".answer").last).to_contain_text("306")
        expect(p.locator(".origin")).to_contain_text("复用 1 步")
        expect(p.locator(".resume-run")).to_have_count(0)
        expect(p.locator("#trace details")).to_have_count(2)
        expect(p.locator("#trace details .reused")).to_have_count(1)
        p.screenshot(path=output / f"resume-{kind}.png")
        p.locator(".origin .relation").click()
        expect(p.locator(".turn").first).to_be_focused()
        p.locator(".linked .relation").click()
        expect(p.locator(".turn").last).to_be_focused()
        states = history(p)
        require(len(states) == 2 and states[0]["resumedBy"] == states[1]["id"] and
                states[1]["resumedFrom"] == before[0]["id"] and states[1]["reusedSteps"] == 1 and
                states[1]["result"]["steps"][0] == before[0]["result"]["steps"][0] and
                states[0]["result"]["status"] == "INTERRUPTED", "invalid resume linkage")
    print("PASS manual confirmation, lineage and checkpoint reuse,", kind)


def restart(browser, java, output):
    # Never use a user's working data. Only this test directory survives across the three processes.
    with tempfile.TemporaryDirectory(dir=output) as temp:
        question = "<b>星桥</b> 项目本月费用是多少？"
        with recovery(java, "--hold", temp) as origin, workbench(browser, origin) as p:
            send(p, question)
            expect(p.locator(".pending")).to_contain_text("search_docs")
            with p.expect_request("**/api/agent/events") as stream:
                p.reload()
            require(stream.value.post_data_json["after"] == 3, "refresh ignored the current checkpoint")
            expect(p.locator("#trace details")).to_have_count(1)
            send(p, "20+2")
            expect(p.locator(".pending").last).to_contain_text("等待执行")
            post(p, "add", title="新资料", text="仅在运行后新增的合成内容。")
            first = history(p)
            require([r["result"]["status"] for r in first] == ["RUNNING", "QUEUED"], "wrong pre-crash state")
            expect(p.locator(".question b")).to_have_count(0)
            require("星桥" not in storage(p), "private input persisted")
        with recovery(java, "tools", temp) as origin, workbench(browser, origin) as p:
            expect(p.locator(".resume-run")).to_have_count(0)
            expect(p.locator(".no-snapshot").first).to_contain_text("模型")
            expect(p.locator(".no-snapshot").last).to_contain_text("快照")
        with recovery(java, "--continue", temp) as origin, workbench(browser, origin) as p, \
                workbench(browser, origin, True) as other:
            for page in (p, other):
                expect(page.locator(".resume-run")).to_have_count(1)
                expect(page.locator(".no-snapshot")).to_contain_text("快照")
                page.locator(".resume-run").click()
                expect(page.locator("#resumeQuestion")).to_have_text(question)
                expect(page.locator("#resumeQuestion b")).to_have_count(0)
            lost = drop_reply(p, "resume")
            p.locator("#confirmResume").click()
            expect(p.locator(".answer").last).to_contain_text("306")
            expect(p.locator(".turn-meta .sync-tag").last).to_contain_text("已找回原任务")
            with other.expect_response("**/api/agent/resume") as second:
                other.locator("#confirmResume").click()
            require(second.value.status == 409, "two independent tabs resumed a parent twice")
            expect(other.locator(".answer").last).to_contain_text("306")
            expect(other.locator(".resume-run")).to_have_count(0)
            rows = history(other)
            require(len(rows) == 3 and rows[-1]["id"] == lost[0][1]["id"] and
                    rows[-1]["result"]["steps"][0] == first[0]["result"]["steps"][0],
                    "child duplicated or original evidence changed")
    print("PASS JVM interruption, unavailable model, queued request, literal markup, lost resume reply, 409")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=REPORT, help="Synthetic screenshots only")
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    jdk, _ = java_runtime(None)
    with sync_playwright() as pw:
        instance = pw.chromium.launch(headless=True, args=["--disable-background-networking", "--no-proxy-server"])
        try:
            for small in (False, True):
                manual_resume(instance, jdk, small, output)
            receipts(instance, jdk)
            absent_and_busy(instance, jdk)
            cursor(instance, jdk)
            fallback(instance, jdk)
            shared_connection_pool(instance, jdk)
            restart(instance, jdk, output)
        finally:
            instance.close()
