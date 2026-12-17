package com.cth2216.voiscribe

import android.text.InputType
import com.cth2216.voiscribe.injector.AccessibilityTextInjector
import com.cth2216.voiscribe.injector.ClipboardAdapter
import com.cth2216.voiscribe.injector.ClipboardChangeWatchHandle
import com.cth2216.voiscribe.injector.ClipboardInspection
import com.cth2216.voiscribe.injector.DelayedTaskScheduler
import com.cth2216.voiscribe.injector.EditableNodeAdapter
import com.cth2216.voiscribe.injector.InjectionMethod
import com.cth2216.voiscribe.injector.resolveVerifiedTargetNode
import com.cth2216.voiscribe.overlay.FocusTargetMatcher
import com.cth2216.voiscribe.overlay.FocusTargetSnapshot
import com.cth2216.voiscribe.security.SensitiveFieldGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TextInjectorTest {

    private class FakeWatchHandle : ClipboardChangeWatchHandle {
        override var hasExternalChange: Boolean = false
        var unregistered: Boolean = false
        override fun unregister() {
            unregistered = true
        }
    }

    private class FakeClipboard(
        private val copySucceeds: Boolean = true,
        var simulateAndroid10NullPrimaryClip: Boolean = false,
        var simulateNullDescription: Boolean = false,
    ) : ClipboardAdapter {
        var currentClip: String? = null
        var currentLabel: String? = null
        var itemCount: Int = 0
        var copyCount = 0
        var sensitiveCopyCount = 0
        var clearNowCount = 0
        var lastWatchHandle: FakeWatchHandle? = null

        override fun copyText(label: String, text: String): Boolean {
            copyCount++
            if (!copySucceeds) return false
            currentLabel = label
            currentClip = text
            itemCount = 1
            return true
        }

        override fun copyTextSensitive(label: String, text: String): Boolean {
            copyCount++
            sensitiveCopyCount++
            if (!copySucceeds) return false
            currentLabel = label
            currentClip = text
            itemCount = 1
            return true
        }

        override fun registerChangeWatcher(expectedMarkerLabel: String): ClipboardChangeWatchHandle {
            return FakeWatchHandle().also { lastWatchHandle = it }
        }

        fun simulateExternalUserCopy(newText: String, newLabel: String = "user-copy") {
            currentClip = newText
            currentLabel = newLabel
            itemCount = 1
            lastWatchHandle?.hasExternalChange = true
        }

        override fun inspectPrimaryClip(): ClipboardInspection {
            if (simulateAndroid10NullPrimaryClip) {
                return ClipboardInspection(
                    primaryClipAvailable = false,
                    label = if (simulateNullDescription) null else currentLabel,
                )
            }
            return ClipboardInspection(
                primaryClipAvailable = currentClip != null,
                itemCount = itemCount,
                label = currentLabel,
                firstItemText = currentClip,
            )
        }

        override fun clearPrimaryClipNow(): Boolean {
            clearNowCount++
            currentClip = null
            currentLabel = null
            itemCount = 0
            return true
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
        val injector = AccessibilityTextInjector(clipboard, scheduler = FakeScheduler())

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
    fun tier2ActionPasteFallbackUsesUniqueMarkerAndClearsAfter300msWhenUnchanged() {
        val clipboard = FakeClipboard()
        val scheduler = FakeScheduler()
        val node = FakeNode(setTextResult = false, pasteResult = true)
        val injector = AccessibilityTextInjector(
            clipboard = clipboard,
            scheduler = scheduler,
            markerFactory = { "Voiscribe-temp-test-uuid-1" },
        )

        val res = injector.inject("웹뷰 텍스트", node, clipboardOnlyMode = false)
        assertEquals(InjectionMethod.ACTION_PASTE, res.method)
        assertTrue(res.injectedIntoField)
        assertTrue(res.copiedToClipboard)
        assertNull(res.userMessage)
        assertTrue(node.pasteCalled)
        assertEquals(1, clipboard.sensitiveCopyCount)
        assertEquals("Voiscribe-temp-test-uuid-1", clipboard.currentLabel)
        assertEquals("웹뷰 텍스트", clipboard.currentClip)
        assertEquals(300L, scheduler.lastDelayMs)
        assertEquals(1, scheduler.pendingCount)

        // After 300ms with unchanged clipboard, listener is unregistered and clip is cleared
        scheduler.runAll()
        assertTrue(clipboard.lastWatchHandle!!.unregistered)
        assertEquals(1, clipboard.clearNowCount)
        assertNull(clipboard.currentClip)
    }

    @Test
    fun tier2Android10NullPrimaryClipClearsViaMarkerAndListenerAndSkipsOnExternalChange() {
        // Case A: Android 10+ background getPrimaryClip()==null, description label matches marker, no listener change -> clears
        val clipA = FakeClipboard(simulateAndroid10NullPrimaryClip = true, simulateNullDescription = false)
        val schedA = FakeScheduler()
        val injA = AccessibilityTextInjector(
            clipboard = clipA,
            scheduler = schedA,
            markerFactory = { "Voiscribe-temp-a10-1" },
        )
        injA.inject("배경 붙여넣기", FakeNode(setTextResult = false, pasteResult = true), clipboardOnlyMode = false)
        schedA.runAll()
        assertEquals(1, clipA.clearNowCount)
        assertTrue(clipA.lastWatchHandle!!.unregistered)

        // Case B: Android 10+ background getPrimaryClip()==null AND description==null (marker unreadable) -> fail-closed, MUST NOT clear
        val clipB = FakeClipboard(simulateAndroid10NullPrimaryClip = true, simulateNullDescription = true)
        val schedB = FakeScheduler()
        val injB = AccessibilityTextInjector(
            clipboard = clipB,
            scheduler = schedB,
            markerFactory = { "Voiscribe-temp-a10-2" },
        )
        injB.inject("배경 붙여넣기2", FakeNode(setTextResult = false, pasteResult = true), clipboardOnlyMode = false)
        schedB.runAll()
        assertEquals(0, clipB.clearNowCount)
        assertTrue(clipB.lastWatchHandle!!.unregistered)

        // Case C: Android 10+ background getPrimaryClip()==null, description matches, BUT user copied during 300ms -> MUST NOT clear
        val clipC = FakeClipboard(simulateAndroid10NullPrimaryClip = true, simulateNullDescription = false)
        val schedC = FakeScheduler()
        val injC = AccessibilityTextInjector(
            clipboard = clipC,
            scheduler = schedC,
            markerFactory = { "Voiscribe-temp-a10-3" },
        )
        injC.inject("임시 텍스트", FakeNode(setTextResult = false, pasteResult = true), clipboardOnlyMode = false)
        clipC.simulateExternalUserCopy("사용자 중요 복사")
        schedC.runAll()
        assertEquals(0, clipC.clearNowCount)
        assertEquals("사용자 중요 복사", clipC.currentClip)
        assertTrue(clipC.lastWatchHandle!!.unregistered)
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
        clipboard.simulateExternalUserCopy("사용자가 직접 복사한 중요한 내용")
        scheduler.runAll()

        assertEquals(0, clipboard.clearNowCount)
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
        assertTrue(clipboard.lastWatchHandle!!.unregistered)
    }

    @Test
    fun clipboardCopyFailureReturnsHonestErrorInsteadOfCopiedNotice() {
        val failingClipboard = FakeClipboard(copySucceeds = false)
        val scheduler = FakeScheduler()
        val injector = AccessibilityTextInjector(failingClipboard, scheduler = scheduler)

        // 1. clipboardOnlyMode
        val resOnly = injector.inject("텍스트", FakeNode(), clipboardOnlyMode = true)
        assertEquals(InjectionMethod.COPY_FAILED, resOnly.method)
        assertFalse(resOnly.copiedToClipboard)
        assertEquals("클립보드 복사에 실패했습니다", resOnly.userMessage)

        // 2. Null target node
        val resNull = injector.inject("텍스트", targetNode = null, clipboardOnlyMode = false)
        assertEquals(InjectionMethod.COPY_FAILED, resNull.method)
        assertFalse(resNull.copiedToClipboard)
        assertEquals("클립보드 복사에 실패했습니다", resNull.userMessage)

        // 3. ACTION_SET_TEXT failed and copyTextSensitive failed
        val node = FakeNode(setTextResult = false, pasteResult = true)
        val resFallback = injector.inject("텍스트", node, clipboardOnlyMode = false)
        assertEquals(InjectionMethod.COPY_FAILED, resFallback.method)
        assertFalse(resFallback.injectedIntoField)
        assertFalse(resFallback.copiedToClipboard)
        assertFalse(node.pasteCalled)
        assertEquals("클립보드 복사에 실패했습니다", resFallback.userMessage)
    }

    @Test
    fun resolveVerifiedTargetNodeReturnsExactSameValidatedNodeWithoutRefetching() {
        val started = FocusTargetSnapshot("com.kakao.talk", windowId = 42, viewIdResourceName = "chat_input")
        val node = FakeNode(packageName = "com.kakao.talk")

        val matched = resolveVerifiedTargetNode(
            capturedTarget = started,
            currentNode = node,
            snapshotProvider = { FocusTargetSnapshot(it.packageName, windowId = 42, viewIdResourceName = "chat_input") },
        )
        assertTrue(matched.targetStillMatches)
        assertSame(node, matched.verifiedNode)

        val mismatched = resolveVerifiedTargetNode(
            capturedTarget = started,
            currentNode = node,
            snapshotProvider = { FocusTargetSnapshot("com.android.chrome", windowId = 99, viewIdResourceName = "url") },
        )
        assertFalse(mismatched.targetStillMatches)
        assertNull(mismatched.verifiedNode)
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
        val injector = AccessibilityTextInjector(clipboard, scheduler = FakeScheduler())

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
