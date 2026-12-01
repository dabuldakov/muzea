package com.example.muzea.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChangelogParserTest {

    @Test
    fun `parses groups with items`() {
        val body = """
            ## ✨ Новое
            - Chat: кликабельные ссылки
            - Share: приём ссылок

            ## 🐛 Исправления
            - Chat: видимый текст
        """.trimIndent()

        val groups = parseChangelog(body)

        assertEquals(2, groups.size)
        assertEquals("✨ Новое", groups[0].title)
        assertEquals(listOf("Chat: кликабельные ссылки", "Share: приём ссылок"), groups[0].items)
        assertEquals("🐛 Исправления", groups[1].title)
        assertEquals(listOf("Chat: видимый текст"), groups[1].items)
    }

    @Test
    fun `supports asterisk bullets`() {
        val groups = parseChangelog("## Group\n* one\n* two")

        assertEquals(1, groups.size)
        assertEquals(listOf("one", "two"), groups[0].items)
    }

    @Test
    fun `ignores lines without markers`() {
        val body = """
            ## Group
            - real item
            Full Changelog: v1.0.0...v1.1.0
            Some paragraph
        """.trimIndent()

        val groups = parseChangelog(body)

        assertEquals(1, groups.size)
        assertEquals(listOf("real item"), groups[0].items)
    }

    @Test
    fun `drops groups without items`() {
        val groups = parseChangelog("## Empty\n\n## With\n- item")

        assertEquals(1, groups.size)
        assertEquals("With", groups[0].title)
    }

    @Test
    fun `blank body yields no groups`() {
        assertTrue(parseChangelog(null).isEmpty())
        assertTrue(parseChangelog("").isEmpty())
        assertTrue(parseChangelog("   ").isEmpty())
    }

    @Test
    fun `empty changelog stays array list for r8 field specialization`() {
        assertTrue(parseChangelog(null) is ArrayList<*>)
        assertTrue(parseChangelog("") is ArrayList<*>)
        assertTrue(mergeChangelog(emptyList()) is ArrayList<*>)
        assertTrue(AppUpdate("1.0", "url").changelog is ArrayList<*>)
    }

    @Test
    fun `supports windows line endings and headings without a space`() {
        val groups = parseChangelog("##Fixed\r\n- one\r\n## Added\r\n- two\r\n")

        assertEquals(listOf("Fixed", "Added"), groups.map { it.title })
        assertEquals(listOf("one"), groups[0].items)
        assertEquals(listOf("two"), groups[1].items)
    }

    @Test
    fun `ignores bullets without a space`() {
        val groups = parseChangelog("## Group\n-item\n- real")

        assertEquals(listOf("real"), groups.single().items)
    }

    @Test
    fun `merge combines same groups in release order`() {
        val old = "## ✨ Новое\n- первое\n## 🐛 Исправления\n- баг старый"
        val new = "## ✨ Новое\n- второе\n## 🐛 Исправления\n- баг новый"

        val merged = mergeChangelog(listOf(old, new))

        assertEquals(2, merged.size)
        assertEquals("✨ Новое", merged[0].title)
        assertEquals(listOf("первое", "второе"), merged[0].items)
        assertEquals(listOf("баг старый", "баг новый"), merged[1].items)
    }

    @Test
    fun `merge keeps distinct groups and ignores blanks`() {
        val a = "## ✨ Новое\n- a"
        val b = "## 🔧 CI\n- b"

        val merged = mergeChangelog(listOf(a, null, b))

        assertEquals(listOf("✨ Новое", "🔧 CI"), merged.map { it.title })
        assertEquals(listOf("a"), merged[0].items)
        assertEquals(listOf("b"), merged[1].items)
    }
}
