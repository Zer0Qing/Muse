package io.zer0.muse.web.a2a

/**
 * A2A 任务簿（有界、归属可判定）。
 *
 * 终态提交有单一入口：取消只允许 WORKING；beginCommit 只允许 WORKING；
 * complete/fail 只允许 COMMITTING；普通 record 不覆盖已登记终态。
 */
internal class A2aTaskRegistry(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {

    private val tasks = LinkedHashMap<String, A2aTask>()

    val size: Int
        get() = synchronized(tasks) { tasks.size }

    /** 登记非终态快照。已登记终态不可被普通 record 覆盖。 */
    fun record(task: A2aTask): A2aTask = synchronized(tasks) {
        val existing = tasks[task.id]
        if (existing != null && isTerminal(existing.state)) {
            existing
        } else {
            store(task)
        }
    }

    fun get(taskId: String): A2aTask? = synchronized(tasks) { tasks[taskId] }

    fun isOwned(taskId: String): Boolean = synchronized(tasks) { tasks.containsKey(taskId) }

    fun isCancelable(taskId: String): Boolean = synchronized(tasks) {
        tasks[taskId]?.state == A2aTaskState.WORKING
    }

    /** 原子取消：只有 WORKING 能变成 CANCELED。 */
    fun cancelOnce(taskId: String): A2aTask? = synchronized(tasks) {
        val current = tasks[taskId] ?: return null
        if (current.state != A2aTaskState.WORKING) return null
        val canceled = current.copy(state = A2aTaskState.CANCELED, error = null)
        store(canceled)
        canceled
    }

    /** 原子取得提交权：只有 WORKING 能变成 COMMITTING。 */
    fun beginCommit(taskId: String): Boolean = synchronized(tasks) {
        val current = tasks[taskId] ?: return false
        if (current.state != A2aTaskState.WORKING) return false
        store(current.copy(state = A2aTaskState.COMMITTING))
        true
    }

    /** 原子完成：只有 COMMITTING 能发布 COMPLETED/FAILED。 */
    fun finishCommit(taskId: String, terminal: A2aTask): Boolean = synchronized(tasks) {
        val current = tasks[taskId] ?: return false
        if (current.state != A2aTaskState.COMMITTING) return false
        if (terminal.state != A2aTaskState.COMPLETED && terminal.state != A2aTaskState.FAILED) return false
        store(terminal)
        true
    }

    /** 兼容早期调用：只有 WORKING/COMMITTING 可直接置终态。 */
    fun finishOnce(taskId: String, terminal: A2aTask): Boolean = synchronized(tasks) {
        val current = tasks[taskId] ?: return false
        if (!isTerminal(terminal.state)) return false
        if (current.state != A2aTaskState.WORKING && current.state != A2aTaskState.COMMITTING) return false
        store(terminal)
        true
    }

    /** 登记一个RUNNING任务；重复 id 不覆盖现有任务。 */
    fun registerWorking(task: A2aTask): Boolean = synchronized(tasks) {
        if (tasks.containsKey(task.id)) return false
        store(task)
        true
    }

    private fun store(task: A2aTask): A2aTask {
        tasks.remove(task.id)
        tasks[task.id] = task
        while (tasks.size > maxEntries) {
            val oldest = tasks.keys.firstOrNull() ?: break
            tasks.remove(oldest)
        }
        return task
    }

    private fun isTerminal(state: String): Boolean = state in setOf(
        A2aTaskState.COMPLETED,
        A2aTaskState.FAILED,
        A2aTaskState.CANCELED,
    )

    companion object {
        const val DEFAULT_MAX_ENTRIES = 64
    }
}
