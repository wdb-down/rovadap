package id.rovadap.core.dap

import id.rovadap.core.model.DapRootRestoreState
import org.json.JSONObject

internal object DapRootRestoreCodec {

    fun serialize(state: DapRootRestoreState): String {
        return JSONObject().apply {
            put("wasDapActive", state.wasDapActive)
            state.previousAutoSync?.let { put("previousAutoSync", it) }
            state.previousWifiOn?.let { put("previousWifiOn", it) }
            state.previousHomeActivity?.let { put("previousHomeActivity", it) }
            put("modifiedDoze", state.modifiedDoze)
            put("modifiedSync", state.modifiedSync)
            put("modifiedPriorityPid", state.modifiedPriorityPid)
            put("modifiedWifi", state.modifiedWifi)
            put("modifiedLauncher", state.modifiedLauncher)
            put("timestampMs", state.timestampMs)
        }.toString()
    }

    fun parse(raw: String): DapRootRestoreState? {
        return try {
            val obj = JSONObject(raw)
            DapRootRestoreState(
                wasDapActive = obj.optBoolean("wasDapActive", true),
                previousAutoSync = obj.optString("previousAutoSync").takeIf { it.isNotBlank() },
                previousWifiOn = obj.optString("previousWifiOn").takeIf { it.isNotBlank() },
                previousHomeActivity = obj.optString("previousHomeActivity").takeIf { it.isNotBlank() },
                modifiedDoze = obj.optBoolean("modifiedDoze", false),
                modifiedSync = obj.optBoolean("modifiedSync", false),
                modifiedPriorityPid = obj.optInt("modifiedPriorityPid", -1),
                modifiedWifi = obj.optBoolean("modifiedWifi", false),
                modifiedLauncher = obj.optBoolean("modifiedLauncher", false),
                timestampMs = obj.optLong("timestampMs", 0L)
            )
        } catch (_: Throwable) {
            null
        }
    }
}
