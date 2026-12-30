package com.example

import com.example.data.agent.AppStateTool
import com.example.data.provider.TextToolCallParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppStateToolTest {

    @Test
    fun `rss add parses from payload object`() {
        val (call, err) = AppStateTool.parse(
            """{"action":"add","surface":"rss_feeds","payload":{"name":"X","url":"https://x.example/feed"}}"""
        )
        assertEquals("", err)
        assertNotNull(call)
        assertTrue(call!!.isWrite)
        assertFalse(call.isHighTier)
        assertEquals("https://x.example/feed", call.payload.optString("url"))
    }

    @Test
    fun `payload_json string parses`() {
        val (call, _) = AppStateTool.parse(
            """{"action":"add","surface":"prompts","payload_json":"{\"title\":\"T\",\"prompt_text\":\"hi\"}"}"""
        )
        assertNotNull(call)
        assertEquals("T", call!!.payload.optString("title"))
    }

    @Test
    fun `secret payload keys are rejected`() {
        val (call, err) = AppStateTool.parse(
            """{"action":"add","surface":"providers","payload":{"name":"P","api_key":"sk-123"}}"""
        )
        assertNull(call)
        assertTrue(err.contains("forbidden"))
    }

    @Test
    fun `unknown surface and approval settings are rejected`() {
        assertNull(AppStateTool.parse("""{"action":"set","surface":"secrets"}""").first)
        assertNull(
            AppStateTool.parse(
                """{"action":"set","surface":"settings","key":"approval_policy","value":"always"}"""
            ).first
        )
    }

    @Test
    fun `providers and mcp writes are high tier`() {
        val (call, _) = AppStateTool.parse(
            """{"action":"add","surface":"mcp_servers","payload":{"name":"M","url":"https://m.example"}}"""
        )
        assertTrue(call!!.isHighTier)
    }

    @Test
    fun `aerodock-action block becomes app_state call`() {
        val content = "Adding it now.\n```aerodock-action\n" +
            """{"action":"add","surface":"rss_feeds","payload":{"name":"X","url":"https://x.example/feed"}}""" +
            "\n```"
        val result = TextToolCallParser.extract(content, setOf("app_state"))
        assertEquals(1, result.calls.size)
        assertEquals("app_state", result.calls[0].toolName)
        assertFalse(result.cleanedContent.contains("aerodock-action"))
        assertTrue(result.cleanedContent.contains("Adding it now."))
    }

    @Test
    fun `aerodock-action ignored when app_state not offered`() {
        val content = "```aerodock-action {\"action\":\"add\",\"surface\":\"rss_feeds\"}```"
        val result = TextToolCallParser.extract(content, setOf("web_search"))
        assertEquals(0, result.calls.size)
    }
}
