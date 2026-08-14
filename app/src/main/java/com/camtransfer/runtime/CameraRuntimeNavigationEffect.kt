package com.camtransfer.runtime

sealed interface CameraRuntimeNavigationDestination {
    data object Home : CameraRuntimeNavigationDestination
    data object Gallery : CameraRuntimeNavigationDestination
}

data class CameraRuntimeNavigationEffect(
    val effectID: Long,
    val destination: CameraRuntimeNavigationDestination,
) {
    init {
        require(effectID > 0) { "effectID must be positive" }
    }
}

data class CameraRuntimeNavigationEffectSnapshot(
    val nextEffectID: Long = 1,
    val acknowledgedEffectID: Long = 0,
    val pendingEffect: CameraRuntimeNavigationEffect? = null,
)

class CameraRuntimeNavigationEffectStateHolder(
    snapshot: CameraRuntimeNavigationEffectSnapshot = CameraRuntimeNavigationEffectSnapshot(),
) {
    private var acknowledgedEffectID = snapshot.acknowledgedEffectID.coerceAtLeast(0)
    private var pending = snapshot.pendingEffect
    private var nextEffectID = maxOf(
        snapshot.nextEffectID,
        acknowledgedEffectID + 1,
        (pending?.effectID ?: 0) + 1,
        1,
    )

    fun publish(destination: CameraRuntimeNavigationDestination): CameraRuntimeNavigationEffect {
        val effect = CameraRuntimeNavigationEffect(nextEffectID++, destination)
        pending = effect
        return effect
    }

    fun pendingEffect(): CameraRuntimeNavigationEffect? =
        pending?.takeIf { it.effectID > acknowledgedEffectID }

    fun acknowledge(effectID: Long) {
        if (effectID > acknowledgedEffectID) acknowledgedEffectID = effectID
        if (pending?.effectID == effectID) pending = null
    }

    fun snapshot(): CameraRuntimeNavigationEffectSnapshot = CameraRuntimeNavigationEffectSnapshot(
        nextEffectID = nextEffectID,
        acknowledgedEffectID = acknowledgedEffectID,
        pendingEffect = pending,
    )
}
