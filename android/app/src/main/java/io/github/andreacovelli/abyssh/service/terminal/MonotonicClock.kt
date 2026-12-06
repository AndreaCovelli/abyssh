package io.github.andreacovelli.abyssh.service.terminal

private const val NANOS_PER_MS = 1_000_000L

/** Monotonic clock in milliseconds for elapsed-time measurements and deadlines. */
internal fun monotonicMillis(): Long = System.nanoTime() / NANOS_PER_MS
