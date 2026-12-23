package com.camtransfer.download

import android.content.Context
import java.io.File

internal class AppDownloadStagingStore(context: Context) {
    private val root = File(context.filesDir, DIRECTORY_NAME)

    fun fileFor(allocationKey: String, displayName: String): File {
        root.mkdirs()
        val safeKey = allocationKey.replace(UNSAFE_FILE_CHARS, "_")
        val safeName = displayName.replace(UNSAFE_FILE_CHARS, "_")
        return File(root, "$safeKey-$safeName.staging")
    }

    companion object {
        const val DIRECTORY_NAME = "camera-download-staging"
        private val UNSAFE_FILE_CHARS = Regex("[^A-Za-z0-9._-]")
    }
}
