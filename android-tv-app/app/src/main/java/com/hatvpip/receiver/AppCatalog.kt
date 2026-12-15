package com.hatvpip.receiver

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** One app on the TV that Home Assistant can open. */
data class InstalledApp(val name: String, val packageName: String)

/**
 * Naming and lookup for the TV's app list. No Android classes, so it runs in plain
 * JVM unit tests.
 */
object AppCatalog {
    private val packageNamePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")

    /** App names made unique: a name used twice gets its package appended. Same order as [apps]. */
    fun uniqueLabels(apps: List<InstalledApp>): List<String> {
        val counts = apps.groupingBy { it.name.lowercase(Locale.ROOT) }.eachCount()
        return apps.map { app ->
            if ((counts[app.name.lowercase(Locale.ROOT)] ?: 0) > 1) {
                "${app.name} (${app.packageName})"
            } else {
                app.name
            }
        }
    }

    /**
     * The package for [request]: an app label as listed, a package name, or an app's plain
     * name when only one app has it. A package name that isn't in [apps] is passed through, so
     * apps without a TV launcher icon can still be opened by package.
     */
    fun resolve(request: String, apps: List<InstalledApp>): String? {
        val text = request.trim()
        if (text.isEmpty()) return null
        val labels = uniqueLabels(apps)
        apps.forEachIndexed { index, app ->
            if (labels[index].equals(text, ignoreCase = true)) return app.packageName
        }
        apps.firstOrNull { it.packageName == text }?.let { return it.packageName }
        val sameName = apps.filter { it.name.equals(text, ignoreCase = true) }
        if (sameName.size == 1) return sameName.single().packageName
        if (sameName.isEmpty() && packageNamePattern.matches(text)) return text
        return null
    }

    fun toJson(apps: List<InstalledApp>): JSONObject {
        val labels = uniqueLabels(apps)
        val list = JSONArray()
        apps.forEachIndexed { index, app ->
            list.put(
                JSONObject()
                    .put("label", labels[index])
                    .put("name", app.name)
                    .put("package", app.packageName)
            )
        }
        return JSONObject().put("count", apps.size).put("apps", list)
    }
}
