package slanglsp.editor.inspections.synchronization

import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiFile
import slanglsp.SlangBundle.message
import slanglsp.build.discoveredSources
import slanglsp.build.usesDiscovery
import slanglsp.build.validation.ShaderValidation
import slanglsp.gpu.validation.safety.AnalysisBudget
import slanglsp.gpu.validation.safety.Finding
import slanglsp.gpu.validation.safety.GroupSize
import slanglsp.gpu.validation.safety.Hazard
import slanglsp.gpu.validation.safety.UnsupportedFlow
import slanglsp.gpu.validation.safety.Workgroup
import slanglsp.gpu.validation.safety.supported
import slanglsp.language.CodeToken
import slanglsp.language.isAsciiIdentifier
import slanglsp.language.sourceTokens
import slanglsp.settings.project.ProjectSettings

internal class ShaderSafetyInspection : LocalInspectionTool() {
    override fun getShortName() = "SlangShaderSafety"

    override fun checkFile(file: PsiFile, manager: InspectionManager, isOnTheFly: Boolean): Array<ProblemDescriptor>? {
        val settings = ProjectSettings.getInstance(file.project)
        if (file.textLength > MAX_SOURCE_LENGTH || settings.sourceAnalysisSettings().predefinedMacros.isNotEmpty()) return null
        val findings = sourceSafety(file.viewProvider.contents)
        if (findings.isEmpty()) return null
        if (settings.activeShaderVariant().usesDiscovery() && file.virtualFile in discoveredSources(file.project)) return null
        val holder = ProblemsHolder(manager, file, isOnTheFly)
        val document = file.viewProvider.document ?: return null
        val validation = file.project.getServiceIfCreated(ShaderValidation::class.java)
        val reported = file.virtualFile?.let { validation?.diagnostics(it) }.orEmpty()
        for ((offset, kind, details) in findings) {
            val token = file.findElementAt(offset) ?: continue
            val line = document.getLineNumber(offset)
            if (reported.any { (issue, _) ->
                    issue.line == line + 1 && issue.column == offset - document.getLineStartOffset(line) + 1 &&
                        (issue.code == "SPIRV_${kind.name}" || issue.code == "DXIL_${kind.name}")
                }) continue
            holder.registerProblem(token, message("safety.source", details))
        }
        return holder.resultsArray
    }
}

internal fun sourceSafety(text: CharSequence): List<Finding> {
    if (text.length > MAX_SOURCE_LENGTH || '#' in text || '\\' in text || "%:" in text ||
        "numthreads" !in text && "fragment" !in text
    ) return emptyList()
    ProgressManager.checkCanceled()
    return try {
        val tokens = sourceTokens(text).take(4097).toList()
        supported(tokens.size in 1..4096)
        val results = SafetyParser(tokens).analyze()
        if (results.none { it.kind == Hazard.BARRIER }) return results
        val existing = divergentBarriers(text).mapTo(hashSetOf()) { it.offset }
        results.filterNot { it.kind == Hazard.BARRIER && it.offset in existing }
    } catch (_: UnsupportedFlow) {
        emptyList()
    }
}

private class Expression(
    val unsigned: Boolean = true,
    val varying: Boolean = true,
    private val evaluate: (Int) -> Long?,
) {
    operator fun invoke(lane: Int) = evaluate(lane)
}
private typealias Statement = (Int) -> Boolean

private val precedence = mapOf(
    "||" to -1, "&&" to 0,
    "|" to 1, "^" to 2, "&" to 3, "==" to 4, "!=" to 4, "<" to 5, ">" to 5, "<=" to 5, ">=" to 5,
    "<<" to 6, ">>" to 6, "+" to 7, "-" to 7, "*" to 8, "/" to 8, "%" to 8,
)
private val sync = setOf("GroupMemoryBarrierWithGroupSync", "AllMemoryBarrierWithGroupSync", "DeviceMemoryBarrierWithGroupSync")
private val derivatives = setOf("ddx", "ddy", "ddx_coarse", "ddy_coarse", "ddx_fine", "ddy_fine", "fwidth")
private const val MASK = 0xffffffffL

/** Closed source subset: one entry, literal allocations, immutable built-ins and no user calls or aliases. */
private class SafetyParser(private val tokens: List<CodeToken>) {
    private data class Allocation(val size: Int, val shared: Boolean)

    private val arrays = mutableMapOf<String, Allocation>()
    private val outputs = mutableSetOf<String>()
    private val locals = mutableMapOf<String, Long?>()
    private val names = mutableSetOf<String>()
    private val budget = AnalysisBudget()
    private lateinit var group: Workgroup
    private lateinit var dimensions: GroupSize
    private val inputs = mutableMapOf<String, String>()
    private var at = 0
    private val token get() = tokens.getOrNull(at) ?: throw UnsupportedFlow()
    private val word get() = tokens.getOrNull(at)?.text

    private fun accept(value: String): Boolean {
        if (word != value) return false
        at++
        return true
    }

    private fun read(): String = token.text.also { at++ }
    private fun expect(value: String) = supported(accept(value))
    private fun name() = read().also { supported(it.isAsciiIdentifier() && names.add(it) && it !in sync && it !in derivatives) }

    private fun literal(): Int {
        val digits = read().removeSuffix("u").removeSuffix("U")
        supported(digits.length == 1 || !digits.startsWith('0'))
        return digits.toIntOrNull()?.takeIf { it >= 0 } ?: throw UnsupportedFlow()
    }

    fun analyze(): List<Finding> {
        while (word != "[") {
            if (accept("groupshared")) {
                allocation(true)
            } else {
                expect("RWStructuredBuffer")
                expect("<")
                expect("uint")
                expect(">")
                outputs.add(name())
                expect(";")
            }
        }
        expect("[")
        expect("shader")
        expect("(")
        val stage = read()
        expect(")")
        expect("]")
        if (stage == "\"fragment\"") return fragment()
        supported(stage == "\"compute\"")
        expect("[")
        expect("numthreads")
        expect("(")
        val x = literal()
        expect(",")
        val y = literal()
        expect(",")
        val z = literal()
        supported(x in 1..1024 && y in 1..1024 && z in 1..1024)
        dimensions = GroupSize(x, y, z)
        group = Workgroup(dimensions.count.toInt())
        expect(")")
        expect("]")
        accept("public")
        expect("void")
        name()
        expect("(")
        if (!accept(")")) {
            do {
                accept("in")
                val vector = accept("uint3")
                if (!vector) expect("uint")
                val id = name()
                expect(":")
                val semantic = read()
                supported(semantic !in inputs.values)
                if (vector) {
                    supported(semantic in setOf("SV_GroupThreadID", "SV_DispatchThreadID", "SV_GroupID"))
                } else {
                    supported(semantic == "SV_GroupIndex")
                }
                inputs[id] = semantic
            } while (accept(","))
            expect(")")
        }
        expect("{")
        val initializers = mutableListOf<(Int) -> Unit>()
        while (word == "uint" || word == "const") {
            if (word == "uint" && tokens.getOrNull(at + 2)?.text == "[") {
                allocation(false)
                continue
            }
            accept("const")
            expect("uint")
            val id = name()
            expect("=")
            val value = expression()
            expect(";")
            locals[id] = null
            initializers.add { lane ->
                budget.step()
                locals[id] = value(lane)
            }
        }
        val body = block(0)
        supported(at == tokens.size)
        group.evaluate { lane ->
            for (initialize in initializers) initialize(lane)
            body(lane)
        }
        return group.findings()
    }

    private fun allocation(shared: Boolean) {
        expect("uint")
        val id = name()
        expect("[")
        val length = literal()
        supported(length in 1..65536)
        arrays[id] = Allocation(length, shared)
        expect("]")
        expect(";")
    }

    private fun block(depth: Int): Statement {
        val statements = mutableListOf<Statement>()
        while (!accept("}")) statements.add(statement(depth + 1))
        return { lane -> statements.all { it(lane) } }
    }

    private fun statement(depth: Int): Statement {
        supported(depth <= 16)
        val offset = token.start
        val action: Statement = when (val id = read()) {
            "{" -> block(depth)
            "return" -> {
                expect(";")
                fun(_: Int) = false
            }
            "if" -> {
                expect("(")
                val condition = expression()
                expect(")")
                val yes = statement(depth + 1)
                val no = if (accept("else")) statement(depth + 1) else null
                { lane -> if (condition(lane).known() != 0L) yes(lane) else no?.invoke(lane) ?: true }
            }
            in sync -> {
                expect("(")
                expect(")")
                expect(";")
                fun(_: Int): Boolean {
                    group.barrier(offset, id != "DeviceMemoryBarrierWithGroupSync")
                    return true
                }
            }
            else -> {
                val array = arrays[id]
                supported(array != null || id in outputs)
                expect("[")
                val index = expression()
                expect("]")
                expect("=")
                val value = expression()
                expect(";")
                fun(lane: Int): Boolean {
                    val position = index(lane)
                    value(lane)
                    if (array != null) group.access(id, array.size, position.known(), offset, true, array.shared)
                    return true
                }
            }
        }
        return { lane ->
            budget.step()
            action(lane)
        }
    }

    private fun Long?.known() = this ?: throw UnsupportedFlow()

    private fun expression(minimum: Int = -1, depth: Int = 0): Expression {
        supported(depth <= 16)
        val start = at
        val offset = token.start
        var left: Expression = when {
            accept("(") -> expression(depth = depth + 1).also { expect(")") }
            word in inputs -> {
                val semantic = inputs.getValue(read())
                val axis = if (semantic != "SV_GroupIndex") {
                    expect(".")
                    read().also { supported(it == "x" || it == "y" || it == "z") }
                } else ""
                Expression { lane ->
                    if (semantic == "SV_DispatchThreadID" || semantic == "SV_GroupID") return@Expression null
                    when (axis) {
                        "" -> lane
                        "x" -> lane % dimensions.x
                        "y" -> lane / dimensions.x % dimensions.y
                        "z" -> lane / dimensions.x / dimensions.y
                        else -> throw UnsupportedFlow()
                    }.toLong()
                }
            }
            word in arrays -> {
                val id = read()
                val array = arrays.getValue(id)
                expect("[")
                val index = expression(depth = depth + 1)
                expect("]")
                Expression { lane ->
                    group.access(id, array.size, index(lane).known(), offset, false, array.shared)
                    null
                }
            }
            word in locals -> {
                val id = read()
                Expression { locals[id] }
            }
            else -> {
                val unsigned = token.text.endsWith('u', ignoreCase = true)
                val constant = literal().toLong()
                Expression(unsigned, varying = false) { constant }
            }
        }
        while (at < tokens.size) {
            val operator = token
            val next = tokens.getOrNull(at + 1)
            val pair = if (next?.start == operator.end) operator.text + next.text else ""
            val op = if (pair in precedence) pair else operator.text
            val rank = precedence[op] ?: break
            if (rank < minimum) break
            at += if (op == pair) 2 else 1
            val right = expression(rank + 1, depth + 1)
            supported(at - start <= 96)
            val previous = left
            val shift = op == "<<" || op == ">>"
            val unsigned = previous.unsigned || !shift && right.unsigned
            left = Expression(unsigned, previous.varying || right.varying) { lane ->
                budget.step()
                val a = previous(lane)
                if (op == "&&" || op == "||") {
                    val truth = a.known() != 0L
                    val result = if (op == "&&") truth && right(lane).known() != 0L else truth || right(lane).known() != 0L
                    return@Expression if (result) 1L else 0L
                }
                val b = right(lane)
                if (a == null || b == null) return@Expression null
                if (shift && b >= 32 || (op == "/" || op == "%") && b == 0L) {
                    // Constant errors already belong to the compiler.
                    supported(right.varying)
                    group.fault(operator.start, if (shift) Hazard.SHIFT else Hazard.DIVISION)
                }
                val result = calculate(a, op, b)
                supported(unsigned || result in 0..Int.MAX_VALUE.toLong())
                result and MASK
            }
        }
        return left
    }

    private fun calculate(a: Long, op: String, b: Long): Long {
        fun bool(value: Boolean) = if (value) 1L else 0L
        return when (op) {
            "+" -> a + b
            "-" -> a - b
            "*" -> a * b
            "&" -> a and b
            "|" -> a or b
            "^" -> a xor b
            "/" -> a / b
            "%" -> a % b
            "<<" -> a shl b.toInt()
            ">>" -> a ushr b.toInt()
            "<" -> bool(a < b)
            ">" -> bool(a > b)
            "<=" -> bool(a <= b)
            ">=" -> bool(a >= b)
            "==" -> bool(a == b)
            "!=" -> bool(a != b)
            else -> throw UnsupportedFlow()
        }
    }

    private fun fragment(): List<Finding> {
        expect("float")
        name()
        expect("(")
        expect("float4")
        val position = name()
        expect(":")
        expect("SV_Position")
        expect(")")
        expect(":")
        supported(read() in setOf("SV_Target", "SV_Target0"))
        expect("{")
        expect("if")
        expect("(")
        expect(position)
        expect(".")
        supported(read() in setOf("x", "y"))
        supported(read() in setOf("<", ">"))
        supported(read().toDoubleOrNull()?.let { it.isFinite() && it > 0 } == true)
        expect(")")
        val findings = mutableListOf<Finding>()
        fun branch() {
            val braced = accept("{")
            expect("return")
            val operation = token
            if (word in derivatives) {
                read()
                expect("(")
                expect(position)
                expect(".")
                supported(read() in setOf("x", "y", "z", "w"))
                expect(")")
                findings.add(Finding(operation.start, Hazard.DERIVATIVE, message("safety.derivative", operation.text)))
            } else {
                supported(read().toDoubleOrNull()?.isFinite() == true)
            }
            expect(";")
            if (braced) expect("}")
        }
        branch()
        accept("else")
        branch()
        expect("}")
        supported(at == tokens.size)
        return findings
    }
}
