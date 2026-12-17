package com.cth2216.voiscribe

import android.text.InputType
import com.cth2216.voiscribe.injector.AccessibilityTextInjector
import com.cth2216.voiscribe.injector.ClipboardAdapter
import com.cth2216.voiscribe.injector.DelayedTaskScheduler
import com.cth2216.voiscribe.injector.EditableNodeAdapter
import com.cth2216.voiscribe.injector.InjectionMethod
import com.cth2216.voiscribe.overlay.FocusTargetMatcher
import com.cth2216.voiscribe.overlay.FocusTargetSnapshot
import com.cth2216.voiscribe.security.SensitiveFieldGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextInjectorTest {

    private class FakeClipboard : ClipboardAdapter {
        var currentClip: String? = null
        var copyCount = 0
        var sensitiveCopyCount = 0
        var clearAttemptCount = 0
        var clearedCount = 0

        override fun copyText(label: String, text: String): Boolean {
            copyCount++
            currentClip = text
            return true
        }

        override fun copyTextSensitive(label: String, text: String): Boolean {
            copyCount++
            sensitiveCopyCount++
            currentClip = text
            return true
        }

        override fun clearIfMatches(expectedText: String): Boolean {
            clearAttemptCount++
            if (currentClip == expectedText) {
                currentClip = null
                clearedCount++
                return true
            }
            return false
        }
    }

    private class FakeScheduler : DelayedTaskScheduler {
        var lastDelayMs: Long? = null
        private val pending = mutableListOf<() -> Unit>()

        override fun schedule(delayMs: Long, task: () -> Unit) {
            lastDelayMs = delayMs
            pending.add(task)
        }

        fun runAll() {
            val copy = pending.toList()
            pending.clear()
            copy.forEach { it() }
        }

        val pendingCount: Int
            get() = pending.size
    }

    private class FakeNode(
        override val packageName: String? = "com.kakao.talk",
        override val isEditable: Boolean = true,
        override val isPassword: Boolean = false,
        override val inputType: Int = InputType.TYPE_CLASS_TEXT,
        override val currentText: String = "",
        override val isShowingHintText: Boolean = false,
        override val selectionStart: Int = 0,
        override val selectionEnd: Int = 0,
        private val pasteResult: Boolean = true,
        private val setTextResult: Boolean = true,
    ) : EditableNodeAdapter {
        var pasteCalled = false
        var setTextArg: String? = null
        var setSelectionPos: Int? = null

        override fun performPaste(): Boolean {
            pasteCalled = true
            return pasteResult
        }

        override fun performSetText(newText: String): Boolean {
            setTextArg = newText
            return setTextResult
        }

        override fun performSetSelection(position: Int): Boolean {
            setSelectionPos = position
            return true
        }
    }

    @Test
    fun tier1ActionSetTextInsertsAtCursorMovesSelectionAndNeverTouchesClipboard() {
        val clipboard = FakeClipboard()
        val scheduler = FakeScheduler()
        val node = FakeNode(
            currentText = "Hello world!",
            selectionStart = 6,
            selectionEnd = 11,
            pasteResult = true,
            setTextResult = true,
        )
        val injector = AccessibilityTextInjector(clipboard, scheduler = scheduler)

        val res = injector.inject("voiscribe", node, clipboardOnlyMode = false)
        assertEquals(InjectionMethod.ACTION_SET_TEXT, res.method)
        assertTrue(res.injectedIntoField)
        assertFalse(res.copiedToClipboard)
        assertNull(res.userMessage)
        assertEquals("Hello voiscribe!", node.setTextArg)
        assertEquals(15, node.setSelectionPos)
        assertFalse(node.pasteCalled)
        assertEquals(0, clipboard.copyCount)
        assertNull(clipboard.currentClip)
        assertEquals(0, scheduler.pendingCount)
    }

    @Test
    fun tier1ActionSetTextIgnoresHintTextAndNormalizesSelectionBounds() {
        val clipboard = FakeClipboard()
        val injector = AccessibilityTextInjector(clipboard)

        // Hint text must be treated as empty string
        val hintNode = FakeNode(
            currentText = "메시지를 입력하세요",
            isShowingHintText = true,
            selectionStart = 0,
            selectionEnd = 0,
            setTextResult = true,
        )
        val hintRes = injector.inject("안녕하세요", hintNode, clipboardOnlyMode = false)
        assertEquals(InjectionMethod.ACTION_SET_TEXT, hintRes.method)
        assertEquals("안녕하세요", hintNode.setTextArg)
        assertEquals(5, hintNode.setSelectionPos)
        assertEquals(0, clipboard.copyCount)

        // Both -1 -> append at end
        val endNode = FakeNode(
            currentText = "Hello",
            selectionStart = -1,
            selectionEnd = -1,
            setTextResult = true,
        )
        injector.inject(" world", endNode, clipboardOnlyMode = false)
        assertEquals("Hello world", endNode.setTextArg)
        assertEquals(11, endNode.setSelectionPos)

        // Reversed start > end -> normalized
        val reversedNode = FakeNode(
            currentText = "abcdef",
            selectionStart = 4,
            selectionEnd = 2,
            setTextResult = true,
        )
        injector.inject("XY", reversedNode, clipboardOnlyMode = false)
        assertEquals("abXYef", reversedNode.setTextArg)
        assertEquals(4, reversedNode.setSelectionPos)
    }

    @Test
    fun tier2ActionPasteFallbackClearsClipboardAfter300msOnlyWhenUnchanged() {
        val clipboard = FakeClipboard()
        val scheduler = FakeScheduler()
        val node = FakeNode(setTextResult = false, pasteResult = true)
        val injector = AccessibilityTextInjector(clipboard, scheduler = scheduler)

        val res = injector.inject("웹뷰 텍스트", node, clipboardOnlyMode = false)
        assertEquals(InjectionMethod.ACTION_PASTE, res.method)
        assertTrue(res.injectedIntoField)
        assertTrue(res.copiedToClipboard)
        assertNull(res.userMessage)
        assertTrue(node.pasteCalled)
        assertEquals(1, clipboard.sensitiveCopyCount)
        assertEquals("웹뷰 텍스트", clipboard.currentClip)
        assertEquals(300L, scheduler.lastDelayMs)
        assertEquals(1, scheduler.pendingCount)

        // After 300ms with unchanged clipboard, text is cleared
        scheduler.runAll()
        assertEquals(1, clipboard.clearAttemptCount)
        assertEquals(1, clipboard.clearedCount)
        assertNull(clipboard.currentClip)
    }

    @Test
    fun tier2ActionPasteFallbackDoesNotClearIfUserCopiedSomethingElseDuring300ms() {
        val clipboard = FakeClipboard()
        val scheduler = FakeScheduler()
        val node = FakeNode(setTextResult = false, pasteResult = true)
        val injector = AccessibilityTextInjector(clipboard, scheduler = scheduler)

        val res = injector.inject("임시 받아쓰기", node, clipboardOnlyMode = false)
        assertEquals(InjectionMethod.ACTION_PASTE, res.method)
        assertEquals("임시 받아쓰기", clipboard.currentClip)

        // User copies something else before the 300ms timer fires
        clipboard.currentClip = "사용자가 직접 복사한 중요한 내용"
        scheduler.runAll()

        assertEquals(1, clipboard.clearAttemptCount)
        assertEquals(0, clipboard.clearedCount)
        assertEquals("사용자가 직접 복사한 중요한 내용", clipboard.currentClip)
    }

    @Test
    fun tier3FallsBackToClipboardAndRetainsTextWhenBothSetTextAndPasteFail() {
        val clipboard = FakeClipboard()
        val scheduler = FakeScheduler()
        val node = FakeNode(setTextResult = false, pasteResult = false)
        val injector = AccessibilityTextInjector(clipboard, scheduler = scheduler)

        val res = injector.inject("백업 텍스트", node, clipboardOnlyMode = false)
        assertEquals(InjectionMethod.FALLBACK_CLIPBOARD, res.method)
        assertFalse(res.injectedIntoField)
        assertTrue(res.copiedToClipboard)
        assertTrue(res.userMessage!!.contains("클립보드에 복사됨"))
        assertEquals("백업 텍스트", clipboard.currentClip)
        assertEquals(0, scheduler.pendingCount)
    }

    @Test
    fun clipboardOnlyModeSkipsAllAccessibilityActionsAndNeverClearsClipboard() {
        val clipboard = FakeClipboard()
        val scheduler = FakeScheduler()
        val node = FakeNode(pasteResult = true, setTextResult = true)
        val injector = AccessibilityTextInjector(clipboard, scheduler = scheduler)

        val res = injector.inject("복사 전용", node, clipboardOnlyMode = true)
        assertEquals(InjectionMethod.CLIPBOARD_ONLY_MODE, res.method)
        assertFalse(res.injectedIntoField)
        assertFalse(node.pasteCalled)
        assertNull(node.setTextArg)
        assertEquals("복사 전용", clipboard.currentClip)
        assertEquals(0, scheduler.pendingCount)
    }

    @Test
    fun blocksPasswordFieldsAndBankingSecurityAppsCompletely() {
        val clipboard = FakeClipboard()
        val injector = AccessibilityTextInjector(clipboard)

        // 1. isPassword == true
        val pwNode = FakeNode(isPassword = true)
        val resPw = injector.inject("secret", pwNode, clipboardOnlyMode = false)
        assertEquals(InjectionMethod.BLOCKED_SENSITIVE, resPw.method)
        assertFalse(pwNode.pasteCalled)
        assertNull(pwNode.setTextArg)
        assertEquals(0, clipboard.copyCount)

        // 2. Password inputType
        val pwInputTypeNode = FakeNode(
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        val resType = injector.inject("secret", pwInputTypeNode, clipboardOnlyMode = false)
        assertEquals(InjectionMethod.BLOCKED_SENSITIVE, resType.method)

        // 3. Default blacklisted banking & password manager packages
        for (pkg in listOf("com.kakaobank.channel", "viva.republica.toss", "com.x8bit.bitwarden", "com.samsung.android.samsungpass")) {
            val bankNode = FakeNode(packageName = pkg)
            val resBank = injector.inject("secret", bankNode, clipboardOnlyMode = false)
            assertEquals("Package $pkg must be blocked", InjectionMethod.BLOCKED_SENSITIVE, resBank.method)
            assertFalse(bankNode.pasteCalled)
            assertNull(bankNode.setTextArg)
        }

        // 4. Custom user-added package in blacklist
        assertTrue(
            SensitiveFieldGuard.shouldBlock(
                packageName = "com.custom.vault",
                isPasswordNode = false,
                inputType = InputType.TYPE_CLASS_TEXT,
                blockedPackages = setOf("com.custom.vault"),
            ),
        )
    }

    @Test
    fun focusTargetMatcherFailsClosedOnNullOrUnknownWindowAndDetectsSwitch() {
        val started = FocusTargetSnapshot("com.kakao.talk", windowId = 42, viewIdResourceName = "chat_input")
        assertTrue(FocusTargetMatcher.isSameTarget(started, started.copy()))
        assertFalse(FocusTargetMatcher.isSameTarget(null, started))
        assertFalse(FocusTargetMatcher.isSameTarget(started.copy(windowId = -1), started))
        assertFalse(FocusTargetMatcher.isSameTarget(started, started.copy(windowId = -1)))
        assertFalse(
            FocusTargetMatcher.isSameTarget(
                started,
                FocusTargetSnapshot("com.android.chrome", windowId = 42, viewIdResourceName = "url_bar"),
            ),
        )
        assertFalse(
            FocusTargetMatcher.isSameTarget(
                started,
                FocusTargetSnapshot("com.kakao.talk", windowId = 99, viewIdResourceName = "chat_input"),
            ),
        )
        assertFalse(FocusTargetMatcher.isSameTarget(started, null))
    }
}
