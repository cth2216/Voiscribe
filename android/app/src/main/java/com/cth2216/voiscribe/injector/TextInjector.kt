package com.cth2216.voiscribe.injector

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.view.accessibility.AccessibilityNodeInfo
import com.cth2216.voiscribe.security.SensitiveFieldGuard

enum class InjectionMethod {
    ACTION_SET_TEXT,
    ACTION_PASTE,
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

data class MergedTextResult(
    val text: String,
    val cursorPosition: Int,
)

fun interface DelayedTaskScheduler {
    fun schedule(delayMs: Long, task: () -> Unit)
}

interface ClipboardAdapter {
    fun copyText(label: String, text: String): Boolean
    fun copyTextSensitive(label: String, text: String): Boolean = copyText(label, text)
    fun clearIfMatches(expectedText: String): Boolean = false
}

interface EditableNodeAdapter {
    val packageName: String?
    val isEditable: Boolean
    val isPassword: Boolean
    val inputType: Int
    val currentText: String
    val isShowingHintText: Boolean
        get() = false
    val selectionStart: Int
    val selectionEnd: Int

    fun performPaste(): Boolean
    fun performSetText(newText: String): Boolean
    fun performSetSelection(position: Int): Boolean = true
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
 * 3-tier Android text injector (Option A):
 * 1. ACTION_SET_TEXT (direct insertion at cursor/selection without touching clipboard, then ACTION_SET_SELECTION)
 * 2. ACTION_PASTE fallback (with EXTRA_IS_SENSITIVE on API 33+, followed by 300ms conditional clearPrimaryClip)
 * 3. Safe clipboard fallback (retains text in clipboard + Korean toast guide)
 * Always respects password/sensitive-app blocking and clipboard-only mode.
 */
class AccessibilityTextInjector(
    private val clipboard: ClipboardAdapter,
    private val pasteClearDelayMs: Long = DEFAULT_PASTE_CLEAR_DELAY_MS,
    private val scheduler: DelayedTaskScheduler = DelayedTaskScheduler { _, task -> task() },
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

        // Tier 1: ACTION_SET_TEXT direct insertion (NEVER touches ClipboardManager)
        val merged = mergeTextAtSelectionWithCursor(
            existing = targetNode.currentText,
            inserted = text,
            selectionStart = targetNode.selectionStart,
            selectionEnd = targetNode.selectionEnd,
            isShowingHintText = targetNode.isShowingHintText,
        )
        if (targetNode.performSetText(merged.text)) {
            targetNode.performSetSelection(merged.cursorPosition)
            return TextInjectionResult(
                method = InjectionMethod.ACTION_SET_TEXT,
                injectedIntoField = true,
                copiedToClipboard = false,
                userMessage = null,
            )
        }

        // Tier 2 (Fallback): ACTION_PASTE + 300ms conditional clipboard clear
        val copied = clipboard.copyTextSensitive("voiscribe", text)
        if (copied && targetNode.performPaste()) {
            scheduler.schedule(pasteClearDelayMs) {
                clipboard.clearIfMatches(text)
            }
            return TextInjectionResult(
                method = InjectionMethod.ACTION_PASTE,
                injectedIntoField = true,
                copiedToClipboard = true,
                userMessage = null,
            )
        }

        // Tier 3 (Safe fallback): keep clipboard copy (DO NOT clear) + guide toast
        return TextInjectionResult(
            method = InjectionMethod.FALLBACK_CLIPBOARD,
            injectedIntoField = false,
            copiedToClipboard = copied,
            userMessage = "클립보드에 복사됨 — 붙여넣으세요",
        )
    }

    companion object {
        const val DEFAULT_PASTE_CLEAR_DELAY_MS: Long = 300L

        fun mergeTextAtSelectionWithCursor(
            existing: String,
            inserted: String,
            selectionStart: Int,
            selectionEnd: Int,
            isShowingHintText: Boolean = false,
        ): MergedTextResult {
            val effectiveExisting = if (isShowingHintText) "" else existing
            if (effectiveExisting.isEmpty()) {
                return MergedTextResult(text = inserted, cursorPosition = inserted.length)
            }
            val len = effectiveExisting.length
            val (start, end) = when {
                selectionStart < 0 && selectionEnd < 0 -> len to len
                selectionStart < 0 -> {
                    val pos = selectionEnd.coerceIn(0, len)
                    pos to pos
                }
                selectionEnd < 0 -> {
                    val pos = selectionStart.coerceIn(0, len)
                    pos to pos
                }
                else -> {
                    val a = selectionStart.coerceIn(0, len)
                    val b = selectionEnd.coerceIn(0, len)
                    minOf(a, b) to maxOf(a, b)
                }
            }
            val merged = effectiveExisting.substring(0, start) + inserted + effectiveExisting.substring(end)
            return MergedTextResult(text = merged, cursorPosition = start + inserted.length)
        }

        fun mergeTextAtSelection(
            existing: String,
            inserted: String,
            selectionStart: Int,
            selectionEnd: Int,
            isShowingHintText: Boolean = false,
        ): String = mergeTextAtSelectionWithCursor(
            existing = existing,
            inserted = inserted,
            selectionStart = selectionStart,
            selectionEnd = selectionEnd,
            isShowingHintText = isShowingHintText,
        ).text
    }
}

class AndroidClipboardAdapter(private val context: Context) : ClipboardAdapter {
    override fun copyText(label: String, text: String): Boolean =
        copyInternal(label, text, isSensitive = false)

    override fun copyTextSensitive(label: String, text: String): Boolean =
        copyInternal(label, text, isSensitive = true)

    private fun copyInternal(label: String, text: String, isSensitive: Boolean): Boolean {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val clip = ClipData.newPlainText(label, text)
        if (isSensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        return try {
            cm.setPrimaryClip(clip)
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun clearIfMatches(expectedText: String): Boolean {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val current = try {
            cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
        } catch (_: Exception) {
            null
        }
        if (current != expectedText) {
            return false
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                cm.clearPrimaryClip()
            } else {
                cm.setPrimaryClip(ClipData.newPlainText("", ""))
            }
            true
        } catch (_: Exception) {
            false
        }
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

    override val isShowingHintText: Boolean
        get() = node.isShowingHintText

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

    override fun performSetSelection(position: Int): Boolean {
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, position)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, position)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
    }
}
