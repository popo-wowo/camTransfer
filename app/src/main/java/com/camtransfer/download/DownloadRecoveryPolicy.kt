package com.camtransfer.download

import com.camtransfer.media.CameraMediaIdentity
import com.camtransfer.media.CameraMediaIdentityStrength

object DownloadRecoveryPolicy {
    fun canAutomaticallyResume(identity: CameraMediaIdentity): Boolean =
        stableMediaKey(identity) != null

    fun stableMediaKey(identity: CameraMediaIdentity): String? = when (identity.strength) {
        CameraMediaIdentityStrength.PERSISTENT_UID ->
            identity.persistentObjectUID?.takeIf(String::isNotBlank)?.let { "uid:$it" }

        CameraMediaIdentityStrength.STORAGE_PATH_EXACT -> {
            val storage = identity.storageIdentity?.takeIf(String::isNotBlank)
            val parent = identity.parentPathFingerprint?.takeIf(String::isNotBlank)
            if (storage == null || parent == null) null else
                "path:$storage:$parent:${identity.filename}:${identity.size}:${identity.captureDate}"
        }

        CameraMediaIdentityStrength.ATTRIBUTE_CANDIDATE,
        CameraMediaIdentityStrength.SESSION_ONLY,
        -> null
    }
}
