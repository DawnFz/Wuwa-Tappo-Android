package cn.ogay.wta.feature.settings

import cn.ogay.wta.core.data.CollectionState
import cn.ogay.wta.core.model.Catalog

/** Only these fields may leave the app. Never serialize a snapshot, error or log line. */
internal object DiagnosticsReport {
    private val versionPattern = Regex("""[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}(?:-test\.[0-9]{8}-[0-9]{6})?""")

    /** Emit one bounded value per line, distinguishing missing catalog data from a real zero. */
    fun render(
        appVersion: String?,
        androidSdk: Int,
        overlayPermission: Boolean,
        catalog: Catalog?,
        collection: CollectionState,
    ): String = buildString {
        appendLine("app_version=${appVersion?.takeIf(versionPattern::matches) ?: "unknown"}")
        appendLine("android_sdk=$androidSdk")
        appendLine("overlay_permission=$overlayPermission")
        appendLine("catalog_characters=${catalog?.characters?.size ?: "unknown"}")
        appendLine("catalog_accessories=${catalog?.accessories?.size ?: "unknown"}")
        appendLine("catalog_emotes=${catalog?.emotes?.size ?: "unknown"}")
        appendLine("inventory_loaded=${collection.bagsLoaded}")
        appendLine("inventory_pending=${collection.inventoryPending}")
        appendLine("inventory_error=${collection.bagError?.kind?.name ?: "none"}")
        appendLine("presets_loaded=${collection.presetsLoaded}")
        appendLine("presets_error=${collection.presetError?.kind?.name ?: "none"}")
    }
}
