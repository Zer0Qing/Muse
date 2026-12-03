package io.zer0.muse.automation.appcontrol

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import io.zer0.common.Logger
import io.zer0.common.Result
import io.zer0.common.resultOf
import io.zer0.muse.R
import io.zer0.muse.automation.core.AutomationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 应用控制的 Android 实现：把 [AppControlCore] 的决策落到 PackageManager / Intent / 设备命令上。
 *
 * 分工：
 *  - 需要越过应用沙盒的动作（强停 / 清数据 / 卸载）→ `AutomationManager.execTiered`
 *    （Shizuku 优先、Root 兜底，与设备命令同一条路径，不在工具层拼 shell）；
 *  - 其余动作（列出 / 启动 / 打开设置页）→ PackageManager 与 Intent，**不需要任何自动化授权**，
 *    这也是"用户不装任何额外能力时 Agent 仍能干活"的部分。
 */
class AndroidAppController(
    private val context: Context,
    private val manager: AutomationManager,
) {
    /**
     * 列出可启动应用。
     *
     * 只列出当前 Android 用户可见且有启动入口的应用。
     */
    suspend fun listLaunchableApps(): List<InstalledAppInfo> = queryLaunchableApps().getOrNull().orEmpty()

    internal suspend fun queryLaunchableApps(): Result<List<InstalledAppInfo>> = withContext(Dispatchers.IO) {
        resultOf {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            // 两个重载的返回类型无法在同一个 if 表达式里统一（Kotlin 会推成 Any），
            // 因此分支各自完成查询后再合并。
            val resolved: List<android.content.pm.ResolveInfo> =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(
                        intent,
                        android.content.pm.PackageManager.ResolveInfoFlags.of(0L),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(intent, 0)
                }
            resolved.mapNotNull { info ->
                val activity = info.activityInfo ?: return@mapNotNull null
                val pkg = activity.packageName
                val appInfo = activity.applicationInfo
                InstalledAppInfo(
                    packageName = pkg,
                    label = appInfo?.let { appLabel(pm, it, pkg) } ?: pkg,
                    versionName = runCatching {
                        @Suppress("DEPRECATION")
                        pm.getPackageInfo(pkg, 0).versionName.orEmpty()
                    }.getOrDefault(""),
                    system = (appInfo?.flags ?: 0) and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0,
                    self = pkg == context.packageName,
                )
            }.distinctBy { it.packageName }
        }.onError { _, error -> Logger.w(TAG, "Application query failed: ${error?.javaClass?.simpleName}") }
    }

    private fun appLabel(pm: PackageManager, info: ApplicationInfo, fallback: String): String =
        resultOf { pm.getApplicationLabel(info).toString().trim() }
            .onError { _, error -> Logger.w(TAG, "Application label unavailable: ${error?.javaClass?.simpleName}") }
            .getOrNull()?.takeIf(String::isNotEmpty) ?: fallback

    /** 当前通道可用性（探测失败一律视为不可用，不谎报能力）。 */
    suspend fun channels(): ChannelAvailability = runCatching {
        val state = manager.permissionState.value.let { cached ->
            if (cached.shellEnabled || cached.rootEnabled) {
                cached
            } else {
                manager.refreshPermissions()
            }
        }
        ChannelAvailability(shell = state.shellEnabled, root = state.rootEnabled)
    }.getOrElse {
        Logger.w(TAG, "通道探测失败: ${it.message}")
        ChannelAvailability(shell = false, root = false)
    }

    /**
     * 执行一次应用控制动作。
     *
     * @param query 包名或应用名
     */
    suspend fun perform(action: AppControlAction, query: String): AppActionResult {
        val input = query.trim()
        val direct = input.takeIf(AppControlCore::isValidPackageName)
        val needsElevation = action in AppControlCore.actionsNeedingElevation()
        val candidates = if (direct == null) {
            val installed = queryLaunchableApps().getOrNull()
                ?: return AppActionResult.Failed(context.getString(R.string.tool_installed_apps_failed))
            AppControlCore.matchCandidates(installed, input)
        } else {
            emptyList()
        }
        if (candidates.size > 1) {
            return AppActionResult.Unavailable(
                UnavailableReason.AMBIGUOUS_TARGET,
                candidates.map { it.packageName }.sorted().take(10),
            )
        }
        val packageName = direct ?: candidates.singleOrNull()?.packageName
            ?: return AppActionResult.Unavailable(UnavailableReason.PACKAGE_NOT_FOUND)
        val target = if (needsElevation) {
            when (val result = inspectPackage(packageName)) {
                is Result.Success -> result.data
                is Result.Error -> {
                    if (result.throwable is PackageManager.NameNotFoundException) {
                        return AppActionResult.Unavailable(UnavailableReason.PACKAGE_NOT_FOUND)
                    }
                    return AppActionResult.Failed(context.getString(R.string.tool_installed_apps_failed))
                }
            }
        } else {
            candidates.singleOrNull()
        }
        val channels = if (needsElevation) channels() else ChannelAvailability(shell = false, root = false)
        val decision = AppControlCore.evaluate(action, packageName, channels, target)
        return if (decision !is AppActionResult.Success) {
            decision
        } else {
            when (action) {
                AppControlAction.LAUNCH -> launchViaIntent(packageName)
                AppControlAction.OPEN_APP_SETTINGS -> openAppSettings(packageName)
                AppControlAction.FORCE_STOP,
                AppControlAction.CLEAR_DATA,
                AppControlAction.UNINSTALL,
                -> runDeviceCommand(action, packageName)
            }
        }
    }

    private suspend fun inspectPackage(packageName: String): Result<InstalledAppInfo> = withContext(Dispatchers.IO) {
        resultOf {
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            val info = pm.getApplicationInfo(packageName, 0)
            InstalledAppInfo(
                packageName = packageName,
                label = packageName,
                versionName = "",
                system = info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
                self = packageName == context.packageName,
            )
        }.onError { _, error -> Logger.w(TAG, "Target application metadata unavailable: ${error?.javaClass?.simpleName}") }
    }

    /** 启动应用：优先应用自身 Intent（无需授权），失败再退到无障碍/通道。 */
    private suspend fun launchViaIntent(packageName: String): AppActionResult {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
        if (intent != null) {
            val ok = runCatching {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                true
            }.onFailure { Logger.w(TAG, "Intent 启动失败: ${it.message}") }.getOrDefault(false)
            if (ok) return AppActionResult.Success(ExecutionChannel.APP)
        }
        // 无启动 Intent（如被隐藏的应用）→ 交给分层通道
        return if (manager.launchApp(packageName)) {
            AppActionResult.Success(ExecutionChannel.APP)
        } else {
            AppActionResult.Failed("无法启动 $packageName（无启动入口且自动化通道不可用）")
        }
    }

    /** 打开该应用的系统设置详情页（无需自动化授权，用户可自行改权限/清数据）。 */
    private suspend fun openAppSettings(packageName: String): AppActionResult {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent) }
            .map { AppActionResult.Success(ExecutionChannel.APP) }
            .getOrElse {
                Logger.w(TAG, "打开应用设置页失败: ${it.message}")
                AppActionResult.Failed("无法打开 $packageName 的设置页")
            }
    }

    /** 越过应用沙盒的动作：统一走 execTiered（Shizuku 优先、Root 兜底）。 */
    private suspend fun runDeviceCommand(action: AppControlAction, packageName: String): AppActionResult {
        val command = AppControlCore.buildCommand(action, packageName)
        // A failed or interrupted transport can leave the action applied. Do not send it through a second channel.
        val executed = command?.let { manager.execTiered(it, retryOnFailure = false) }
        return when {
            command == null -> AppActionResult.Failed("内部错误：动作 $action 未登记设备命令")
            // 两档通道都不可用：如实回报缺少能力，让模型向用户说明
            executed == null -> AppActionResult.Unavailable(UnavailableReason.NEED_SHELL_OR_ROOT)
            else -> {
                val (channelName, detail) = executed
                val via = if (channelName == "Root") ExecutionChannel.ROOT else ExecutionChannel.SHELL
                val ok = AppControlCore.reportsSuccess(action, detail.exitCode, detail.output)
                if (ok) {
                    AppActionResult.Success(via)
                } else {
                    AppActionResult.Failed(detail.output.take(512).ifBlank { "系统未确认操作完成（退出码 ${detail.exitCode}）" })
                }
            }
        }
    }

    private companion object {
        const val TAG = "AndroidAppController"
    }
}
