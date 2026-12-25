package cn.ogay.wta.core.data

import cn.ogay.wta.core.model.AssetType
import cn.ogay.wta.core.model.BagAsset
import cn.ogay.wta.core.model.CatalogIndex
import cn.ogay.wta.core.model.Rarity
import cn.ogay.wta.core.network.ApiError

/** How many spare copies one group needs before it can be synthesized. */
data class SynthesisGroup(
    val type: AssetType,
    val rarity: Rarity,
    val spareCopies: Int,
    val materials: List<SynthesisMaterial>,
) {
    val key: String
        get() = "${type.apiName}:${rarity.name}"
}

/** One eligible asset with resolved metadata shared by the picker and auto-selection. */
data class SynthesisMaterial(
    val asset: BagAsset,
    val usable: Int,
    val type: AssetType,
    val rarity: Rarity,
) {
    /** Manual picking and draft reconciliation agree on grouping. */
    fun sameGroupAs(other: SynthesisMaterial): Boolean = type == other.type && rarity == other.rarity
}

/** Only lightweight user choices survive activity recreation, never a frozen inventory. */
data class SynthesisDraft(
    val mode: SynthesisMode = SynthesisMode.UPGRADE,
    val protectFavorites: Boolean = false,
    val selected: List<Int> = emptyList(),
)

enum class SynthesisMode(val sameLevel: Boolean) {
    SAME_LEVEL(true),
    UPGRADE(false);

    val required: Int
        get() = SynthesisRules.required(sameLevel)
}

/**
 * Pure material selection and validation. Every material must be the same
 * type and rarity; a copy marked favorite is never preferred while another
 * copy is available. The last copy of each asset is always retained.
 */
object SynthesisRules {
    private val typeOrder = listOf(AssetType.CHARACTER_SKIN, AssetType.ACCESSORY, AssetType.EMOTE)

    fun required(sameLevel: Boolean): Int = if (sameLevel) 5 else 10

    fun usable(bag: BagAsset): Int = if (bag.quantity > 1) bag.quantity - 1 else 0

    fun resolvedType(bag: BagAsset, index: CatalogIndex?): AssetType? =
        bag.type ?: index?.itemById(bag.assetId)?.type

    fun resolvedRarity(bag: BagAsset, index: CatalogIndex?, type: AssetType): Rarity {
        val fromBag = bag.rarityValue
        if (fromBag != Rarity.UNKNOWN) return fromBag
        return index?.item(type, bag.assetId)?.rarity ?: Rarity.UNKNOWN
    }

    /** Resolve sparse rows identically for the picker, automatic selection and final validation. */
    private fun groupOf(bag: BagAsset, index: CatalogIndex?): TypeRarity? {
        val type = resolvedType(bag, index) ?: return null
        val rarity = resolvedRarity(bag, index, type)
        if (type !in typeOrder || rarity == Rarity.UNKNOWN) return null
        return TypeRarity(type, rarity)
    }

    /** Upgrades need a proven higher tier for this specific material type. */
    private fun eligible(group: TypeRarity, index: CatalogIndex?, sameLevel: Boolean): Boolean {
        if (sameLevel) return true
        val maxRarity = index?.maxRarityByType?.get(group.type) ?: return false
        return group.rarity.ordinal < maxRarity.ordinal
    }

    /** Only material that can safely contribute at least one copy belongs in a picker. */
    fun material(
        bag: BagAsset,
        index: CatalogIndex,
        sameLevel: Boolean,
        protectFavorites: Boolean,
    ): SynthesisMaterial? {
        if (bag.assetId <= 0 || (protectFavorites && bag.favorite)) return null
        val spare = usable(bag)
        if (spare == 0) return null
        val group = groupOf(bag, index) ?: return null
        if (!eligible(group, index, sameLevel)) return null
        return SynthesisMaterial(bag, spare, group.type, group.rarity)
    }

    /** Use the same eligibility rule as grouping and per-copy selection. */
    fun isEligible(bag: BagAsset, index: CatalogIndex, sameLevel: Boolean, protectFavorites: Boolean = false): Boolean =
        material(bag, index, sameLevel, protectFavorites) != null

    /** Drop unavailable copies and incompatible groups in place, without choosing any replacements. */
    fun reconcile(draft: SynthesisDraft, bags: List<BagAsset>, index: CatalogIndex): SynthesisDraft {
        if (draft.selected.isEmpty()) return draft
        val candidates = draft.selected.distinct().associateWith { id ->
            bags.firstOrNull { it.assetId == id }?.let {
                material(it, index, draft.mode.sameLevel, draft.protectFavorites)
            }
        }
        val first = draft.selected.firstNotNullOfOrNull { candidates[it] } ?: return draft.copy(selected = emptyList())
        val kept = buildList<Int> {
            for (id in draft.selected) {
                if (size == draft.mode.required) break
                val candidate = candidates[id] ?: continue
                if (!candidate.sameGroupAs(first)) continue
                if (count { it == id } < candidate.usable) add(id)
            }
        }
        return draft.copy(selected = kept)
    }

    /** A group must still have a complete batch after excluding protected spares. */
    fun groups(
        bags: List<BagAsset>,
        index: CatalogIndex,
        sameLevel: Boolean,
        protectFavorites: Boolean = false,
    ): List<SynthesisGroup> {
        val required = required(sameLevel)
        return bags.mapNotNull { material(it, index, sameLevel, protectFavorites) }
            .groupBy { TypeRarity(it.type, it.rarity) }
            .map { (key, materials) ->
                SynthesisGroup(
                    type = key.type,
                    rarity = key.rarity,
                    spareCopies = materials.sumOf { it.usable },
                    materials = materials.sortedWith(
                        compareBy<SynthesisMaterial> { it.asset.favorite }
                            .thenBy { it.asset.assetId },
                    ),
                )
            }
            .filter { it.spareCopies >= required }
            .sortedWith(
                compareBy<SynthesisGroup> { typeOrder.indexOf(it.type) }
                    .thenBy { it.rarity.ordinal },
            )
    }

    /** Never replace a manually chosen group when there are not enough matching spares. */
    fun autoSelect(
        bags: List<BagAsset>,
        index: CatalogIndex,
        sameLevel: Boolean,
        selected: List<Int>,
        protectFavorites: Boolean = false,
    ): List<Int> {
        val first = selected.firstOrNull()
        val group = groups(bags, index, sameLevel, protectFavorites).firstOrNull { candidate ->
            first == null || candidate.materials.any { it.asset.assetId == first }
        } ?: return emptyList()
        return materialIds(group, sameLevel, selected)
    }

    /** Reserve hand-picked copies in order before taking any more copies from the group. */
    fun materialIds(
        group: SynthesisGroup,
        sameLevel: Boolean,
        selected: List<Int> = emptyList(),
    ): List<Int> {
        val required = required(sameLevel)
        if (selected.size > required) return emptyList()
        val remaining = group.materials.associateTo(linkedMapOf()) { it.asset.assetId to it.usable }
        for (id in selected) {
            val count = remaining[id] ?: return emptyList()
            if (count <= 0) return emptyList()
            remaining[id] = count - 1
        }
        val ids = selected.toMutableList()
        for ((id, count) in remaining) {
            repeat(minOf(count, required - ids.size)) { ids.add(id) }
            if (ids.size == required) break
        }
        return ids.takeIf { it.size == required }.orEmpty()
    }

    /** Null when the ids are a valid batch; otherwise a user-comparable error. */
    fun validate(
        ids: List<Int>,
        bags: List<BagAsset>,
        sameLevel: Boolean,
        index: CatalogIndex? = null,
        protectFavorites: Boolean = false,
    ): ApiError? {
        val required = required(sameLevel)
        if (ids.size != required) {
            return ApiError.validation("请选择 $required 个材料")
        }
        if (ids.any { it <= 0 }) {
            return ApiError.validation("材料 ID 无效")
        }
        val byId = bags.associateBy { it.assetId }
        var group: TypeRarity? = null
        for ((id, count) in ids.groupingBy { it }.eachCount()) {
            val bag = byId[id] ?: return ApiError.validation("材料已不在背包中，请刷新背包")
            if (protectFavorites && bag.favorite) return ApiError.validation("已开启收藏保护，请重新选择材料")
            val key = groupOf(bag, index) ?: return ApiError.validation("材料类型或稀有度无效")
            if (group != null && key != group) return ApiError.validation("材料须为相同品类和稀有度")
            if (!eligible(key, index, sameLevel)) return ApiError.validation("该稀有度无法继续升阶")
            if (usable(bag) < count) return ApiError.validation("重复材料不足，每种道具需保留 1 个")
            group = key
        }
        return null
    }

    private data class TypeRarity(val type: AssetType, val rarity: Rarity)
}
