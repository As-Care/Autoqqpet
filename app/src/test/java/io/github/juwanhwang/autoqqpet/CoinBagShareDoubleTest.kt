package io.github.juwanhwang.autoqqpet

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.net.pb
import io.github.juwanhwang.autoqqpet.pet.FriendPolicy
import io.github.juwanhwang.autoqqpet.pet.parse.Parsers
import io.github.juwanhwang.autoqqpet.store.SettingKeys
import io.github.juwanhwang.autoqqpet.store.Store
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CoinBagShareDoubleTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        app.getSharedPreferences("autoqqpet_friends", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(Store.FILE, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun parsersCoinBagExtractsShareButtonStatusCanShareAndLeftTimes() {
        val body = pb {
            msg(1) {
                msg(1) { num(14, 3) }
                msg(3) {
                    str(2, "5个福袋共 330 金币，已领2个")
                    num(4, 1)
                }
                num(11, 330)
                num(12, 180)
            }
            num(3, 2) // shareButtonStatus = 2 -> 支持分享翻倍
        }

        val bag = Parsers.coinBag("6400-bag-1", body)
        assertEquals("6400-bag-1", bag.bagId)
        assertEquals(330L, bag.total)
        assertEquals(180L, bag.remaining)
        assertEquals("5个福袋共 330 金币，已领2个", bag.summary)
        assertEquals(2, bag.shareButtonStatus)
        assertTrue(bag.canShare)
        assertTrue(bag.canShareDouble)
        assertEquals(3, bag.leftTimes)
    }

    @Test
    fun parsersCoinBagNonDoubleAndZeroLeftTimes() {
        val body = pb {
            msg(1) {
                msg(1) { num(14, 0) }
                msg(3) { str(2, "福袋已领完") }
            }
            num(3, 1) // 非 2 -> 不可翻倍
        }

        val bag = Parsers.coinBag("6400-bag-2", body)
        assertFalse(bag.canShareDouble)
        assertEquals(0, bag.leftTimes)
    }

    @Test
    fun parsersCoinBagShareArkAndReportAddCoin() {
        val templateBody = pb { str(1, """{"app":"com.tencent.tuwen.lua","meta":{"ok":1}}""") }
        assertEquals("""{"app":"com.tencent.tuwen.lua","meta":{"ok":1}}""", Parsers.coinBagTemplateArk(templateBody))

        val randomBody = pb {
            str(1, "ark-id-9")
            str(2, """{"app":"com.tencent.tuwen.lua","meta":{"rand":1}}""")
        }
        assertEquals("""{"app":"com.tencent.tuwen.lua","meta":{"rand":1}}""", Parsers.coinBagRandomArk(randomBody))

        val reportBody = pb { num(3, 88) }
        assertEquals(88L, Parsers.coinBagShareAddCoin(reportBody))
    }

    @Test
    fun friendPolicyDeduplicatesSharedBagPerDay() {
        val policy = FriendPolicy(app)
        assertFalse(policy.bagShared("6400-dup-1"))
        policy.markBagShared("6400-dup-1")
        assertTrue(policy.bagShared("6400-dup-1"))
        assertFalse(policy.bagShared("6400-dup-2"))
    }

    @Test
    fun coinBagShareTargetPersistsThroughBackendAndDefaultsOff() {
        val prefs = app.getSharedPreferences(ModulePrefs.NAME, Context.MODE_PRIVATE)
        assertFalse(SettingKeys.bool(prefs, SettingKeys.COINBAG_SHARE_DOUBLE_ON))

        val backend = Backend(app)
        backend.setCoinBagShareTarget("12345678", "测试小号")
        assertEquals("12345678", prefs.getString(SettingKeys.COINBAG_SHARE_TARGET_UIN.key, ""))
        assertEquals("测试小号", prefs.getString(SettingKeys.COINBAG_SHARE_TARGET_NAME.key, ""))
    }
}
