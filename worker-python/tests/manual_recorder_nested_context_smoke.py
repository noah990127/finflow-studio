"""DOM ancestor matches are one event path, not separate business buttons."""
import asyncio,os,tempfile
from pathlib import Path
from playwright.async_api import async_playwright
from app.manual_recorder.context_evidence import DESCRIBE_JS,normalize_state
from app.manual_recorder.engine import resolve_recorded_control

async def main():
 async with async_playwright() as pw:
  launch={"headless":True}
  if os.environ.get("MANUAL_RECORDER_EXECUTABLE"):launch["executable_path"]=os.environ["MANUAL_RECORDER_EXECUTABLE"]
  browser=await pw.chromium.launch(**launch)
  try:
   page=await browser.new_page()
   markup='<div class="outer"><div class="a"><div class="b"><div class="c"><div class="target">Write</div></div></div></div></div>'
   await page.set_content(markup)
   path=await page.locator('.target').evaluate('el=>{const describe='+DESCRIBE_JS+';return [el,el.parentElement,el.parentElement.parentElement,el.parentElement.parentElement.parentElement,el.parentElement.parentElement.parentElement.parentElement].map(describe)}')
   proof={"contextEvidence":{"before":[normalize_state(x) for x in path]}}
   await page.evaluate("""()=>{window.clicked=0;document.querySelector('.target').onclick=()=>window.clicked++}""")
   loc=page.locator("div").filter(has_text="Write")
   receipt={}
   target=await resolve_recorded_control(loc,proof,receipt,timeout=2000)
   assert receipt["contextResolution"]=="RECORDED_TARGET_PATH" and receipt["candidateCount"]==5 and receipt["contextMatchCount"]==5,receipt
   assert await target.evaluate("el=>el.className")=="target"
   await target.click()
   assert await page.evaluate("window.clicked")==1
   print("NESTED_EVENT_PATH_UNIQUE_TARGET_SELECTED",flush=True)
   await page.set_content(markup+markup)
   receipt={}
   try:await resolve_recorded_control(page.locator("div").filter(has_text="Write"),proof,receipt,timeout=750)
   except ValueError:pass
   else:raise AssertionError("Independent identical target should remain unresolved")
   assert receipt["contextResolution"]=="UNRESOLVED"
   print("INDEPENDENT_IDENTICAL_NESTED_TARGETS_BLOCKED",flush=True)
  finally:await browser.close()
if __name__=="__main__":asyncio.run(main())
