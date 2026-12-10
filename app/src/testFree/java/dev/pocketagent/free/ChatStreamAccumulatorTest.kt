package dev.pocketagent.free

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatStreamAccumulatorTest {
    private val mapper = ObjectMapper()

    private fun run(inlineTags: Boolean, vararg chunks: String): Triple<ChatStreamAccumulator, String, String> {
        val acc = ChatStreamAccumulator(inlineTags)
        val shownText = StringBuilder()
        val shownThinking = StringBuilder()
        chunks.forEach { acc.accept(mapper.readTree(it), { t -> shownText.append(t) }, { r -> shownThinking.append(r) }) }
        acc.finish({ t -> shownText.append(t) }, { r -> shownThinking.append(r) })
        return Triple(acc, shownText.toString(), shownThinking.toString())
    }

    @Test
    fun incrementalToolCallsAreJoinedByIndex() {
        val (acc, _, _) = run(
            false,
            """{"choices":[{"delta":{"role":"assistant","content":null,"tool_calls":[{"index":0,"id":"call_a","type":"function","function":{"name":"search_contacts","arguments":""}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"query\":"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_b","function":{"name":"device_status","arguments":"{}"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"Sam\"}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            """{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5}}""",
        )
        val calls = acc.toolCalls()
        assertEquals(2, calls.size)
        assertEquals(ToolCallData("call_a", "search_contacts", """{"query":"Sam"}"""), calls[0])
        assertEquals(ToolCallData("call_b", "device_status", "{}"), calls[1])
        assertEquals("tool_calls", acc.finishReason)
    }

    @Test
    fun aNewIdOnAReusedIndexStartsAnotherCall() {
        // Some Ollama builds send every streamed call with index 0.
        val (acc, _, _) = run(
            false,
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","function":{"name":"search_contacts","arguments":"{\"query\":"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"Sam\"}"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_b","function":{"name":"device_status","arguments":"{"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
        )
        val calls = acc.toolCalls()
        assertEquals(2, calls.size)
        assertEquals(ToolCallData("call_a", "search_contacts", """{"query":"Sam"}"""), calls[0])
        assertEquals(ToolCallData("call_b", "device_status", "{}"), calls[1])
    }

    @Test
    fun ollamaWholeToolCallAndReasoningField() {
        val (acc, text, thinking) = run(
            false,
            """{"choices":[{"delta":{"role":"assistant","reasoning":"User wants the time. "}}]}""",
            """{"choices":[{"delta":{"reasoning":"Call device_status."}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"id":"call_x","type":"function","function":{"name":"device_status","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""",
        )
        assertEquals("", text)
        assertEquals("User wants the time. Call device_status.", thinking)
        assertEquals(listOf(ToolCallData("call_x", "device_status", "{}")), acc.toolCalls())
    }

    @Test
    fun deepSeekReasoningContentIsKeptSeparateFromText() {
        val (acc, text, thinking) = run(
            false,
            """{"choices":[{"delta":{"reasoning_content":"Short answer is fine."}}]}""",
            """{"choices":[{"delta":{"content":"It's "}}]}""",
            """{"choices":[{"delta":{"content":"sunny."},"finish_reason":"stop"}]}""",
        )
        assertEquals("It's sunny.", text)
        assertEquals("Short answer is fine.", thinking)
        assertEquals("It's sunny.", acc.content.toString())
        assertEquals("Short answer is fine.", acc.reasoning.toString())
        assertEquals("stop", acc.finishReason)
    }

    @Test
    fun inlineThinkTagsSplitAcrossChunks() {
        val (acc, text, thinking) = run(
            true,
            """{"choices":[{"delta":{"content":"<thi"}}]}""",
            """{"choices":[{"delta":{"content":"nk>plan the reply</th"}}]}""",
            """{"choices":[{"delta":{"content":"ink>Hello <"}}]}""",
            """{"choices":[{"delta":{"content":"b>there</b>"},"finish_reason":"stop"}]}""",
        )
        assertEquals("Hello <b>there</b>", text)
        assertEquals("plan the reply", thinking)
        assertEquals("Hello <b>there</b>", acc.content.toString())
    }

    @Test
    fun objectArgumentsAreSerialized() {
        val (acc, _, _) = run(
            false,
            """{"choices":[{"message":{"tool_calls":[{"id":"c1","function":{"name":"list_sms","arguments":{"limit":5}}}]},"finish_reason":"tool_calls"}]}""",
        )
        assertEquals("""{"limit":5}""", acc.toolCalls().single().arguments)
    }

    @Test
    fun missingIdsGetStableFallbacks() {
        val (acc, _, _) = run(
            false,
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"device_status","arguments":"{}"}}]}}]}""",
        )
        assertEquals("call_0", acc.toolCalls().single().id)
        assertNull(acc.finishReason)
    }

    @Test
    fun splitterWithoutTagsPassesTextThrough() {
        val out = StringBuilder()
        val splitter = ThinkTagSplitter()
        splitter.feed("a < b and c <", { out.append(it) }, { error("no thinking expected") })
        splitter.feed("= d", { out.append(it) }, { error("no thinking expected") })
        splitter.flush({ out.append(it) }, { error("no thinking expected") })
        assertEquals("a < b and c <= d", out.toString())
    }
}
