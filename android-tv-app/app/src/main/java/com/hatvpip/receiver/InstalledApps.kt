package com.hatvpip.receiver

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.util.Locale

/** Lists the apps on this TV and opens them for Home Assistant. */
object InstalledApps {
    data class LaunchResult(
        val accepted: Boolean,
        /** `app_not_found`, `not_launchable` or `launch_failed` when not accepted. */
        val error: String? = null,
        val label: String? = null,
        val packageName: String? = null
    )

    /**
     * Apps with a TV launcher icon, sorted by name. [includeMobile] adds phone-style apps
     * that only have a phone launcher icon. Needs the `<queries>` entries in the manifest.
     */
    fun list(context: Context, includeMobile: Boolean = false): List<InstalledApp> {
        val packageManager = context.packageManager
        val categories = buildList {
            add(Intent.CATEGORY_LEANBACK_LAUNCHER)
            if (includeMobile) add(Intent.CATEGORY_LAUNCHER)
        }
        val seen = mutableSetOf(context.packageName)
        val apps = mutableListOf<InstalledApp>()
        for (category in categories) {
            val query = Intent(Intent.ACTION_MAIN).addCategory(category)
            val found = runCatching { packageManager.queryIntentActivities(query, 0) }
                .getOrDefault(emptyList())
            for (info in found) {
                val packageName = info.activityInfo?.packageName ?: continue
                if (!seen.add(packageName)) continue
                val label = info.loadLabel(packageManager)?.toString()?.trim().orEmpty()
                apps += InstalledApp(label.ifEmpty { packageName }, packageName)
            }
        }
        return apps.sortedWith(
            compareBy<InstalledApp> { it.name.lowercase(Locale.ROOT) }.thenBy { it.packageName }
        )
    }

    /**
     * Opens an app by [request] (a listed name, or a package name), or opens [uri] (a deep
     * link such as `netflix://`), optionally in the app named by [request].
     *
     * Android only lets an app start another one from the background when it holds
     * "Display over other apps"; this app already needs that for its popups.
     */
    fun launch(context: Context, request: String, uri: String? = null): LaunchResult {
        val packageManager = context.packageManager
        val packageName = AppCatalog.resolve(request, list(context))
            ?: AppCatalog.resolve(request, list(context, includeMobile = true))
        if (packageName == null && uri.isNullOrBlank()) {
            return LaunchResult(false, error = "app_not_found")
        }
        val label = packageName?.let { name ->
            list(context, includeMobile = true).let { apps ->
                val index = apps.indexOfFirst { it.packageName == name }
                if (index >= 0) AppCatalog.uniqueLabels(apps)[index] else null
            }
        }

        val intent = if (!uri.isNullOrBlank()) {
            Intent(Intent.ACTION_VIEW, Uri.parse(uri)).also { view ->
                if (packageName != null) view.setPackage(packageName)
            }
        } else {
            packageManager.getLeanbackLaunchIntentForPackage(packageName.orEmpty())
                ?: packageManager.getLaunchIntentForPackage(packageName.orEmpty())
        } ?: return LaunchResult(false, error = "not_launchable", label = label, packageName = packageName)

        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            context.startActivity(intent)
            LaunchResult(true, label = label, packageName = packageName)
        } catch (_: ActivityNotFoundException) {
            LaunchResult(false, error = "not_launchable", label = label, packageName = packageName)
        } catch (_: RuntimeException) {
            LaunchResult(false, error = "launch_failed", label = label, packageName = packageName)
        }
    }

    fun goHome(context: Context): Boolean =
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.isSuccess
}
