package slanglsp.renderdoc

import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

/** Executable overrides and the shared cache belong to this IDE, never to a checkout. */
@Service(Service.Level.APP)
@State(name = "SlangGpuPreferences", storages = [Storage("slangGpu.xml", roamingType = RoamingType.DISABLED)])
internal class GpuPreferences : SerializablePersistentStateComponent<GpuPreferences.State>(State()) {
    data class State(
        var installation: String = "",
        var retain: Boolean = true,
        var capacity: Int = 128,
        var timeout: Int = 120,
    ) {
        fun settings() = if (installation.isBlank()) RenderDocSettings(retain = retain)
            else RenderDocSettings(installation, retain = retain)
    }

    fun apply(value: State) = updateState { value }
}
