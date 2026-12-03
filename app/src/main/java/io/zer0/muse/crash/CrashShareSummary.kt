package io.zer0.muse.crash

import java.io.File

internal object CrashShareSummary {
    private const val MAX_INPUT_CHARS = 128 * 1024
    private const val MAX_LINES = 64
    private const val MAX_SYMBOL_CHARS = 240
    private val packagePrefixes = listOf(
        "io.zer0.", "android.", "androidx.", "com.android.", "dalvik.", "libcore.",
        "java.", "javax.", "kotlin.", "kotlinx.", "okhttp3.", "okio.",
    )
    private val type = Regex("""^(?:(Caused by|Suppressed):\s+)?([A-Za-z_$][A-Za-z0-9_$.]*)(?::.*)?$""")
    private val frame = Regex("""^at ([A-Za-z_$][A-Za-z0-9_$.<>-]*)\(([^()]*)\)$""")
    private val obfuscatedFrame = Regex("""^[a-z][a-z0-9]{0,3}(?:\$[A-Za-z0-9]{1,5})*\.(?:[A-Za-z][A-Za-z0-9]{0,3}|invokeSuspend|<init>|<clinit>)$""")
    private val obfuscatedSource = Regex("""^(?:SourceFile|Unknown Source|r8-map-id-[a-f0-9]{7,64})(?::[0-9]{1,7})?$""")
    private val sourceLine = Regex(""":([0-9]{1,7})$""")
    private val heap = Regex("""^Heap: used ([0-9]{1,8})MB / max ([0-9]{1,8})MB$""")

    fun read(file: File): String = file.bufferedReader().use { reader ->
        val buffer = CharArray(MAX_INPUT_CHARS)
        var size = 0
        while (size < buffer.size) {
            val count = reader.read(buffer, size, buffer.size - size)
            if (count < 0) break
            size += count
        }
        fromTrace(String(buffer, 0, size))
    }

    fun fromTrace(trace: String): String {
        val lines = trace.take(MAX_INPUT_CHARS).lineSequence()
            .mapNotNull { project(it.trim()) }
            .take(MAX_LINES)
            .toList()
        return if (lines.isEmpty()) "stack=unavailable" else lines.joinToString("\n")
    }

    private fun project(line: String): String? {
        if (line == "OutOfMemory: true" || line == "OutOfMemory: false" || heap.matches(line)) return line
        frame.matchEntire(line)?.let { found ->
            val symbol = found.groupValues[1]
            val source = found.groupValues[2]
            if (symbol.length > MAX_SYMBOL_CHARS) return null
            val isObfuscated = obfuscatedFrame.matches(symbol) && obfuscatedSource.matches(source)
            if (!isShareableSymbol(symbol) && !isObfuscated) return null
            val number = sourceLine.find(source)?.groupValues?.get(1)
            val location = if (number == null) "Unknown Source" else "SourceFile:$number"
            return "    at $symbol($location)"
        }
        val found = type.matchEntire(line) ?: return null
        val symbol = found.groupValues[2]
        if (!isShareableSymbol(symbol) || !symbol.endsWithThrowableName()) return null
        val prefix = found.groupValues[1]
        return if (prefix.isEmpty()) symbol else "$prefix: $symbol"
    }

    private fun isShareableSymbol(symbol: String): Boolean =
        symbol.length <= MAX_SYMBOL_CHARS && packagePrefixes.any(symbol::startsWith)

    private fun String.endsWithThrowableName(): Boolean =
        endsWith("Exception") || endsWith("Error") || endsWith("Throwable")
}
