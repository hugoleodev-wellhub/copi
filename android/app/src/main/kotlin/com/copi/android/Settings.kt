package com.copi.android

import android.content.Context
import com.copi.sync.Endpoint
import com.copi.sync.EndpointResult

/**
 * The one stored setting: the server address as the user typed it. Plain private SharedPreferences, not
 * backed up (see `allowBackup` and `data_extraction_rules.xml`). The service re-reads and re-parses it on
 * every start, so nothing outside the app's own screen can change where the clipboard goes.
 */
internal object Settings {
    private const val PREFS = "copi_settings"
    private const val KEY_SERVER = "server"

    fun server(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SERVER, "") ?: ""

    fun saveServer(context: Context, text: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SERVER, text).apply()
    }

    /** The saved address as an [Endpoint], or null when nothing valid is saved. */
    fun endpoint(context: Context): Endpoint? =
        (Endpoint.parse(server(context)) as? EndpointResult.Valid)?.endpoint
}
