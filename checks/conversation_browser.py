"""Browser acceptance for queued and concurrent conversations. Run after mvn package."""
from contextlib import contextmanager
import os
import queue
import re
import subprocess
import threading

from playwright.sync_api import expect, sync_playwright
from browser_test import ENV, HIDDEN, REPORT, ROOT, java_runtime


@contextmanager
def fixture(java):
    command = [java, "-cp", os.pathsep.join(["target/taskpilot.jar", "target/test-classes"]),
               "dev.taskpilot.ConversationTest", "--demo"]
    proc = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, cwd=ROOT, env=ENV, creationflags=HIDDEN)
    origins = queue.Queue()

    def drain():
        for line in proc.stdout:
            match = re.search(rb"http://127\.0\.0\.1:\d+/", line)
            if match:
                origins.put(match.group().decode("ascii"))
        origins.put(None)

    def send_enter():
        proc.stdin.write(b"\n")
        proc.stdin.flush()

    threading.Thread(target=drain, daemon=True).start()
    try:
        origin = origins.get(timeout=25)
        if not origin:
            raise RuntimeError("Fixture not ready. Run mvn package first.")
        yield origin, send_enter
    finally:
        if proc.poll() is None:
            proc.stdin.close()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()


def check(browser, java, mobile):
    with fixture(java) as (origin, release):
        context = browser.new_context(viewport={"width": 390 if mobile else 1440, "height": 890},
                                      locale="zh-CN", service_workers="block")
        context.route("**/*", lambda route: route.continue_() if route.request.url.startswith(origin) else route.abort())
        page = context.new_page()
        errors = []
        page.on("pageerror", lambda error: errors.append(str(error)))
        page.goto(origin)

        def nav():
            if mobile:
                page.locator("#navToggle").click()

        def send(value):
            page.locator("#compose").fill(value)
            page.locator("#go").click()
            expect(page.locator(".question").last).to_have_text(value)

        def switch_to(title):
            nav()
            page.locator("#threads button").filter(has_text=title).click()
            expect(page.locator(".question").first).to_have_text(title)

        send("10+1")
        expect(page.locator(".pending")).to_contain_text("正在处理")
        send("20+2")
        expect(page.locator(".pending").last).to_contain_text("等待执行")
        page.locator("#compose").fill("99+1")
        expect(page.locator("#go")).to_be_disabled()
        nav()
        page.locator("#newChat").click()
        expect(page.locator("#welcome")).to_be_visible()
        send("30+3")
        expect(page.locator(".pending")).to_contain_text("正在处理")
        switch_to("10+1")
        expect(page.locator("#compose")).to_have_value("99+1")
        expect(page.locator(".pending")).to_have_count(2)
        expect(page.locator(".question")).to_have_text(["10+1", "20+2"])
        page.screenshot(path=REPORT / ("queued-mobile.png" if mobile else "queued-desktop.png"))
        page.locator(".cancel-run").last.click()
        expect(page.locator(".answer")).to_contain_text("已停止")
        expect(page.locator("#go")).to_be_enabled()
        page.locator(".cancel-run").click()
        expect(page.locator(".answer")).to_have_count(2)
        switch_to("30+3")
        expect(page.locator(".pending")).to_have_count(1)
        # Drop the SSE reader. The new tab state must recover this run from HTTP history.
        page.reload()
        expect(page.locator(".pending")).to_have_count(1)
        release()
        expect(page.locator(".answer")).to_have_text("33", timeout=10000)
        expect(page.locator("#trace")).to_contain_text("30+3")
        switch_to("10+1")
        expect(page.locator(".answer")).to_have_text(["已停止本轮运行。", "已停止本轮运行。"])
        expect(page.locator("#trace")).not_to_contain_text("30+3")
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        assert not errors, errors
        context.close()
        print("PASS", "mobile" if mobile else "desktop", "parallel streams, drafts, cancel, reload")


def check_tabs(browser, java):
    """Both tabs open inbox before either sends. Also cover a client with no channel."""
    with fixture(java) as (origin, release):
        context = browser.new_context(locale="zh-CN", service_workers="block")
        context.route("**/*", lambda route: route.continue_() if route.request.url.startswith(origin) else route.abort())
        errors = []
        first, second = context.new_page(), context.new_page()
        for tab in (first, second):
            tab.on("pageerror", lambda error: errors.append(str(error)))
            tab.goto(origin)
            expect(tab.locator("#compose")).to_be_enabled()

        def post_elsewhere(question):
            response = context.request.post(origin + "api/agent/run", headers={"Origin": origin.rstrip("/")},
                                            data={"thread": "inbox", "question": question, "model": False})
            assert response.ok and "event: finish" in response.text()

        first.locator("#compose").fill("10+1")
        first.locator("#go").click()
        expect(first.locator(".pending")).to_have_count(1)
        second.locator("#compose").fill("20+2")
        second.locator("#go").click()
        expect(second.locator(".pending").last).to_contain_text("等待执行")
        second.locator("#compose").fill("99+1")
        release()
        for tab in (second, first):
            expect(tab.locator(".question")).to_have_text(["10+1", "20+2"])
            expect(tab.locator(".answer")).to_have_text(["11", "22"])
        expect(second.locator("#compose")).to_have_value("99+1")
        # An HTTP client cannot announce a change. A successful submission still
        # needs the server's committed order, even if its own SSE was complete.
        post_elsewhere("30+3")
        second.locator("#go").click()
        expect(second.locator(".answer")).to_have_text(["11", "22", "33", "100"])
        expect(first.locator(".answer")).to_have_text(["11", "22", "33", "100"])
        second.locator("#compose").fill("123+456")
        second.locator("#compose").evaluate("el=>el.setSelectionRange(1, 3)")
        post_elsewhere("40+4")
        second.evaluate("window.dispatchEvent(new Event('focus'))")
        expect(second.locator(".answer").last).to_have_text("44")
        post_elsewhere("50+5")
        second.evaluate("document.dispatchEvent(new Event('visibilitychange'))")
        expect(second.locator(".answer").last).to_have_text("55")
        expect(second.locator("#compose")).to_have_value("123+456")
        assert second.locator("#compose").evaluate("el=>[el.selectionStart,el.selectionEnd]") == [1, 3]
        # Repeated wake-up notifications with no changes must leave the DOM in place.
        last = second.locator(".answer").last.element_handle()
        with second.expect_response("**/api/agent/history") as result:
            second.evaluate("window.dispatchEvent(new Event('focus'))")
        result.value.body()
        second.evaluate("new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)))")
        assert last.evaluate("node=>node.isConnected")
        assert not errors, errors
        context.close()
        print("PASS two tabs, external client, visibility and focus, draft and selection")


if __name__ == "__main__":
    jdk, _ = java_runtime(None)
    REPORT.mkdir(parents=True, exist_ok=True)
    with sync_playwright() as pw:
        instance = pw.chromium.launch(headless=True, args=["--disable-background-networking", "--no-proxy-server"])
        try:
            for narrow in (False, True):
                check(instance, jdk, narrow)
            check_tabs(instance, jdk)
        finally:
            instance.close()
