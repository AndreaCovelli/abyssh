package io.github.andreacovelli.abyssh.service

import kotlin.coroutines.cancellation.CancellationException

/**
 * Runs [block] and wraps the outcome in a [Result], rethrowing [CancellationException] so
 * structured concurrency cancellation is never swallowed.
 */
// Preserve structured cancellation while returning all other failures as Result.failure.
@Suppress("TooGenericExceptionCaught")
internal inline fun <T> suspendRunCatching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }
