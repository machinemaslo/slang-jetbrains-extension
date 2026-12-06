package slanglsp.server.protocol

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.TypeAdapter
import com.google.gson.TypeAdapterFactory
import com.google.gson.reflect.TypeToken
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import org.eclipse.lsp4j.jsonrpc.json.JsonRpcMethod

/** Some slangd versions reply with {} when a definition request has no result. */
internal fun MutableMap<String, JsonRpcMethod>.allowEmptyDefinitionResult() {
    val method = getValue("textDocument/definition")
    val adapter = DefinitionResultAdapter(checkNotNull(method.returnTypeAdapterFactory))
    put(method.methodName, JsonRpcMethod.request(method.methodName, method.returnType, adapter, *method.parameterTypes))
}

private class DefinitionResultAdapter(private val original: TypeAdapterFactory) : TypeAdapterFactory {
    override fun <T> create(gson: Gson, type: TypeToken<T>): TypeAdapter<T> {
        val delegate = original.create(gson, type)
        return object : TypeAdapter<T>() {
            override fun read(input: JsonReader): T? {
                if (input.peek() != JsonToken.BEGIN_OBJECT) return delegate.read(input)

                val result = JsonParser.parseReader(input).asJsonObject
                return if (result.isEmpty) null else delegate.fromJsonTree(result)
            }

            override fun write(output: JsonWriter, value: T) {
                delegate.write(output, value)
            }
        }
    }
}
