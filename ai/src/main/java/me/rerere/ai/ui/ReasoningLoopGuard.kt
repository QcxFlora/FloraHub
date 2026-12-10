package me.rerere.ai.ui

/**
 * 思考内容复读的检测。
 *
 * 长上下文里模型偶尔会陷进复读：「执行。执行。执行。」能连着写几百遍，然后把这堆内容当成
 * 还没做完的理由继续复读。复读还会被存进消息，下一轮又原样喂回去，越陷越深，整轮对话就废了。
 *
 * 这里只负责认出来：末尾是不是同一个短片段连续重复。判定为复读之后由调用方停止累积思考，
 * 上下文里就不会再留下让模型接着复读的引子。
 */
internal object ReasoningLoopGuard {
    /** 连续重复这么多次才算复读；正常表达的排比远达不到 */
    private const val MIN_REPEATS = 6

    /** 复读片段最长这么多个字符：「先看 release.yml 的 secret 需求。」这种整句复读也能认出来 */
    private const val MAX_UNIT = 40

    /** 只看末尾这么多字符：前面写得再啰嗦也不影响判断 */
    private const val WINDOW = 1024

    fun isLooping(text: String): Boolean {
        val tail = text.takeLast(WINDOW).trimEnd()
        if (tail.length < MIN_REPEATS * 2) return false
        for (unit in 2..MAX_UNIT) {
            if (tail.length < unit * MIN_REPEATS) break
            val sample = tail.substring(tail.length - unit)
            // 全是空白或标点的重复（分隔线之类）不算，避免把正常排版当成复读
            if (sample.isBlank() || sample.all { !it.isLetterOrDigit() }) continue
            var repeats = 1
            var start = tail.length - unit
            while (start - unit >= 0 && tail.regionMatches(start - unit, sample, 0, unit)) {
                repeats++
                start -= unit
                if (repeats >= MIN_REPEATS) return true
            }
        }
        return false
    }
}
