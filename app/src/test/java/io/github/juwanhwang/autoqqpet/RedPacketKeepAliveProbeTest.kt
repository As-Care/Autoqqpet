package io.github.juwanhwang.autoqqpet

import android.content.Context
import android.os.Binder
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.pet.service.RedPacketApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 覆盖 `:MSF` 进程跨版本探活修复（解决真机 `msfBind=false` 问题）：
 *  1. 远程 `IBinder` 存活时直接 `pingBinder()` 跨进程解冻 `:MSF`；
 *  2. 沿父类链反射 `protected bindBaseService()` 解决旧版只扫 `public` 漏掉父类绑定方法的问题；
 *  3. 支持内部 `mProxy` 委托对象绑定并复查 `pingBinder()`；
 *  4. 未知结构返回 `no_api:<类名>` 便于真机日志一眼定位。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RedPacketKeepAliveProbeTest {

    private class AliveBinder : Binder() {
        var pinged = 0
        override fun pingBinder(): Boolean {
            pinged++
            return true
        }
    }

    private open class FakeRemoteServiceProxy {
        var boundCount = 0
        protected var baseService: IBinder? = null
        protected fun bindBaseService() {
            boundCount++
        }
    }

    private class FakeMsfSdkSubclass : FakeRemoteServiceProxy()

    private class FakeProxyDelegate {
        @Suppress("unused")
        private var mService: IBinder? = null
        var bindCalled = 0

        @Suppress("unused")
        private fun bindMsfService() {
            bindCalled++
            mService = AliveBinder()
        }
    }

    private class FakeMsfSdkWithProxy {
        @Suppress("unused")
        private val mProxy = FakeProxyDelegate()
        fun proxyRef(): FakeProxyDelegate = mProxy
    }

    private class FakeMsfSdkAlreadyAlive(
        @Suppress("unused")
        private val mService: IBinder,
    )

    private class UnknownSdk

    @Test
    fun probeMsfSdkPingsAliveBinderDirectlyWithoutRebind() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val api = RedPacketApi(ctx, javaClass.classLoader!!)
        val binder = AliveBinder()
        val res = api.probeMsfSdk(FakeMsfSdkAlreadyAlive(binder), ctx)
        assertTrue(res.ok)
        assertTrue(res.pingOk)
        assertEquals("ping", res.detail)
        assertTrue("应直接触发至少一次 IBinder.pingBinder() 跨进程解冻 :MSF", binder.pinged >= 1)
    }

    @Test
    fun probeMsfSdkFindsProtectedSuperclassBindBaseService() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val api = RedPacketApi(ctx, javaClass.classLoader!!)
        val sdk = FakeMsfSdkSubclass()
        val res = api.probeMsfSdk(sdk, ctx)
        assertTrue("父类 protected bindBaseService() 必须被识别并调用", res.ok)
        assertEquals("bindBaseService", res.bindInvoked)
        assertEquals(1, sdk.boundCount)
    }

    @Test
    fun probeMsfSdkWalksInternalProxyAndReverifiesPing() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val api = RedPacketApi(ctx, javaClass.classLoader!!)
        val sdk = FakeMsfSdkWithProxy()
        val res = api.probeMsfSdk(sdk, ctx)
        assertTrue(res.ok)
        assertTrue(res.pingOk)
        assertEquals("bindMsfService", res.bindInvoked)
        assertEquals("bindMsfService+ping", res.detail)
        assertEquals(1, sdk.proxyRef().bindCalled)
    }

    @Test
    fun probeMsfSdkReportsDiagnosticDetailWhenNoMethodExists() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val api = RedPacketApi(ctx, javaClass.classLoader!!)
        val res = api.probeMsfSdk(UnknownSdk(), ctx)
        assertFalse(res.ok)
        assertFalse(res.pingOk)
        assertTrue(res.detail.startsWith("no_api:UnknownSdk"))
    }
}
