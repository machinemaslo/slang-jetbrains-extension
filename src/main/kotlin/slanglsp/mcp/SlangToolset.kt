package slanglsp.mcp

import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.project
import java.io.IOException
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runInterruptible

/** Loaded only when JetBrains' MCP Server plugin is available. */
class SlangToolset : McpToolset {
    // These tools are stable; the platform default marks them experimental.
    //noinspection SameReturnValue
    override fun isExperimental(): Boolean = false

    // Opt into direct exposure in router sessions on IDEs that support it.
    //noinspection SameReturnValue
    override fun alwaysIncluded(): Boolean = true

    @McpTool(name = "slang_lookup")
    @McpDescription(
        "Look up Slang shader language rules, syntax, standard-library intrinsics, and examples in the official Slang docs. " +
            "Use when explaining or writing .slang or .slangh code, especially before assuming that an HLSL rule applies. " +
            "For an intrinsic, query its exact name. Pass the project's Slang SDK version if known. Returns cited excerpts.",
    )
    suspend fun lookup(
        @McpDescription("Slang topic or identifier, such as generic value parameters or saturate.") query: String,
        @McpDescription("Installed Slang SDK version, such as 2026.22, if known.") sdkVersion: String? = null,
    ): String = perform { OfficialSlangDocs.lookup(query, sdkVersion) }

    @McpTool(name = "slang_check_files")
    @McpDescription(
        "Validate edited .slang and .slangh shader files with the project's configured Slang compiler, include paths, and macros. " +
            "Use after editing Slang code to catch syntax and type errors. Checks current editor contents without saving " +
            "or producing shader binaries. Returns compiler diagnostics; incomplete checks are flagged.",
    )
    suspend fun checkFiles(
        @McpDescription("One to sixteen project-relative Slang file paths.") files: List<String>,
    ): String {
        val project = currentCoroutineContext().project
        return perform { AgentAnalysis.checkFiles(project, files) }
    }

    @McpTool(name = "slang_symbol")
    @McpDescription(
        "Find the declaration of a Slang identifier at a source position, using the project's Slang language server. " +
            "Use to follow imports, resolve overloads, or find usages instead of guessing from text matches. " +
            "Returns definition locations and short declaration excerpts. Pass references=true to also find project usages.",
    )
    suspend fun symbol(
        @McpDescription("Project-relative Slang file path.") file: String,
        @McpDescription("1-based source line.") line: Int,
        @McpDescription("1-based UTF-16 column pointing at the identifier.") column: Int,
        @McpDescription("Also return up to 20 project references (default: false).") references: Boolean = false,
    ): String {
        val project = currentCoroutineContext().project
        return perform { AgentAnalysis.symbol(project, file, line, column, references) }
    }

    private suspend fun perform(action: () -> String): String {
        try {
            return runInterruptible(Dispatchers.IO) { action() }
        } catch (failure: IllegalArgumentException) {
            throw McpExpectedError(failure.message ?: "Invalid Slang tool input.")
        } catch (failure: IOException) {
            throw McpExpectedError(failure.message ?: "Could not access the requested Slang source.")
        } catch (failure: CompletionException) {
            if (failure.cause is TimeoutException) {
                throw McpExpectedError("Slang symbol lookup timed out.")
            }
            throw failure
        }
    }
}
