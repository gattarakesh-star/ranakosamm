package com.tanakosam.downloader.data.settings

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log

/**
 * Launcher icon choices. Each entry maps to an <activity-alias> in AndroidManifest.xml that
 * carries its own icon. Switching enables the chosen alias and disables the others.
 *
 * The `alias` values must stay in sync with the manifest.
 */
enum class AppIcon(
    val id: String,
    val alias: String,
    val label: String,
    val blurb: String
) {
    CLASSIC("classic", ".LauncherClassic", "Classic", "Your photo icon"),
    VIOLET("violet", ".LauncherViolet", "Violet", "Violet gradient"),
    OBSIDIAN("obsidian", ".LauncherObsidian", "Obsidian", "Black glass"),
    OCEAN("ocean", ".LauncherOcean", "Ocean", "Deep blue");

    companion object {
        /** Default icon declared enabled in the manifest. */
        val default: AppIcon = CLASSIC

        fun fromId(id: String?): AppIcon = values().firstOrNull { it.id == id } ?: default
    }
}

object AppIconManager {
    private const val TAG = "AppIconManager"
    private const val PREFS_NAME = "tanakosam_settings"
    private const val KEY_APP_ICON = "app_icon"

    /** The icon the user has picked (persisted in SharedPreferences). */
    fun current(context: Context): AppIcon =
        AppIcon.fromId(prefs(context).getString(KEY_APP_ICON, AppIcon.default.id))

    /**
     * Enables [icon]'s launcher alias and disables the rest. The new alias is enabled before
     * the old one is disabled so the app never disappears from the launcher mid-switch.
     */
    fun apply(context: Context, icon: AppIcon): Boolean {
        return try {
            setEnabled(context, icon, true)
            AppIcon.values().forEach { other ->
                if (other != icon) setEnabled(context, other, false)
            }
            prefs(context).edit().putString(KEY_APP_ICON, icon.id).apply()
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to switch app icon to ${icon.id}", t)
            false
        }
    }

    /**
     * Makes sure the enabled aliases match the saved choice. Called once on app start so the
     * icon recovers if component states drifted (e.g. after a restore or backup).
     */
    fun sync(context: Context) {
        val target = current(context)
        val drifted = AppIcon.values().any { isEnabled(context, it) != (it == target) }
        if (!drifted) return
        try {
            setEnabled(context, target, true)
            AppIcon.values().forEach { other ->
                if (other != target) setEnabled(context, other, false)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to sync app icon", t)
        }
    }

    private fun isEnabled(context: Context, icon: AppIcon): Boolean {
        return when (context.packageManager.getComponentEnabledSetting(componentName(context, icon))) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> false
            // Not touched yet: only the default alias is enabled in the manifest.
            else -> icon == AppIcon.default
        }
    }

    private fun setEnabled(context: Context, icon: AppIcon, enabled: Boolean) {
        context.packageManager.setComponentEnabledSetting(
            componentName(context, icon),
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )
    }

    private fun componentName(context: Context, icon: AppIcon): ComponentName =
        ComponentName(context.packageName, context.packageName + icon.alias)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
