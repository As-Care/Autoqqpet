package io.github.juwanhwang.autoqqpet

import android.content.Context
import android.os.Binder
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.pet.service.RedPacketApi
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    @Suppress("unused")
    enum class FakeMsfCommand {
        _msf_HeartbeatAlive,
    }

    @Suppress("unused")
    class FakeToServiceMsg(
        val serviceName: String,
        val uin: String,
        val serviceCmd: String,
    ) {
        var msfCommand: FakeMsfCommand? = null
        var needCallback: Boolean = true
        var timeout: Long = 0L
        var wupBuffer: ByteArray? = null
        var appId: Int = 0

        fun putWupBuffer(buf: ByteArray) { wupBuffer = buf }
    }

    @Suppress("unused")
    private class FakeMsfSdkForHeartbeat {
        val sent = ArrayList<FakeToServiceMsg>()
        fun getMsfServiceName(): String = "com.tencent.mobileqq.msf.service.MsfService"
        fun getMsfAppid(): Int = 537199999
        fun sendMsg(msg: FakeToServiceMsg): Int {
            sent += msg
            return 1001
        }
    }

    interface FakeOperateCallback {
        fun onResult(code: Int, errMsg: String)
    }

    @Suppress("unused")
    private class FakeMsgServiceNoArgSync {
        var syncCalls = 0
        fun startMsgSync() {
            syncCalls++
        }
    }

    @Suppress("unused")
    private class FakeMsgServiceCbSync {
        var syncCalls = 0
        var lastCb: FakeOperateCallback? = null
        fun startMsgSync(cb: FakeOperateCallback) {
            syncCalls++
            lastCb = cb
        }
    }

    private fun stubClassLoader(overrides: Map<String, Class<*>>): ClassLoader =
        object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                overrides[name] ?: super.loadClass(name, resolve)
        }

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

    @Test
    fun sendMsfHeartbeatDispatchesHeartbeatAliveWithoutCallbackLeak() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val loader = stubClassLoader(
            mapOf(
                "com.tencent.qphone.base.remote.ToServiceMsg" to FakeToServiceMsg::class.java,
                "com.tencent.mobileqq.msf.sdk.MsfCommand" to FakeMsfCommand::class.java,
            ),
        )
        val api = RedPacketApi(ctx, loader)
        val sdk = FakeMsfSdkForHeartbeat()
        val res = api.sendMsfHeartbeat(sdk, uin = "10001", classLoader = loader)
        assertEquals("ok", res)
        assertEquals(1, sdk.sent.size)
        val msg = sdk.sent[0]
        assertEquals("com.tencent.mobileqq.msf.service.MsfService", msg.serviceName)
        assertEquals("10001", msg.uin)
        assertEquals("Heartbeat.Alive", msg.serviceCmd)
        assertEquals(FakeMsfCommand._msf_HeartbeatAlive, msg.msfCommand)
        assertFalse("心跳包应关闭回调避免泄漏", msg.needCallback)
        assertEquals(10_000L, msg.timeout)
        assertEquals(537199999, msg.appId)
        assertArrayEquals(byteArrayOf(0, 0, 0, 4), msg.wupBuffer)
    }

    @Test
    fun triggerKernelMsgSyncSupportsNoArgAndCallbackOverloadsAndGracefulFallback() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val loader = stubClassLoader(
            mapOf("com.tencent.qqnt.kernel.nativeinterface.IOperateCallback" to FakeOperateCallback::class.java),
        )
        val api = RedPacketApi(ctx, loader)

        val noArgSvc = FakeMsgServiceNoArgSync()
        assertEquals("ok", api.triggerKernelMsgSync(listOf(noArgSvc), loader))
        assertEquals(1, noArgSvc.syncCalls)

        val cbSvc = FakeMsgServiceCbSync()
        assertEquals("ok(cb)", api.triggerKernelMsgSync(listOf(cbSvc), loader))
        assertEquals(1, cbSvc.syncCalls)
        assertNotNull(cbSvc.lastCb)
        assertTrue(cbSvc.lastCb == cbSvc.lastCb)
        assertFalse(cbSvc.lastCb == Any())

        assertEquals("no_svc", api.triggerKernelMsgSync(emptyList(), loader))
        assertEquals("no_api", api.triggerKernelMsgSync(listOf(UnknownSdk()), loader))
    }
}
