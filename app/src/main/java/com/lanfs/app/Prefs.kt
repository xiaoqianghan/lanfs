package com.lanfs.app

import android.content.Context
import android.net.Uri

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("lanfs", Context.MODE_PRIVATE)

    var port: Int
        get() = sp.getInt("port", DEFAULT_PORT)
        set(v) = sp.edit().putInt("port", v).apply()

    /** [MODE_ALL] = whole shared storage, [MODE_TREE] = a folder picked via SAF. */
    var mode: String
        get() = sp.getString("mode", MODE_TREE) ?: MODE_TREE
        set(v) = sp.edit().putString("mode", v).apply()

    var treeUri: Uri?
        get() = sp.getString("tree", null)?.let(Uri::parse)
        set(v) = sp.edit().putString("tree", v?.toString()).apply()

    var keepScreenOn: Boolean
        get() = sp.getBoolean("screen_on", false)
        set(v) = sp.edit().putBoolean("screen_on", v).apply()

    companion object {
        const val DEFAULT_PORT = 8080
        const val MODE_ALL = "all"
        const val MODE_TREE = "tree"
    }
}
