package cn.ogay.wta.overlay

import android.graphics.Bitmap
import cn.ogay.wta.core.media.ImageStore
import cn.ogay.wta.core.model.CatalogIndex
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Loaded desktop-pet artwork. When the appearance catalog provides the
 * original layered character sprites, [heads] contains normal/blink head
 * layers and [bodies] contains normal/left-hand/right-hand body layers. Older
 * or incomplete catalog entries fall back to [full].
 */
data class PetArtwork(
    val full: Bitmap? = null,
    val heads: List<Bitmap?> = emptyList(),
    val bodies: List<Bitmap?> = emptyList(),
    val accessory: Bitmap? = null,
    val accessoryOffsetX: Float = 0f,
    val accessoryOffsetY: Float = 0f,
) {
    val animated: Boolean
        get() = heads.getOrNull(0) != null && bodies.getOrNull(0) != null
}

/**
 * Loads the character layers and accessory through the shared [ImageStore].
 * Layer URLs come from the public appearance catalog (`head1`, `head2`,
 * `body1`, `body2`, `body3`). Accessory placement follows the original client:
 * the character entry's offset is used for the layered accessory sprite.
 * The original client draws every layer on the same 200x200 canvas; the
 * character's full image is only a fallback when layers are unavailable.
 */
object PetArtworkLoader {
    /** Resolve full-body fallback using the outcome of loading the essential layers. */
    internal suspend fun <T : Any> fallback(
        head: T?,
        body: T?,
        loadFull: suspend () -> T?,
    ): T? = if (head == null || body == null) loadFull() else null

    suspend fun load(
        index: CatalogIndex,
        imageStore: ImageStore,
        onMissingAsset: (Int) -> Unit,
        characterId: Int,
        accessoryId: Int,
        width: Int,
    ): PetArtwork? {
        val characterItem = index.character(characterId)
        if (characterItem == null) {
            onMissingAsset(characterId)
            return null
        }
        // Both windows now end at the 200-unit artwork boundary.
        val artPx = width.coerceAtLeast(1)
        val layers = characterItem.layers
        val headUrls: List<String?> = listOf(
            layers["head1"]?.url,
            layers["head2"]?.url,
        )
        val bodyUrls: List<String?> = listOf(
            layers["body1"]?.url,
            layers["body2"]?.url,
            layers["body3"]?.url,
        )
        val hasLayers = headUrls[0] != null && bodyUrls[0] != null
        val fullUrl = characterItem.image?.url
        val accessory = accessoryId.takeIf { it > 0 }?.let(index::accessory)
        if (accessoryId > 0 && accessory == null) onMissingAsset(accessoryId)
        val accessoryUrl = accessory?.image?.url

        val distinctUrls = buildList {
            if (hasLayers) {
                headUrls.filterNotNull().forEach(::add)
                bodyUrls.filterNotNull().forEach(::add)
            } else {
                fullUrl?.let(::add)
            }
            accessoryUrl?.let(::add)
        }.distinct()
        if (distinctUrls.isEmpty()) return null

        val loaded = coroutineScope {
            distinctUrls.map { url -> async { imageStore.load(url, artPx, artPx) } }.awaitAll()
        }
        val byUrl = distinctUrls.zip(loaded).toMap()

        val heads = headUrls.map { url -> url?.let { byUrl[it] } }
        val bodies = bodyUrls.map { url -> url?.let { byUrl[it] } }
        val full = fallback(heads[0], bodies[0]) {
            fullUrl?.let { url -> byUrl.getOrElse(url) { imageStore.load(url, artPx, artPx) } }
        }
        return PetArtwork(
            full = full,
            heads = heads,
            bodies = bodies,
            accessory = accessoryUrl?.let { byUrl[it] },
            accessoryOffsetX = characterItem.image?.offsetX?.toFloat() ?: 0f,
            accessoryOffsetY = characterItem.image?.offsetY?.toFloat() ?: 0f,
        ).takeIf { it.animated || it.full != null }
    }
}
