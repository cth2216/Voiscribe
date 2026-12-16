package com.cth2216.voiscribe.injector

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.cth2216.voiscribe.security.SensitiveFieldGuard

enum class InjectionMethod {
    ACTION_PASTE,
    ACTION_SET_TEXT,
    CLIPBOARD_ONLY_MODE,
    FALLBACK_CLIPBOARD,
    BLOCKED_SENSITIVE,
}

data class TextInjectionResult(
    val method: InjectionMethod,
    val injectedIntoField: Boolean,
    val copiedToClipboard: Boolean,
    val userMessage: String?,
)

interface ClipboardAdapter {
    fun copyText(label: String, text: String): Boolean
}

interface EditableNodeAdapter {
    val packageName: String?
    val isEditable: Boolean
    val isPassword: Boolean
    val inputType: Int
    val currentText: String
    val selectionStart: Int
    val selectionEnd: Int

    fun performPaste(): Boolean
    fun performSetText(newText: String): Boolean
}

interface TextInjector {
    fun inject(
        text: String,
        targetNode: EditableNodeAdapter?,
        clipboardOnlyMode: Boolean,
        blockedPackages: Set<String> = SensitiveFieldGuard.DEFAULT_BLOCKED_PACKAGES,
    ): TextInjectionResult
}

/**
 * 3-tier Android text injector:
 * 1. ACTION_PASTE (preserves cursor & existing text)
 * 2. ACTION_SET_TEXT (merges text into selectionStart..selectionEnd)
 * 3. Safe clipboard fallback with Korean toast message
 * Always respects password/sensitive-app blocking and clipboard-only mode.
 */
class AccessibilityTextInjector(
    private val clipboard: ClipboardAdapter,
) : TextInjector {

    override fun inject(
        text: String,
        targetNode: EditableNodeAdapter?,
        clipboardOnlyMode: Boolean,
        blockedPackages: Set<String>,
    ): TextInjectionResult {
        if (targetNode != null && SensitiveFieldGuard.shouldBlock(
                packageName = targetNode.packageName,
                isPasswordNode = targetNode.isPassword,
                inputType = targetNode.inputType,
                blockedPackages = blockedPackages,
            )
        ) {
            return TextInjectionResult(
                method = InjectionMethod.BLOCKED_SENSITIVE,
                injectedIntoField = false,
                copiedToClipboard = false,
                userMessage = "비밀번호·보안 앱에서는 자동 입력이 차단됩니다.",
            )
        }

        if (clipboardOnlyMode) {
            val copied = clipboard.copyText("voiscribe", text)
            return TextInjectionResult(
                method = InjectionMethod.CLIPBOARD_ONLY_MODE,
                injectedIntoField = false,
                copiedToClipboard = copied,
                userMessage = "클립보드에 복사됨 — 붙여넣으세요",
            )
        }

        if (targetNode == null || !targetNode.isEditable) {
            val copied = clipboard.copyText("voiscribe", text)
            return TextInjectionResult(
                method = InjectionMethod.FALLBACK_CLIPBOARD,
                injectedIntoField = false,
                copiedToClipboard = copied,
                userMessage = "클립보드에 복사됨 — 붙여넣으세요",
            )
        }

        // Tier 1: ACTION_PASTE (set clipboard first, then paste at cursor)
        val copied = clipboard.copyText("voiscribe", text)
        if (copied && targetNode.performPaste()) {
            return TextInjectionResult(
                method = InjectionMethod.ACTION_PASTE,
                injectedIntoField = true,
                copiedToClipboard = true,
                userMessage = null,
            )
        }

        // Tier 2: ACTION_SET_TEXT (merge into current selection range)
        val merged = mergeTextAtSelection(
            existing = targetNode.currentText,
            inserted = text,
            selectionStart = targetNode.selectionStart,
            selectionEnd = targetNode.selectionEnd,
        )
        if (targetNode.performSetText(merged)) {
            return TextInjectionResult(
                method = InjectionMethod.ACTION_SET_TEXT,
                injectedIntoField = true,
                copiedToClipboard = copied,
                userMessage = null,
            )
        }

        // Tier 3: Safe fallback (keep clipboard copy + guide toast)
        return TextInjectionResult(
            method = InjectionMethod.FALLBACK_CLIPBOARD,
            injectedIntoField = false,
            copiedToClipboard = copied,
            userMessage = "클립보드에 복사됨 — 붙여넣으세요",
        )
    }

    companion object {
        fun mergeTextAtSelection(
            existing: String,
            inserted: String,
            selectionStart: Int,
            selectionEnd: Int,
        ): String {
            if (existing.isEmpty()) return inserted
            val start = selectionStart.coerceIn(0, existing.length)
            val end = selectionEnd.coerceIn(start, existing.length)
            return if (selectionStart < 0 || selectionEnd < 0) {
                existing + inserted
            } else {
                existing.substring(0, start) + inserted + existing.substring(end)
            }
        }
    }
}

class AndroidClipboardAdapter(private val context: Context) : ClipboardAdapter {
    override fun copyText(label: String, text: String): Boolean {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        return true
    }
}

class AccessibilityNodeInfoAdapter(
    private val node: AccessibilityNodeInfo,
) : EditableNodeAdapter {
    override val packageName: String?
        get() = node.packageName?.toString()

    override val isEditable: Boolean
        get() = node.isEditable

    override val isPassword: Boolean
        get() = node.isPassword

    override val inputType: Int
        get() = node.inputType

    override val currentText: String
        get() = node.text?.toString().orEmpty()

    override val selectionStart: Int
        get() = node.textSelectionStart

    override val selectionEnd: Int
        get() = node.textSelectionEnd

    override fun performPaste(): Boolean =
        node.performAction(AccessibilityNodeInfo.ACTION_PASTE)

    override fun performSetText(newText: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }
}
