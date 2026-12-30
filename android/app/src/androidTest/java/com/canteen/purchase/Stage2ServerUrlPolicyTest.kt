package com.canteen.purchase

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.canteen.purchase.sync.SessionStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** 阶段二：调试包服务器地址策略（允许本机回环/模拟器 http，其他 http 与危险 URL 一律拒绝）。 */
@RunWith(AndroidJUnit4::class)
class Stage2ServerUrlPolicyTest {
    private val store = SessionStore(ApplicationProvider.getApplicationContext())

    private fun rejected(raw: String, keyword: String) {
        try {
            store.validateServerUrl(raw)
            fail("不应接受地址：$raw")
        } catch (e: IllegalArgumentException) {
            assertTrue("错误提示应包含「$keyword」，实际：${e.message}", e.message.orEmpty().contains(keyword))
        }
    }

    @Test
    fun debugAllowsOnlyLoopbackCleartextAndKeepsHttps() {
        assertEquals("http://10.0.2.2:18766", store.validateServerUrl(" http://10.0.2.2:18766/ "))
        assertEquals("http://127.0.0.1:8000", store.validateServerUrl("http://127.0.0.1:8000"))
        assertEquals("http://localhost:8000", store.validateServerUrl("http://localhost:8000"))
        assertEquals("https://purchase.example.test", store.validateServerUrl("https://purchase.example.test/"))
    }

    @Test
    fun rejectsOtherCleartextSchemesAndMalformedUrls() {
        rejected("http://192.168.1.10:8000", "本机回环")
        rejected("http://example.com", "本机回环")
        rejected("ftp://10.0.2.2:8000", "只支持")
        rejected("http://buyer:secret@10.0.2.2:8000", "不能包含")
        rejected("http://10.0.2.2:8000/?token=abc", "不能包含")
        rejected("http://10.0.2.2:8000/#frag", "不能包含")
        rejected("", "http")
    }
}