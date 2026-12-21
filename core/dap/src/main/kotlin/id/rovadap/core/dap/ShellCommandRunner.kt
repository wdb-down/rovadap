package id.rovadap.core.dap

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String = ""
) {
    val isSuccess: Boolean get() = exitCode == 0
}

/**
 * Abstraction for executing shell/root commands, allowing deterministic unit tests.
 */
interface ShellCommandRunner {
    fun isRootAvailable(): Boolean
    fun runAsRoot(command: String, timeoutMs: Long = 3_000L): ShellResult
}

/**
 * Safe, timeout-bounded Root shell executor using `su -c`.
 * Never blocks indefinitely and never throws uncaught exceptions.
 */
class RootShellExecutor : ShellCommandRunner {

    override fun isRootAvailable(): Boolean {
        val result = runAsRoot("id", timeoutMs = 2_000L)
        return result.isSuccess && result.stdout.contains("uid=0")
    }

    override fun runAsRoot(command: String, timeoutMs: Long): ShellResult {
        var process: Process? = null
        return try {
            process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(false)
                .start()

            val stdoutBuilder = StringBuilder()
            val stderrBuilder = StringBuilder()

            val outThread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            if (stdoutBuilder.isNotEmpty()) stdoutBuilder.append('\n')
                            stdoutBuilder.append(line)
                            line = reader.readLine()
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            val errThread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.errorStream)).use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            if (stderrBuilder.isNotEmpty()) stderrBuilder.append('\n')
                            stderrBuilder.append(line)
                            line = reader.readLine()
                        }
                    }
                } catch (_: Throwable) {
                }
            }

            outThread.start()
            errThread.start()

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return ShellResult(-1, stdoutBuilder.toString(), "Command timed out after ${timeoutMs}ms")
            }

            outThread.join(300L)
            errThread.join(300L)
            ShellResult(
                exitCode = process.exitValue(),
                stdout = stdoutBuilder.toString().trim(),
                stderr = stderrBuilder.toString().trim()
            )
        } catch (t: Throwable) {
            process?.destroyForcibly()
            ShellResult(-1, "", t.message ?: "Root execution error")
        }
    }
}
