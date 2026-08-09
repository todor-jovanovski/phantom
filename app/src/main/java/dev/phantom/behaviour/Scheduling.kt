package dev.phantom.behaviour

import kotlinx.coroutines.delay

// delay() guarantees *at least* its argument, so chaining relative delays adds the scheduler's latency to
// every tick and a long replay ends up seconds away from the capture. An absolute deadline lets one late
// tick catch up instead of shifting everything after it.
internal suspend fun awaitUntil(dueAtMs: Long, now: () -> Long) {
    val remaining = dueAtMs - now()
    if (remaining > 0) delay(remaining)
}
