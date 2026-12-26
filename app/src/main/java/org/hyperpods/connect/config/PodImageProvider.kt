package org.hyperpods.connect.config

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Process
import android.os.ParcelFileDescriptor
import java.io.File

class PodImageProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        authorizeCaller()
        requirePodImageReadMode(mode)
        val context = context ?: return null
        val fileName = imageFileName(uri.pathSegments) ?: return null
        val prefs = context.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
        val allowedNames = PodImagePrefs.load(prefs).flatMap { earphone ->
            PodImageResource.entries.flatMap { resource ->
                listOfNotNull(
                    earphone.userImagePath(resource),
                    earphone.officialImagePath(resource),
                ).map { File(it).name }
            }
        }.toSet()
        if (fileName !in allowedNames) return null
        val dir = PodImagePrefs.imageDir(context)
        val file = File(dir, fileName).canonicalFile
        if (file.parentFile != dir.canonicalFile || file.name != fileName || !file.isFile) return null
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String {
        authorizeCaller()
        val context = context ?: return "image/*"
        val fileName = imageFileName(uri.pathSegments) ?: return "image/*"
        val prefs = context.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
        return PodImagePrefs.load(prefs).firstNotNullOfOrNull { earphone ->
            earphone.officialArtwork?.assets?.firstOrNull { asset ->
                earphone.officialImagePath(asset.resource)?.let(::File)?.name == fileName
            }?.mimeType
        } ?: "image/*"
    }

    private fun authorizeCaller() {
        val uid = Binder.getCallingUid()
        val ownUid = Process.myUid()
        if (uid == ownUid) return
        val allowed = runCatching {
            val packages = context?.packageManager?.getPackagesForUid(uid)
            isPodImageCallerAllowed(uid, ownUid, packages?.toSet(), callingPackage)
        }.getOrDefault(false)
        if (!allowed) throw SecurityException("Caller cannot access pod images")
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}


private val POD_IMAGE_PACKAGES = setOf(
    "org.hyperpods.connect",
    "com.android.bluetooth",
    "com.xiaomi.bluetooth",
    "com.milink.service",
    "com.android.settings",
)

internal fun isPodImageCallerAllowed(
    uid: Int,
    ownUid: Int,
    packages: Set<String>?,
    callingPackage: String?,
): Boolean = uid == ownUid || (
    uid >= 0 && !packages.isNullOrEmpty() && if (callingPackage == null) {
        packages.all(POD_IMAGE_PACKAGES::contains)
    } else {
        callingPackage in packages && callingPackage in POD_IMAGE_PACKAGES
    }
    )

internal fun imageFileName(path: List<String>): String? =
    path.singleOrNull()?.takeIf {
        it.isNotBlank() && it != "." && it != ".." && '/' !in it && '\\' !in it
    }

internal fun requirePodImageReadMode(mode: String) {
    if (mode != "r") throw SecurityException("Pod images are read-only")
}
