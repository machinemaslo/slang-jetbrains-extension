package slanglsp.reflection

import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import slanglsp.reflection.ReflectionMetadataLookup.Result
import slanglsp.reflection.ReflectionMetadataLookup.Result.Unavailable
import slanglsp.reflection.ReflectionMetadataLookup.SlangTarget

/** Resolves the build and validates handoffs for both directions of cross-language navigation. */
@Service(Service.Level.PROJECT)
internal class ReflectionNavigation(private val project: Project) {
    class BuildChoice internal constructor(internal val association: MsBuildReflectionConfiguration.Choice) {
        val solution: String get() = association.solution
        val identity: ReflectionBuildIdentity get() = association.identity
        val labels: List<String> get() = association.solutionConfigurations
    }

    internal class ResolvedBuild(
        val workspace: Path,
        val configuration: ActiveCppConfiguration,
        val choice: BuildChoice? = null,
        val associationRevision: String? = null,
    )

    sealed interface Lookup<out T> {
        class Mapped<T> internal constructor(
            internal val build: ResolvedBuild,
            internal val mapping: Result.Mapped<T>,
        ) : Lookup<T> {
            val targets: List<T> get() = mapping.matches
            val buildChoice: BuildChoice? get() = build.choice
        }

        data class ChooseBuild(val choices: List<BuildChoice>) : Lookup<Nothing>
        data class Rejected(val reason: Unavailable) : Lookup<Nothing>
    }

    fun findCpp(
        position: ReflectionMetadataLookup.SourcePosition,
        indicator: ProgressIndicator,
        choice: BuildChoice? = null,
    ): Lookup<CppTarget> = lookup(choice, indicator) { builds, build ->
        builds.find(build.workspace, build.configuration, position, indicator)
    }

    fun findSlang(
        cpp: ReflectionLocation,
        indicator: ProgressIndicator,
        choice: BuildChoice? = null,
    ): Lookup<SlangTarget> = lookup(choice, indicator) { builds, build ->
        builds.findSlangTargets(build.workspace, build.configuration, cpp, indicator)
    }

    /** Re-read the build and check pack/input revisions off the UI thread just before a delayed handoff. */
    fun checkCurrent(result: Lookup.Mapped<*>, indicator: ProgressIndicator): Unavailable? {
        indicator.checkCanceled()
        val problem = when {
            !buildIsCurrent(result.build) -> Unavailable.BUILD_CHANGED
            !result.mapping.filesAreCurrent() -> Unavailable.STALE
            else -> checkDocuments(result)
        }
        indicator.checkCanceled()
        return problem
    }

    /** Lightweight final check on the UI thread; does not read the build or filesystem. */
    fun checkDocuments(result: Lookup.Mapped<*>): Unavailable? = when {
        !selectionIsCurrent(result.build) -> Unavailable.BUILD_CHANGED
        !result.mapping.documentsAreCurrent() -> Unavailable.STALE
        else -> null
    }

    private inline fun <T> lookup(
        choice: BuildChoice?,
        indicator: ProgressIndicator,
        read: (ReflectionMetadataLookup, ResolvedBuild) -> Result<T>,
    ): Lookup<T> = try {
        indicator.checkCanceled()
        val workspace = workspace()
        if (workspace == null) {
            Lookup.Rejected(Unavailable.NO_ACTIVE_BUILD)
        } else {
            when (val resolution = resolveBuild(workspace, choice, indicator)) {
                is BuildResolution.Choose -> Lookup.ChooseBuild(resolution.choices)
                is BuildResolution.Rejected -> Lookup.Rejected(resolution.reason)
                is BuildResolution.Found -> {
                    val build = resolution.build
                    val result = read(project.service<ReflectionMetadataLookup>(), build)
                    indicator.checkCanceled()
                    if (!buildIsCurrent(build)) {
                        Lookup.Rejected(Unavailable.BUILD_CHANGED)
                    } else {
                        when (result) {
                            is Unavailable -> Lookup.Rejected(result)
                            is Result.Mapped -> Lookup.Mapped(build, result)
                        }
                    }
                }
            }
        }
    } catch (_: InvalidReflectionMetadata) {
        Lookup.Rejected(Unavailable.CONFLICTING)
    } catch (_: InvalidPathException) {
        Lookup.Rejected(Unavailable.CONFLICTING)
    } catch (_: IOException) {
        Lookup.Rejected(Unavailable.CONFLICTING)
    }

    private fun resolveBuild(workspace: Path, choice: BuildChoice?, indicator: ProgressIndicator): BuildResolution {
        if (choice == null && !isRiderForWindows()) {
            val configuration = ActiveCppConfiguration.readCMake(project)
                ?: return BuildResolution.Rejected(Unavailable.NO_ACTIVE_BUILD)
            return BuildResolution.Found(ResolvedBuild(workspace, configuration))
        }

        val association = if (choice == null) {
            val options = MsBuildReflectionConfiguration.choices(workspace, indicator)
            if (options.size > 1) {
                return BuildResolution.Choose(options.map(::BuildChoice))
            }
            options.singleOrNull() ?: return BuildResolution.Rejected(Unavailable.NO_ACTIVE_BUILD)
        } else {
            MsBuildReflectionConfiguration.refreshChoice(workspace, choice.association, indicator)
                ?: return BuildResolution.Rejected(Unavailable.BUILD_CHANGED)
        }
        return when (val resolved = MsBuildReflectionConfiguration.resolveFreshChoice(project, workspace, association)) {
            is MsBuildReflectionConfiguration.Association.Rejected -> BuildResolution.Rejected(resolved.reason)
            is MsBuildReflectionConfiguration.Association.Found -> BuildResolution.Found(
                ResolvedBuild(workspace, resolved.configuration, BuildChoice(association), resolved.revision),
            )
        }
    }

    private fun selectionIsCurrent(build: ResolvedBuild): Boolean =
        workspace() == build.workspace && ActiveCppConfiguration.matchesIdeSelection(project, build.configuration)

    private fun buildIsCurrent(build: ResolvedBuild): Boolean {
        if (!selectionIsCurrent(build)) {
            return false
        }
        val choice = build.choice ?: return ActiveCppConfiguration.readCMake(project) == build.configuration
        val resolved = MsBuildReflectionConfiguration.resolve(project, build.workspace, choice.association)
        return resolved is MsBuildReflectionConfiguration.Association.Found &&
            resolved.configuration == build.configuration && resolved.revision == build.associationRevision
    }

    private fun workspace(): Path? =
        if (project.isDisposed) null else project.basePath?.let { Path.of(it).toAbsolutePath().normalize() }

    private sealed interface BuildResolution {
        data class Found(val build: ResolvedBuild) : BuildResolution
        data class Choose(val choices: List<BuildChoice>) : BuildResolution
        data class Rejected(val reason: Unavailable) : BuildResolution
    }
}

internal fun supportsCppReflection(): Boolean =
    ApplicationInfo.getInstance().build.productCode == "CL" || isRiderForWindows()

internal fun isRiderForWindows(): Boolean = SystemInfo.isWindows && ApplicationInfo.getInstance().build.productCode == "RD"
