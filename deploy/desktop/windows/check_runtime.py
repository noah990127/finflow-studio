"""Installer smoke check. No user profile, network target, credentials or pair requests."""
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
    with tempfile.TemporaryDirectory() as work:
        configure(Path(work))
        import browser_use
        from app.browser_agent import service
        from app.browser_runner import app
        from playwright.sync_api import sync_playwright
        with sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=str(root/"chromium/chrome.exe"),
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
