package me.custom.biliextras.sponsorblock

import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SponsorBlockOnceSkipsTest {
    @Test fun rebindOfTheSamePartKeepsEachCompletedSkip() {
        val skips = SponsorBlockOnceSkips()
        skips.bind("BVfirst", 10)
        val first = skips.current("BVfirst", 10)!!
        assertTrue(first.skip("intro") { true })

        skips.bind("BVfirst", 10)
        val rebound = skips.current("BVfirst", 10)!!
        assertSame(first, rebound)
        assertTrue(rebound.contains("intro"))
        assertFalse(rebound.skip("intro") { error("rewinding must not skip again") })
        assertTrue(rebound.skip("outro") { true })
    }

    @Test fun failedSeekLeavesTheSegmentEligible() {
        val skips = SponsorBlockOnceSkips()
        skips.bind("BVfirst", 10)
        val playback = skips.current("BVfirst", 10)!!
        assertFalse(playback.skip("intro") { false })
        assertFalse(playback.contains("intro"))
        assertTrue(playback.skip("intro") { true })
    }

    @Test fun newPartStartsWithItsOwnHistory() {
        val skips = SponsorBlockOnceSkips()
        skips.bind("BVfirst", 10)
        val old = skips.current("BVfirst", 10)!!
        assertTrue(old.skip("intro") { true })

        skips.bind("BVfirst", 20)
        val next = skips.current("BVfirst", 20)!!
        assertFalse(next.contains("intro"))
        assertTrue(next.skip("intro") { true })
        assertFalse(skips.current("BVfirst", 10) != null)

        skips.bind("BVfirst", 10)
        assertFalse(skips.current("BVfirst", 10)!!.contains("intro"))
    }
}
