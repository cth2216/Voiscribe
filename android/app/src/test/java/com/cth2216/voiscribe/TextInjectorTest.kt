package com.cth2216.voiscribe

import android.text.InputType
import com.cth2216.voiscribe.injector.AccessibilityTextInjector
import com.cth2216.voiscribe.injector.ClipboardAdapter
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
        var lastText: String? = null
        var copyCount = 0
        override fun copyText(label: String, text: String): Boolean {
            copyCount++
            lastText = text
            return true
        }
    }

    private class FakeNode(
        override val packageName: String? = "com.kakao.talk",
        override val isEditable: Boolean = true,
        override val isPassword: Boolean = false,
        override val inputType: Int = InputType.TYPE_CLASS_TEXT,
        override val currentText: String = "",
        override val selectionStart: Int = 0,
        override val selectionEnd: Int = 0,
        private val pasteResult: Boolean = true,
        private val setTextResult: Boolean = true,
    ) : EditableNodeAdapter {
        var pasteCalled = false
        var setTextArg: String? = null

        override fun performPaste(): Boolean {
            pasteCalled = true
            return pasteResult
        }

        override fun performSetText(newText: String): Boolean {
            setTextArg = newText
            return setTextResult
        }
    }

    @Test
    fun tier1ActionPasteSucceedsWithoutCallingSetText() {
        val clipboard = FakeClipboard()
        val node = FakeNode(pasteResult = true)
        val injector = AccessibilityTextInjector(clipboard)

        val res = injector.inject("안녕하세요", node, clipboardOnlyMode = false)
        assertEquals(InjectionMethod.ACTION_PASTE, res.method)
        assertTrue(res.injectedIntoField)
        assertTrue(node.pasteCalled)
        assertNull(node.setTextArg)
        assertEquals("안녕하세요", clipboard.lastText)
    }

    @Test
    fun tier2ActionSetTextMergesSelectionWhenPasteFails() {
        val clipboard = FakeClipboard()
        val node = FakeNode(
            currentText = "Hello world!",
            selectionStart = 6,
            selectionEnd = 11,
            pasteResult = false,
            setTextResult = true,
        )
        val injector = AccessibilityTextInjector(clipboard)

        val res = injector.inject("voiscribe", node, clipboardOnlyMode = false)
        assertEquals(InjectionMethod.ACTION_SET_TEXT, res.method)
        assertTrue(res.injectedIntoField)
        assertEquals("Hello voiscribe!", node.setTextArg)
    }

    @Test
    fun tier3FallsBackToClipboardWhenBothPasteAndSetTextFail() {
        val clipboard = FakeClipboard()
        val node = FakeNode(pasteResult = false, setTextResult = false)
        val injector = AccessibilityTextInjector(clipboard)

        val res = injector.inject("백업 텍스트", node, clipboardOnlyMode = false)
        assertEquals(InjectionMethod.FALLBACK_CLIPBOARD, res.method)
        assertFalse(res.injectedIntoField)
        assertTrue(res.copiedToClipboard)
        assertTrue(res.userMessage!!.contains("클립보드에 복사됨"))
        assertEquals("백업 텍스트", clipboard.lastText)
    }

    @Test
    fun clipboardOnlyModeSkipsAllAccessibilityActions() {
        val clipboard = FakeClipboard()
        val node = FakeNode(pasteResult = true, setTextResult = true)
        val injector = AccessibilityTextInjector(clipboard)

        val res = injector.inject("복사 전용", node, clipboardOnlyMode = true)
        assertEquals(InjectionMethod.CLIPBOARD_ONLY_MODE, res.method)
        assertFalse(res.injectedIntoField)
        assertFalse(node.pasteCalled)
        assertNull(node.setTextArg)
        assertEquals("복사 전용", clipboard.lastText)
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
