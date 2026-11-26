package io.github.mangi.eta.agent.device

import io.github.mangi.eta.core.AgentLogger
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BoundedRootCommandExecutorTest {
    @Test
    fun stdoutReadFailureIsUnavailableInsteadOfDenied() {
        assertReadFailurePreservesAuthorization(failStdout = true)
    }

    @Test
    fun stderrReadFailureIsUnavailableInsteadOfDenied() {
        assertReadFailurePreservesAuthorization(failStdout = false)
    }

    private fun assertReadFailurePreservesAuthorization(failStdout: Boolean) {
        val executor = BoundedRootCommandExecutor(
            logger = NoOpLogger,
            rootAvailable = { true },
            processStarter = { script -> FailingOutputProcess(script, failStdout) },
        )
        executor.use {
            val result = it.execute("id -u")

            assertFalse(result.ok)
            assertEquals(0, result.exitCode)
            assertEquals("ROOT_OUTPUT_FAILED", result.errorCode)
            assertEquals(
                RootAccessStatus.UNAVAILABLE to true,
                classifyRootProbeOutcome(wasGranted = true, result = result),
            )
        }
    }

    private class FailingOutputProcess(script: String, private val failStdout: Boolean) : Process() {
        private val stdin = ByteArrayOutputStream()
        private val stdout = if (failStdout) FailingInputStream() else ByteArrayInputStream("0\n".toByteArray())
        private val marker = checkNotNull(Regex("ETA_ROOT_GRANTED_[A-Za-z0-9-]+").find(script)).value + "\n"
        private val stderr = if (failStdout) ByteArrayInputStream(marker.toByteArray()) else FailingInputStream()

        override fun getOutputStream(): OutputStream = stdin
        override fun getInputStream(): InputStream = stdout
        override fun getErrorStream(): InputStream = stderr
        override fun waitFor(): Int = 0
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = 0
        override fun destroy() = Unit
        override fun isAlive(): Boolean = false
    }

    private class FailingInputStream : InputStream() {
        override fun read(): Int = throw IOException("测试管道读取失败")
        override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("测试管道读取失败")
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
