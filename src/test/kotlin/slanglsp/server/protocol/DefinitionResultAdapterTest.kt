package slanglsp.server.protocol

import com.google.gson.JsonParseException
import java.io.ByteArrayInputStream
import org.eclipse.lsp4j.jsonrpc.json.MessageJsonHandler
import org.eclipse.lsp4j.jsonrpc.json.StreamMessageProducer
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage
import org.eclipse.lsp4j.jsonrpc.services.ServiceEndpoints
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.LanguageServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

internal class DefinitionResultAdapterTest {
    @Test
    fun mapsEmptyDefinitionsToNullInEitherFieldOrder() {
        val parser = parser(normalize = true)
        for (body in listOf(
            """{"id":7,"result":{}}""",
            "{\"result\": { \r\n\t },\"id\":7}",
            """{"id":7,"result":null}""",
        )) {
            assertNull((parser.parseMessage(body) as ResponseMessage).result)
        }
        assertThrows(JsonParseException::class.java) {
            parser.parseMessage("""{"id":7,"result":{"detail":{}}}""")
        }
    }

    @Test
    fun usesTheRegularLspParserForConsecutiveFramesAndOtherResults() {
        val range = """{"start":{"line":0,"character":0},"end":{"line":0,"character":1}}"""
        val locations = """{"id":7,"result":[{"uri":"file:///é.slang","range":$range}]}"""
        val links = """{"id":7,"result":[{"targetUri":"file:///é.slang","targetRange":$range,"targetSelectionRange":$range}]}"""
        val hover = """{"id":8,"result":{}}"""
        val request = """{"id":7,"method":"workspace/configuration","params":{"items":[]}}"""
        val error = """{"id":7,"error":{"code":-32603,"message":"é🙂"}}"""
        val emptyDefinition = """{"result":{},"id":7}"""
        val wire = listOf(locations, emptyDefinition, links, hover, request, error).joinToString("") { body ->
            "Content-Length: ${body.encodeToByteArray().size}\r\n\r\n$body"
        }

        val received = mutableListOf<Message>()
        StreamMessageProducer(ByteArrayInputStream(wire.encodeToByteArray()), parser(normalize = true)).use { producer ->
            producer.listen { received.add(it) }
        }
        val stock = parser(normalize = false)
        val expected = listOf(locations, """{"result":null,"id":7}""", links, hover, request, error)
            .map(stock::parseMessage)
        assertEquals(expected, received)
    }

    private fun parser(normalize: Boolean): MessageJsonHandler {
        val methods = ServiceEndpoints.getSupportedMethods(LanguageServer::class.java)
        methods.putAll(ServiceEndpoints.getSupportedMethods(LanguageClient::class.java))
        if (normalize) methods.allowEmptyDefinitionResult()

        return MessageJsonHandler(methods).apply {
            methodProvider = { id -> if (id == "7") "textDocument/definition" else "textDocument/hover" }
        }
    }
}
