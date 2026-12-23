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

    fun ownedFile(intent: DownloadSinkIntent, descriptor: String?): File? {
        if (descriptor == null) return null
        val expected = fileFor(intent.externalAllocationKey, intent.displayName)
        return expected.takeIf {
            it.path == descriptor && it.canonicalFile == File(root.canonicalFile, it.name)
        }
    }

    companion object {
        const val DIRECTORY_NAME = "camera-download-staging"
        private val UNSAFE_FILE_CHARS = Regex("[^A-Za-z0-9._-]")
    }
}
