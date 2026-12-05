package com.scrcpy.remote.session

import android.content.Context
import com.scrcpy.remote.scrcpy.AppPackage

/**
 * The fallback app list ADB can read without deploying the scrcpy server.
 *
 * `pm list packages` knows only package names; labels belong to the device's PackageManager and
 * come from [ScrcpySession.listAppsOnDevice][com.scrcpy.remote.scrcpy.ScrcpySession.listAppsOnDevice]
 * when that is available. This parser keeps the picker usable on a device that refuses to run
 * the server jar, where showing package names is better than showing nothing.
 */
object RemoteAppPicker {

    /** Third-party packages only: the device's own apps are not what someone opens remotely. */
    const val LIST_COMMAND = "pm list packages -3"

    /**
     * Reads `pm list packages -3`, ignoring anything that is not a package line.
     *
     * `pm` prints errors to the same stream as the list. An error must never turn into an app:
     * only lines with the exact `package:` prefix are considered, and a name that cannot be sent
     * back as a package is dropped.
     */
    fun parse(output: String): List<String> = output.lineSequence()
        .map(String::trim)
        .filter { it.startsWith("package:") }
        .map { it.removePrefix("package:").trim() }
        .filter(AppPackage::isPackageName)
        .distinct()
        .sorted()
        .toList()

    private const val PREFS_NAME = "single_app_picker"
    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Favourites belong to an endpoint: the same package on another device may be unrelated. */
    private fun key(host: String, port: Int) = "favorites:$host:$port"

    fun favorites(context: Context, host: String, port: Int): Set<String> =
        preferences(context).getStringSet(key(host, port), emptySet()) ?: emptySet()

    fun setFavorite(context: Context, host: String, port: Int, packageName: String, favorite: Boolean) {
        val current = favorites(context, host, port).toMutableSet()
        if (favorite) current.add(packageName) else current.remove(packageName)
        preferences(context).edit().putStringSet(key(host, port), current).apply()
    }
}
