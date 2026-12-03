package io.zer0.muse.automation.executors

import android.content.Context
import android.os.Build
import io.zer0.common.Logger
import io.zer0.muse.automation.core.AutomationExecutor
import io.zer0.muse.automation.core.PermissionLevel
import io.zer0.muse.automation.core.ScreenInfo
import io.zer0.muse.automation.core.UiNode
import io.zer0.muse.tools.system.sanitizeShellCommandForLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Shell 执行器 —— 第二层 UI 自动化。
 *
 * 两种工作模式:
 * 1. 已 root 设备: 通过 su 执行命令(此时由 [RootExecutor] 继承使用)
 * 2. Shizuku/adb: 通过 `adb shell` 或 Shizuku 服务执行
 *
 * 未授权时所有命令返回失败,但不会崩溃。
 *
 * 注: 纯 `adb shell` 无法直接持久化(App 进程不能继承 adb shell 的 uid)。
 * 当前实现通过 [io.zer0.muse.tools.system.ShizukuAuthorizer] 复用已授权的 Shizuku UserService；
 * RootExecutor 复用本类的 `su` 原语作为降级通道，普通应用 `sh` 不再被当成第二层权限。
 */
open class ShellExecutor(
    protected val context: Context,
    /** 第二层必须显式走 Shizuku；null 仅供 RootExecutor 复用本类的 su 原语。 */
    protected val shizukuAuthorizer: io.zer0.muse.tools.system.ShizukuAuthorizer? = null,
) : AutomationExecutor {

    override val level = PermissionLevel.SHELL

    /** 仅在 RootExecutor 复用时使用本地 su；第二层不会以普通 sh 冒充授权。 */
    protected open val shellPrefix: List<String> = listOf("sh")

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        if (shizukuAuthorizer != null) return@withContext shizukuAuthorizer.checkReady()
        val result = exec("id")
        result.isSuccess && result.getOrDefault("").isNotBlank()
    }

    // ── 屏幕读取 ──────────────────────────────────────────────

    override suspend fun screenshot(): ByteArray? = withContext(Dispatchers.IO) {
        try {
            val result = if (shizukuAuthorizer != null) {
                screenshotViaShizuku()
            } else {
                execBinary("screencap -p")
            }
            if (result.isSuccess) result.getOrNull() else null
        } catch (e: Exception) {
            Logger.w(TAG, "screenshot failed: ${e.message}")
            null
        }
    }

    /**
     * v2.6.13: Shizuku 截图改走流式管道，不再把图片塞回 AIDL 字符串。
     *
     * 旧实现是 `screencap -p | gzip -c | base64` 走 [ShizukuAuthorizer.execute]（AIDL String）。
     * 1080p 截图就算 gzip 后 base64 仍常有 1MB+，超过 binder 单次事务缓冲，
     * UserService 直接被打死（真机日志：`Transaction failed on small parcel; remote process
     * probably died` + 后续每次 `bindUserService 失败: UserService 连接超时`）。
     *
     * 现在用 [ShizukuAuthorizer.executeToFile]：命令在 shell 进程执行，字节经
     * ParcelFileDescriptor 管道流回本进程写文件，完全绕开 binder 体积上限。
     */
    private suspend fun screenshotViaShizuku(): Result<ByteArray> {
        val file = File(context.cacheDir, "muse_shell_shot_${System.currentTimeMillis()}.png")
        return try {
            // UserService 以 shell 身份运行，写不了 App 私有 cache；字节必须经管道回本进程再落盘。
            val result = shizukuAuthorizer?.executeToFile("screencap -p 2>/dev/null", file)
            val ok = result != null && result.exitCode == 0 && file.exists() && file.length() > 0
            if (!ok) {
                Logger.w(
                    TAG,
                    "Shizuku 流式截图失败 exit=${result?.exitCode} size=${if (file.exists()) file.length() else -1}",
                )
                file.delete()
                Result.failure(IllegalStateException(result?.stderr?.ifBlank { null } ?: "截图未产生有效文件"))
            } else {
                val bytes = file.readBytes()
                file.delete()
                Result.success(bytes)
            }
        } catch (e: Exception) {
            file.delete()
            Logger.w(TAG, "Shizuku 流式截图异常: ${e.message}")
            Result.failure(e)
        }
    }

    override suspend fun readScreen(): ScreenInfo = withContext(Dispatchers.IO) {
        val pkg = currentPackage()
        // dumpsys window 拿到当前焦点窗口和控件信息(比无障碍粗)
        val dump = exec("dumpsys window displays").getOrDefault("")
        val activityName = Regex("mCurrentFocus=.*?\\s+([\\w.]+/[\\w.$]+)")
            .find(dump)?.groupValues?.get(1)

        // uiautomator dump 可以拿到完整控件树 XML,但较慢(约 200-500ms)
        val nodes = dumpUiAutomator()

        val metrics = context.resources.displayMetrics
        ScreenInfo(
            packageName = pkg,
            activityName = activityName,
            nodes = nodes,
            screenWidth = metrics.widthPixels,
            screenHeight = metrics.heightPixels,
            source = if (shizukuAuthorizer != null) "shizuku" else "root",
        )
    }

    /**
     * 读取指定 display 的控件树，供虚拟屏 Agent 使用。
     *
     * Android 的 uiautomator dump 在支持多 display 的系统上可通过
     * `--display-id` 选择后台屏幕；失败时返回空树而不是把主屏误报给 Agent。
     */
    @Suppress("TooGenericExceptionCaught") // Shell/uiautomator failures must degrade to an unavailable display tree.
    suspend fun readScreenOnDisplay(displayId: Int): ScreenInfo = withContext(Dispatchers.IO) {
        if (displayId < 0) return@withContext ScreenInfo(source = "shell-display(invalid)")
        val dumpPath = "/sdcard/muse_window_dump_${System.currentTimeMillis()}_$displayId.xml"
        try {
            val dump = exec("uiautomator dump --display-id $displayId --compressed $dumpPath")
            if (!dump.isSuccess) {
                return@withContext ScreenInfo(source = "shell-display($displayId,unavailable)")
            }
            val xml = exec("cat $dumpPath").getOrDefault("")
            val nodes = parseUiAutomatorXml(xml)
            val displayDims = parseVirtualDisplaySize(displayId, nodes)
            ScreenInfo(
                nodes = nodes,
                screenWidth = displayDims.first,
                screenHeight = displayDims.second,
                source = "shell-display:$displayId",
            )
        } catch (error: Exception) {
            Logger.w(TAG, "uiautomator display dump failed($displayId): ${error.message}")
            ScreenInfo(source = "shell-display($displayId,error)")
        } finally {
            exec("rm $dumpPath")
        }
    }

    override suspend fun currentPackage(): String? = withContext(Dispatchers.IO) {
        val result = exec("dumpsys window | grep mCurrentFocus")
        result.getOrNull()?.let { output ->
            Regex("([\\w.]+)/[\\w.\$]+").find(output)?.groupValues?.get(1)
        }
    }

    // ── 输入动作 ──────────────────────────────────────────────

    override suspend fun tap(x: Int, y: Int): Boolean = exec("input tap $x $y").isSuccess

    override suspend fun longPress(x: Int, y: Int, durationMs: Long): Boolean = withContext(Dispatchers.IO) {
        // input swipe 同坐标 + 时长 模拟长按
        exec("input swipe $x $y $x $y $durationMs").isSuccess
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean =
        exec("input swipe $x1 $y1 $x2 $y2 $durationMs").isSuccess

    override suspend fun inputText(text: String): Boolean = withContext(Dispatchers.IO) {
        // input text 不支持中文;且把文本直接拼进 sh -c 存在命令注入风险。
        // 仅当文本纯 ASCII 且不含 shell 元字符($、反引号、;、&、|、<、>)时才走
        // input text 快速路径;其余一律走剪贴板 + KEYCODE_PASTE(文本经 ClipData,
        // 不经过 shell 文本内插,无注入面)。
        val safeAscii = text.all { it.code < 128 } && !SHELL_META_REGEX.containsMatchIn(text)
        if (safeAscii) {
            val escaped = text.replace(" ", "%s").replace("\"", "\\\"")
            exec("input text \"$escaped\"").isSuccess
        } else {
            // 主线程写剪贴板后通过 KEYCODE_PASTE = 279 粘贴，避免 IO 线程触碰 ClipboardManager
            try {
                withContext(Dispatchers.Main) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("auto", text))
                }
                exec("input keyevent 279").isSuccess
            } catch (e: Exception) {
                Logger.w(TAG, "inputText i18n failed: ${e.message}")
                false
            }
        }
    }

    override suspend fun pressKey(keyCode: Int): Boolean = exec("input keyevent $keyCode").isSuccess

    override suspend fun launchApp(packageName: String): Boolean = if (!PACKAGE_NAME_REGEX.matches(packageName)) {
        Logger.w(TAG, "launchApp 拒绝非法包名(可能含 shell 元字符): $packageName")
        false
    } else {
        exec("monkey -p $packageName -c android.intent.category.LAUNCHER 1").isSuccess
    }

    override suspend fun openNotifications(): Boolean = withContext(Dispatchers.IO) {
        // 展开通知栏: cmd statusbar expand-notifications (API 24+) 或 service call
        val result = if (Build.VERSION.SDK_INT >= 24) {
            exec("cmd statusbar expand-notifications")
        } else {
            exec("service call statusbar 1")
        }
        result.isSuccess
    }

    override suspend fun openQuickSettings(): Boolean = withContext(Dispatchers.IO) {
        val result = if (Build.VERSION.SDK_INT >= 24) {
            exec("cmd statusbar expand-settings")
        } else {
            exec("service call statusbar 2")
        }
        result.isSuccess
    }

    // ── 命令执行 ──────────────────────────────────────────────

    data class ExecResult(val exitCode: Int, val stdout: String) {
        fun isSuccess() = exitCode == 0
        fun getOrDefault(default: String) = if (isSuccess()) stdout else default
    }

    /** v2.x: 带退出码的详细执行结果(输出为 stdout+stderr 合并,供 device_shell 反馈使用)。 */
    data class ExecDetail(val exitCode: Int, val output: String)

    /**
     * 单条命令的超时。`input` / `screencap` 都是秒级；15s 足够，且能兜住「命令挂死」。
     * internal 是为了让测试能调小（不用真等 15 秒）。
     */
    internal var commandTimeoutMs: Long = 15_000L

    private data class ProcResult(val exit: Int, val output: String, val timedOut: Boolean)

    /**
     * 执行一条本地命令并**强制超时**。
     *
     * 旧实现是 `bufferedReader().readText()` 然后 `waitFor()` —— 两个都是无界阻塞：
     * 只要子进程不关 stdout（或干脆卡住），自动化那个 `Mutex` 会被永久占住，
     * 之后所有点击/读屏全部排队等死。这里改为：
     *  - 读流放在独立线程，主线程 `waitFor(timeout)`；
     *  - 超时就 `destroyForcibly()`，并把已读到的部分带回去（便于排查）。
     */
    private fun runProcess(command: String, redirectErrorStream: Boolean): ProcResult {
        val proc = ProcessBuilder(shellPrefix + listOf("-c", command))
            .redirectErrorStream(redirectErrorStream)
            .start()
        val buffer = StringBuilder()
        val reader = Thread {
            runCatching {
                proc.inputStream.bufferedReader().use { r ->
                    val chunk = CharArray(4096)
                    while (true) {
                        val n = r.read(chunk)
                        if (n < 0) break
                        synchronized(buffer) { buffer.append(chunk, 0, n) }
                    }
                }
            }
        }.apply {
            isDaemon = true
            name = "muse-shell-reader"
            start()
        }

        val finished = runCatching { proc.waitFor(commandTimeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!finished) {
            runCatching { proc.destroyForcibly() }
            runCatching { reader.join(1_000) }
            return ProcResult(-1, synchronized(buffer) { buffer.toString() }, timedOut = true)
        }
        runCatching { reader.join(2_000) }
        return ProcResult(proc.exitValue(), synchronized(buffer) { buffer.toString() }, timedOut = false)
    }

    /** 执行 shell 命令,返回 stdout 字符串。open 供 RootExecutor 覆写为 libsu 持久 shell。 */
    open suspend fun exec(command: String): Result<String> = withContext(Dispatchers.IO) {
        if (shizukuAuthorizer != null) {
            if (!shizukuAuthorizer.checkPermission()) {
                return@withContext Result.failure(IllegalStateException("Shizuku 未授权"))
            }
            val result = shizukuAuthorizer.execute(command)
            return@withContext if (result.isSuccess) {
                Result.success(result.stdout)
            } else {
                Logger.w(
                    TAG,
                    "Shizuku exec failed (exit=${result.exitCode}, verb=${sanitizeShellCommandForLog(command)})",
                )
                Result.failure(IllegalStateException(result.stderr.ifBlank { "Shizuku 命令执行失败" }))
            }
        }
        runCatching {
            val result = runProcess(command, redirectErrorStream = true)
            if (result.timedOut) {
                Logger.w(TAG, "exec 超时(${commandTimeoutMs}ms, verb=${sanitizeShellCommandForLog(command)})")
                error("命令超时(${commandTimeoutMs}ms)：${sanitizeShellCommandForLog(command)}")
            }
            if (result.exit != 0) {
                Logger.w(TAG, "exec failed (exit=${result.exit}, verb=${sanitizeShellCommandForLog(command)})")
            }
            result.output
        }.onFailure { Logger.w(TAG, "exec error: ${it.message}") }
    }

    /**
     * v2.x 自动化一期:带退出码的详细执行 —— 供 [io.zer0.muse.automation.core.AutomationManager.execTiered]
     * 与 device_shell 使用。Shizuku 模式保留 stdout/stderr 分块;本地( su )模式合并输出流。
     */
    open suspend fun execDetailed(command: String): ExecDetail = withContext(Dispatchers.IO) {
        if (shizukuAuthorizer != null) {
            if (!shizukuAuthorizer.checkPermission()) {
                return@withContext ExecDetail(-1, "Shizuku 未授权")
            }
            val result = shizukuAuthorizer.executeForTool(command)
            val merged = buildString {
                append(result.stdout)
                if (result.stderr.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append("[stderr]\n").append(result.stderr)
                }
            }
            return@withContext ExecDetail(result.exitCode, merged)
        }
        runCatching {
            val result = runProcess(command, redirectErrorStream = true)
            if (result.timedOut) {
                Logger.w(TAG, "execDetailed 超时(${commandTimeoutMs}ms, verb=${sanitizeShellCommandForLog(command)})")
            }
            ExecDetail(
                if (result.timedOut) -1 else result.exit,
                if (result.timedOut) "命令超时(${commandTimeoutMs}ms)" else result.output,
            )
        }.getOrElse { e ->
            Logger.w(TAG, "execDetailed error: ${e.message}")
            ExecDetail(-1, e.message ?: "执行失败")
        }
    }

    /**
     * exit=-1 的含义解释，供模型侧工具在失败时附上。
     *
     * -1 不是命令的退出码，而是「这条命令没能拿到退出码」。它有两种可能：通道根本没起来
     * （命令没执行），或命令执行了但结果没能回传。两者的下一步完全不同 —— 只报一个 -1，
     * 模型会原样重发同一条命令，带副作用的命令就被做两遍。
     *
     * @return 非 Shizuku 模式（含 [RootExecutor]）返回 null：那里的 -1 只有超时一种来源，
     *   输出文本里已经写明，不需要再解释一遍。
     */
    fun describeChannelFailure(): String? {
        val authorizer = shizukuAuthorizer ?: return null
        return buildString {
            append("[执行路径] ").append(authorizer.lastExecutionPath)
            append("\n[含义] exit=-1 是通道级失败,不是命令的退出码:")
            append("命令可能根本没执行,也可能执行了但结果没能回传。")
            append("\n[下一步] 不要原样重发这条命令。先请用户确认 Shizuku 正在运行且已授权 Muse")
            append("(设置 → 权限配置向导);再用一条只读命令(如 `echo ok`)确认通道是否恢复;")
            append("若刚才那条命令带副作用,用只读命令核实它是否已经生效,再决定要不要重做。")
        }
    }

    private suspend fun execBinary(command: String): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            val proc = ProcessBuilder(shellPrefix + listOf("-c", command))
                .redirectErrorStream(false)
                .start()
            // 二进制输出（截图）同样不能无界等待：读流放线程，主线程带超时 waitFor。
            val out = java.io.ByteArrayOutputStream()
            val reader = Thread {
                runCatching {
                    proc.inputStream.use { input ->
                        val chunk = ByteArray(8192)
                        while (true) {
                            val n = input.read(chunk)
                            if (n < 0) break
                            synchronized(out) { out.write(chunk, 0, n) }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                name = "muse-shell-binary-reader"
                start()
            }

            val finished = runCatching { proc.waitFor(commandTimeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!finished) {
                runCatching { proc.destroyForcibly() }
                error("命令超时(${commandTimeoutMs}ms)：${sanitizeShellCommandForLog(command)}")
            }
            runCatching { reader.join(2_000) }
            synchronized(out) { out.toByteArray() }
        }
    }

    // ── uiautomator dump ──────────────────────────────────────

    private suspend fun dumpUiAutomator(): List<UiNode> = withContext(Dispatchers.IO) {
        try {
            // uiautomator dump 把 XML 写到文件,再读出来解析
            val dumpPath = "/sdcard/window_dump_${System.currentTimeMillis()}.xml"
            exec("uiautomator dump --compressed $dumpPath")
            val xml = exec("cat $dumpPath").getOrDefault("")
            exec("rm $dumpPath") // 清理
            parseUiAutomatorXml(xml)
        } catch (e: Exception) {
            Logger.w(TAG, "uiautomator dump failed: ${e.message}")
            emptyList()
        }
    }

    private fun parseUiAutomatorXml(xml: String): List<UiNode> {
        if (xml.isBlank()) return emptyList()
        val nodes = mutableListOf<UiNode>()
        // 轻量正则解析(不引 XML 解析器): 提取 <node ... />
        val nodeRegex = Regex("<node\\b([^>]*?)/?>")
        for (match in nodeRegex.findAll(xml)) {
            val attrs = match.groupValues[1]
            fun attr(name: String): String? = Regex("$name=\"([^\"]*)\"").find(attrs)?.groupValues?.get(1)

            val isPassword = attr("password") == "true"
            val text = if (isPassword) null else unescapeXml(attr("text"))?.takeIf { it.isNotBlank() }
            val desc = if (isPassword) null else unescapeXml(attr("content-desc"))?.takeIf { it.isNotBlank() }
            val clickable = attr("clickable") == "true"
            val editable = attr("class")?.contains("EditText") == true
            val scrollable = attr("scrollable") == "true"
            val enabled = attr("enabled") != "false"
            val checked = when (attr("checked")) {
                "true" -> true
                "false" -> false
                else -> null
            }
            // bounds="[x1,y1][x2,y2]"
            val bounds = attr("bounds")?.let { b ->
                Regex("\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]").find(b)?.let { m ->
                    intArrayOf(
                        m.groupValues[1].toInt(),
                        m.groupValues[2].toInt(),
                        m.groupValues[3].toInt(),
                        m.groupValues[4].toInt(),
                    )
                }
            }

            // 只要有信息的节点
            if (isPassword || text != null || desc != null || clickable || editable) {
                nodes.add(
                    UiNode(
                        text = text,
                        contentDescription = desc,
                        className = attr("class"),
                        viewIdResourceName = attr("resource-id"),
                        boundsLeft = bounds?.get(0) ?: 0,
                        boundsTop = bounds?.get(1) ?: 0,
                        boundsRight = bounds?.get(2) ?: 0,
                        boundsBottom = bounds?.get(3) ?: 0,
                        isClickable = clickable,
                        isEditable = editable,
                        isScrollable = scrollable,
                        isChecked = checked,
                        isEnabled = enabled,
                        isProtectedInput = isPassword,
                        packageName = attr("package"),
                    ),
                )
            }
        }
        return nodes
    }

    private suspend fun parseVirtualDisplaySize(displayId: Int, nodes: List<UiNode>): Pair<Int, Int> {
        val wmOut = runCatching { exec("wm size -d $displayId").getOrNull() }.getOrNull()
        val wmMatch = wmOut?.let { Regex("(\\d+)x(\\d+)").find(it) }
        if (wmMatch != null) {
            val w = wmMatch.groupValues[1].toIntOrNull() ?: 0
            val h = wmMatch.groupValues[2].toIntOrNull() ?: 0
            if (w > 0 && h > 0) return w to h
        }
        val maxRight = nodes.maxOfOrNull { it.boundsRight } ?: 0
        val maxBottom = nodes.maxOfOrNull { it.boundsBottom } ?: 0
        if (maxRight in 320..1920 && maxBottom in 320..2560) return maxRight to maxBottom
        return 720 to 1280
    }

    companion object {
        private const val TAG = "ShellExec"

        /** shell 元字符:出现在插值文本中即视为命令注入风险,改用剪贴板路径绕过内插。 */
        private val SHELL_META_REGEX = Regex("[\$`;&|<>]")

        private fun unescapeXml(raw: String?): String? = raw
            ?.replace("&amp;", "&")
            ?.replace("&lt;", "<")
            ?.replace("&gt;", ">")
            ?.replace("&quot;", "\"")
            ?.replace("&apos;", "'")

        /** 合法包名白名单(仅字母数字点下划线),拒绝含 shell 元字符的包名注入。 */
        private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_.]*\$")
    }
}
