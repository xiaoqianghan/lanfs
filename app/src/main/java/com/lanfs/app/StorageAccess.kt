package com.lanfs.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import com.lanfs.storage.FileStorage
import com.lanfs.storage.SafStorage
import com.lanfs.storage.Storage

/** Decides whether the configured root is usable and builds the matching [Storage]. */
object StorageAccess {

    fun hasAllFilesAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

    fun hasTreeAccess(context: Context, uri: Uri?): Boolean =
        uri != null && context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }

    /** Human-readable label for a picked tree, e.g. "DCIM/Camera". */
    fun treeLabel(uri: Uri): String {
        val docId = try { DocumentsContract.getTreeDocumentId(uri) } catch (e: Exception) { return uri.toString() }
        // ExternalStorageProvider ids look like "primary:DCIM/Camera".
        val path = docId.substringAfter(':', docId)
        val volume = docId.substringBefore(':', "")
        return when {
            path.isNotEmpty() -> path
            volume == "primary" -> "内部存储"
            else -> volume.ifEmpty { docId }
        }
    }

    /** The configured storage, or an error message explaining what is missing. */
    fun open(context: Context, prefs: Prefs): Result<Storage> {
        return if (prefs.mode == Prefs.MODE_ALL) {
            if (!hasAllFilesAccess(context)) return Result.failure(IllegalStateException("未授予“所有文件访问”权限"))
            @Suppress("DEPRECATION")
            val root = Environment.getExternalStorageDirectory()
            Result.success(FileStorage(root, "内部存储"))
        } else {
            val uri = prefs.treeUri
            if (!hasTreeAccess(context, uri)) return Result.failure(IllegalStateException("尚未选择共享目录，或目录授权已失效"))
            Result.success(SafStorage(context.contentResolver, uri!!, treeLabel(uri).substringAfterLast('/').ifEmpty { "根目录" }))
        }
    }
}
