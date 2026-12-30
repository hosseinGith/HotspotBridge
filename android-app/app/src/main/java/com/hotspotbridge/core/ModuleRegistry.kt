package com.hotspotbridge.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Registry that manages pluggable [BridgeModule] instances, dispatches authenticated
 * control messages, and starts/stops modules strictly based on active authorized sessions.
 */
class ModuleRegistry {
    private val modules = ConcurrentHashMap<String, BridgeModule>()
    private val _descriptors = MutableStateFlow<List<ModuleDescriptor>>(emptyList())
    val descriptors: StateFlow<List<ModuleDescriptor>> = _descriptors.asStateFlow()

    @Volatile
    private var moduleContext: ModuleContext? = null

    fun register(module: BridgeModule) {
        modules[module.id] = module
        refreshDescriptors()
    }

    fun getModule(id: String): BridgeModule? = modules[id]

    fun registeredIds(): Set<String> = modules.keys.toSet()

    fun attachContext(context: ModuleContext) {
        moduleContext = context
        refreshDescriptors()
    }

    fun notifySessionsChanged(allActiveSessions: List<DeviceSession>) {
        val ctx = moduleContext
        modules.values.forEach { module ->
            val permitted = allActiveSessions.filter { module.id in it.approvedModules }
            if (permitted.isNotEmpty() && ctx != null && !module.isRunning.value) {
                module.start(ctx)
            }
            module.onSessionsChanged(permitted)
            if (permitted.isEmpty() && module.isRunning.value) {
                module.stop()
            }
        }
        refreshDescriptors()
    }

    fun dispatchControlMessage(
        moduleId: String,
        session: DeviceSession,
        message: JSONObject
    ): JSONObject? {
        val module = modules[moduleId] ?: return JSONObject()
            .put("ok", false)
            .put("error", "unknown_module")

        if (moduleId !in session.approvedModules) {
            return JSONObject()
                .put("ok", false)
                .put("error", "module_not_permitted")
        }

        return module.onControlMessage(session, message)
    }

    fun stopAll() {
        modules.values.forEach { module ->
            module.onSessionsChanged(emptyList())
            if (module.isRunning.value) {
                module.stop()
            }
        }
        refreshDescriptors()
    }

    fun refreshDescriptors() {
        _descriptors.value = modules.values
            .sortedBy { it.id }
            .map {
                ModuleDescriptor(
                    id = it.id,
                    displayName = it.displayName,
                    description = it.description,
                    isRunning = it.isRunning.value
                )
            }
    }
}

