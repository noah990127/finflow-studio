"""Native locator semantics first; fallback only for genuine ambiguity."""
import asyncio,os,tempfile
from playwright.async_api import async_playwright
from app.manual_recorder.engine import native_target
from app.manual_recorder.context_evidence import DESCRIBE_JS,normalize_state

async def snapshot(page,selector):
 return normalize_state(await page.locator(selector).evaluate(DESCRIBE_JS))

async def main():
 async with async_playwright() as pw:
  launch={"headless":True}
  if os.environ.get("MANUAL_RECORDER_EXECUTABLE"):launch["executable_path"]=os.environ["MANUAL_RECORDER_EXECUTABLE"]
  browser=await pw.chromium.launch(**launch)
  try:
   page=await browser.new_page()
   await page.set_content('<section id="recorded"><div class="row"><span class="old">Target</span></div></section>')
   proof={"action":"click","contextEvidence":{"before":[await snapshot(page,"span")]}}
   # A unique native locator remains authoritative even after every recorded
   # context attribute changes; ordinary native execution must not be blocked.
   await page.set_content('<aside id="other"><span class="new">Target</span></aside>')
   receipt={};target=await native_target(page.get_by_text("Target",exact=True),proof,receipt)
   assert receipt["contextResolution"]=="NATIVE_LOCATOR"
   assert await target.count()==1
   # True ambiguity with dynamic class changes: require anchored structural
   # evidence, not a raw class equality or arbitrary first() fallback.
   await page.set_content('<section id="other"><div class="row"><span class="new">Target</span></div></section><section id="recorded"><div class="row"><span class="new">Target</span></div></section>')
   receipt={};target=await native_target(page.get_by_text("Target",exact=True),proof,receipt)
   assert receipt["contextResolution"]=="RECORDED_STABLE_STRUCTURE",receipt
   assert await target.evaluate("el=>el.closest('section').id")=="recorded"
   # A hidden duplicate cannot be the actual visible pointer target.
   await page.set_content('<span style="display:none">Target</span><span id="visible">Target</span>')
   receipt={};target=await native_target(page.get_by_text("Target",exact=True),proof,receipt)
   assert receipt["contextResolution"]=="UNIQUE_VISIBLE_LOCATOR" and await target.evaluate("el=>el.id")=="visible"
   await page.set_content('<section id="other"><div class="row"><span class="new">Target</span></div></section><section id="recorded"><div class="row"><span class="new">Target</span></div></section>')
   # Explicit original Codegen ordinal is preserved, never widened by default.
   receipt={};target=await native_target(page.get_by_text("Target",exact=True).nth(1),proof,receipt)
   assert receipt["contextResolution"]=="NATIVE_LOCATOR"
   assert await target.evaluate("el=>el.closest('section').id")=="recorded"
   print("NATIVE_UNIQUE_CLASS_DRIFT_AMBIGUITY_AND_RECORDED_ORDINAL_PASSED")
  finally:await browser.close()
if __name__=="__main__":asyncio.run(main())
