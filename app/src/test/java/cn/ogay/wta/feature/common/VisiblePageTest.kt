package cn.ogay.wta.feature.common

import cn.ogay.wta.core.data.CollectionState
import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.Catalog
import cn.ogay.wta.core.model.CatalogItem
import cn.ogay.wta.feature.bag.BagQuery
import cn.ogay.wta.feature.bag.BagRow
import cn.ogay.wta.feature.bag.BagRowBuilder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Count real row projections, not Android frame timings or dispatcher speed. */
@OptIn(ExperimentalCoroutinesApi::class)
class VisiblePageTest {
    /** Changes while hidden do not build rows, and the first frame back uses the latest inventory. */
    @Test
    fun hiddenPageBuildsNothingThenProjectsLatestSnapshotOnce() = runTest {
        val visible = MutableStateFlow(false)
        val inventory = MutableStateFlow(CollectionState())
        val index = Catalog(
            fetchedAtEpochMs = 1L, assetsHost = "", characters = listOf(CatalogItem(1, AssetType.CHARACTER_SKIN, "A")),
        ).index
        val quantities = mutableListOf<Int?>()
        val observer = launch {
            visible.collectWhileVisible {
                inventory.collect { state ->
                    val rows = BagRowBuilder.build(null, index, state, BagQuery())
                    quantities += rows.filterIsInstance<BagRow.Card>().single().model.quantity
                }
            }
        }
        runCurrent()
        repeat(32) { i ->
            inventory.value = CollectionState(bags = listOf(BagAsset(1, quantity = i + 1)), bagsLoaded = true)
            runCurrent()
        }
        assertEquals(emptyList<Int>(), quantities)
        assertEquals(0, inventory.subscriptionCount.value)
        visible.value = true
        runCurrent()
        assertEquals(listOf(32), quantities)
        visible.value = false
        runCurrent()
        inventory.value = inventory.value.copy(bags = listOf(BagAsset(1, quantity = 40)))
        runCurrent()
        assertEquals(listOf(32), quantities)
        visible.value = true
        runCurrent()
        assertEquals(listOf(32, 40), quantities)
        observer.cancelAndJoin()
        assertEquals(0, inventory.subscriptionCount.value)
    }

    /** Moving between other tabs does not restart work or retain children after cancellation. */
    @Test
    fun duplicateSelectionAndStopDoNotLeakCollectors() = runTest {
        val visible = MutableSharedFlow<Boolean>()
        val state = MutableStateFlow(7)
        var starts = 0
        val job = launch {
            visible.collectWhileVisible {
                starts++
                kotlinx.coroutines.coroutineScope {
                    repeat(3) { launch { state.collect {} } }
                }
            }
        }
        runCurrent()
        for (selected in listOf(false, true, true, false, false, true)) {
            visible.emit(selected)
            runCurrent()
            assertEquals(if (selected) 3 else 0, state.subscriptionCount.value)
        }
        assertEquals(2, starts)
        job.cancelAndJoin()
        assertEquals(0, state.subscriptionCount.value)
    }
}
