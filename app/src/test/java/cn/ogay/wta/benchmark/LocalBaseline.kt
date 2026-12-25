package cn.ogay.wta.benchmark

import cn.ogay.wta.core.data.CollectionState
import cn.ogay.wta.core.data.RoomProtocol
import cn.ogay.wta.core.data.RoomStateReducer
import cn.ogay.wta.core.data.SocketFrame
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.CatalogItem
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.model.RoomMember
import cn.ogay.wta.core.model.RoomUiState
import cn.ogay.wta.feature.atlas.AtlasFilterState
import cn.ogay.wta.feature.atlas.AtlasRow
import cn.ogay.wta.feature.atlas.AtlasRowBuilder
import cn.ogay.wta.overlay.MemberLayoutCache
import cn.ogay.wta.overlay.PetOverlayGeometry
import kotlin.system.measureNanoTime

private const val WARMUPS = 8
private const val SAMPLES = 21

// Let the full result escape so the JVM cannot discard an unused projection.
@Volatile private var result: Any? = null

/** Run explicitly with :app:localBaseline. Never gate correctness on noisy wall-clock timings. */
fun main() {
    println("WTA_BASELINE java=${System.getProperty("java.version")} warmups=$WARMUPS samples=$SAMPLES")
    catalogBaseline()
    roomBaseline()
    overlayBaseline()
}

/** Report nearest-rank percentiles of batch averages, not individual event latencies. */
private fun measure(name: String, batch: Int, operation: () -> Any) {
    fun sample(): Long = measureNanoTime { repeat(batch) { result = operation() } } / batch
    repeat(WARMUPS) { sample() }
    val times = LongArray(SAMPLES) { sample() }.sortedArray()
    val p90 = times[(9 * SAMPLES - 1) / 10]
    println("WTA_BASELINE $name batch=$batch median_ns=${times[SAMPLES / 2]} p90_ns=$p90")
}

/** Isolate index construction from rebuilding a paged four-rarity atlas with a warm index. */
private fun catalogBaseline() {
    val items = (1..1200).map { id ->
        CatalogItem(id, AssetType.CHARACTER_SKIN, "Item $id", roleId = id % 40 + 1, rarity = Rarity.entries[id % 4])
    }
    val catalog = Catalog(fetchedAtEpochMs = 0, assetsHost = "", characters = items)
    val state = CollectionState()
    val filters = AtlasFilterState()
    check(catalog.index.items.size == items.size)
    measure("catalog_index_1200", 20) { catalog.copy().index }
    measure("atlas_page_1200", 20) { AtlasRowBuilder.build(catalog.index, state, null, filters) }
    check((result as List<*>).last() == AtlasRow.LoadMore(240, 1200))
}

/** Decode a fixed desktop event and merge every patch into a fresh copy of the same roster. */
private fun roomBaseline() {
    val roster = RoomUiState(members = (1..12).map { RoomMember(it, "M$it") })
    val rows = roster.members.joinToString(",") { """{"a":${it.uid},"b":${it.uid + 100},"c":0}""" }
    val frame = """42["rd",{"l":[$rows]}]"""
    measure("room_rd_12", 200) {
        val event = RoomProtocol.parseFrame(frame) as SocketFrame.Event
        RoomStateReducer.event(roster, checkNotNull(RoomProtocol.parseProtocolEvent(event)))
    }
    check((result as RoomUiState).members.all { it.roleId == it.uid + 100 })
}

/** Compare packing an empty layout cache with repeatedly supplying an identical member order. */
private fun overlayBaseline() {
    val ids = (1..12).toSet()
    val area = PetOverlayGeometry.PixelArea(8, 20, 420, 750)
    val size = PetOverlayGeometry.memberSize(100, 1f)
    val cache = MemberLayoutCache()
    fun layout() = cache.positions(ids, area, size, 1f, null, emptyMap(), emptyMap())
    measure("layout_cold_12", 200) {
        cache.clear()
        layout()
    }
    val packed = layout()
    check(packed.keys == ids)
    measure("layout_warm_12", 2000) { layout() }
    check(result === packed)
}
