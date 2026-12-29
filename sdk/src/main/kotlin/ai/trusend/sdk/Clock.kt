package ai.trusend.sdk

/**
 * @property now wall clock, ms: token expiry and message age.
 * @property elapsed monotonic clock that keeps running while the device sleeps, ms: connection age and silence.
 */
internal class Clock(val now: () -> Long, val elapsed: () -> Long)
