import java.nio.file.Files
import org.gradle.api.GradleException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StopPlaygroundTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun checksOnlyTheLockOfTheRequestedSandbox() {
        val sandbox = directory.newFolder("sandbox").toPath()
        val other = directory.newFolder("other").toPath()
        val pid = ProcessHandle.current().pid()
        Files.writeString(other.resolve(".lock"), pid.toString())

        assertNull(runningSandbox(sandbox))

        Files.writeString(sandbox.resolve(".lock"), pid.toString())
        assertEquals(pid, runningSandbox(sandbox)?.pid())
    }

    @Test
    fun refusesToStageWhenTheLockCannotBeReadAsAPid() {
        val sandbox = directory.newFolder("sandbox").toPath()
        Files.writeString(sandbox.resolve(".lock"), "")

        assertThrows(GradleException::class.java) { runningSandbox(sandbox) }
    }
}
