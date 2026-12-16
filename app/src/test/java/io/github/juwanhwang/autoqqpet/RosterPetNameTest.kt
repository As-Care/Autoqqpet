package io.github.juwanhwang.autoqqpet

import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
import io.github.juwanhwang.autoqqpet.pet.service.FriendApi
import io.github.juwanhwang.autoqqpet.ui.data.SparkModel
import io.github.juwanhwang.autoqqpet.ui.settings.SettingsRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RosterPetNameTest {

    @Test
    fun pkPageExtractsBothQqNickAndPetName() {
        val body = pb {
            msg(1) {
                msg(1) {
                    str(1, "谁雇佣我我...")
                    str(5, "1225904997")
                    str(8, "pet-abc")
                }
                msg(2) {
                    num(1, 1225904997L)
                    str(2, "Bumble bee")
                }
            }
            num(3, 0)
        }
        val page = Parsers.pkPage(body)
        assertEquals(1, page.items.size)
        val item = page.items.first()
        assertEquals("1225904997", item.uin)
        assertEquals("Bumble bee", item.nick)
        assertEquals("谁雇佣我我...", item.petName)
    }

    @Test
    fun mergeFriendPreservesPetName() {
        val a = FriendApi.Friend("123", "p1", 0, 100, nick = "好樊", petName = "")
        val b = FriendApi.Friend("123", "", 0, 0, nick = "", petName = "小橘")
        val merged = FriendApi.mergeFriend(a, b)
        assertEquals("好樊", merged.nick)
        assertEquals("小橘", merged.petName)
        assertEquals("p1", merged.petId)
    }

    @Test
    fun parseRosterFriendsReadsPetNameMergesSparksAndSearchesAllFields() {
        // sparks format: uin⋄nick⋄stage⋄days⋄gapDays⋄pokedToday (~ separated)
        val json = """
            {
              "spark_self_uin": "77001",
              "roster_77001": "1225904997⋄Bumble bee⋄谁雇佣我我...~332940039⋄好樊",
              "sparks_77001": "332940039⋄团子⋄1⋄12⋄0⋄0~999888⋄小煤球⋄1⋄5⋄0⋄0",
              "roster": "111⋄旧号好友⋄旧宠物"
            }
        """.trimIndent()

        val list = SettingsRegistry.parseRosterFriends(json)
        assertEquals(3, list.size)

        val f1 = list.first { it.uin == "1225904997" }
        assertEquals("Bumble bee", f1.displayName)
        assertEquals("谁雇佣我我...", f1.displayPetName)
        assertTrue(f1.matchesQuery("谁雇佣"))
        assertTrue(f1.matchesQuery("bumble"))
        assertTrue(f1.matchesQuery("4997"))
        assertFalse(f1.matchesQuery("不存在"))

        // 旧 2 段名册记录自动从 sparks 补全宠物名
        val f2 = list.first { it.uin == "332940039" }
        assertEquals("好樊", f2.displayName)
        assertEquals("团子", f2.displayPetName)
        assertTrue(f2.matchesQuery("团子"))

        // 仅在火花列表里的好友也并入，不遗漏
        val f3 = list.first { it.uin == "999888" }
        assertEquals("小煤球", f3.displayName)
        assertEquals("小煤球", f3.displayPetName)
    }

    @Test
    fun sparkModelReadsRosterPetNameEvenWithoutSparkEntry() {
        val json = """
            {
              "spark_self_uin": "77001",
              "roster_77001": "1225904997⋄Bumble bee⋄谁雇佣我我..."
            }
        """.trimIndent()
        val model = SparkModel.parse(json)
        assertEquals(1, model.rows.size)
        val row = model.rows.first()
        assertEquals("Bumble bee", row.nick)
        assertEquals("谁雇佣我我...", row.petNick)
        assertEquals("Bumble bee（谁雇佣我我...）", row.displayLabel)
        assertTrue(row.matchesQuery("谁雇佣"))
    }
}
