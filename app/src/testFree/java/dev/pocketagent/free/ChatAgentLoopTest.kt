package dev.pocketagent.free

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.pocketagent.agent.AgentEvent
import dev.pocketagent.agent.AgentTool
import dev.pocketagent.agent.Risk
import dev.pocketagent.agent.RunMode
import dev.pocketagent.agent.Schema
import dev.pocketagent.agent.ToolGroup
import dev.pocketagent.agent.ToolOutput
import dev.pocketagent.agent.ToolStatus
import dev.pocketagent.agent.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ChatAgentLoopTest {

    private class FakeBackend(
        turns: List<ChatTurn>,
        override val supportsImages: Boolean = false,
        override val replayReasoning: Boolean = false,
        private val failWith: Exception? = null,
    ) : ChatBackend {
        override val label = "fake"
        val requests = mutableListOf<ChatRequest>()
        private val queue = ArrayDeque(turns)

        override suspend fun complete(request: ChatRequest, emit: suspend (AgentEvent) -> Unit): ChatTurn {
            requests += request.copy(messages = request.messages.deepCopy())
            failWith?.let { throw it }
            val turn = queue.removeFirst()
            if (turn.content.isNotEmpty()) emit(AgentEvent.TextDelta(turn.content))
            return turn
        }
    }

    private class EchoTool : AgentTool("echo", "Echoes text.", ToolGroup.DEVICE, Risk.READ) {
        override val properties = mapOf("text" to Schema.str("Text"))
        override val required = listOf("text")
        override suspend fun run(input: JsonNode) = ToolOutput("echo:" + input.str("text"))
    }

    private class SendTool(val sent: MutableList<String>) : AgentTool("send", "Sends a message.", ToolGroup.PERSONAL, Risk.EXTERNAL) {
        override val properties = mapOf("body" to Schema.str("Body"))
        override suspend fun run(input: JsonNode): ToolOutput {
            sent += input.str("body").orEmpty()
            return ToolOutput("sent")
        }
    }

    private class ShotTool : AgentTool("shot", "Takes a screenshot.", ToolGroup.SCREEN, Risk.READ) {
        override val properties = emptyMap<String, Map<String, Any>>()
        override suspend fun run(input: JsonNode) = ToolOutput("Screenshot 10x10", imageJpeg = byteArrayOf(1, 2, 3))
    }

    private fun call(name: String, args: String, id: String = "c1") = ChatTurn("", "", listOf(ToolCallData(id, name, args)), "tool_calls")
    private fun reply(text: String, reasoning: String = "") = ChatTurn(text, reasoning, emptyList(), "stop")

    private fun loop(backend: ChatBackend, vararg tools: AgentTool) =
        ChatAgentLoop(backend, "system prompt", tools.toList(), RunMode.INTERACTIVE, approver = null)

    @Test
    fun toolRoundTripBuildsOpenAiShapedHistory() {
        val backend = FakeBackend(listOf(call("echo", """{"text":"hi"}"""), reply("done")))
        val agent = loop(backend, EchoTool())
        val events = mutableListOf<AgentEvent>()

        val result = runBlocking { agent.send("go") { events += it } }

        assertEquals("done", result)
        val history = agent.historyForTest()
        assertEquals(listOf("user", "assistant", "tool", "assistant"), history.map { it["role"].asText() })
        assertEquals("echo", history[1]["tool_calls"][0]["function"]["name"].asText())
        assertTrue(history[1]["content"].isNull)
        assertEquals("c1", history[2]["tool_call_id"].asText())
        assertEquals("echo:hi", history[2]["content"].asText())
        assertEquals(3, backend.requests[1].messages.size())
        assertEquals("echo", backend.requests[0].tools[0]["function"]["name"].asText())
        assertTrue(events.any { it is AgentEvent.ToolCall })
        assertTrue(events.any { it is AgentEvent.TextDelta })
    }

    @Test
    fun externalToolIsDeniedWithoutApprover() {
        val sent = mutableListOf<String>()
        val backend = FakeBackend(listOf(call("send", """{"body":"hello"}"""), reply("ok")))
        val agent = loop(backend, SendTool(sent))

        runBlocking { agent.send("text Sam") {} }

        assertTrue(sent.isEmpty())
        assertTrue(agent.historyForTest()[2]["content"].asText().contains("declined"))
    }

    @Test
    fun aCapabilitySwitchedOffMidChatIsRefusedAndLeavesTheNextRequest() {
        var on = true
        val backend = FakeBackend(listOf(call("echo", """{"text":"hi"}"""), reply("ok")))
        val agent = ChatAgentLoop(backend, "system prompt", listOf(EchoTool()), RunMode.INTERACTIVE, approver = null, isEnabled = { on })
        val statuses = mutableListOf<ToolStatus>()

        // Switched off after the model has asked for the tool, before it runs.
        runBlocking {
            agent.send("go") {
                if (it is AgentEvent.ToolCall) on = false
                if (it is AgentEvent.ToolResult) statuses += it.status
            }
        }

        assertEquals(1, backend.requests[0].tools.size())
        assertEquals(listOf(ToolStatus.DENIED), statuses)
        assertTrue(agent.historyForTest()[2]["content"].asText().contains("switched off"))
        assertEquals(0, backend.requests[1].tools.size())
    }

    @Test
    fun toolsThatRanStayOnRecordWhenALaterCallIsStopped() {
        val twoCalls = ChatTurn("", "", listOf(ToolCallData("c1", "echo", """{"text":"hi"}"""), ToolCallData("c2", "stop", "{}")), "tool_calls")
        val stopTool = object : AgentTool("stop", "Never finishes.", ToolGroup.DEVICE, Risk.READ) {
            override val properties = emptyMap<String, Map<String, Any>>()
            override suspend fun run(input: JsonNode): ToolOutput = throw CancellationException("Stopped.")
        }
        val agent = loop(FakeBackend(listOf(twoCalls)), EchoTool(), stopTool)

        assertThrows(CancellationException::class.java) { runBlocking { agent.send("go") {} } }

        val history = agent.historyForTest()
        assertEquals(listOf("user", "assistant", "tool", "tool"), history.map { it["role"].asText() })
        assertEquals("echo:hi", history[2]["content"].asText())
        assertEquals("c2", history[3]["tool_call_id"].asText())
        assertTrue(history[3]["content"].asText().contains("stopped before"))
    }

    @Test
    fun aRoundStoppedBeforeAnyToolRanIsRolledBackWhole() {
        val stopTool = object : AgentTool("stop", "Never finishes.", ToolGroup.DEVICE, Risk.READ) {
            override val properties = emptyMap<String, Map<String, Any>>()
            override suspend fun run(input: JsonNode): ToolOutput = throw CancellationException("Stopped.")
        }
        val agent = loop(FakeBackend(listOf(call("stop", "{}"))), stopTool)

        assertThrows(CancellationException::class.java) { runBlocking { agent.send("go") {} } }

        assertTrue(agent.historyForTest().isEmpty())
    }

    @Test
    fun lengthLimitRollsBackTheTurn() {
        val backend = FakeBackend(listOf(ChatTurn("partial", "", emptyList(), "length")))
        val agent = loop(backend)
        val notices = mutableListOf<String>()

        runBlocking { agent.send("write a novel") { if (it is AgentEvent.Notice) notices += it.text } }

        assertTrue(agent.historyForTest().isEmpty())
        assertTrue(notices.single().contains("length limit"))
    }

    @Test
    fun aCutOffTurnDoesNotRunItsToolCalls() {
        for (reason in listOf("length", "content_filter")) {
            // The arguments never arrived, so the call would run as echo({}) if it were dispatched.
            val backend = FakeBackend(listOf(ChatTurn("", "", listOf(ToolCallData("c1", "echo", "")), reason)))
            val ran = mutableListOf<String>()
            val tool = object : AgentTool("echo", "Echoes text.", ToolGroup.DEVICE, Risk.READ) {
                override val properties = mapOf("text" to Schema.str("Text"))
                override suspend fun run(input: JsonNode): ToolOutput = ToolOutput("ran").also { ran += reason }
            }
            val agent = loop(backend, tool)
            val notices = mutableListOf<String>()

            runBlocking { agent.send("go") { if (it is AgentEvent.Notice) notices += it.text } }

            assertTrue(reason, ran.isEmpty())
            assertTrue(reason, agent.historyForTest().isEmpty())
            assertEquals(reason, 1, notices.size)
        }
    }

    private fun streamBackend(body: String) = HttpChatBackend(
        OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("text/event-stream".toMediaType())).build()
        }.build(),
        OpenAiEndpoint("test", "http://localhost:11434/v1/", null, "m", ReasoningStyle.REASONING),
    )

    private fun complete(backend: HttpChatBackend) =
        runBlocking { backend.complete(ChatRequest("sys", ObjectMapper().createArrayNode(), ObjectMapper().createArrayNode(), 64)) {} }

    @Test
    fun aStreamThatJustStopsIsAnErrorNotAReply() {
        val toolDelta = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"echo","arguments":""}}]}}]}"""
        assertThrows(IOException::class.java) { complete(streamBackend("$toolDelta\n\n")) }
        assertThrows(IOException::class.java) { complete(streamBackend("data: {\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}\n\n")) }
    }

    @Test
    fun aStreamThatEndsProperlyIsAccepted() {
        val text = "data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}\n\n"
        assertEquals("Hello", complete(streamBackend(text + "data: [DONE]\n\n")).content)
        // No [DONE], but the server said the choice finished.
        assertEquals("Hello", complete(streamBackend(text + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n")).content)
    }

    @Test
    fun backendErrorRollsBackAndPropagates() {
        val agent = loop(FakeBackend(emptyList(), failWith = IOException("boom")))
        assertThrows(IOException::class.java) { runBlocking { agent.send("hi") {} } }
        assertTrue(agent.historyForTest().isEmpty())
    }

    @Test
    fun reasoningIsReplayedOnlyWhenTheBackendRequiresIt() {
        val replaying = FakeBackend(listOf(ChatTurn("", "look it up", listOf(ToolCallData("c1", "echo", """{"text":"x"}""")), "tool_calls"), reply("done")), replayReasoning = true)
        val a = loop(replaying, EchoTool())
        runBlocking { a.send("q") {} }
        assertEquals("look it up", a.historyForTest()[1]["reasoning_content"].asText())

        val plain = FakeBackend(listOf(ChatTurn("", "look it up", listOf(ToolCallData("c1", "echo", """{"text":"x"}""")), "tool_calls"), reply("done")))
        val b = loop(plain, EchoTool())
        runBlocking { b.send("q") {} }
        assertFalse(b.historyForTest()[1].has("reasoning_content"))
    }

    @Test
    fun invalidArgumentsAreReportedWithoutRunningTheTool() {
        val backend = FakeBackend(listOf(call("echo", "{not json"), reply("sorry")))
        val agent = loop(backend, EchoTool())

        runBlocking { agent.send("q") {} }

        val toolMessage = agent.historyForTest()[2]
        assertTrue(toolMessage["content"].asText().contains("valid JSON"))
    }

    @Test
    fun unknownToolIsReported() {
        val agent = loop(FakeBackend(listOf(call("nope", "{}"), reply("ok"))))
        runBlocking { agent.send("q") {} }
        assertTrue(agent.historyForTest()[2]["content"].asText().contains("Unknown tool"))
    }

    @Test
    fun imagesFollowToolMessagesWhenTheModelCanSee() {
        val agent = loop(FakeBackend(listOf(call("shot", "{}"), reply("I see it")), supportsImages = true), ShotTool())
        runBlocking { agent.send("look") {} }

        val history = agent.historyForTest()
        assertEquals(listOf("user", "assistant", "tool", "user", "assistant"), history.map { it["role"].asText() })
        val imagePart = history[3]["content"][0]
        assertEquals("image_url", imagePart["type"].asText())
        assertTrue(imagePart["image_url"]["url"].asText().startsWith("data:image/jpeg;base64,"))
    }

    @Test
    fun imagesAreDescribedWhenTheModelCannotSee() {
        val agent = loop(FakeBackend(listOf(call("shot", "{}"), reply("ok"))), ShotTool())
        runBlocking { agent.send("look") {} }

        val history = agent.historyForTest()
        assertEquals(listOf("user", "assistant", "tool", "assistant"), history.map { it["role"].asText() })
        assertTrue(history[2]["content"].asText().contains("can't see images"))
    }

    @Test
    fun httpRequestBodyPutsSystemFirstAndCarriesTools() {
        val mapper = ObjectMapper()
        val backend = HttpChatBackend(
            OkHttpClient(),
            OpenAiEndpoint("test", "http://localhost:11434/v1/", null, "qwen3.5:9b", ReasoningStyle.REASONING, extraBody = mapOf("reasoning_effort" to "none")),
        )
        val tools = mapper.createArrayNode().apply { addObject().put("type", "function").putObject("function").put("name", "echo") }
        val messages = mapper.createArrayNode().apply { addObject().put("role", "user").put("content", "hi") }

        val body = mapper.readTree(backend.requestBody(ChatRequest("sys", messages, tools, 1024)))

        assertEquals("http://localhost:11434/v1/chat/completions", OpenAiEndpoint.ollama("http://localhost:11434/v1/", "m").chatCompletionsUrl)
        assertEquals("qwen3.5:9b", body["model"].asText())
        assertTrue(body["stream"].asBoolean())
        assertTrue(body["stream_options"]["include_usage"].asBoolean())
        assertEquals("system", body["messages"][0]["role"].asText())
        assertEquals("sys", body["messages"][0]["content"].asText())
        assertEquals("user", body["messages"][1]["role"].asText())
        assertEquals("echo", body["tools"][0]["function"]["name"].asText())
        assertEquals("none", body["reasoning_effort"].asText())
        assertFalse(body.has("tool_choice"))
    }
}
