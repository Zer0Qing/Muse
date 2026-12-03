package io.zer0.muse.intent

import kotlin.math.abs

/**
 * AUD-20261011-TASKER-ABUSE: Tasker 广播入口的三道成本防线(纯判定,可单测)。
 *
 * 背景:TaskerTriggerReceiver 为 exported=true 且无 permission 的广播入口,
 * 任意应用可循环触发计费 LLM 补全。已验证的缓解:completeText 不带 tools,
 * 外部广播无法间接触发工具执行、无用户数据外泄面 —— 因此缺口是**成本滥用**
 * 与通知垃圾,而非权限提升。
 *
 * 三道防线:
 *  1) 总开关(默认关闭):用户没在设置里启用过就不响应;
 *  2) 长度上限:超长 prompt 直通计费模型,必须拒绝;
 *  3) 限频:同一广播在最小间隔内重复到达即节流。
 */
internal object TaskerTriggerGuard {

    /** 限频判定与占用必须在同一临界区完成，否则并发广播会共用旧时间戳。 */
    private val claimLock = Any()
    private var claimedAtMs: Long? = null

    /** 判定结果。 */
    enum class Decision {
        ACCEPTED,
        REJECTED_DISABLED,
        REJECTED_BLANK,
        REJECTED_TOO_LONG,
        REJECTED_THROTTLED,
    }

    /** prompt 最大字符数(超出直接拒绝,避免巨型文本直通计费)。 */
    const val MAX_PROMPT_LENGTH = 4_000

    /** 最小触发间隔(毫秒):期间内的重复广播一律节流。 */
    const val MIN_INTERVAL_MS = 5_000L

    data class Claim(val decision: Decision, val acceptedAtMs: Long?)

    /**
     * 原子完成"检查上次时间 + 占用本次时间"。
     * 只有 ACCEPTED 时才推进 [lastAcceptedAtMs]，并发调用不会同时通过限频。
     */
    fun tryClaim(
        enabled: Boolean,
        promptLength: Int,
        nowMs: Long,
        lastAcceptedAtMs: Long?,
        maxPromptLength: Int = MAX_PROMPT_LENGTH,
        minIntervalMs: Long = MIN_INTERVAL_MS,
    ): Claim = synchronized(claimLock) {
        val decision = evaluate(enabled, promptLength, maxPromptLength, nowMs, lastAcceptedAtMs, minIntervalMs)
        Claim(decision, if (decision == Decision.ACCEPTED) nowMs else lastAcceptedAtMs)
    }

    /** 进程内单一时间戳的原子占用；并发广播不会共用旧值。 */
    fun claimFromProcess(enabled: Boolean, promptLength: Int): Decision = synchronized(claimLock) {
        claimFromProcess(enabled, promptLength, android.os.SystemClock.elapsedRealtime())
    }

    internal fun claimFromProcess(enabled: Boolean, promptLength: Int, nowMs: Long): Decision = synchronized(claimLock) {
        val claim = tryClaim(enabled, promptLength, nowMs, claimedAtMs)
        claimedAtMs = claim.acceptedAtMs
        claim.decision
    }

    /** 仅供测试复位进程内时间戳。 */
    internal fun resetClaimForTest() {
        synchronized(claimLock) { claimedAtMs = null }
    }

    @Suppress("ReturnCount", "CyclomaticComplexMethod", "LongParameterList")
    fun evaluate(
        enabled: Boolean,
        promptLength: Int,
        maxPromptLength: Int = MAX_PROMPT_LENGTH,
        nowMs: Long,
        lastAcceptedAtMs: Long?,
        minIntervalMs: Long = MIN_INTERVAL_MS,
    ): Decision {
        if (!enabled) return Decision.REJECTED_DISABLED
        if (promptLength <= 0) return Decision.REJECTED_BLANK
        if (promptLength > maxPromptLength) return Decision.REJECTED_TOO_LONG
        val last = lastAcceptedAtMs
        // 按与上次放行时刻的绝对差判窗口，而不是只看 now >= last。
        // 并发广播的到达顺序不定：先放行 now=1005、后到 now=1001，单向比较会把
        // 更早的时刻当成「间隔已过」再放行一次，限频就形同虚设。
        // 绝对差同时保留原有容错：真正的时间回拨差得够远仍放行，不会永久阻塞。
        if (last != null && abs(nowMs - last) < minIntervalMs) {
            return Decision.REJECTED_THROTTLED
        }
        return Decision.ACCEPTED
    }
}
