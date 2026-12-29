package com.github.damontecres.wholphin.test

import com.github.damontecres.wholphin.services.AppUpgradeHandler
import com.github.damontecres.wholphin.util.Version
import org.junit.Assert
import org.junit.Test

class VersionCompareTests {
    companion object {
        val V_0_2_0 = Version.fromString("v0.2.0")
        val V_0_1_0 = Version.fromString("v0.1.0")
        val V_0_1_1 = Version.fromString("v0.1.1")

        val V_0_2_0_0 = Version.fromString("v0.2.0-0-gabc1234")
        val V_0_2_0_7 = Version.fromString("v0.2.0-7-gabc1234")
        val V_0_1_0_7 = Version.fromString("v0.1.0-7-gabc1234")
        val V_0_1_0_6 = Version.fromString("v0.1.0-6-gabc1234")
        val V_0_1_1_4 = Version.fromString("v0.1.1-4-gabc1234")
        val V_0_1_1_5 = Version.fromString("v0.1.1-5-gabc1234")
    }

    @Test
    fun installSuffixesKeepRealUpgradeVersionsAndSkipLegacyWorkOnFreshAlphas() {
        for (suffix in listOf("-benchmark", "-alpha")) {
            val name = "1.2.55-4-gfb7b8a15$suffix"
            Assert.assertNull(AppUpgradeHandler.upgradeVersions(null, name))
            Assert.assertEquals(
                Version(1, 2, 54) to Version(1, 2, 55, 4, "fb7b8a15"),
                AppUpgradeHandler.upgradeVersions("1.2.54$suffix", name),
            )
        }
        Assert.assertEquals(Version(0, 0, 0) to Version(1, 2, 55), AppUpgradeHandler.upgradeVersions(null, "1.2.55"))
        Assert.assertNull(AppUpgradeHandler.upgradeVersions("unknown", "1.2.55"))
    }

    @Test
    fun `version ordering respects minor, patch and commit distance including zero`() {
        fun ordering(
            left: Version,
            right: Version,
            expected: Int,
        ) {
            val pair = "$left (${left.numCommits}) vs $right (${right.numCommits})"
            Assert.assertEquals(pair, expected >= 0, left.isAtLeast(right))
            Assert.assertEquals(pair, expected > 0, left.isGreaterThan(right))
            Assert.assertEquals(pair, expected <= 0, left.isEqualOrBefore(right))
            Assert.assertEquals(pair, expected < 0, left.isLessThan(right))
        }

        ordering(V_0_2_0, V_0_2_0, 0)
        ordering(V_0_2_0, V_0_2_0_0, 0)
        ordering(V_0_2_0_0, V_0_2_0, 0)
        ordering(V_0_1_0_7, V_0_1_0_7, 0)
        for ((older, newer) in listOf(
            V_0_1_0 to V_0_2_0,
            V_0_1_0 to V_0_1_1,
            V_0_1_1 to V_0_2_0,
            V_0_2_0_0 to V_0_2_0_7,
            V_0_1_0_6 to V_0_1_0_7,
            V_0_1_0_6 to V_0_1_1_4,
            V_0_1_0 to V_0_1_1_4,
            V_0_1_1 to V_0_1_1_5,
            V_0_1_1_4 to V_0_1_1_5,
        )) {
            ordering(older, newer, -1)
            ordering(newer, older, 1)
        }
    }

    @Test
    fun testToString() {
        Assert.assertEquals("v0.2.0", V_0_2_0.toString())
        Assert.assertEquals("v0.2.0", V_0_2_0_0.toString())
        Assert.assertEquals("v0.3.0", Version(0, 3, 0, null).toString())
        Assert.assertEquals("v0.3.0", Version(0, 3, 0, 0, "abc1234").toString())
        Assert.assertEquals("v0.2.0-1-gabc1234", Version(0, 2, 0, 1, "abc1234").toString())
        Assert.assertEquals("v0.2.0-7-gabc1234", V_0_2_0_7.toString())
    }
}
