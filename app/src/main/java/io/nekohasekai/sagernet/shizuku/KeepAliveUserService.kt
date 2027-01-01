package io.nekohasekai.sagernet.shizuku

import android.content.Context
import android.os.Process
import androidx.annotation.Keep
import io.nekohasekai.sagernet.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

@Keep
class KeepAliveUserService : IKeepAliveService.Stub {

    companion object {
        private const val COMMAND_TIMEOUT_MS = 5_000L
        private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9._]+$")
        private val ALLOWED_PACKAGES = setOf(
            "com.nb4a.throne.fork",
            "com.nb4a.throne.fork.debug",
        )
    }

    private val targetPackage: String?
    private val validationError: String?

    @Keep
    constructor() : super() {
        val (pkg, err) = resolveValidatedPackage(null)
        targetPackage = pkg
        validationError = err
    }

    @Keep
    constructor(context: Context) : super() {
        val (pkg, err) = resolveValidatedPackage(context.packageName)
        targetPackage = pkg
        validationError = err
    }

    private fun resolveValidatedPackage(contextPackage: String?): Pair<String?, String?> {
        val candidate = contextPackage?.trim()?.takeIf { it.isNotEmpty() }
            ?: BuildConfig.APPLICATION_ID.trim()
        if (!PACKAGE_NAME_REGEX.matches(candidate) || candidate !in ALLOWED_PACKAGES) {
            return null to "包名校验失败，拒绝执行：$candidate"
        }
        return candidate to null
    }

    override fun destroy() {
        // Delay exit briefly so the Binder transaction returns cleanly before the process terminates.
        Thread {
            runCatching { Thread.sleep(50L) }
            exitProcess(0)
        }.apply {
            isDaemon = true
            start()
        }
    }

    override fun queryKeepAliveStatus(): String {
        val pkg = targetPackage ?: return errorPayload(validationError ?: "包名校验失败")
        val items = listOf(
            readDeviceIdle(pkg, applied = false, applyError = ""),
            readAppOp(pkg, "runInBackground", "RUN_IN_BACKGROUND", applied = false, applyError = ""),
            readAppOp(pkg, "runAnyInBackground", "RUN_ANY_IN_BACKGROUND", applied = false, applyError = ""),
            readStandbyBucket(pkg, applied = false, applyError = ""),
        )
        return buildPayload(pkg, items)
    }

    override fun applyKeepAlive(): String {
        val pkg = targetPackage ?: return errorPayload(validationError ?: "包名校验失败")

        val idleSet = execCommand(listOf("dumpsys", "deviceidle", "whitelist", "+$pkg"))
        val bgSet = execCommand(listOf("cmd", "appops", "set", pkg, "RUN_IN_BACKGROUND", "allow"))
        val anyBgSet = execCommand(listOf("cmd", "appops", "set", pkg, "RUN_ANY_IN_BACKGROUND", "allow"))
        val bucketSet = execCommand(listOf("am", "set-standby-bucket", pkg, "active"))

        val items = listOf(
            readDeviceIdle(
                pkg = pkg,
                applied = idleSet.succeeded,
                applyError = idleSet.errorSummary(),
            ),
            readAppOp(
                pkg = pkg,
                id = "runInBackground",
                opName = "RUN_IN_BACKGROUND",
                applied = bgSet.succeeded,
                applyError = bgSet.errorSummary(),
            ),
            readAppOp(
                pkg = pkg,
                id = "runAnyInBackground",
                opName = "RUN_ANY_IN_BACKGROUND",
                applied = anyBgSet.succeeded,
                applyError = anyBgSet.errorSummary(),
            ),
            readStandbyBucket(
                pkg = pkg,
                applied = bucketSet.succeeded,
                applyError = bucketSet.errorSummary(),
            ),
        )
        return buildPayload(pkg, items)
    }

    private fun readDeviceIdle(
        pkg: String,
        applied: Boolean,
        applyError: String,
    ): ItemStatus {
        val res = execCommand(listOf("dumpsys", "deviceidle", "whitelist"))
        if (!res.succeeded) {
            return ItemStatus(
                id = "deviceidle",
                applied = applied,
                verified = false,
                rawValue = "",
                error = mergeErrors(applyError, res.errorSummary()),
            )
        }
        val matchedLine = res.output.lineSequence()
            .map { it.trim() }
            .firstOrNull { line ->
                line.split(',').any { segment -> segment.trim() == pkg }
            }
        val verified = matchedLine != null
        return ItemStatus(
            id = "deviceidle",
            applied = applied,
            verified = verified,
            rawValue = if (verified) "已加入白名单" else "未在白名单中",
            error = if (verified) "" else applyError,
        )
    }

    private fun readAppOp(
        pkg: String,
        id: String,
        opName: String,
        applied: Boolean,
        applyError: String,
    ): ItemStatus {
        val res = execCommand(listOf("cmd", "appops", "get", pkg, opName))
        if (!res.succeeded) {
            return ItemStatus(
                id = id,
                applied = applied,
                verified = false,
                rawValue = "",
                error = mergeErrors(applyError, res.errorSummary()),
            )
        }
        val lines = res.output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        val raw = lines.joinToString(" | ")
        val targetLine = lines.firstOrNull { line ->
            line.contains(opName, ignoreCase = true)
        } ?: lines.firstOrNull() ?: ""
        val lower = targetLine.lowercase()
        val modeValue = Regex("""$opName\s*:\s*([a-z]+)""", RegexOption.IGNORE_CASE)
            .find(targetLine)
            ?.groupValues
            ?.getOrNull(1)
            ?.lowercase()
        val rawLower = raw.lowercase()
        // kirz-fork review fix: an explicit mode wins over the default-mode line some ROMs print alongside it.
        val verified = if (modeValue != null) {
            modeValue == "allow"
        } else if (rawLower.contains("default mode: allow") || rawLower.contains("no operations")) {
            true
        } else {
            Regex("""\ballow\b""").containsMatchIn(lower) &&
                !Regex("""\b(ignore|deny|errored|foreground)\b""").containsMatchIn(lower)
        }
        val display = when {
            verified -> "allow"
            Regex("""\bignore\b""").containsMatchIn(lower) -> "ignore"
            Regex("""\bdeny\b""").containsMatchIn(lower) -> "deny"
            Regex("""\bdefault\b""").containsMatchIn(lower) -> "default"
            Regex("""\bforeground\b""").containsMatchIn(lower) -> "foreground"
            raw.isNotEmpty() -> raw.take(64)
            else -> "未知"
        }
        return ItemStatus(
            id = id,
            applied = applied,
            verified = verified,
            rawValue = display,
            error = if (verified) "" else applyError,
        )
    }

    private fun readStandbyBucket(
        pkg: String,
        applied: Boolean,
        applyError: String,
    ): ItemStatus {
        val res = execCommand(listOf("am", "get-standby-bucket", pkg))
        if (!res.succeeded) {
            return ItemStatus(
                id = "standbyBucket",
                applied = applied,
                verified = false,
                rawValue = "",
                error = mergeErrors(applyError, res.errorSummary()),
            )
        }
        val trimmed = res.output.trim()
        val numeric = Regex("""\b(\d+)\b""").find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val verified = numeric == 5 || numeric == 10 || trimmed.equals("active", ignoreCase = true)
        val display = when (numeric) {
            5 -> "exempted (5)"
            10 -> "active (10)"
            20 -> "working_set (20)"
            30 -> "frequent (30)"
            40 -> "rare (40)"
            45 -> "restricted (45)"
            50 -> "never (50)"
            else -> trimmed.ifEmpty { "未知" }.take(48)
        }
        return ItemStatus(
            id = "standbyBucket",
            applied = applied,
            verified = verified,
            rawValue = display,
            error = if (verified) "" else applyError,
        )
    }

    private fun execCommand(args: List<String>): CommandResult {
        var process: java.lang.Process? = null
        return try {
            val proc = ProcessBuilder(args)
                .redirectErrorStream(true)
                .start()
            process = proc
            val outputBuilder = StringBuilder()
            val readerThread = Thread {
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        val buffer = CharArray(1024)
                        while (true) {
                            val read = reader.read(buffer)
                            if (read < 0) break
                            if (outputBuilder.length < 32_768) {
                                outputBuilder.append(buffer, 0, read)
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }.apply {
                isDaemon = true
                start()
            }

            val finished = proc.waitFor(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                readerThread.join(500)
                return CommandResult(exitCode = -1, output = outputBuilder.toString(), timedOut = true)
            }
            readerThread.join(1_000)
            CommandResult(
                exitCode = proc.exitValue(),
                output = outputBuilder.toString(),
                timedOut = false,
            )
        } catch (t: Throwable) {
            CommandResult(
                exitCode = -1,
                output = t.message ?: t.javaClass.simpleName,
                timedOut = false,
            )
        } finally {
            runCatching { process?.destroy() }
        }
    }

    private fun buildPayload(pkg: String, items: List<ItemStatus>): String {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("applied", item.applied)
                    put("verified", item.verified)
                    put("rawValue", item.rawValue)
                    put("error", item.error)
                },
            )
        }
        return JSONObject().apply {
            put("ok", true)
            put("packageName", pkg)
            put("uid", Process.myUid())
            put("items", arr)
        }.toString()
    }

    private fun errorPayload(message: String): String =
        JSONObject().apply {
            put("ok", false)
            put("error", message)
            put("uid", Process.myUid())
            put("items", JSONArray())
        }.toString()

    private fun mergeErrors(first: String, second: String): String =
        listOf(first.trim(), second.trim()).filter { it.isNotEmpty() }.joinToString("；")

    private data class ItemStatus(
        val id: String,
        val applied: Boolean,
        val verified: Boolean,
        val rawValue: String,
        val error: String,
    )

    private data class CommandResult(
        val exitCode: Int,
        val output: String,
        val timedOut: Boolean,
    ) {
        val succeeded: Boolean get() = !timedOut && exitCode == 0

        fun errorSummary(): String = when {
            succeeded -> ""
            timedOut -> "命令执行超时"
            output.isNotBlank() -> "退出码 $exitCode：${output.trim().take(120)}"
            else -> "命令执行失败（退出码 $exitCode）"
        }
    }
}
