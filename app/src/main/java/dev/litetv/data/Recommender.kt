package dev.litetv.data

import kotlin.random.Random

/** Picks the order of "Recommended for you", so every refresh looks different. */
object Recommender {
    /** The first cards of a mix are the ones people actually see; those count as shown. */
    const val COUNTED = 12

    /**
     * Mixes [cards] (newest suggestions first): videos shown least often come first, and the
     * videos they were suggested for ([Card.note]) take turns so none dominates.
     */
    fun mix(cards: List<Card>, shown: Map<String, Int>, max: Int, rnd: Random = Random): List<Card> {
        val out = ArrayList<Card>()
        cards.distinctBy { it.url }
            .groupBy { shown[it.url] ?: 0 }
            .toSortedMap()
            .values.forEach { tier ->
                val groups = tier.groupBy { it.note }.values.map { it.shuffled(rnd).toMutableList() }
                // What you watched last leads; the rest take turns in random order.
                val order = groups.take(1) + groups.drop(1).shuffled(rnd)
                while (out.size < max && order.any { it.isNotEmpty() }) {
                    for (g in order) if (g.isNotEmpty() && out.size < max) out += g.removeAt(0)
                }
            }
        return out
    }
}
