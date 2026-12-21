package com.example
import com.example.data.provider.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
@RunWith(RobolectricTestRunner::class) @Config(sdk=[36])
class CascadeToolCallStreamTest {
  private fun parse(lines:List<String>):List<ChatStreamEvent> { val out=mutableListOf<ChatStreamEvent>(); runBlocking{ OpenAICompatibleProvider(okhttp3.OkHttpClient()).parseSseLines(lines.asSequence()){out.add(it)} }; return out }
  @Test fun cascadeEmptyContentToolCall() {
    val ev=parse(listOf(
      """data: {"choices":[{"delta":{"role":"assistant","content":"","reasoning_content":"thinking"},"finish_reason":null}]}""",
      """data: {"choices":[{"delta":{"content":null,"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"web_search","arguments":"{\"query\":"}}]},"finish_reason":null}]}""",
      """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"web_search","arguments":"\"wifi\"}"}}]},"finish_reason":"tool_calls"}]}""",
      "data: [DONE]"))
    val calls=ev.filterIsInstance<ChatStreamEvent.ToolCall>()
    assertEquals(1,calls.size); assertEquals("web_search",calls[0].call.toolName)
    assertEquals("""{"query":"wifi"}""",calls[0].call.argumentsJson)
    assertTrue(ev.none{it is ChatStreamEvent.Delta})
  }
  @Test fun objectArgumentsAndNoIndex() {
    val ev=parse(listOf("""data: {"choices":[{"delta":{"tool_calls":[{"id":"x","function":{"name":"read_file","arguments":{"path":"/tmp/a"}}}]},"finish_reason":"tool_calls"}]}"""))
    val c=ev.filterIsInstance<ChatStreamEvent.ToolCall>().single().call
    assertEquals("read_file",c.toolName); assertTrue(c.argumentsJson.contains("/tmp/a"))
  }
  @Test fun normalTextStillFlows() {
    val ev=parse(listOf("""data: {"choices":[{"delta":{"content":"hello"},"finish_reason":"stop"}]}""","data: [DONE]"))
    assertEquals("hello",ev.filterIsInstance<ChatStreamEvent.Delta>().single().textChunk)
  }
}
