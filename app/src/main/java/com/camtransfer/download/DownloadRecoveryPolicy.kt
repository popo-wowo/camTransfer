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

    fun matchesPathCandidate(stableKey: String, identity: CameraMediaIdentity): Boolean {
        if (!stableKey.startsWith("path:")) return false
        val components = stableKey.removePrefix("path:").split(':')
        if (components.size < 5) return false
        val storage = components.first()
        val captureDate = components.last()
        val parent = components.subList(1, components.size - 3).joinToString(":")
        return identity.storageIdentity == storage &&
            identity.parentPathFingerprint == parent &&
            identity.captureDate == captureDate
    }

    fun matchesStableIdentity(stableKey: String, identity: CameraMediaIdentity): Boolean =
        stableMediaKey(identity) == stableKey
}
