package slanglsp.reflection

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.HexFormat
import slanglsp.analysis.WeightedCache
import slanglsp.analysis.sha256
import slanglsp.reflection.ReflectionMetadataLookup.Result.Unavailable

/** Uses explicit solution mappings and build-published IntDir associations, never build recency. */
internal object MsBuildReflectionConfiguration {
    data class Choice(
        val solution: String,
        val solutionHash: String,
        val identity: ReflectionBuildIdentity,
        val solutionConfigurations: List<String>,
    )

    sealed interface Association {
        data class Found(
            val configuration: ActiveCppConfiguration,
            val producer: Producer?,
            val revision: String,
        ) : Association

        data class Rejected(val reason: Unavailable) : Association
    }

    data class Producer(val target: String, val executable: Path)

    fun choices(workspace: Path, indicator: ProgressIndicator): List<Choice> {
        val solutions = Files.list(workspace).use { paths ->
            paths.filter {
                solutionKind(it.fileName.toString()) != null && Files.isRegularFile(it, NOFOLLOW_LINKS)
            }.limit(MAX_SOLUTIONS + 1L).toList()
        }
        requireMetadata(solutions.size <= MAX_SOLUTIONS)
        return solutions.sorted().flatMap { solution ->
            indicator.checkCanceled()
            loadChoices(solution, indicator)
        }
    }

    /** Refresh a selection by solution and exact project tuple, not by a display label or build recency. */
    fun refreshChoice(workspace: Path, choice: Choice, indicator: ProgressIndicator): Choice? {
        val solution = workspace.resolve(choice.solution)
        if (!Files.isRegularFile(solution, NOFOLLOW_LINKS)) {
            return null
        }
        return loadChoices(solution, indicator)
            .singleOrNull { it.identity == choice.identity }
    }

    /** Shares input hashes from this planning pass. Execution revalidates through [resolve]. */
    fun renameAssociations(
        project: Project,
        workspace: Path,
        indicator: ProgressIndicator,
    ): List<Pair<Choice, Association.Found>> {
        val projects = mutableMapOf<Path, String>()
        return choices(workspace, indicator).mapNotNull { choice ->
            indicator.checkCanceled()
            val association = resolveAssociation(
                project, workspace, choice, selection = "", observedSolutionHash = choice.solutionHash,
            ) { path ->
                projects.getOrPut(path) { inputHash(path) }
            }
            (association as? Association.Found)?.let { choice to it }
        }
    }

    fun resolve(project: Project, workspace: Path, choice: Choice, selection: String? = null): Association =
        resolveAssociation(project, workspace, choice, selection)

    /** A choice parsed in this phase already contains the digest of the bytes used to select its mapping. */
    fun resolveFreshChoice(project: Project, workspace: Path, choice: Choice): Association =
        resolveAssociation(project, workspace, choice, selection = null, observedSolutionHash = choice.solutionHash)

    private fun resolveAssociation(
        project: Project,
        workspace: Path,
        choice: Choice,
        selection: String?,
        observedSolutionHash: String? = null,
        hashProject: (Path) -> String = ::inputHash,
    ): Association = try {
        val solution = workspace.resolve(choice.solution)
        val projectFile = workspace.resolve(choice.identity.target)
        val file = associationPath(workspace, choice)
        val root = workspace.toRealPath()
        requireMetadata(file.toRealPath().startsWith(root) && projectFile.toRealPath().startsWith(root) &&
            solution.toRealPath().startsWith(root))
        val associationBytes = read(file, MAX_ASSOCIATION_BYTES)
        val parts = decodeMetadataText(associationBytes).lineSequence().toList()
        requireMetadata(parts.lastOrNull() == "" &&
            ((parts.size == 5 && parts[0] == MAGIC_V1) || (parts.size == 7 && parts[0] == MAGIC_V2)))
        val solutionHash = observedSolutionHash ?: hexDigest(read(solution, MAX_SOLUTION_BYTES, noFollow = true))
        val projectHash = hashProject(projectFile)
        if (choice.solutionHash != parts[1] || solutionHash != choice.solutionHash ||
            projectHash != parts[2] || hasUnsavedDocuments(solution, projectFile)) {
            Association.Rejected(Unavailable.STALE)
        } else {
            val directory = Path.of(parts[3])
            requireMetadata(directory.isAbsolute && directory == directory.normalize())
            // Invalid or unavailable producer information need not prevent read-only navigation.
            val producer = if (parts[0] == MAGIC_V2) producer(parts[4], parts[5]) else null
            val identity = choice.identity
            val configuration = if (selection == null) {
                ActiveCppConfiguration.snapshot(project, directory, identity.configuration, identity.target, "msbuild", identity.platform)
            } else {
                ActiveCppConfiguration.snapshot(project, directory, identity.configuration, identity.target, "msbuild", identity.platform, selection)
            }
            Association.Found(configuration, producer, hexDigest(associationBytes))
        }
    } catch (_: NoSuchFileException) {
        Association.Rejected(Unavailable.MISSING_PACK)
    } catch (_: InvalidPathException) {
        Association.Rejected(Unavailable.CONFLICTING)
    } catch (_: InvalidReflectionMetadata) {
        Association.Rejected(Unavailable.CONFLICTING)
    } catch (_: IOException) {
        Association.Rejected(Unavailable.CONFLICTING)
    }

    fun associationPath(workspace: Path, choice: Choice): Path {
        val solutionKey = hexDigest(choice.solution.encodeToByteArray())
        val variantKey = choice.identity.packName().removeSuffix(".pack")
        return workspace.resolve(".jb-slanglsp/reflection/msbuild/v1/$solutionKey/$variantKey.assoc")
    }

    private fun producer(target: String, tool: String): Producer? {
        if (!isReflectionGenerationTarget(target)) {
            return null
        }
        val executable = try {
            Path.of(tool)
        } catch (_: InvalidPathException) {
            return null
        }
        if (!executable.isAbsolute || executable != executable.normalize() ||
            !executable.fileName.toString().equals("MSBuild.exe", ignoreCase = true)) {
            return null
        }
        return Producer(target, executable)
    }

    private data class SolutionProject(val path: String, val order: Int)

    private fun loadChoices(path: Path, indicator: ProgressIndicator): List<Choice> {
        val solution = path.fileName.toString()
        requireMetadata(isReflectionPath(solution))
        val kind = solutionKind(solution) ?: throw InvalidReflectionMetadata()
        val bytes = read(path, MAX_SOLUTION_BYTES, noFollow = true)
        indicator.checkCanceled()
        val hash = hexDigest(bytes)
        val variants = when (kind) {
            SolutionKind.SLN -> parseSln(bytes, indicator)
            SolutionKind.SLNX -> parsedSlnx[hash] ?: SlnxReflectionConfigurations.parse(bytes, indicator, MAX_VARIANTS).also { parsed ->
                val weight = parsed.entries.sumOf { (identity, labels) ->
                    256L + 2L * identity.target.length + labels.sumOf { 32L + 2L * it.length }
                }
                parsedSlnx.put(hash, parsed, bytes.size + weight + 128)
            }
        }
        return variants.map { (identity, labels) -> Choice(solution, hash, identity, labels) }
    }

    private fun parseSln(bytes: ByteArray, indicator: ProgressIndicator): Map<ReflectionBuildIdentity, List<String>> {
        val text = decodeMetadataText(bytes).removePrefix("\uFEFF")
        val projects = mutableMapOf<String, SolutionProject>()
        val configurations = linkedSetOf<String>()
        val mappings = mutableMapOf<String, MutableMap<String, Pair<String, String>>>()
        var section = ""
        for (line in text.lineSequence()) {
            indicator.checkCanceled()
            val trimmed = line.trim()
            val entry = PROJECT.matchEntire(trimmed)
            if (entry != null) {
                val path = entry.groupValues[1].replace('\\', '/')
                if (path.endsWith(".vcxproj", ignoreCase = true)) {
                    requireMetadata(isReflectionPath(path))
                    val guid = entry.groupValues[2].lowercase()
                    requireMetadata(projects.put(guid, SolutionProject(path, projects.size)) == null)
                }
                continue
            }
            when {
                trimmed.startsWith("GlobalSection(") -> section = trimmed.substringAfter('(').substringBefore(')')
                trimmed == "EndGlobalSection" -> section = ""
                section == "SolutionConfigurationPlatforms" && '=' in trimmed -> {
                    val label = trimmed.substringBefore('=').trim()
                    requireMetadata(configuration(label) != null && configurations.add(label))
                }
                section == "ProjectConfigurationPlatforms" -> {
                    val assignment = MAPPING.matchEntire(trimmed) ?: continue
                    val project = assignment.groupValues[1].lowercase()
                    val label = assignment.groupValues[2]
                    val mapped = configuration(assignment.groupValues[3]) ?: throw InvalidReflectionMetadata()
                    requireMetadata(mappings.getOrPut(label) { mutableMapOf() }.put(project, mapped) == null)
                }
            }
        }
        val choices = linkedMapOf<ReflectionBuildIdentity, MutableList<String>>()
        for (label in configurations) {
            indicator.checkCanceled()
            val assignments = mappings[label] ?: continue
            // Present actual assignments in project declaration order, independent of their order in the mapping section.
            val projectIds = assignments.keys.filter { guid ->
                indicator.checkCanceled()
                guid in projects
            }.sortedBy { guid ->
                indicator.checkCanceled()
                projects.getValue(guid).order
            }
            for (guid in projectIds) {
                indicator.checkCanceled()
                val (configuration, platform) = assignments.getValue(guid)
                val identity = ReflectionBuildIdentity("msbuild", projects.getValue(guid).path, configuration, platform)
                choices.getOrPut(identity) { mutableListOf() }.add(label)
                requireMetadata(choices.size <= MAX_VARIANTS)
            }
        }
        return choices
    }

    private fun configuration(text: String): Pair<String, String>? {
        val parts = text.split('|', limit = 3)
        if (parts.size != 2 || parts.any { part -> part.isBlank() || part.any { it < ' ' || it == '\u007f' } }) {
            return null
        }
        return parts[0] to parts[1]
    }

    private fun read(path: Path, limit: Int, noFollow: Boolean = false): ByteArray {
        val input = if (noFollow) Files.newInputStream(path, NOFOLLOW_LINKS) else Files.newInputStream(path)
        return input.use { stream -> stream.readNBytes(limit + 1).also { requireMetadata(it.size <= limit) } }
    }

    private fun inputHash(path: Path): String = hexDigest(read(path, MAX_SOLUTION_BYTES))

    private fun hasUnsavedDocuments(vararg files: Path): Boolean {
        val vfs = LocalFileSystem.getInstance()
        val virtualFiles = files.mapNotNull(vfs::findFileByNioFile)
        return runReadActionBlocking {
            val manager = FileDocumentManager.getInstance()
            virtualFiles.any { manager.getCachedDocument(it)?.let(manager::isDocumentUnsaved) == true }
        }
    }

    private fun hexDigest(bytes: ByteArray): String = HexFormat.of().formatHex(sha256(bytes))

    private enum class SolutionKind { SLN, SLNX }

    private fun solutionKind(name: String): SolutionKind? = when {
        name.endsWith(".sln", ignoreCase = true) -> SolutionKind.SLN
        name.endsWith(".slnx", ignoreCase = true) -> SolutionKind.SLNX
        else -> null
    }

    private val parsedSlnx = WeightedCache<String, Map<ReflectionBuildIdentity, List<String>>>(8L * 1024 * 1024, MAX_SOLUTIONS)
    private val PROJECT = Regex("""Project\("\{[^}]+}"\)\s*=\s*"[^"]*",\s*"([^"]+)",\s*"(\{[^}]+})["]""")
    private val MAPPING = Regex("""(\{[^}]+})\.(.+)\.ActiveCfg\s*=\s*(.+)""")
    private const val MAGIC_V1 = "JB-SLANGLSP-MSBUILD-1"
    private const val MAGIC_V2 = "JB-SLANGLSP-MSBUILD-2"
    private const val MAX_SOLUTIONS = 16
    private const val MAX_VARIANTS = 512
    private const val MAX_SOLUTION_BYTES = 4 * 1024 * 1024
    private const val MAX_ASSOCIATION_BYTES = 64 * 1024
}
