"""Headless workbench test against an isolated, live TaskPilot service."""
import argparse
from pathlib import Path
from playwright.sync_api import sync_playwright, expect
from browser_test import temporary_server, java_runtime, REPORT


def check(browser, origin, mobile, model):
    context = browser.new_context(viewport={"width": 390 if mobile else 1440, "height": 844 if mobile else 920},
                                  locale="zh-CN", reduced_motion="reduce", service_workers="block")
    errors = []
    context.route("**/*", lambda route: route.continue_() if route.request.url.startswith(origin + "/") else route.abort())
    p = context.new_page()
    p.on("pageerror", lambda e: errors.append(str(e)))
    p.goto(origin + "/")
    expect(p.locator("#compose")).to_be_enabled()
    if not mobile:
        p.screenshot(path=REPORT / ("agent-model-home.png" if model else "agent-home.png"))
    if model:
        if p.locator(".turn").count():
            if mobile:
                p.locator("#navToggle").click()
            p.locator("#newChat").click()
            expect(p.locator("#welcome")).to_be_visible()
        expect(p.locator(".turn")).to_have_count(0)
        p.locator("#compose").fill("请检索资料，星桥项目本月的计算费用是多少？需要用计算器，标注两处来源。")
        p.locator("#go").click()
        expect(p.locator(".answer").last).to_contain_text("306", timeout=140000)
        expect(p.locator("#stop")).not_to_be_visible()
        expect(p.locator(".answer")).to_have_count(1)
        expect(p.locator(".source-link")).to_have_count(2)
        expect(p.locator(".source-link").first).to_be_visible()
        p.screenshot(path=REPORT / ("agent-mobile-live.png" if mobile else "agent-desktop-live.png"))
        p.locator(".source-link").first.click()
        expect(p.locator("dialog[open]")).to_contain_text("星桥")
        p.keyboard.press("Escape")
    else:
        if mobile:
            p.locator("#navToggle").click()
        p.locator("#addDoc").click()
        p.locator("#docTitle").fill("会议记录")
        p.locator("#docBody").fill("发版协调会改到周四。<b>只作为文字</b>")
        p.locator("#saveDoc").click()
        expect(p.locator("#docDialog")).not_to_be_visible()
        p.locator("#compose").fill("发版协调会")
        p.locator("#compose").press("Enter")
        expect(p.locator(".answer").last).to_contain_text("周四")
        expect(p.locator(".answer b")).to_have_count(0)
        p.locator("#compose").fill("计算 150 - 25")
        p.locator("#go").click()
        expect(p.locator(".answer").last).to_contain_text("125")
        p.reload()
        expect(p.locator(".answer").last).to_contain_text("125")
        if mobile:
            p.locator("#traceToggle").click()
        expect(p.locator("#trace")).to_contain_text("calculate")
        if mobile:
            p.keyboard.press("Escape")
            p.locator("#navToggle").click()
        p.locator("#newChat").click()
        expect(p.locator("#welcome")).to_be_visible()
        expect(p.locator(".answer")).to_have_count(0)
        p.locator("#ticketLink").click()
        expect(p.locator("#taskName")).to_contain_text("task-001")
        p.locator("#agentLink").click()
        expect(p.locator("#compose")).to_be_enabled()
    for w in (320, 390, 768, 890, 1040, 1280, 1440):
        p.set_viewport_size({"width":w, "height":820})
        assert p.evaluate("document.documentElement.scrollWidth<=innerWidth && document.body.scrollWidth<=innerWidth"), w
    assert not errors, errors
    context.close()
    print("PASS", "mobile" if mobile else "desktop", "Ollama" if model else "tool mode")


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--jdk", type=Path)
    p.add_argument("--ollama", action="store_true")
    args = p.parse_args()
    java, _ = java_runtime(args.jdk)
    REPORT.mkdir(parents=True, exist_ok=True)
    with temporary_server(java, args.ollama) as origin, sync_playwright() as pw:
        b = pw.chromium.launch(headless=True, args=["--disable-background-networking", "--no-proxy-server"])
        try:
            for mobile in (False, True):
                check(b, origin, mobile, args.ollama)
        finally:
            b.close()
