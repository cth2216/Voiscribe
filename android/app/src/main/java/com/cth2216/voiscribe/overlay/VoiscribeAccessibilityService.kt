package com.cth2216.voiscribe.overlay

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.cth2216.voiscribe.VoiscribeAppContainer
import com.cth2216.voiscribe.security.SensitiveFieldGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

data class FocusTargetSnapshot(
    val packageName: String?,
    val windowId: Int,
    val viewIdResourceName: String?,
)

object FocusTargetMatcher {
    /**
     * Fail-closed target window check: returns true ONLY when both start and current snapshots
     * identify a concrete non-empty package and valid windowId (!= -1) and match.
     * Prevents mis-injecting into a different app when focus was unknown at recording start.
     */
    fun isSameTarget(started: FocusTargetSnapshot?, current: FocusTargetSnapshot?): Boolean {
        if (started == null || current == null) return false
        if (started.packageName.isNullOrBlank() || current.packageName.isNullOrBlank()) return false
        if (started.windowId == -1 || current.windowId == -1) return false
        return started.packageName == current.packageName && started.windowId == current.windowId
    }
}

/**
 * Watches input focus events to automatically show the floating microphone icon
 * only when an ordinary editable field is focused, while strictly hiding and blocking
 * password fields and blacklisted banking/security apps.
 */
class VoiscribeAccessibilityService : AccessibilityService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var cachedBlockedPackages: Set<String> = SensitiveFieldGuard.DEFAULT_BLOCKED_PACKAGES

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val container = VoiscribeAppContainer.get(applicationContext)
        scope.launch {
            container.settingsRepository.settingsFlow.collect { settings ->
                cachedBlockedPackages = settings.blockedPackages
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_VIEW_FOCUSED &&
            type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return
        }

        val eventPkg = event.packageName?.toString()
        if (SensitiveFieldGuard.isBlockedPackage(eventPkg, cachedBlockedPackages)) {
            OverlayCoordinator.onSensitiveFocusEntered(applicationContext, eventPkg)
            return
        }

        val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused == null) {
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                OverlayCoordinator.onSensitiveFocusExited(applicationContext, eventPkg)
                OverlayCoordinator.onEditableFocusLost(applicationContext)
            }
            return
        }

        val nodePkg = focused.packageName?.toString() ?: eventPkg
        val blocked = SensitiveFieldGuard.shouldBlock(
            packageName = nodePkg,
            isPasswordNode = focused.isPassword,
            inputType = focused.inputType,
            blockedPackages = cachedBlockedPackages,
        )

        if (blocked) {
            OverlayCoordinator.onSensitiveFocusEntered(applicationContext, nodePkg)
            return
        }

        OverlayCoordinator.onSensitiveFocusExited(applicationContext, nodePkg)
        if (focused.isEditable) {
            OverlayCoordinator.onEditableFocusGained(applicationContext, nodePkg)
        } else {
            OverlayCoordinator.onEditableFocusLost(applicationContext)
        }
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var instance: VoiscribeAccessibilityService? = null

        fun isConnected(): Boolean = instance != null

        fun currentEditableNode(): AccessibilityNodeInfo? {
            val svc = instance ?: return null
            val focused = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
            return if (focused.isEditable) focused else null
        }

        fun snapshotOf(node: AccessibilityNodeInfo): FocusTargetSnapshot =
            FocusTargetSnapshot(
                packageName = node.packageName?.toString(),
                windowId = node.windowId,
                viewIdResourceName = node.viewIdResourceName,
            )

        fun currentFocusTarget(): FocusTargetSnapshot? {
            val node = currentEditableNode() ?: return null
            return snapshotOf(node)
        }
    }
}
