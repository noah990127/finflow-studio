"""Bound the whole wait, including the last asynchronous read. Never repeat an action."""
import asyncio
from playwright.async_api import TimeoutError as PlaywrightTimeoutError


async def wait_until(read, *, seconds, message):
    async def observe():
        while True:
            try:
                result = await read()
            except PlaywrightTimeoutError:
                result = None
            if result:
                return result
            await asyncio.sleep(0.1)

    try:
        return await asyncio.wait_for(observe(), seconds)
    except asyncio.TimeoutError:
        raise ValueError(message() if callable(message) else message) from None
