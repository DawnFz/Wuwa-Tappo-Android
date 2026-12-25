package cn.ogay.wta.feature.bag

import cn.ogay.wta.core.data.AppearanceRules
import cn.ogay.wta.core.model.AppearanceSlot
import cn.ogay.wta.core.model.Artwork
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.model.UserProfile

/** Reference-space positions within the large outfit mask and the small preset mask. */
internal object PreviewGeometry {
    /** The character and its accessory are drawn on equally sized square canvases. */
    data class Layers(
        val left: Float,
        val top: Float,
        val accessoryLeft: Float,
        val accessoryTop: Float,
        val size: Float,
    )

    /** The large preview uses the equipped character's offsets, not the accessory's. */
    fun outfit(character: AppearanceSlot?, artwork: Artwork?): Layers = layers(
        left = 30f,
        top = 80.5f,
        size = 240f,
        x = character?.x ?: 0,
        y = character?.y ?: 0,
        myX = character?.myX ?: 0,
        myY = character?.myY ?: 0,
        artwork = artwork,
    )

    /** The small mask has a different origin and sprite scale, but the same layer order. */
    fun preset(preset: PresetEntry?, artwork: Artwork?): Layers = layers(
        left = 8.5f,
        top = 8.5f,
        size = 88f,
        x = preset?.characterOffsetX ?: 0,
        y = preset?.characterOffsetY ?: 0,
        myX = preset?.characterMyOffsetX ?: 0,
        myY = preset?.characterMyOffsetY ?: 0,
        artwork = artwork,
    )

    /** Overall translation is outside the sprite scale; accessory translation is inside it. */
    private fun layers(
        left: Float,
        top: Float,
        size: Float,
        x: Int,
        y: Int,
        myX: Int,
        myY: Int,
        artwork: Artwork?,
    ): Layers {
        // The wire models default missing coordinates to zero. Fall back as pairs so
        // that a valid zero axis in a nonzero vector never inherits a catalog offset.
        val base = artwork?.takeIf { myX == 0 && myY == 0 }
        val part = artwork?.takeIf { x == 0 && y == 0 }
        val roleLeft = left + (base?.myOffsetX ?: myX)
        val roleTop = top + (base?.myOffsetY ?: myY)
        val scale = size / 200f
        return Layers(
            left = roleLeft,
            top = roleTop,
            accessoryLeft = roleLeft + (part?.offsetX ?: x) * scale,
            accessoryTop = roleTop + (part?.offsetY ?: y) * scale,
            size = size,
        )
    }
}

/** Each binding owns its local drag tokens. Never send indices or stale IDs to account actions. */
internal class PreviewSlots(profile: UserProfile?) {
    val emotes = profile?.emote.orEmpty().filter { it.id > 0 }.take(AppearanceRules.MAX_EMOTES)
    val ids = emotes.map { it.id }

    /** Local-only handle; a recycled preview must reject even an identical-looking loadout. */
    class Drag(val owner: PreviewSlots, val id: Int)

    /** Reject empty slots and ambiguous duplicates before beginning a destructive action. */
    fun dragFrom(index: Int): Drag? = uniqueId(index)?.let { Drag(this, it) }

    /** Accept removal only for the current preview's original source. */
    fun source(drag: Drag): Int? = drag.id.takeIf { drag.owner === this }

    /** Only a second, occupied and distinct target is a valid exchange. */
    fun swapTarget(drag: Drag, index: Int): Int? {
        val source = source(drag) ?: return null
        return uniqueId(index)?.takeUnless { it == source }
    }

    /** Asset IDs, not slot indices, are the identifiers understood by the write API. */
    private fun uniqueId(index: Int): Int? = ids.getOrNull(index)?.takeIf { ids.indexOf(it) == ids.lastIndexOf(it) }
}
