package com.shippopotamus.bloviate.data

import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TaskAwaitTest {

    @Test
    fun `a successful task resumes with its result`() = runTest {
        val value = Tasks.forResult("text").awaitTaskValue { exception ->
            IllegalStateException("unexpected failure", exception)
        }
        assertEquals("text", value)
    }

    @Test
    fun `a failed task resumes with the mapped exception instead of hanging`() = runTest {
        val failure = RuntimeException("provider said no")
        val thrown = try {
            Tasks.forException<String>(failure).awaitTaskValue { exception ->
                IllegalStateException("mapped", exception)
            }
            null
        } catch (exception: IllegalStateException) {
            exception
        }
        assertEquals("mapped", thrown?.message)
        // The original failure rides in the mapped exception's chain
        // (the Tasks runtime may interpose its own wrapper).
        val chain = generateSequence(thrown as Throwable?) { it.cause }.toList()
        assertTrue(chain.any { it === failure || it.cause === failure })
    }

    @Test
    fun `a null result resumes with the failure mapping`() = runTest {
        val thrown = try {
            Tasks.forResult<String>(null).awaitTaskValue {
                IllegalStateException("null-result")
            }
            null
        } catch (exception: IllegalStateException) {
            exception
        }
        assertEquals("null-result", thrown?.message)
    }
}
