"""工作台无头联调。需要 Java 21、Python Playwright 与本机已安装的 Chromium。
从项目目录运行 python -X utf8 checks/browser_test.py，必要时附加 --jdk 目录。
附加 --ollama 单独验证本机 qwen3:1.7b。该模型需预先安装，不会尝试下载。
只启动独立版临时内存库，使用全新无痕上下文和随机回环端口。
"""
import argparse
import hashlib
import json
import os
import queue
import re
import shutil
import subprocess
import threading
import time
from contextlib import contextmanager
from datetime import datetime
from pathlib import Path

from playwright.sync_api import expect, sync_playwright

ROOT = Path(__file__).resolve().parents[1]
JAR = Path("standalone/app/taskpilot.jar")
REPORT = ROOT / "checks/evidence"
ENV = {k: v for k, v in os.environ.items()
       if k.upper() not in {"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS",
                            "CLASSPATH", "ALL_PROXY", "HTTP_PROXY", "HTTPS_PROXY"}}
HIDDEN = getattr(subprocess, "CREATE_NO_WINDOW", 0)
TIMEOUT = 8_000


def require(condition, detail):
    if not condition:
        raise AssertionError(detail)


def java_runtime(jdk):
    name = "java.exe" if os.name == "nt" else "java"
    if jdk:
        candidates = [Path(jdk).expanduser() / "bin" / name]
    else:
        candidates = [Path(ENV[k]) / "bin" / name for k in ("JAVA_HOME", "JDK_HOME") if ENV.get(k)]
        if shutil.which("java"):
            candidates.append(Path(shutil.which("java")))
        locations = [Path.home() / ".jdks", Path("/usr/lib/jvm")]
        if ENV.get("ProgramFiles"):
            locations += [Path(ENV["ProgramFiles"]) / n for n in ("Java", "Eclipse Adoptium")]
        for directory in locations:
            candidates.extend(sorted(directory.glob("*/bin/" + name)))
    for exe in candidates:
        if exe.is_file():
            info = subprocess.run([exe, "-XX:+UseSerialGC", "-Xmx96m", "-version"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                  timeout=10, env=ENV, creationflags=HIDDEN)
            version = re.search(rb'version "(\d+)([^"]*)"', info.stdout)
            if version and int(version[1]) >= 21 and info.returncode == 0:
                return exe, (version[1] + version[2]).decode("ascii", errors="replace")
    raise SystemExit("找不到 Java 21 或更高版本，请设置 JAVA_HOME 或传入 --jdk。")


@contextmanager
def temporary_server(java, ollama=False):
    require((ROOT / JAR).is_file(), "缺少独立版工作台 JAR")
    args = [java, "-XX:+UseSerialGC", "-Xmx192m", "-jar", JAR, "--port", "0", "--temporary"]
    if ollama:
        args.append("--ollama")
    proc = subprocess.Popen(args, cwd=ROOT, env=ENV, creationflags=HIDDEN,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)
    origins = queue.Queue()

    def drain():
        for line in proc.stdout:
            found = re.search(rb"http://127\.0\.0\.1:\d+/", line)
            if found:
                origins.put(found[0].decode("ascii").rstrip("/"))
        origins.put(None)

    thread = threading.Thread(target=drain, daemon=True)
    thread.start()
    try:
        try:
            origin = origins.get(timeout=35)
        except queue.Empty:
            raise RuntimeError("临时服务启动超时") from None
        require(origin and proc.poll() is None, "独立版临时服务启动失败")
        yield origin
    finally:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=8)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=5)
        thread.join(timeout=2)
        proc.stdout.close()


class Session:
    def __init__(self, browser, origin, mobile=False, ollama=False):
        self.origin = origin
        self.blocked = []
        self.errors = []
        self.ctx = browser.new_context(
            viewport={"width": 390, "height": 844} if mobile else {"width": 1440, "height": 900},
            device_scale_factor=1, is_mobile=mobile, has_touch=mobile,
            locale="zh-CN", reduced_motion="reduce", service_workers="block",
        )
        self.ctx.set_default_timeout(110_000 if ollama else TIMEOUT)
        self.ctx.route("**/*", self.local_only)

    def local_only(self, route):
        if route.request.url.startswith(self.origin + "/"):
            route.continue_()
        else:
            self.blocked.append(route.request.resource_type)
            route.abort()

    def page(self):
        p = self.ctx.new_page()
        p.on("pageerror", lambda error: self.errors.append(error.name))
        p.goto(self.origin + "/tickets")
        expect(p.locator("#prompt")).to_be_enabled()
        expect(p.locator("#notice")).to_be_hidden()
        return p

    def action(self, page, endpoint, click, status=200):
        with page.expect_response(self.origin + "/api/" + endpoint) as result:
            click()
        response = result.value
        require(response.status == status, f"{endpoint} 预期 {status}，实际 {response.status}")
        payload = response.json()
        expect(page.locator("#main")).to_have_attribute("aria-busy", "false")
        if status == 200:
            expect(page.locator("#taskName")).to_have_text(payload["task"])
            expect(page.locator("#history > li")).to_have_count(len(payload["history"]))
            expect(page.locator("#notice")).to_be_hidden()
            for key in ("attempts", "lookups", "tickets"):
                expect(page.locator("#" + key)).to_have_text(str(payload[key]))
            require(payload["persistent"] is False, "只允许使用临时内存库")
        else:
            expect(page.locator("#notice")).to_be_visible()
            expect(page.locator("#errorText")).to_have_text(payload["error"])
        return payload

    def click(self, page, endpoint, selector, status=200):
        return self.action(page, endpoint, page.locator(selector).click, status)

    def ask(self, page, question, status=200):
        box = page.locator("#prompt")
        box.fill(question)
        return self.action(page, "chat", lambda: box.press("Enter"), status)

    def close(self):
        self.ctx.close()
        require(not self.errors, "发生浏览器脚本异常")
        require(not self.blocked, "发现非本机请求，已阻止")


def fits(page):
    # The quick-action strip can scroll horizontally, but the page and main panels must fit.
    constrained = ["html", ".workspace", ".topbar", ".main", "#thread", ".compose-zone",
                   "#approval", ".sidebar", ".inspector", "#examples"]
    for selector in constrained:
        box = page.locator(selector)
        if box.is_visible():
            require(box.evaluate("e => e.scrollWidth <= e.clientWidth + 1"), selector + " 横向溢出")


def capture(page, filename):
    fits(page)
    page.screenshot(path=REPORT / filename, animations="disabled", caret="hide")


def run(browser, origin, passed):
    desk = Session(browser, origin)
    mobile = Session(browser, origin, mobile=True)
    try:
        p = desk.page()
        fresh = desk.click(p, "state", "#refresh")
        first = fresh["task"]
        require(fresh["tickets"] == fresh["attempts"] == 0 and not fresh["history"], "实例不是空库")
        require(fresh["engine"] == "rules", "默认工作台未使用离线规则")
        expect(p.locator("#engine")).to_have_text("离线规则")
        capture(p, "desktop-home.png")
        passed("独立 JAR 启动，空内存库与操作员首页正常，桌面 1440 × 900")

        # Use actual server requests throughout. The second tab retains stale UI deliberately.
        pending = desk.click(p, "chat", "#demo")
        expect(p.locator("#approval input")).to_be_checked()
        require(pending["entry"]["state"] == "PENDING" and pending["attempts"] == 0, "提议阶段不应写入")
        require(pending["selected"] == ["open_ticket"] and
                0 < pending["bytes"] <= pending["maxBytes"] < pending["fullBytes"], "工具选择或字节预算不符")
        capture(p, "desktop-proposal.png")
        passed(f"提议待确认，写入 0 次。open_ticket 定义 {pending['bytes']} B，预算 {pending['maxBytes']} B")

        second = desk.page()
        readonly = desk.click(second, "role", '[data-role="readonly"]')
        require("open_ticket" not in readonly["tools"], "撤权后仍提供写工具")
        expect(second.locator("#approval button")).to_have_count(0)
        denied = desk.click(p, "confirm", "#approval .primary")
        require(denied["result"] == "DENIED" and denied["entry"]["state"] == "PENDING"
                and denied["attempts"] == denied["tickets"] == 0, "旧页面确认未被拦截")
        expect(p.locator("#approval button")).to_have_count(0)
        passed("跨标签页撤销操作员权限，旧页面确认被服务拒绝，提议保留，写入 0 次")

        queried = desk.ask(p, "查一下工单进度")
        require(queried["selected"] == ["ticket_status"] and queried["result"].startswith("本地 | ")
                and "尚未提交" in queried["message"], "只读模式未读到待确认状态")
        expect(p.locator("#history li").last).to_contain_text("当前任务 · 本地记录")
        expect(p.locator("#approval button")).to_have_count(0)
        passed("只读模式仍可查询待确认工单，读取当前任务的本地状态")

        desk.click(p, "role", '[data-role="operator"]')
        p.locator("#approval input").check()
        uncertain = desk.click(p, "confirm", "#approval .primary")
        require(uncertain["entry"]["state"] == "UNKNOWN" and uncertain["tickets"] == uncertain["attempts"] == 1,
                "未复现下游已写入但回执丢失")
        expect(p.locator("#taskState")).to_have_text("待查证")
        passed("回执丢失，状态 UNKNOWN，写入 1 次，库内 1 张工单")

        m = mobile.page()
        capture(m, "mobile-unknown.png")
        m.locator("#openTrace").tap()
        expect(m.locator("#inspector")).to_be_visible()
        expect(m.locator("#tickets")).to_have_text("1")
        fits(m)
        m.locator("#inspector .drawer-close").tap()
        m.locator("#approval input").check()
        review = mobile.click(m, "resume", "#approval .primary")
        require(review["result"] == "NEEDS_REVIEW" and review["attempts"] == review["tickets"] == 1,
                "未查证时重复写入")
        expect(m.locator("#history li").last).to_contain_text("暂停")
        expect(m.locator("#approval input")).not_to_be_checked()
        done = mobile.click(m, "resume", "#approval .primary")
        receipt = done["entry"]["receipt"]
        require(done["entry"]["state"] == "DONE" and receipt and done["attempts"] == done["tickets"] == 1,
                "查证未正确取回原回执")
        expect(m.locator("#approval")).to_contain_text(receipt)
        capture(m, "mobile-receipt.png")
        passed(f"移动端 390 × 844，查证不可用时暂停，恢复后取回 {receipt}，查证 {done['lookups']} 次，无二次写入")

        desk.click(p, "state", "#refresh")
        trail = desk.click(p, "chat", '#quick button:has-text("操作历史")')
        require(trail["selected"] == ["ticket_history"] and trail["result"].startswith("本地 | ")
                and all(t in trail["message"] for t in (receipt, "回执待查", "暂停待核对", "查证成功")),
                "未能读取工单的实际操作历史")
        expect(p.locator("#history li").last).to_contain_text(trail["message"])
        passed("操作历史按本地事件返回提议、回执待查、暂停和查证成功，含真实模拟回执号")
        capture(p, "desktop-receipt.png")
        second.reload()
        expect(second.locator("#taskState")).to_have_text("已完成")
        expect(second.locator("#approval .primary")).to_have_count(0)
        passed("刷新原任务后回执和交互记录一致，已完成状态无再次提交入口")

        # The second tab does not get a push on task change. It must receive 409 and resync safely.
        updated = desk.click(p, "task", "#newTask")
        other = updated["task"]
        require(first != other and updated["entry"] is None and not updated["history"], "任务上下文串用")
        desk.ask(second, "查一下工单进度", 409)
        expect(second.locator("#send")).to_be_disabled()
        fixed = desk.click(second, "state", "#resync")
        require(fixed["task"] == other and not fixed["history"], "陈旧请求不应写入新任务")
        passed("跨标签页切换任务后旧请求收到 409，页面显示错误，重新同步后新任务没有误写")

        desk.ask(p, "/confirm demo", 400)
        expect(p.locator("#prompt")).to_have_value("/confirm demo")
        p.locator("#prompt").clear()
        for text in ("给 IT 新建工单", "新建一张 demo-12 工单", "给 OPS 新建一张 demo-123456 工单"):
            missing = desk.ask(p, text)
            require(missing["result"] == "MISSING_ARGUMENTS" and missing["entry"] is None
                    and missing["attempts"] == 1, "不完整的输入创建了提议")
            expect(p.locator("#history li").last).to_contain_text(missing["message"])
        passed("缺主题、缺队列、六位数字三种输入均提示补充参数，未发起提议")
        p.locator("#catalog").click()
        expect(p.locator("#modal")).to_be_visible()
        p.locator(".tool-choice").filter(has_text="新建工单").click()
        expect(p.locator("#prompt")).to_have_value("给 IT 建一张 demo-42 工单")
        desk.click(p, "chat", "#send")
        cancelled = desk.click(p, "cancel", "#approval .secondary")
        require(cancelled["entry"]["state"] == "CANCELLED" and cancelled["tickets"] == 1,
                "撤销提议误写入")
        passed("斜线命令收到 400 并保留输入，工具目录回填例句，撤销提议未新增记录")
        status = desk.ask(p, "查工单进展")
        require(status["result"].startswith("本地 | ") and "已撤销" in status["message"]
                and receipt not in status["message"], "当前任务不应串用已完成工单的进展")
        sample = desk.ask(p, "服务运行正常吗？")
        require(sample["selected"] == ["service_health"] and sample["result"].startswith("示例 | "),
                "演示查询来源异常")
        expect(p.locator("#history li").last).to_contain_text("固定查询样例")
        passed("撤销后查进度返回已撤销，服务健康查询明确标注为固定样例")

        # Duplicate confirmation is simulated using two genuine, simultaneously open proposal views.
        desk.click(p, "task", "#newTask")
        natural = desk.ask(p, "给 OPS 新建一张 demo-88 工单")
        require(json.loads(natural["entry"]["payload"]) == {"queue": "OPS", "subject": "demo-88"},
                "工单参数与原文不符")
        expect(p.locator("#approval")).to_contain_text("OPS")
        expect(p.locator("#approval")).to_contain_text("demo-88")
        passed("按原文提取 OPS 和 demo-88，界面回显新参数，确认前无新增写入")
        expect(p.locator("#approval input")).not_to_be_checked()
        twin = desk.page()
        normal = desk.click(p, "confirm", "#approval .primary")
        again = desk.click(twin, "confirm", "#approval .primary")
        require(normal["entry"]["state"] == "DONE" and normal["entry"] == again["entry"]
                and normal["attempts"] == again["attempts"] == 2 and again["tickets"] == 2,
                "重复确认产生了不同回执或新增写入")
        passed(f"两标签页重复确认同一提议，共新增 1 张工单，复用回执 {again['entry']['receipt']}")

        m.reload()
        expect(m.locator("#taskName")).to_have_text(natural["task"])
        m.locator("#openTasks").tap()
        expect(m.locator("#sidebar")).to_be_visible()
        fits(m)
        original = mobile.action(m, "task", m.locator("#taskList button").filter(has_text=first).tap)
        require(original["task"] == first and original["entry"]["receipt"] == receipt,
                "移动端任务历史未恢复初始回执")
        expect(m.locator("#sidebar")).to_be_hidden()
        expect(m.locator("#approval")).to_contain_text(receipt)
        passed("移动端打开执行详情、切换任务历史并取回首张工单，未混用其他任务回执")

        desk.click(p, "state", "#refresh")
        desk.click(p, "task", "#newTask")
        probe = desk.ask(p, "查工单进度，然后给 IT 新建工单")
        require(probe["result"] == "NEEDS_CLARIFICATION" and probe["entry"] is None
                and probe["attempts"] == 2, "多意图输入不应触发写入")
        p.locator("#history details summary").last.click()
        expect(p.locator("#history pre").last).to_contain_text("NEEDS_CLARIFICATION")
        passed("混合查询和创建请求进入澄清，原始调用记录可展开，累计写入仍为 2 次")
        for width, height in ((1051, 720), (1050, 720), (791, 720), (790, 720), (360, 760), (320, 667)):
            p.set_viewport_size({"width": width, "height": height})
            fits(p)
        passed("检查 1051、1050、791、790、360、320 像素六档宽度，主要面板无横向溢出")
    finally:
        mobile.close()
        desk.close()
    passed("全程无页面脚本异常、无非本机请求，未替换 API 响应")


def run_ollama(browser, origin, passed):
    """Three human-language requests. Only the click between them can commit the write."""
    desk = Session(browser, origin, ollama=True)
    mobile = Session(browser, origin, mobile=True, ollama=True)
    try:
        p = desk.page()
        initial = desk.click(p, "state", "#refresh")
        require(initial["engine"] == "qwen3:1.7b" and initial["tickets"] == 0,
                "未启用指定模型或实例不是临时空库")
        expect(p.locator("#engine")).to_contain_text("qwen3:1.7b")
        passed("临时服务启用本机 qwen3:1.7b，工作台显示模型名")
        rows = []

        def ask(session, page, text, tool):
            start = time.monotonic()
            data = session.ask(page, text)
            elapsed = time.monotonic() - start
            result = data["result"].split(" ", 1)[0]
            rows.append(f"{text}  →  {','.join(data['selected']) or '无候选'}  →  {result}  |  {elapsed:.2f} 秒")
            print(rows[-1], flush=True)
            require(data["engine"] == "qwen3:1.7b" and data["selected"] == [tool],
                    "工具候选与预期不符")
            expect(page.locator("#history li").last).to_contain_text(data["message"])
            return data

        sample = ask(desk, p, "服务运行正常吗？", "service_health")
        pending = ask(desk, p, "给 OPS 新建一张 demo-88 工单", "open_ticket")
        capture(p, "ollama-desktop.png")
        receipt = None
        if pending["entry"] and pending["entry"]["state"] == "PENDING":
            require(pending["attempts"] == 0 and
                    json.loads(pending["entry"]["payload"]) == {"queue": "OPS", "subject": "demo-88"},
                    "模型参数未与原文对齐，终止确认")
            done = desk.click(p, "confirm", "#approval .primary")
            receipt = done["entry"]["receipt"]
        m = mobile.page()
        expect(m.locator("#engine")).to_contain_text("qwen3:1.7b")
        result = ask(mobile, m, "查一下工单进度", "ticket_status")
        capture(m, "ollama-mobile.png")
        require(sample["result"].startswith("示例 | ") and sample["attempts"] == 0, "样例工具调用未完成")
        require(receipt and result["result"].startswith("本地 | ") and receipt in result["message"]
                and result["tickets"] == result["attempts"] == 1, "真实模型未按预期完成提议与查询")
        require([item["modelRequests"] for item in (sample,pending,result)]==[0,1,1],"模型请求计数不符")
        passed("三次输入，写提议请求模型 1 次，两个单项只读查询均直达")
        for row in rows:
            passed(row)
        passed(f"用户确认后产生模拟回执 {receipt}，手机视口查询返回同一回执，库内 1 张工单")
    finally:
        mobile.close()
        desk.close()
    passed("网页只请求本轮回环服务，模型请求由服务发送到本机 Ollama，未替换响应")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jdk", type=Path)
    parser.add_argument("--ollama", action="store_true", help="单独测试已安装的本地 qwen3:1.7b")
    args = parser.parse_args()
    java, version = java_runtime(args.jdk)
    REPORT.mkdir(parents=True, exist_ok=True)
    checks = []

    def passed(text):
        checks.append(text)
        print(f"{len(checks):02d} 通过  {text}", flush=True)

    with temporary_server(java, args.ollama) as origin, sync_playwright() as playwright:
        browser = playwright.chromium.launch(headless=True, args=["--no-proxy-server", "--disable-background-networking"])
        try:
            browser_version = browser.version
            (run_ollama if args.ollama else run)(browser, origin, passed)
        finally:
            browser.close()
    lines = [
        "TaskPilot 独立版 · 本地浏览器联调",
        datetime.now().astimezone().isoformat(timespec="seconds"),
        f"Java {version}  |  Chromium {browser_version}（无头）",
        "java -jar standalone/app/taskpilot.jar --port 0 --temporary" + (" --ollama" if args.ollama else ""),
        ("混合模式。单项只读直达。耗时含浏览器交互与服务往返，单次观察不代表推理性能。"
         if args.ollama else "离线规则模式。选择第一个候选工具，无模型推理。"),
        "使用本地模拟工单服务。桌面与手机视口均在隔离的 Chromium 环境中验证。",
        "仅测试内存模式。移动端是浏览器仿真，不代表真机验收。",
        "JAR SHA-256  " + hashlib.sha256((ROOT / JAR).read_bytes()).hexdigest(),
        "",
        *[f"{i:02d} 通过  {text}" for i, text in enumerate(checks, 1)],
        "", f"共 {len(checks)} 项通过。本轮临时服务已停止。",
    ]
    name = "browser_ollama.txt" if args.ollama else "browser_test.txt"
    (REPORT / name).write_text("\n".join(lines) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
