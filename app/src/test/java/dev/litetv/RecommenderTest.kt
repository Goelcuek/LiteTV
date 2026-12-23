package dev.litetv

import dev.litetv.data.Card
import dev.litetv.data.Recommender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
class RecommenderTest {
    private fun card(i: Int, seed: Int) =
        Card(type = Card.VIDEO, url = "https://www.youtube.com/watch?v=%011d".format(i), title = "Video $i", note = "seed $seed")

    private val cards = (0 until 60).map { card(it, it / 10) }

    @Test fun eachRefreshLeadsWithVideosNotShownYet() {
        val shown = HashMap<String, Int>()
        val seen = HashSet<String>()
        repeat(5) {
            val top = Recommender.mix(cards, shown, 90, Random(it)).take(Recommender.COUNTED).map { c -> c.url }
            assertTrue("repeated a video in refresh $it", top.none { u -> u in seen })
            seen += top
            top.forEach { u -> shown.merge(u, 1, Int::plus) }
        }
        assertEquals(60, seen.size)
        // Everything was shown once: it still returns a full, reshuffled list.
        assertEquals(60, Recommender.mix(cards, shown, 90).size)
    }

    @Test fun mixesSeedsAndKeepsEveryVideoOnce() {
        val m = Recommender.mix(cards + cards, emptyMap(), 90, Random(1))
        assertEquals(60, m.map { it.url }.distinct().size)
        assertEquals(60, m.size)
        assertEquals("one seed dominates the top", 6, m.take(6).map { it.note }.distinct().size)
        assertNotEquals(m, Recommender.mix(cards, emptyMap(), 90, Random(2)))
    }
}
