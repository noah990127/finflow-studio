"""Manual login preparation, deliberately outside recorded business actions."""
from .program import canonical_url,origin

async def ready_business_page(page,entry):
    """Do not infer authentication success; user explicitly confirms readiness."""
    if page.is_closed():raise ValueError("业务浏览器已关闭，请重新打开")
    try:url=canonical_url(page.url)
    except ValueError:raise ValueError("请完成登录并返回正常业务页面") from None
    if origin(url)!=origin(entry):raise ValueError("请完成登录后返回原业务网站")
    # Visible credential controls are concrete evidence that login is not ready.
    for frame in page.frames:
        try:
            loc=frame.locator('input[type=password], input[autocomplete="one-time-code"]').filter(visible=True)
            if await loc.count():raise ValueError("登录页面仍在，请先完成登录")
        except ValueError:raise
        except Exception:continue
    return url
