package com.shippopotamus.bloviate.data

import com.google.android.gms.tasks.Task
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/** Runs the listener on the completing thread: it only resumes a continuation. */
private val DIRECT_EXECUTOR = Executor { command -> command.run() }

/**
 * The one Firebase Task → coroutine bridge for the data layer: resumes
 * with the task's result on success, and with [failure] applied to the
 * task's exception on failure (or on a null result). The success check
 * comes FIRST — reading `Task.getResult()` on a failed task throws
 * inside the listener, which kills the listener and strands the
 * continuation forever. The listener runs on a direct executor: its
 * whole job is resuming the continuation, and the awaiting coroutine's
 * own dispatcher decides where execution continues.
 */
internal suspend fun <T> Task<T>.awaitTaskValue(
    failure: (Exception?) -> Exception,
): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener(DIRECT_EXECUTOR) { task ->
        if (!continuation.isActive) return@addOnCompleteListener
        if (task.isSuccessful) {
            val value = task.result
            if (value != null) {
                continuation.resume(value)
            } else {
                continuation.resumeWithException(failure(null))
            }
        } else {
            continuation.resumeWithException(failure(task.exception))
        }
    }
}
