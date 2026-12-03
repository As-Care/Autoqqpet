package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import io.github.juwanhwang.autoqqpet.pet.SparkEntry
import io.github.juwanhwang.autoqqpet.pet.SparkPolicy
import io.github.juwanhwang.autoqqpet.pet.SparkStage
import org.junit.Assert.assertEquals
import org.junit.Test

class ManualSparkTest {
    private fun targets(mode: String, list: Set<String>): List<String> {
        val sparks = listOf("2", "3", "4").map {
            SparkEntry(it, it, "", SparkStage.LIT, 3, pokedToday = it == "4")
        }
        // 1=自己、2=两个列表都有、3=只在火花列表、4=已互踩、5=今天已踩、6=今天被拒、7=只在名册。
        return SparkPolicy.manualTargets(listOf("1","2","4","5","6","7"), sparks, mode, list,
            "1", setOf("5"), setOf("6"), emptyMap())
    }

    @Test fun whitelistAlsoCoversFriendsSeenOnlyOnSparkPage() =
        assertEquals(listOf("3", "7"), targets(FriendPolicy.MODE_WL, setOf("3", "4", "7")))

    @Test fun blacklistAndLocalDailyRecordsAreRespected() =
        assertEquals(listOf("2", "7"), targets(FriendPolicy.MODE_BL, setOf("3")))

    @Test fun emptyWhitelistMatchesSparkSettings() =
        assertEquals(listOf("2", "3", "7"), targets(FriendPolicy.MODE_WL, emptySet()))
}
