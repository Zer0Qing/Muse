package io.zer0.muse.workspace

internal object WorkspaceToolScope {
    // 这些入口直接使用宿主的文件权限，无法逐次校验工作区的目录作用域。
    private val unrestrictedTools = setOf(
        "terminal_exec",
        "terminal_job_start",
        "terminal_job_status",
        "terminal_job_list",
        "execute_shell",
        "termux_exec",
        "execute_node_script",
        "execute_python_script",
        "read_file",
        "write_file",
        "list_dir",
        "delete_file",
        "file_exists",
        "file_download",
        "read_public_file",
        "save_to_downloads",
        "list_public_files",
    )

    suspend fun refusal(
        toolName: String,
        sessionId: String?,
        bindings: WorkspaceSessionBindingStore,
    ): String? {
        if (toolName !in unrestrictedTools || sessionId.isNullOrBlank()) return null
        return if (bindings.allowedMountIds(sessionId) != null) {
            "此会话按目录授权，请使用工作区工具处理已授权的文件。"
        } else {
            null
        }
    }
}
