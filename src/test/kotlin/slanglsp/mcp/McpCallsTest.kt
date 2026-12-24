package slanglsp.mcp

import com.intellij.mcpserver.ClientInfo
import com.intellij.mcpserver.McpCallAdditionalDataElement
import com.intellij.mcpserver.McpCallInfo
import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpSessionInvocationMode
import com.intellij.mcpserver.McpToolFilter
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.impl.McpServerService
import com.intellij.mcpserver.impl.util.asTools
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.runInEdtAndWait
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.io.TempDir

private const val MCP_SESSION_ID_HEADER = "Mcp-Session-Id"

/** Exercise MCP discovery, argument binding, and project context without contacting external services. */
@EnabledIfSystemProperty(named = "slang.test.mcp", matches = "true")
class McpCallsTest {
    @Test
    fun listsSlangToolsWithDescriptionsAndSchemas(@TempDir directory: Path) {
        val fixture = IdeaTestFixtureFactory.getFixtureFactory()
            .createFixtureBuilder("SlangToolDiscovery", directory.toRealPath(), false)
            .fixture
        runInEdtAndWait { fixture.setUp() }
        try {
            // Air uses router mode. The 2026.2 server ignores alwaysIncluded in that mode.
            val mode = if (ApplicationInfo.getInstance().build.baselineVersion >= 263) {
                McpSessionInvocationMode.VIA_ROUTER
            } else {
                McpSessionInvocationMode.DIRECT
            }
            val options = McpServerService.McpSessionOptions(
                McpServerService.AskCommandExecutionMode.ASK,
                toolFilter = McpToolFilter.MaskBased("*"),
                invocationMode = mode,
            )
            runBlocking {
                McpServerService.getInstance().authorizedSession(options) { port, authHeader, token ->
                    val url = URI("http://127.0.0.1:$port/stream")
                    HttpClient.newHttpClient().use { client ->
                        fun send(body: String, sessionId: String? = null): HttpResponse<String> {
                            val request = HttpRequest.newBuilder(url)
                                .header(authHeader, token)
                                .header("Content-Type", "application/json")
                                .header("Accept", "application/json, text/event-stream")
                                .POST(HttpRequest.BodyPublishers.ofString(body))
                            if (sessionId != null) {
                                request.header(MCP_SESSION_ID_HEADER, sessionId)
                            }
                            return client.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString())
                                .get(10, TimeUnit.SECONDS)
                        }

                        val initialized = send(
                            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"opencode","version":"test"}}}""",
                        )
                        assertEquals(200, initialized.statusCode())
                        val sessionId = initialized.headers().firstValue(MCP_SESSION_ID_HEADER).orElseThrow()
                        send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", sessionId)
                        val response = send("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""", sessionId)
                        assertEquals(200, response.statusCode())
                        val body = response.body().lineSequence().firstOrNull { it.startsWith("data:") }
                            ?.removePrefix("data:") ?: response.body()
                        val tools = Json.parseToJsonElement(body).jsonObject.getValue("result").jsonObject
                            .getValue("tools").jsonArray.map { it.jsonObject }
                            .associateBy { it.getValue("name").jsonPrimitive.content }
                        for ((name, argument) in mapOf(
                            "slang_lookup" to "query",
                            "slang_check_files" to "files",
                            "slang_symbol" to "file",
                            "slang_gpu_render_graph" to "capture",
                        )) {
                            val tool = tools.getValue(name)
                            assertTrue("Slang" in tool.getValue("description").jsonPrimitive.content)
                            val properties = tool.getValue("inputSchema").jsonObject.getValue("properties").jsonObject
                            assertTrue(argument in properties, "$name should describe its $argument argument")
                        }
                        for ((name, tool) in tools.filterKeys { it.startsWith("slang_gpu_") }) {
                            val properties = tool.getValue("inputSchema").jsonObject.getValue("properties").jsonObject
                            for ((argument, schema) in properties) {
                                val description = schema.jsonObject["description"]?.jsonPrimitive?.content
                                assertTrue(!description.isNullOrBlank(), "$name is missing a description for $argument")
                            }
                        }
                    }
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun callsRegisteredTools(@TempDir directory: Path) {
        val fixture =
            IdeaTestFixtureFactory.getFixtureFactory()
                .createFixtureBuilder("SlangCalls", directory.toRealPath(), false)
                .fixture
        runInEdtAndWait { fixture.setUp() }
        try {
            val toolset = McpToolset.EP.extensionList.filterIsInstance<SlangToolset>().single()
            val tools = toolset.asTools(Json).associateBy { it.descriptor.name }
            val requests =
                mapOf(
                    "slang_lookup" to ("""{"query":""}""" to "Use a Slang topic or identifier (1–240 characters)."),
                    "slang_check_files" to ("""{"files":[]}""" to "Supply 1–16 project-relative Slang files."),
                    "slang_symbol" to
                        ("""{"file":"../x.slang","line":1,"column":1}""" to "Path is outside the project: ../x.slang"),
                )
            for ((name, request) in requests) {
                val tool = tools.getValue(name)
                val args = Json.parseToJsonElement(request.first).jsonObject
                val info =
                    McpCallInfo(
                        1,
                        ClientInfo("test", "1"),
                        fixture.project,
                        tool.descriptor,
                        args,
                        Json.parseToJsonElement("{}").jsonObject,
                        McpServerService.McpSessionOptions(McpServerService.AskCommandExecutionMode.ASK),
                    )
                val failure =
                    assertThrows(McpExpectedError::class.java) {
                        runBlocking(McpCallAdditionalDataElement(info)) { tool.call(args) }
                    }
                assertEquals(request.second, failure.mcpErrorText)
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
