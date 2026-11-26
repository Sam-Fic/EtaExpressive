package io.github.mangi.eta.agent.tool

import android.content.Context
import android.provider.Settings
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.core.AgentLogger
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentStructuredDeviceToolsRotationAuditTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun bothRotationKeysLogPublicMutationAuditTrail() {
        val infoLogs = mutableListOf<String>()
        val logger = recordingLogger(infoLogs)
        Settings.System.putString(context.contentResolver, "accelerometer_rotation", "0")
        Settings.System.putString(context.contentResolver, "user_rotation", "0")
        rejectingRootExecutor().use { root ->
            val tools = AgentStructuredDeviceTools(
                context,
                logger,
                root,
                rootAvailable = { false },
                canWriteSettings = { true },
            )
            listOf("accelerometer_rotation" to "1", "user_rotation" to "3").forEach { (key, value) ->
                val result = JSONObject(tools.execute("set_setting", JSONObject()
                    .put("namespace", "system").put("key", key).put("value", value))!!.content)
                assertTrue(result.toString(), result.getBoolean("ok"))
            }
        }
        assertEquals(2, infoLogs.size)
        assertTrue(infoLogs[0].contains("key=accelerometer_rotation before=0 after=1 expected=1 ok=true method=public_api"))
        assertTrue(infoLogs[1].contains("key=user_rotation before=0 after=3 expected=3 ok=true method=public_api"))
    }

    @Test
    fun ordinarySettingsDoNotEnterRotationAuditLog() {
        val infoLogs = mutableListOf<String>()
        rejectingRootExecutor().use { root ->
            val tools = AgentStructuredDeviceTools(
                context,
                recordingLogger(infoLogs),
                root,
                rootAvailable = { false },
                canWriteSettings = { true },
            )
            val result = JSONObject(tools.execute("set_setting", JSONObject()
                .put("namespace", "system").put("key", "eta_ordinary_setting").put("value", "secret"))!!.content)
            assertTrue(result.toString(), result.getBoolean("ok"))
        }
        assertTrue(infoLogs.isEmpty())
    }

    @Test
    fun deniedRotationMutationIsAuditedAsFailure() {
        val infoLogs = mutableListOf<String>()
        Settings.System.putString(context.contentResolver, "user_rotation", "0")
        rejectingRootExecutor().use { root ->
            val tools = AgentStructuredDeviceTools(
                context,
                recordingLogger(infoLogs),
                root,
                rootAvailable = { false },
                canWriteSettings = { false },
            )
            val result = JSONObject(tools.execute("set_setting", JSONObject()
                .put("namespace", "system").put("key", "user_rotation").put("value", "1"))!!.content)
            assertEquals("WRITE_SETTINGS_REQUIRED", result.getString("code"))
        }
        assertEquals(1, infoLogs.size)
        assertTrue(infoLogs.single().contains("key=user_rotation before=0 after=0 expected=1 ok=false method=none"))
    }

    @Test
    fun rootRotationSuccessIsAuditedWithVerifiedReadBack() {
        Settings.System.putString(context.contentResolver, "user_rotation", "0")
        val infoLogs = mutableListOf<String>()
        rootExecutor(exitCode = 0) {
            Settings.System.putString(context.contentResolver, "user_rotation", "1")
        }.use { root ->
            val tools = AgentStructuredDeviceTools(context, recordingLogger(infoLogs), root,
                rootAvailable = { true }, canWriteSettings = { false })
            val result = JSONObject(tools.execute("set_setting", JSONObject()
                .put("namespace", "system").put("key", "user_rotation").put("value", "1"))!!.content)
            assertTrue(result.toString(), result.getBoolean("ok"))
        }
        assertTrue(infoLogs.single().contains("key=user_rotation before=0 after=1 expected=1 ok=true method=root"))
    }

    @Test
    fun rootRotationFailureAndReadBackMismatchAreAuditedAsFailures() {
        listOf(1 to "ROOT_COMMAND_FAILED", 0 to "SETTING_NOT_APPLIED").forEach { (exitCode, expectedCode) ->
            Settings.System.putString(context.contentResolver, "user_rotation", "0")
            val infoLogs = mutableListOf<String>()
            rootExecutor(exitCode) {}.use { root ->
                val tools = AgentStructuredDeviceTools(context, recordingLogger(infoLogs), root,
                    rootAvailable = { true }, canWriteSettings = { false })
                val result = JSONObject(tools.execute("set_setting", JSONObject()
                    .put("namespace", "system").put("key", "user_rotation").put("value", "1"))!!.content)
                assertEquals(expectedCode, result.getString("code"))
            }
            assertTrue(infoLogs.single().contains("key=user_rotation before=0 after=0 expected=1 ok=false method=root"))
        }
    }

    private fun rejectingRootExecutor(): BoundedRootCommandExecutor =
        BoundedRootCommandExecutor(NoOpLogger, rootAvailable = { false })

    private fun rootExecutor(exitCode: Int, onStart: () -> Unit): BoundedRootCommandExecutor =
        BoundedRootCommandExecutor(
            NoOpLogger,
            rootAvailable = { true },
            processStarter = { script ->
                onStart()
                SettingsProcess(script, exitCode)
            },
        )

    private class SettingsProcess(script: String, private val exitCode: Int) : Process() {
        private val stdin = ByteArrayOutputStream()
        private val marker = checkNotNull(Regex("ETA_ROOT_GRANTED_[A-Za-z0-9-]+").find(script)).value + "\n"
        override fun getOutputStream(): OutputStream = stdin
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(marker.toByteArray())
        override fun waitFor(): Int = exitCode
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = exitCode
        override fun destroy() = Unit
        override fun isAlive(): Boolean = false
    }

    private fun recordingLogger(logs: MutableList<String>): AgentLogger = object : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) { logs += message }
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
