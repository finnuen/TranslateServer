package lemon.translateserver.storage

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat

/**
 * Whether Translate Server may keep models in the shared
 * `Phone storage/Translate Server/Models` folder. Android 11+ calls that
 * "All files access" (MANAGE_EXTERNAL_STORAGE, granted on a system Settings
 * screen); Android 8-10 use the WRITE_EXTERNAL_STORAGE runtime permission.
 */
object StorageAccess {
    const val LEGACY_WRITE_PERMISSION = Manifest.permission.WRITE_EXTERNAL_STORAGE

    fun hasAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(context, LEGACY_WRITE_PERMISSION) ==
                PackageManager.PERMISSION_GRANTED
        }
}
