"""Installer smoke check. No user profile, network target, credentials or pair requests."""
import hashlib
import os
from pathlib import Path
import sys
import tempfile


def main():
    root = Path(__file__).resolve().parent
    if sys.platform != "win32" or sys.version_info[:3] != (3, 13, 17) or not sys.flags.isolated:
        return 1
    if not Path(sys.executable).samefile(root/"python/python.exe"):
        return 1
    os.environ.update(PYTHON_DOTENV_DISABLED="1", PLAYWRIGHT_BROWSERS_PATH="0",
                      ANONYMIZED_TELEMETRY="false", BROWSER_USE_CLOUD_SYNC="false")
    for key in ("BROWSER_MODEL_API_KEY", "BROWSER_MODEL_API_KEY_FILE", "PLAYWRIGHT_NODEJS_PATH"):
        os.environ.pop(key, None)
    from app.browser_desktop import configure, workstation
    if not workstation():
        return 2
    browser_path = root/"chromium/chrome.exe"
    args = sys.argv[1:]
    if len(args) == 2 and args[0] == "--installer":
        with open(args[1], "rb") as installer:
            (root/"installed.sha256").write_bytes(hashlib.file_digest(installer, "sha256").hexdigest().encode())
    elif args:
        return 1
    if not browser_path.is_file():
        return 1
    os.environ["BROWSER_EXECUTABLE_PATH"] = str(browser_path)
    with tempfile.TemporaryDirectory() as work:
        os.environ["BROWSER_USE_CONFIG_DIR"] = str(Path(work)/"browser-use")
        configure(Path(work))
        # Force lazy imports needed by the actual AI runner before swapping versions.
        from browser_use import Agent, Browser, ChatOpenAI, Tools
        from browser_use.llm.deepseek.chat import ChatDeepSeek
        from app.browser_agent import service
        from app.browser_runner import app
        from playwright.sync_api import sync_playwright
        with sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=str(browser_path),
                                         headless=True, chromium_sandbox=True, timeout=25000)
            try:
                page = browser.new_context(offline=True).new_page()
                page.set_content("<button onclick='this.innerText=42'>test</button>")
                page.get_by_role("button").click(timeout=5000)
                if page.get_by_role("button").inner_text() != "42":
                    return 3
            finally:
                browser.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
