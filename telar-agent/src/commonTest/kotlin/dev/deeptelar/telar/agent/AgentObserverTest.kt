package dev.deeptelar.telar.agent

import dev.deeptelar.telar.GraphConfig
import dev.deeptelar.telar.GraphObserver
import dev.deeptelar.telar.GraphValidationException
import dev.deeptelar.telar.MemoryCheckpointer
import dev.deeptelar.telar.NodeExecutionException
import dev.deeptelar.telar.ObservedCaller
import dev.deeptelar.telar.ObservedEdge
import dev.deeptelar.telar.ObservedNode
import dev.deeptelar.telar.START
import dev.deeptelar.telar.StateGraph
import dev.deeptelar.telar.interrupt
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/** Where a call was made: `node@step`, or `edge from node@step` for the condition of an edge. */
private val ObservedCaller.label: String
    get() =
        when (this) {
            is ObservedNode -> "$name@$step"
            is ObservedEdge -> "edge from $from@$step"
        }

/** Writes down the calls it is told about, one line per call. */
private class CallRecorder : AgentObserver {
    val log = mutableListOf<String>()
    val modelCalls = mutableListOf<ObservedModelCall>()

    override fun onNodeStarted(node: ObservedNode) {
        log += "${node.name}@${node.step} started"
    }

    override fun onModelCallStarted(call: ObservedModelCall) {
        modelCalls += call
        log += "${call.caller.label} asks the model"
    }

    override fun onModelCallCompleted(call: ObservedModelCall, usage: TokenUsage?) {
        log += "${call.caller.label} got an answer, ${usage?.total ?: "no"} tokens"
    }

    override fun onModelCallFailed(call: ObservedModelCall, cause: Throwable) {
        log += "${call.caller.label} model failed: ${cause.message}"
    }

    override fun onToolCallStarted(call: ObservedToolCall) {
        log += "${call.caller.label} runs ${call.name} (${call.id})"
    }

    override fun onToolCallCompleted(call: ObservedToolCall, isError: Boolean) {
        log += "${call.caller.label} ${call.name} ${if (isError) "returned an error" else "returned"}"
    }

    override fun onToolCallFailed(call: ObservedToolCall, cause: Throwable) {
        log += "${call.caller.label} ${call.name} ended without a result"
    }
}

/** Writes down what the calls send and get back, one line per callback. */
private class ConversationRecorder : ConversationObserver {
    val log = mutableListOf<String>()
    val requests = mutableListOf<ChatRequest>()

    override fun onModelCallStarted(call: ObservedModelCall) {
        log += "started"
    }

    override fun onModelCallRequest(call: ObservedModelCall, request: ChatRequest) {
        requests += request
        log += "request: " + request.messages.joinToString(" | ") { it.text }
    }

    override fun onModelCallResponse(call: ObservedModelCall, response: ChatResponse) {
        log += "response: " + response.message.text + response.message.toolCalls.joinToString("") { " ${it.name}()" }
    }

    override fun onModelCallCompleted(call: ObservedModelCall, usage: TokenUsage?) {
        log += "completed"
    }

    override fun onModelCallFailed(call: ObservedModelCall, cause: Throwable) {
        log += "failed"
    }

    override fun onToolCallStarted(call: ObservedToolCall) {
        log += "${call.name} started"
    }

    override fun onToolCallInput(call: ObservedToolCall, toolCall: ToolCall) {
        log += "${call.name} input: ${toolCall.invalidInput ?: toolCall.input}"
    }

    override fun onToolCallResult(call: ObservedToolCall, result: ChatMessage.ToolResult) {
        log += "${call.name} result: ${result.text}"
    }

    override fun onToolCallCompleted(call: ObservedToolCall, isError: Boolean) {
        log += "${call.name} completed"
    }
}

class AgentObserverTest {
    private val recorder = CallRecorder()
    private val config = GraphConfig<AgentState>(observers = listOf(recorder))

    private val orderStatus = Tool<Unit>("order_status", "Returns where the order is.") { "The driver is 5 minutes away." }
    private val broken = Tool<Unit>("broken", "Always fails.") { error("The service is down.") }

    @Test
    fun `an agent observer is told about each call to the model and each tool`() =
        runTest {
            val model =
                ScriptedModel(
                    calls(ToolCall("call-1", "order_status", noInput), ToolCall("call-2", "broken", noInput)).using(10, 5),
                    says("5 minutes.").using(20, 3),
                )

            toolAgent(model, listOf(orderStatus, broken), inOrder = true).invoke(AgentState("Where is my pizza?"), config)

            assertEquals(
                listOf(
                    "model@1 started",
                    "model@1 asks the model",
                    "model@1 got an answer, 15 tokens",
                    "tools@2 started",
                    "tools@2 runs order_status (call-1)",
                    "tools@2 order_status returned",
                    "tools@2 runs broken (call-2)",
                    "tools@2 broken returned an error",
                    "model@3 started",
                    "model@3 asks the model",
                    "model@3 got an answer, 23 tokens",
                ),
                recorder.log,
            )
            assertSame(model, recorder.modelCalls.first().model)
        }

    /** Writes down which agent makes each call: `node: model by agent` and `node: tool by agent`. */
    private class AgentRecorder : AgentObserver {
        val log = mutableListOf<String>()

        override fun onModelCallStarted(call: ObservedModelCall) {
            log += "${call.caller.label} in ${call.caller.run.parent
                ?.name ?: "top"}: model by ${call.agent}"
        }

        override fun onToolCallStarted(call: ObservedToolCall) {
            log += "${call.caller.label} in ${call.caller.run.parent
                ?.name ?: "top"}: ${call.name} by ${call.agent}"
        }
    }

    @Test
    fun `each call says which agent makes it`() =
        runTest {
            val agents = AgentRecorder()
            val model = ScriptedModel(calls(ToolCall("call-1", "order_status", noInput)), says("5 minutes."))

            toolAgent(
                model,
                listOf(orderStatus),
                name = "support",
            ).invoke(AgentState("Where is my pizza?"), GraphConfig(observers = listOf(agents)))

            assertEquals(
                listOf("model@1 in top: model by support", "tools@2 in top: order_status by support", "model@3 in top: model by support"),
                agents.log,
            )
        }

    @Test
    fun `the agents of a team and its supervisor make their own calls`() =
        runTest {
            val agents = AgentRecorder()
            val lead = ScriptedModel(calls(ToolCall("1", "ask_orders", buildJsonObject { put("task", "Where?") })), says("Soon."))
            val orders = ScriptedModel(calls(ToolCall("2", "order_status", noInput)), says("5 minutes."))
            val team = supervisor(lead, listOf(TeamAgent("orders", "Knows orders.", orders, listOf(orderStatus))))

            team.invoke(TeamState("Where is my pizza?"), GraphConfig(observers = listOf(agents)))

            assertEquals(
                listOf(
                    "supervisor@1 in top: model by supervisor",
                    "model@1 in orders: model by orders",
                    "tools@2 in orders: order_status by orders",
                    "model@3 in orders: model by orders",
                    "supervisor@3 in top: model by supervisor",
                ),
                agents.log,
            )
        }

    @Test
    fun `a loop without a name and a run started inside an agent's tool are no agent's`() =
        runTest {
            val agents = AgentRecorder()
            val observed = GraphConfig<AgentState>(observers = listOf(agents))
            val inner =
                StateGraph<AgentState> {
                    START then
                        toolLoop(
                            model = ScriptedModel(says("Inside.")),
                            messages = { it.messages },
                            append = { state, new -> state.copy(messages = state.messages + new) },
                        )
                }.compile()
            val starts =
                Tool<Unit>("starts", "Starts a run.") {
                    inner
                        .invoke(AgentState("Go"), observed)
                        .state.answer
                        .orEmpty()
                }
            val model = ScriptedModel(calls(ToolCall("call-1", "starts", noInput)), says("Done."))

            toolAgent(model, listOf(starts), name = "outer").invoke(AgentState("Go"), observed)

            assertEquals(
                listOf(
                    "model@1 in top: model by outer",
                    "tools@2 in top: starts by outer",
                    "model@1 in top: model by null",
                    "model@3 in top: model by outer",
                ),
                agents.log,
            )
        }

    @Test
    fun `a call of a node inside a named loop's run is no agent's`() =
        runTest {
            val agents = AgentRecorder()
            val outside = ScriptedModel(says("Summary."))
            val graph =
                StateGraph<AgentState> {
                    val summarize = node("summarize") { state -> state.also { outside.chatWithProgress("Summarize") } }
                    START then
                        toolLoop(
                            model = ScriptedModel(says("Done.")),
                            messages = { it.messages },
                            append = { state, new -> state.copy(messages = state.messages + new) },
                            then = summarize,
                            agent = "writer",
                        )
                }.compile()

            graph.invoke(AgentState("Go"), GraphConfig(observers = listOf(agents)))

            assertEquals(listOf("model@1 in top: model by writer", "summarize@2 in top: model by null"), agents.log)
        }

    @Test
    fun `an agent needs a name`() {
        assertFailsWith<GraphValidationException> { toolAgent(ScriptedModel(), name = " ") }
    }

    @Test
    fun `the model that answered is known when the call completes`() =
        runTest {
            val seen = mutableListOf<String?>()
            val observer =
                object : AgentObserver {
                    override fun onModelCallStarted(call: ObservedModelCall) {
                        seen += call.responseModel
                    }

                    override fun onModelCallCompleted(call: ObservedModelCall, usage: TokenUsage?) {
                        seen += call.responseModel
                    }
                }
            val model = ScriptedModel(says("5 minutes.").copy(model = "gpt-5-2026-08-07"))

            toolAgent(model).invoke(AgentState("Where is my pizza?"), GraphConfig(observers = listOf(observer)))

            assertEquals(listOf(null, "gpt-5-2026-08-07"), seen)
            assertEquals(null, model.name)
        }

    @Test
    fun `a streamed run reports the call once and a call to an unknown tool as an error`() =
        runTest {
            val model = ScriptedModel(calls(ToolCall("call-1", "missing", noInput)), says("Sorry."))

            toolAgent(model, listOf(orderStatus)).stream(AgentState("Hi"), config).toList()

            assertEquals(
                listOf(
                    "model@1 started",
                    "model@1 asks the model",
                    "model@1 got an answer, no tokens",
                    "tools@2 started",
                    "tools@2 runs missing (call-1)",
                    "tools@2 missing returned an error",
                    "model@3 started",
                    "model@3 asks the model",
                    "model@3 got an answer, no tokens",
                ),
                recorder.log,
            )
        }

    @Test
    fun `a model that fails ends its call as failed`() =
        runTest {
            val model = ChatModel { throw ChatModelException("Overloaded") }

            assertFailsWith<NodeExecutionException> { toolAgent(model).invoke(AgentState("Hi"), config) }

            assertEquals(listOf("model@1 started", "model@1 asks the model", "model@1 model failed: Overloaded"), recorder.log)
        }

    @Test
    fun `a state tool that pauses the run ends its call without a result`() =
        runTest {
            val ask = StateTool<AgentState, Unit>("ask", "Asks a person.") { state, _ -> interrupt(state) }
            val graph =
                StateGraph<AgentState> {
                    START then
                        toolLoop(
                            model = ScriptedModel(calls(ToolCall("call-1", "ask", noInput))),
                            stateTools = listOf(ask),
                            messages = { it.messages },
                            append = { state, new -> state.copy(messages = state.messages + new) },
                        )
                }.compile()

            graph.invoke(AgentState("Hi"), GraphConfig(observers = listOf(recorder), threadId = "t", checkpointer = MemoryCheckpointer()))

            assertEquals("tools@2 ask ended without a result", recorder.log.last())
        }

    @Test
    fun `a node that asks for a typed answer reports each attempt as a call`() =
        runTest {
            val model = ScriptedModel(says("""{"stars": 9}""").using(10, 2), says("""{"stars": 4}""").using(12, 2))
            val graph =
                StateGraph<AgentState> {
                    val rate = node("rate") { state -> state.also { model.ask<Rating>("How was the pizza?") } }
                    START then rate
                }.compile()

            graph.invoke(AgentState("Hi"), config)

            assertEquals(
                listOf(
                    "rate@1 started",
                    "rate@1 asks the model",
                    "rate@1 got an answer, 12 tokens",
                    "rate@1 asks the model",
                    "rate@1 got an answer, 14 tokens",
                ),
                recorder.log,
            )
        }

    @Test
    fun `a node that asks a chat decision model reports its call`() =
        runTest {
            val chat = ScriptedModel(says("""{"decision": {"yes": 0.8, "no": 0.2}}""").using(30, 4))
            val graph =
                StateGraph<AgentState> {
                    val triage =
                        node("triage") { state ->
                            state.also { ChatDecisionModel(chat).isYes("It is late again!", "Is the customer angry?") }
                        }
                    START then triage
                }.compile()

            graph.invoke(AgentState("Hi"), config)

            assertEquals(listOf("triage@1 started", "triage@1 asks the model", "triage@1 got an answer, 34 tokens"), recorder.log)
            assertSame(chat, recorder.modelCalls.single().model)
        }

    @Test
    fun `the call of a decision edge is reported under its edge`() =
        runTest {
            val chat = ScriptedModel(says("""{"decision": {"refund": 0.1, "technical": 0.9}}""").using(30, 4))
            val graph =
                StateGraph<AgentState> {
                    val refund = node("refund") { it }
                    val technical = node("technical") { it }
                    decisionEdge(START, ChatDecisionModel(chat), "Which team?", routes = mapOf(refund to null, technical to null)) {
                        "It crashes"
                    }
                }.compile()

            graph.invoke(AgentState("Hi"), config)

            assertEquals(
                listOf(
                    "edge from __START__@0 asks the model",
                    "edge from __START__@0 got an answer, 34 tokens",
                    "technical@1 started",
                ),
                recorder.log,
            )
            val edge = assertIs<ObservedEdge>(recorder.modelCalls.single().caller)
            assertEquals(START, edge.from)
        }

    @Test
    fun `the call of a decision edge after a node is reported in the step of that node`() =
        runTest {
            val chat = ScriptedModel(says("""{"decision": {"refund": 0.8, "technical": 0.2}}""").using(30, 4))
            val graph =
                StateGraph<AgentState> {
                    val read = node("read") { it }
                    val refund = node("refund") { it }
                    val technical = node("technical") { it }
                    START then read
                    decisionEdge(read, ChatDecisionModel(chat), "Which team?", routes = mapOf(refund to null, technical to null)) {
                        "Cold pizza"
                    }
                }.compile()

            graph.invoke(AgentState("Hi"), config)

            assertEquals(
                listOf(
                    "read@1 started",
                    "edge from read@1 asks the model",
                    "edge from read@1 got an answer, 34 tokens",
                    "refund@2 started",
                ),
                recorder.log,
            )
        }

    @Test
    fun `calls outside a node and observers of the graph alone are not told`() =
        runTest {
            val plain = object : GraphObserver {}
            val model = ScriptedModel(says("Hello!"), says("Hello again!"))

            model.chatWithProgress("Hi")
            ScriptedModel(says("""{"stars": 4}""")).ask<Rating>("How was the pizza?")
            ChatDecisionModel(ScriptedModel(says("""{"decision": {"yes": 0.8, "no": 0.2}}""")))
                .isYes("It is late again!", "Is the customer angry?")
            listOf(orderStatus).execute(listOf(ToolCall("call-1", "order_status", noInput)))
            toolAgent(model).invoke(AgentState("Hi"), GraphConfig(observers = listOf(plain)))

            assertEquals(emptyList(), recorder.log)
            assertEquals(2, model.requests.size)
        }

    @Test
    fun `a conversation observer is told what each call sends and gets back in the order of the call`() =
        runTest {
            val conversation = ConversationRecorder()
            val model = ScriptedModel(calls(ToolCall("call-1", "order_status", noInput)), says("5 minutes."))

            toolAgent(model, listOf(orderStatus))
                .invoke(AgentState("Where is my pizza?"), GraphConfig(observers = listOf(recorder, conversation)))

            assertEquals(
                listOf(
                    "started",
                    "request: Where is my pizza?",
                    "response:  order_status()",
                    "completed",
                    "order_status started",
                    "order_status input: {}",
                    "order_status result: The driver is 5 minutes away.",
                    "order_status completed",
                    "started",
                    "request: Where is my pizza? |  | The driver is 5 minutes away.",
                    "response: 5 minutes.",
                    "completed",
                ),
                conversation.log,
            )
            // An agent observer in the same run is told what it was told before, and no more.
            assertEquals(
                listOf(
                    "model@1 started",
                    "model@1 asks the model",
                    "model@1 got an answer, no tokens",
                    "tools@2 started",
                    "tools@2 runs order_status (call-1)",
                    "tools@2 order_status returned",
                    "model@3 started",
                    "model@3 asks the model",
                    "model@3 got an answer, no tokens",
                ),
                recorder.log,
            )
        }

    @Test
    fun `the request is the part of the conversation that shorten keeps`() =
        runTest {
            val conversation = ConversationRecorder()
            val model = ScriptedModel(calls(ToolCall("call-1", "order_status", noInput)), says("5 minutes."))

            toolAgent(model, listOf(orderStatus), shorten = { it.takeLast(1) })
                .invoke(AgentState("Where is my pizza?"), GraphConfig(observers = listOf(conversation)))

            val last = conversation.requests.last()
            assertEquals(listOf("The driver is 5 minutes away."), last.messages.map { it.text })
            assertEquals(true, last.shortened)
            assertEquals(model.requests.last(), last)
        }

    @Test
    fun `a call that fails has its request and no response`() =
        runTest {
            val conversation = ConversationRecorder()
            val model = ChatModel { throw ChatModelException("Overloaded") }

            assertFailsWith<NodeExecutionException> {
                toolAgent(model).invoke(AgentState("Hi"), GraphConfig(observers = listOf(conversation)))
            }

            assertEquals(listOf("started", "request: Hi", "failed"), conversation.log)
        }

    @Test
    fun `an input that is not JSON reaches the observer as the model wrote it`() =
        runTest {
            val conversation = ConversationRecorder()
            val model = ScriptedModel(calls(ToolCall("call-1", "order_status", noInput, invalidInput = "{order: 42")), says("Sorry."))

            toolAgent(model, listOf(orderStatus)).invoke(AgentState("Hi"), GraphConfig(observers = listOf(conversation)))

            assertEquals(
                listOf(
                    "order_status started",
                    "order_status input: {order: 42",
                    "order_status result: The input is not a JSON object: {order: 42",
                    "order_status completed",
                ),
                conversation.log.filter { it.startsWith("order_status") },
            )
        }

    @Test
    fun `the requests of a typed answer and of a chat decision model are the prompts they send`() =
        runTest {
            val conversation = ConversationRecorder()
            val model = ScriptedModel(says("Nine stars"), says("""{"stars": 4}"""))
            val chat = ScriptedModel(says("""{"decision": {"yes": 0.8, "no": 0.2}}"""))
            val graph =
                StateGraph<AgentState> {
                    val rate =
                        node("rate") { state ->
                            state.also {
                                model.ask<Rating>("How was the pizza?")
                                ChatDecisionModel(chat).isYes("It is late again!", "Is the customer angry?")
                            }
                        }
                    START then rate
                }.compile()

            graph.invoke(AgentState("Hi"), GraphConfig(observers = listOf(conversation)))

            assertEquals(model.requests + chat.requests, conversation.requests)
            assertEquals(3, conversation.requests[1].messages.size)
        }
}
