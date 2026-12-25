package xyz.nulldev.androidcompat.webkit

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.cef.CefApp
import org.cef.CefClient
import org.cef.handler.CefAppStateHandler
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

class CefHelperTest {
    @Test
    fun clientTimesOutWhenInitializationNeverCompletesAndCanRetry() =
        runTest {
            val previous = CefHelper.cefApp.value
            val app = mockk<CefApp>()
            val client = mockk<CefClient>()
            every { app.onInitialization(any()) } returns Unit
            every { app.createClient() } returns client
            try {
                CefHelper.cefApp.value = Result.success(app)
                withTimeout(31.seconds) {
                    assertFailsWith<IOException> { CefHelper.createClient() }
                }

                every { app.onInitialization(any()) } answers {
                    firstArg<CefAppStateHandler>().stateHasChanged(CefApp.CefAppState.INITIALIZED)
                }
                assertSame(client, CefHelper.createClient())
            } finally {
                CefHelper.cefApp.value = previous
            }
        }

    @Test
    fun clientPreservesCallerCancellationAndStartupErrors() =
        runTest {
            val previous = CefHelper.cefApp.value
            try {
                CefHelper.cefApp.value = Result.success(null)
                assertFailsWith<TimeoutCancellationException> {
                    withTimeout(1.seconds) { CefHelper.createClient() }
                }

                val failure = IllegalStateException("Startup failed")
                CefHelper.cefApp.value = Result.failure(failure)
                val thrown = assertFailsWith<IllegalStateException> { CefHelper.createClient() }
                assertEquals(failure.message, thrown.message)
            } finally {
                CefHelper.cefApp.value = previous
            }
        }
}
