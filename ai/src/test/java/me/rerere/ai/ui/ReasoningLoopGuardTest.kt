package me.rerere.ai.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReasoningLoopGuardTest {
    @Test
    fun `repeated short segments are recognised as a loop`() {
        assertTrue(ReasoningLoopGuard.isLooping("执行。".repeat(8)))
        assertTrue(ReasoningLoopGuard.isLooping("时间紧。执行。".repeat(6)))
        assertTrue(ReasoningLoopGuard.isLooping("先看 release.yml 的 secret 需求。".repeat(6)))
    }

    @Test
    fun `a loop is recognised even after a long normal prefix`() {
        val prefix = "先检查构建脚本，再确认签名配置，然后跑测试。".repeat(10)
        assertTrue(ReasoningLoopGuard.isLooping(prefix + "执行。".repeat(20)))
    }

    @Test
    fun `ordinary reasoning is left alone`() {
        assertFalse(ReasoningLoopGuard.isLooping("先看文件，再改代码，最后跑测试。"))
        assertFalse(ReasoningLoopGuard.isLooping("执行。执行。执行。"))
        assertFalse(ReasoningLoopGuard.isLooping(""))
        // 分隔线这类纯标点重复不算复读
        assertFalse(ReasoningLoopGuard.isLooping("-".repeat(40)))
    }
}
