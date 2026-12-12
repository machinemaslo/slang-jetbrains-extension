package slanglsp.editor.inspections.packing

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.runInEdtAndWait
import kotlin.system.measureNanoTime
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import slanglsp.analysis.ProjectSlangChanges
import slanglsp.editor.NativeServerSupport

/** Opt-in measurements, not wall-clock assertions on CI hardware. */
@EnabledIfEnvironmentVariable(named = "SLANG_PACKING_BENCH", matches = "1")
internal class PackingBenchmarkTest {
    @Test
    fun snapshotAndPlanning() {
        val fixture = NativeServerSupport.isolatedFixture("PackingCost")
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            val source = "struct Data { float3 a; float3 b; float x; float y; };"
            lateinit var target: VirtualFile
            lateinit var edit: Document
            runInEdtAndWait {
                ModuleRootModificationUtil.addContentRoot(fixture.module, fixture.tempDirPath)
                fixture.addFileToProject("build.sh", "slangc -target spirv shader.slang")
                target = fixture.addFileToProject("data.slang", source).virtualFile
                fixture.addFileToProject("shader.slang", "import data; StructuredBuffer<Data> items;")
                repeat(300) { i ->
                    fixture.addFileToProject(
                        "modules/m$i.slang",
                        "import data; struct M$i { Data d; float x; }; StructuredBuffer<M$i> b$i;",
                    )
                }
                val file = fixture.addFileToProject("other.slang", "int f() { return 0; }")
                edit = checkNotNull(PsiDocumentManager.getInstance(project).getDocument(file))
            }
            val changes = project.service<ProjectSlangChanges>()
            val builds = project.service<PackingBuilds>()
            val sources = project.service<PackingSources>()
            fun measure(): Long = measureNanoTime {
                val revision = runReadActionBlocking { changes.projectRevision() }
                val snapshot = sources.snapshot(revision, PackingTarget.AUTO, false, builds.revision)
                check(snapshot.files.size == 303)
                val file = snapshot.files.getValue(target)
                check(snapshot.plans(source, file, emptySet()).single().savings.single().after == 32L)
            }
            fun report(label: String, times: List<Long>) {
                val sorted = times.sorted()
                println("PACKING $label n=${times.size} p50=${sorted[times.size / 2]} p95=${sorted[times.size * 95 / 100]} ns")
            }
            report("cold", listOf(measure()))
            repeat(100) { measure() }
            report("warm", List(1000) { measure() })
            report("edit", List(80) { i ->
                runInEdtAndWait {
                    WriteCommandAction.runWriteCommandAction(project) {
                        edit.replaceString(0, edit.textLength, "int f() { return ${i + 1}; }")
                    }
                    PsiDocumentManager.getInstance(project).commitDocument(edit)
                }
                measure()
            })
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
