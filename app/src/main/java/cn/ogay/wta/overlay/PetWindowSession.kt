package cn.ogay.wta.overlay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Main-thread coordination shared by the two overlay owners; nothing is persisted. */
class PetWindowSession {
    private val _selfBounds = MutableStateFlow<PetOverlayGeometry.PixelArea?>(null)
    val selfBounds = _selfBounds.asStateFlow()
    private val _hidden = MutableStateFlow(false)
    val hidden = _hidden.asStateFlow()

    /** Temporary hiding releases occupied space without changing the saved window settings. */
    fun setHidden(value: Boolean) {
        _hidden.value = value
        if (value) _selfBounds.value = null
    }

    /** Only an attached self window reserves space. Publish once on drop, never per drag frame. */
    fun setSelfBounds(area: PetOverlayGeometry.PixelArea?) {
        _selfBounds.value = area.takeUnless { _hidden.value }
    }
}
