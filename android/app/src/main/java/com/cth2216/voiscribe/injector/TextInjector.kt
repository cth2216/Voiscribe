package com.cth2216.voiscribe.injector

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.view.accessibility.AccessibilityNodeInfo
import com.cth2216.voiscribe.overlay.FocusTargetMatcher
import com.cth2216.voiscribe.overlay.FocusTargetSnapshot
import com.cth2216.voiscribe.security.SensitiveFieldGuard
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class InjectionMethod {
    ACTION_SET_TEXT,
    ACTION_PASTE,
    CLIPBOARD_ONLY_MODE,
    FALLBACK_CLIPBOARD,
    COPY_FAILED,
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

data class ClipboardInspection(
    val primaryClipAvailable: Boolean,
    val itemCount: Int = 0,
    val label: String? = null,
    val firstItemText: String? = null,
)

interface ClipboardChangeWatchHandle {
    val hasExternalChange: Boolean
    fun unregister()
}

private object NoOpWatchHandle : ClipboardChangeWatchHandle {
    override val hasExternalChange: Boolean = false
    override fun unregister() = Unit
}

fun interface DelayedTaskScheduler {
    fun schedule(delayMs: Long, task: () -> Unit)
}

/**
 * Production-safe delayed scheduler that NEVER runs immediately (0ms).
 * Uses Main Looper Handler when available on Android, or a daemon ScheduledExecutorService otherwise.
 */
object SafeDelayedTaskScheduler : DelayedTaskScheduler {
    private val executor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "voiscribe-clip-clear").apply { isDaemon = true }
        }
    }

    override fun schedule(delayMs: Long, task: () -> Unit) {
        val safeDelay = delayMs.coerceAtLeast(1L)
        val mainLooper = try {
            Looper.getMainLooper()
        } catch (_: Throwable) {
            null
        }
        if (mainLooper != null) {
            Handler(mainLooper).postDelayed(
                {
                    try {
                        task()
                    } catch (_: Exception) {
                        // Ignore background clipboard errors during cleanup
                    }
                },
                safeDelay,
            )
        } else {
            executor.schedule(
                {
                    try {
                        task()
                    } catch (_: Exception) {
                        // Ignore background clipboard errors during cleanup
                    }
                },
                safeDelay,
                TimeUnit.MILLISECONDS,
            )
        }
    }
}

interface ClipboardAdapter {
    fun copyText(label: String, text: String): Boolean
    fun copyTextSensitive(label: String, text: String): Boolean = copyText(label, text)
    fun registerChangeWatcher(expectedMarkerLabel: String): ClipboardChangeWatchHandle = NoOpWatchHandle
    fun inspectPrimaryClip(): ClipboardInspection = ClipboardInspection(primaryClipAvailable = false)
    fun clearPrimaryClipNow(): Boolean = false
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

data class VerifiedTargetResolution<T>(
    val targetStillMatches: Boolean,
    val verifiedNode: T?,
)

/**
 * Eliminates TOCTOU by validating a single fetched node via [FocusTargetMatcher]
 * and returning that exact same node instance for injection.
 */
fun <T> resolveVerifiedTargetNode(
    capturedTarget: FocusTargetSnapshot?,
    currentNode: T?,
    snapshotProvider: (T) -> FocusTargetSnapshot,
): VerifiedTargetResolution<T> {
    val currentTarget = currentNode?.let(snapshotProvider)
    val matches = FocusTargetMatcher.isSameTarget(capturedTarget, currentTarget)
    return VerifiedTargetResolution(
        targetStillMatches = matches,
        verifiedNode = if (matches) currentNode else null,
    )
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
 * 2. ACTION_PASTE fallback (unique marker label + EXTRA_IS_SENSITIVE on API 33+ + OnPrimaryClipChangedListener + 300ms conditional clearPrimaryClip)
 * 3. Safe clipboard fallback (retains text in clipboard + Korean toast guide, or honest copy-failed notice)
 * Always respects password/sensitive-app blocking and clipboard-only mode.
 */
class AccessibilityTextInjector(
    private val clipboard: ClipboardAdapter,
    private val pasteClearDelayMs: Long = DEFAULT_PASTE_CLEAR_DELAY_MS,
    private val scheduler: DelayedTaskScheduler = SafeDelayedTaskScheduler,
    private val markerFactory: () -> String = { "$TEMP_CLIP_LABEL_PREFIX${UUID.randomUUID()}" },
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
            return if (copied) {
                TextInjectionResult(
                    method = InjectionMethod.CLIPBOARD_ONLY_MODE,
                    injectedIntoField = false,
                    copiedToClipboard = true,
                    userMessage = MSG_COPIED_TO_CLIPBOARD,
                )
            } else {
                TextInjectionResult(
                    method = InjectionMethod.COPY_FAILED,
                    injectedIntoField = false,
                    copiedToClipboard = false,
                    userMessage = MSG_COPY_FAILED,
                )
            }
        }

        if (targetNode == null || !targetNode.isEditable) {
            val copied = clipboard.copyText("voiscribe", text)
            return if (copied) {
                TextInjectionResult(
                    method = InjectionMethod.FALLBACK_CLIPBOARD,
                    injectedIntoField = false,
                    copiedToClipboard = true,
                    userMessage = MSG_COPIED_TO_CLIPBOARD,
                )
            } else {
                TextInjectionResult(
                    method = InjectionMethod.COPY_FAILED,
                    injectedIntoField = false,
                    copiedToClipboard = false,
                    userMessage = MSG_COPY_FAILED,
                )
            }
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

        // Tier 2 (Fallback): ACTION_PASTE + unique marker + OnPrimaryClipChangedListener + 300ms conditional clear
        val marker = markerFactory()
        val copied = clipboard.copyTextSensitive(marker, text)
        if (!copied) {
            return TextInjectionResult(
                method = InjectionMethod.COPY_FAILED,
                injectedIntoField = false,
                copiedToClipboard = false,
                userMessage = MSG_COPY_FAILED,
            )
        }

        val watchHandle = clipboard.registerChangeWatcher(marker)
        if (targetNode.performPaste()) {
            scheduler.schedule(pasteClearDelayMs) {
                try {
                    watchHandle.unregister()
                    val inspection = clipboard.inspectPrimaryClip()
                    if (shouldClearTemporaryClip(
                            markerLabel = marker,
                            expectedText = text,
                            externalChangeDetected = watchHandle.hasExternalChange,
                            inspection = inspection,
                        )
                    ) {
                        clipboard.clearPrimaryClipNow()
                    }
                } catch (_: Exception) {
                    // Best-effort cleanup
                }
            }
            return TextInjectionResult(
                method = InjectionMethod.ACTION_PASTE,
                injectedIntoField = true,
                copiedToClipboard = true,
                userMessage = null,
            )
        }

        // Tier 3 (Safe fallback): unregister watcher and keep clipboard copy (DO NOT clear) + guide toast
        watchHandle.unregister()
        return TextInjectionResult(
            method = InjectionMethod.FALLBACK_CLIPBOARD,
            injectedIntoField = false,
            copiedToClipboard = true,
            userMessage = MSG_COPIED_TO_CLIPBOARD,
        )
    }

    companion object {
        const val DEFAULT_PASTE_CLEAR_DELAY_MS: Long = 300L
        const val TEMP_CLIP_LABEL_PREFIX: String = "Voiscribe-temp-"
        const val MSG_COPIED_TO_CLIPBOARD: String = "클립보드에 복사됨 — 붙여넣으세요"
        const val MSG_COPY_FAILED: String = "클립보드 복사에 실패했습니다"

        /**
         * Determines whether it is safe to clear our temporary ACTION_PASTE clip after 300ms:
         * 1. If any external clipboard change was detected by the listener, NEVER clear.
         * 2. If `getPrimaryClip()` is readable, clear ONLY when `itemCount == 1 && label == markerLabel && text == expectedText`.
         * 3. On Android 10+ background where `getPrimaryClip()` returns `null`, clear when
         *    `primaryClipDescription?.label == markerLabel`, or when description is also `null`
         *    and no external change was observed during the 300ms window.
         */
        fun shouldClearTemporaryClip(
            markerLabel: String,
            expectedText: String,
            externalChangeDetected: Boolean,
            inspection: ClipboardInspection,
        ): Boolean {
            if (externalChangeDetected) return false
            if (inspection.primaryClipAvailable) {
                return inspection.itemCount == 1 &&
                    inspection.label == markerLabel &&
                    inspection.firstItemText == expectedText
            }
            return inspection.label == null || inspection.label == markerLabel
        }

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

    override fun registerChangeWatcher(expectedMarkerLabel: String): ClipboardChangeWatchHandle {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return NoOpWatchHandle
        val changed = AtomicBoolean(false)
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            val currentLabel = try {
                cm.primaryClipDescription?.label?.toString()
            } catch (_: Exception) {
                null
            }
            // Ignore any asynchronous self-notification for our own unique marker label
            if (currentLabel != expectedMarkerLabel) {
                changed.set(true)
            }
        }
        return try {
            cm.addPrimaryClipChangedListener(listener)
            object : ClipboardChangeWatchHandle {
                private val unregistered = AtomicBoolean(false)
                override val hasExternalChange: Boolean
                    get() = changed.get()

                override fun unregister() {
                    if (unregistered.compareAndSet(false, true)) {
                        try {
                            cm.removePrimaryClipChangedListener(listener)
                        } catch (_: Exception) {
                            // Ignore
                        }
                    }
                }
            }
        } catch (_: Exception) {
            NoOpWatchHandle
        }
    }

    override fun inspectPrimaryClip(): ClipboardInspection {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return ClipboardInspection(primaryClipAvailable = false)
        val clip = try {
            cm.primaryClip
        } catch (_: Exception) {
            null
        }
        if (clip != null) {
            val firstText = if (clip.itemCount > 0) clip.getItemAt(0)?.text?.toString() else null
            return ClipboardInspection(
                primaryClipAvailable = true,
                itemCount = clip.itemCount,
                label = clip.description?.label?.toString(),
                firstItemText = firstText,
            )
        }
        val descLabel = try {
            cm.primaryClipDescription?.label?.toString()
        } catch (_: Exception) {
            null
        }
        return ClipboardInspection(
            primaryClipAvailable = false,
            label = descLabel,
        )
    }

    override fun clearPrimaryClipNow(): Boolean {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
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
