package io.zer0.muse.knowledge

import io.zer0.muse.knowledge.ingest.ParsedBlock
import io.zer0.muse.knowledge.ingest.StructuredChunker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M10 的前置验证：结构化分块必须保留原文页码/章节定位。
 *
 * 生产导入仍关闭；本测试先证明默认单块重建的假设不成立、
 * 结构化分块能在任意物理块粒度下保留定位，避免直接切流丢引用。
 */
class KnowledgeStructuredLocatorTest {

    private val chunker = StructuredChunker(chunkSize = 8, chunkOverlap = 2)

    @Test
    fun `structured chunks keep page and section locators`() {
        val blocks = listOf(
            ParsedBlock(text = "第一章正文内容甲乙丙丁戊", page = 1, section = 1, kind = "heading"),
            ParsedBlock(text = "第二章正文内容", page = 2, section = 3, kind = "paragraph"),
        )

        val chunks = chunker.chunkFromBlocks(blocks)

        assertTrue(chunks.isNotEmpty())
        assertTrue("所有 chunk 都必须有可解释定位", chunks.all { it.locator.isNotBlank() })
        assertTrue("应保留第一页定位", chunks.any { it.locator == "p1s1" })
        assertTrue("应保留第二页定位", chunks.any { it.locator == "p2s3" })
    }

    @Test
    fun `chunking is independent of physical block granularity`() {
        val whole = listOf(ParsedBlock(text = "abcdefghijklmnop", page = 3, section = 2, kind = "paragraph"))
        val split = listOf(
            ParsedBlock(text = "abc", page = 3, section = 2, kind = "paragraph"),
            ParsedBlock(text = "defghij", page = 3, section = 2, kind = "paragraph"),
            ParsedBlock(text = "klmnop", page = 3, section = 2, kind = "paragraph"),
        )

        val a = chunker.chunkFromBlocks(whole).map { it.text to it.locator }
        val b = chunker.chunkFromBlocks(split).map { it.text to it.locator }

        assertEquals(a, b)
    }
}
