package io.github.juwanhwang.autoqqpet.ui

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.test.core.app.ApplicationProvider
import io.github.juwanhwang.autoqqpet.pet.ManualAction
import io.github.juwanhwang.autoqqpet.ui.data.Backend
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ManualActionTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val backend = Backend(app)

    @Test fun commandsReachExistingReceiverAndRenderReplyWithoutResending() {
        for (action in ManualAction.entries) {
            backend.runManual(action)
            backend.runManual(action)
            val sent = shadowOf(app).broadcastIntents.filter { it.getStringExtra("op") == action.name }.single()
            assertEquals("com.tencent.mobileqq", sent.`package`)
            assertEquals(ManualAction.COMMAND, sent.getStringExtra("action"))
            val reply = sent.getParcelableExtra("reply", Messenger::class.java)!!
            reply.send(Message.obtain().apply {
                arg1 = 1
                data = Bundle().apply { putString("text", "确认结果") }
            })
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(Backend.ManualStatus("确认结果", false), backend.manualStatus(action))
        }
    }

    @Test fun missingHostDoesNotReportSuccessOrLeaveButtonDisabled() {
        backend.runManual(ManualAction.FOOD)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
        val status = backend.manualStatus(ManualAction.FOOD)!!
        assertFalse(status.pending)
        assertTrue(status.text.contains("暂未收到结果"))
    }
}
