package cn.ogay.wta.feature.settings

import cn.ogay.wta.core.data.CollectionState
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.CatalogItem
import cn.ogay.wta.core.model.PresetEntry
import cn.ogay.wta.core.network.ApiError
import cn.ogay.wta.core.network.ApiErrorKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The exported document is an allowlist, never a dump of objects or exception messages. */
class DiagnosticsReportTest {
    /** Exact output protects against accidental serialization of new or sensitive fields. */
    @Test
    fun exportsOnlyPublicCountsFlagsAndErrorCategories() {
        val catalog = Catalog(
            fetchedAtEpochMs = 987654321,
            assetsHost = "https://private.example/secret",
            characters = listOf(CatalogItem(99991, AssetType.CHARACTER_SKIN, "private appearance")),
        )
        val collection = CollectionState(
            bags = listOf(BagAsset(99992, assetName = "private item")),
            presets = listOf(PresetEntry(99993, 99994, "private preset")),
            bagsLoaded = true,
            bagAccountId = 99995L,
            inventoryPending = true,
            bagError = ApiError(ApiErrorKind.HTTP, 99996, 403, "token=secret", "private-id", "/storage/file"),
            presetError = ApiError(ApiErrorKind.TIMEOUT, detail = "room=99997"),
        )
        assertEquals(
            """
            app_version=0.2.0-test.20261224-231539
            android_sdk=36
            overlay_permission=true
            catalog_characters=1
            catalog_accessories=0
            catalog_emotes=0
            inventory_loaded=true
            inventory_pending=true
            inventory_error=HTTP
            presets_loaded=false
            presets_error=TIMEOUT
            """.trimIndent() + "\n",
            DiagnosticsReport.render("0.2.0-test.20261224-231539", 36, true, catalog, collection),
        )
    }

    /** Reject free-form version strings and distinguish unavailable from an empty catalog. */
    @Test
    fun rejectsInjectedVersionAndMarksUnreadCatalogAsUnknown() {
        val report = DiagnosticsReport.render("1.2.3\nsecret=abc", 31, false, null, CollectionState())
        assertFalse(report.contains("secret"))
        assertTrue(report.startsWith("app_version=unknown\n"))
        assertTrue(report.contains("catalog_characters=unknown\n"))
        assertTrue(report.contains("inventory_error=none\n"))
        assertTrue(report.contains("presets_error=none\n"))
    }
}
