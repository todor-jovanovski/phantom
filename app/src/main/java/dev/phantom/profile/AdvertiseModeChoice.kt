package dev.phantom.profile

import kotlin.math.abs

// Android exposes three coarse modes rather than an interval, so a profile's `intervalMs` is a request.
// The resolved mode is an input to the advertiser rather than something it derives, which is what lets the
// UI or the control surface override it without the profile changing.
enum class AdvertiseModeChoice(val token: String, val nominalIntervalMs: Int) {
    LOW_LATENCY("lowLatency", 100),
    BALANCED("balanced", 250),
    LOW_POWER("lowPower", 1000);

    companion object {
        // Declaration order breaks ties towards the faster mode, since a request for a short interval that
        // lands exactly between two is asking to be responsive.
        fun nearest(intervalMs: Int): AdvertiseModeChoice =
            entries.minBy { abs(it.nominalIntervalMs - intervalMs) }
    }
}
