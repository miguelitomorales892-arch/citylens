"""Per-event-loop admission, in-flight sharing and bounded public query vectors."""
import asyncio
from collections import OrderedDict
from contextvars import Context
from dataclasses import dataclass
import time

from app.rag.embedding import Meter, Unavailable


class Circuit:
    """A single probe after cooldown. Older completions cannot close an open circuit."""
    def __init__(self, reason):
        self.reason = reason
        self.active = self.failures = 0
        self.resume_at = 0.0

    def check(self):
        if self.resume_at and (self.active or time.monotonic() < self.resume_at):
            raise Unavailable(self.reason)

    def enter(self):
        self.check()
        self.active += 1
        return bool(self.resume_at)

    def leave(self, probe, success):
        self.active -= 1
        if success is None or (self.resume_at and not probe):
            return
        if success:
            self.failures = 0
            self.resume_at = 0.0
        else:
            self.failures += 1
            if probe or self.failures >= 3:
                self.resume_at = time.monotonic() + 5


class VectorCache:
    def __init__(self, size, ttl):
        if not 0 <= size <= 128 or not 0 < ttl <= 300:
            raise ValueError("invalid vector cache bounds")
        self.size, self.ttl = size, ttl
        self.entries = OrderedDict()

    def get(self, key):
        item = self.entries.pop(key, None)
        if item is not None and item[0] > time.monotonic():
            self.entries[key] = item
            return item[1]
        return None

    def put(self, key, vector):
        if self.size:
            self.entries[key] = (time.monotonic() + self.ttl, vector)
            if len(self.entries) > self.size:
                self.entries.popitem(last=False)


@dataclass
class Flight:
    task: asyncio.Task
    usage: Meter
    participants: int = 0


class Flights:
    """Share only simultaneous calls. The first remaining waiter takes usage exactly once."""
    def __init__(self, limit):
        self.limit = limit
        self.active = {}

    async def run(self, key, end, meter, produce, joined):
        flight = self.active.get(key)
        left = end - time.monotonic()
        if flight is not None and not flight.task.done():
            if not flight.participants or flight.participants >= 12 or left < .25:
                raise Unavailable("busy")
            joined()
        else:
            if len(self.active) >= self.limit:
                raise Unavailable("busy")
            if left < .10:
                raise Unavailable("deadline")
            usage = Meter()
            task = asyncio.create_task(produce(usage), context=Context())
            self.active[key] = flight = Flight(task, usage)
            task.add_done_callback(lambda t: self._retire(key, t), context=Context())
        flight.participants += 1
        try:
            async with asyncio.timeout(end - time.monotonic()):
                return await asyncio.shield(flight.task)
        except TimeoutError:
            raise Unavailable("deadline") from None
        finally:
            flight.participants -= 1
            if not flight.participants and not flight.task.done():
                flight.task.cancel()
                await asyncio.gather(flight.task, return_exceptions=True)
            if flight.task.done():
                meter.take(flight.usage)

    def _retire(self, key, task):
        current = self.active.get(key)
        if current is not None and current.task is task:
            self.active.pop(key)
        if not task.cancelled():
            task.exception()

    async def close(self):
        tasks = [f.task for f in self.active.values()]
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)


async def acquire(slots, end):
    # Allow a short burst to drain. Never put a backlog into ThreadPoolExecutor.
    left = end - time.monotonic()
    if left < .02:
        raise Unavailable("deadline")
    try:
        async with asyncio.timeout(min(.35, left - .01)):
            await slots.acquire()
    except TimeoutError:
        raise Unavailable("busy") from None
