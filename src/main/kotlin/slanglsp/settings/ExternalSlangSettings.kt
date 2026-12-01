package slanglsp.settings

import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service

@Service(Service.Level.APP)
@State(name = "SlangExternalServer", storages = [Storage("SlangExternalServer.xml", roamingType = RoamingType.DISABLED)])
internal class ExternalSlangSettings : SerializablePersistentStateComponent<ExternalSlangSettings.State>(State()) {
    data class State(var directory: String = "")

    var directory: String
        get() = getState().directory
        set(value) {
            updateState { it.copy(directory = value) }
        }

    companion object {
        fun getInstance(): ExternalSlangSettings = service()
    }
}
