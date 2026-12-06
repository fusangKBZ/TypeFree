package com.typefree.ime.bubble

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.typefree.ime.TypeFreeApp
import com.typefree.ime.data.AppSettings
import com.typefree.ime.privacy.ImagePrivacyGuard

/**
 * Mirrors official `com.typefree.ime.floating.Services.FloatingAccessibilityService`:
 * 1. Tracks whether an editable text field currently holds input focus across apps.
 * 2. Detects password/sensitive fields and hides the bubble automatically.
 * 3. Extracts selected text & surrounding context for App-Aware Tone and Speak-to-Edit.
 * 4. Injects AI-polished text directly at the cursor via Android 13+ (`API 33+`)
 *    `AccessibilityInputConnection` (`FLAG_INPUT_METHOD_EDITOR`), falling back cleanly
 *    to `ACTION_SET_TEXT` selection splicing or `ACTION_PASTE`.
 * 5. On-demand text-only accessibility chat context capture (`captureVisibleChatContextOnDemand`).
 */
class TypeFreeAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        try {
            val info = serviceInfo ?: AccessibilityServiceInfo()
            var updatedFlags = info.flags or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                updatedFlags = updatedFlags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
            }
            info.flags = updatedFlags
            serviceInfo = info
        } catch (_: Exception) {
        }
        TypeFreeBubbleController.setAccessibilityConnected(true)
        refreshFocusedInputState()
        TypeFreeBubbleController.syncBubbleService(this)
    }

    @Volatile
    private var lastContentChangedHandledAtMs: Long = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val bubbleEnabled = runCatching {
            TypeFreeApp.instance.repository.settings.value.bubbleEnabled
        }.getOrDefault(false)
        val nowMs = SystemClock.uptimeMillis()
        val (shouldProcess, allowMultiWindowScan) = shouldProcessAccessibilityEvent(
            eventType = event.eventType,
            bubbleEnabled = bubbleEnabled,
            nowMs = nowMs,
            lastContentChangedMs = lastContentChangedHandledAtMs
        )
        if (!shouldProcess) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            lastContentChangedHandledAtMs = nowMs
        }
        refreshFocusedInputState(allowMultiWindowScan = allowMultiWindowScan)
    }

    override fun onInterrupt() {
        // Required override
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        TypeFreeBubbleController.setAccessibilityConnected(false)
        super.onDestroy()
    }

    fun refreshFocusedInputState(allowMultiWindowScan: Boolean = true): FocusedInputSnapshot {
        val focusedNode = findFocusedEditableNode(allowMultiWindowScan = allowMultiWindowScan)
        if (focusedNode == null) {
            val empty = FocusedInputSnapshot(hasEditableFocus = false)
            TypeFreeBubbleController.updateFocusedInput(empty)
            return empty
        }

        val pkg = focusedNode.packageName?.toString().orEmpty()
        val inputType = focusedNode.inputType
        val isPassword = isPasswordNode(focusedNode, inputType)

        val actualText = readActualNodeText(focusedNode)
        val selStart = focusedNode.textSelectionStart
        val selEnd = focusedNode.textSelectionEnd
        val safeStart = minOf(selStart, selEnd)
        val safeEnd = maxOf(selStart, selEnd)

        val selected = if (
            !isPassword &&
            safeStart >= 0 &&
            safeEnd > safeStart &&
            safeEnd <= actualText.length
        ) {
            actualText.substring(safeStart, safeEnd)
        } else {
            ""
        }

        val beforeCursor = if (
            !isPassword &&
            safeStart > 0 &&
            safeStart <= actualText.length
        ) {
            actualText.substring(0, safeStart).takeLast(80)
        } else if (!isPassword) {
            actualText.takeLast(80)
        } else {
            ""
        }

        val snap = FocusedInputSnapshot(
            hasEditableFocus = true,
            isSensitivePassword = isPassword,
            packageName = pkg,
            inputType = inputType,
            selectedText = selected,
            surroundingBeforeCursor = beforeCursor
        )
        TypeFreeBubbleController.updateFocusedInput(snap)
        return snap
    }

    /**
     * Injects [polishedText] into the currently focused editable field without switching keyboards.
     * Returns `true` if directly inserted into the field, `false` if copied to clipboard as fallback.
     */
    fun insertPolishedText(polishedText: String): Boolean {
        if (polishedText.isEmpty()) return false
        val node = findFocusedEditableNode()
        if (node != null && isPasswordNode(node, node.inputType)) {
            return false
        }

        // Channel 1: Android 13+ (API 33+) AccessibilityInputConnection (exact cursor insertion!)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val aic = inputMethod?.currentInputConnection
                if (aic != null) {
                    aic.commitText(polishedText, 1, null)
                    refreshFocusedInputState()
                    return true
                }
            } catch (_: Exception) {
            }
        }

        // Channel 2: AccessibilityNodeInfo ACTION_SET_TEXT splicing at selection/cursor
        if (node != null) {
            try {
                val existing = readActualNodeText(node)
                val selStart = node.textSelectionStart
                val selEnd = node.textSelectionEnd
                val insertStart = if (selStart >= 0 && selEnd >= 0) {
                    minOf(selStart, selEnd).coerceIn(0, existing.length)
                } else {
                    existing.length
                }
                val insertEnd = if (selStart >= 0 && selEnd >= 0) {
                    maxOf(selStart, selEnd).coerceIn(insertStart, existing.length)
                } else {
                    existing.length
                }
                val merged = buildString {
                    append(existing.substring(0, insertStart))
                    append(polishedText)
                    append(existing.substring(insertEnd))
                }
                val setArgs = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        merged
                    )
                }
                if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)) {
                    val newCursor = (insertStart + polishedText.length).coerceAtMost(merged.length)
                    val selArgs = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newCursor)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newCursor)
                    }
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                    refreshFocusedInputState()
                    return true
                }
            } catch (_: Exception) {
            }
        }

        // Channel 3: Clipboard + ACTION_PASTE fallback
        copyToClipboard(polishedText)
        if (node != null) {
            try {
                if (node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                    refreshFocusedInputState()
                    return true
                }
            } catch (_: Exception) {
            }
        }
        return false
    }

    private fun findFocusedEditableNode(allowMultiWindowScan: Boolean = true): AccessibilityNodeInfo? {
        try {
            val root = rootInActiveWindow
            if (root != null) {
                val inputFocused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (inputFocused != null && isEditableTarget(inputFocused)) {
                    return inputFocused
                }
            }
            if (!allowMultiWindowScan) {
                return null
            }
            val windowList = windows
            if (windowList != null) {
                for (win in windowList) {
                    val winRoot = win.root ?: continue
                    val focused = winRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    if (focused != null && isEditableTarget(focused)) {
                        return focused
                    }
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun isEditableTarget(node: AccessibilityNodeInfo): Boolean {
        if (node.isEditable) return true
        val cls = node.className?.toString().orEmpty()
        return cls.contains("EditText", ignoreCase = true) ||
            cls.contains("AutoCompleteTextView", ignoreCase = true)
    }

    private fun isPasswordNode(node: AccessibilityNodeInfo, inputType: Int): Boolean {
        if (node.isPassword) return true
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val cls = inputType and InputType.TYPE_MASK_CLASS
        if (cls == InputType.TYPE_CLASS_TEXT) {
            if (
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            ) {
                return true
            }
        }
        if (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) {
            return true
        }
        return false
    }

    private fun readActualNodeText(node: AccessibilityNodeInfo): String {
        if (node.isShowingHintText) return ""
        return node.text?.toString().orEmpty()
    }

    private fun copyToClipboard(text: String) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            cm.setPrimaryClip(ClipData.newPlainText("TypeFree", text))
        } catch (_: Exception) {
        }
    }

    /**
     * Wall 2 Hard Circuit-Breaker: Recursively scans the active window for ANY visible password
     * node (`isPasswordNode(node, node.inputType) == true`). If even a single visible password
     * node exists anywhere on screen, all context and screenshot capture is physically aborted.
     */
    private fun hasAnyVisiblePasswordNodeInTree(
        node: AccessibilityNodeInfo?,
        depth: Int = 0
    ): Boolean {
        if (node == null || depth > 28) return false
        if (!node.isVisibleToUser) return false
        if (isPasswordNode(node, node.inputType)) return true
        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = try {
                node.getChild(i)
            } catch (_: Exception) {
                null
            }
            if (child != null && hasAnyVisiblePasswordNodeInTree(child, depth + 1)) {
                return true
            }
        }
        return false
    }

    /**
     * Strictly on-demand snapshot of visible chat/screen messages in the active window.
     * Never called from [onAccessibilityEvent]; only invoked when the user explicitly
     * taps `✍️` (`HELP_ME_WRITE`) and all privacy & package gates pass.
     */
    fun captureVisibleChatContextOnDemand(
        expectedPackage: String,
        appName: String,
        settings: AppSettings,
        isIncognitoMode: Boolean,
        isPasswordInput: Boolean,
        ignoreChatContextForTurn: Boolean,
        isFullScreenPeek: Boolean = false
    ): CapturedChatContext {
        return try {
            val root = rootInActiveWindow ?: return CapturedChatContext()
            val activePkg = root.packageName?.toString().orEmpty()
            // Wall 2: Full-screen password node circuit-breaker before reading any text
            val hasPasswordNode = hasAnyVisiblePasswordNodeInTree(root)
            val gateAllowed = ChatScreenContextExtractor.shouldAllowChatContextCapture(
                settings = settings,
                isIncognitoMode = isIncognitoMode,
                isPasswordInput = isPasswordInput,
                ignoreChatContextForTurn = ignoreChatContextForTurn,
                activeWindowPackage = activePkg,
                targetInputPackage = expectedPackage,
                hasVisiblePasswordNode = hasPasswordNode
            )
            if (!gateAllowed) {
                return CapturedChatContext()
            }

            val rootBounds = Rect()
            root.getBoundsInScreen(rootBounds)
            val dm = resources.displayMetrics
            val screenWidth = rootBounds.width().takeIf { it > 0 } ?: dm.widthPixels
            val screenHeight = rootBounds.height().takeIf { it > 0 } ?: dm.heightPixels

            val focusedNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            var inputBoxTop = -1
            if (focusedNode != null && isEditableTarget(focusedNode)) {
                val editRect = Rect()
                focusedNode.getBoundsInScreen(editRect)
                if (editRect.top > 0) {
                    inputBoxTop = editRect.top
                }
            }

            val collectedNodes = ArrayList<RawScreenTextNode>(64)
            collectVisibleTextNodes(root, collectedNodes, depth = 0)
            if (inputBoxTop <= 0) {
                val editableCandidate = collectedNodes.firstOrNull { it.isEditable && it.boundsTop > 0 }
                if (editableCandidate != null) {
                    inputBoxTop = editableCandidate.boundsTop
                }
            }
            recordInputBoxTopHint(expectedPackage, inputBoxTop)

            val maxMessages = if (isFullScreenPeek) 12 else 10
            val maxTotalChars = if (isFullScreenPeek) 1100 else 800

            ChatScreenContextExtractor.extractChatContext(
                nodes = collectedNodes,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                inputBoxTop = inputBoxTop,
                packageName = expectedPackage,
                appName = appName,
                maxMessages = maxMessages,
                maxTotalChars = maxTotalChars,
                redactPii = true,
                context = this
            )
        } catch (_: Exception) {
            CapturedChatContext()
        }
    }

    private fun collectVisibleTextNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<RawScreenTextNode>,
        depth: Int
    ) {
        if (node == null || depth > 28 || out.size >= 260) return
        if (!node.isVisibleToUser) return
        if (isPasswordNode(node, node.inputType)) return

        val editable = isEditableTarget(node)
        val clsName = node.className?.toString().orEmpty()
        val primaryText = if (!node.isShowingHintText) {
            node.text?.toString()?.trim().orEmpty()
        } else {
            ""
        }
        val descText = if (!node.isShowingHintText && primaryText.isEmpty()) {
            node.contentDescription?.toString()?.trim().orEmpty()
        } else {
            ""
        }
        val rawText = primaryText.ifEmpty { descText }

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val width = rect.width()
        val height = rect.height()
        val screenW = runCatching { resources.displayMetrics.widthPixels }.getOrDefault(1080)
        val isDescOnlyImage = primaryText.isEmpty() &&
            descText.isNotEmpty() &&
            clsName.contains("Image", ignoreCase = true)
        val isSquareEdgeAvatar = width in 24..180 &&
            height in 24..180 &&
            kotlin.math.abs(width - height) <= 24 &&
            (rect.left <= (screenW * 0.22).toInt().coerceAtLeast(180) || rect.right >= (screenW * 0.78).toInt())
        val skipAsAvatarOrNoiseImage = isDescOnlyImage &&
            (ChatScreenContextExtractor.isNoiseText(descText) || isSquareEdgeAvatar)

        if ((rawText.isNotEmpty() || editable) && width > 0 && height > 0 && !skipAsAvatarOrNoiseImage) {
            out.add(
                RawScreenTextNode(
                    text = rawText,
                    boundsTop = rect.top,
                    boundsBottom = rect.bottom,
                    boundsLeft = rect.left,
                    boundsRight = rect.right,
                    isEditable = editable,
                    isClickable = node.isClickable,
                    viewIdResourceName = node.viewIdResourceName.orEmpty(),
                    className = clsName,
                    isPassword = false,
                    isVisibleToUser = true
                )
            )
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = try {
                node.getChild(i)
            } catch (_: Exception) {
                null
            }
            if (child != null) {
                collectVisibleTextNodes(child, out, depth + 1)
            }
        }
    }

    companion object {
        const val CONTENT_CHANGED_THROTTLE_MS = 180L

        @Volatile
        var activeInstance: TypeFreeAccessibilityService? = null
            private set

        @Volatile
        private var lastKnownInputBoxTopPx: Int = -1

        @Volatile
        private var lastKnownInputBoxPackage: String = ""

        fun recordInputBoxTopHint(packageName: String, inputBoxTopPx: Int) {
            if (packageName.isBlank() || inputBoxTopPx <= 0) {
                if (packageName.isNotBlank() && packageName == lastKnownInputBoxPackage) {
                    lastKnownInputBoxTopPx = -1
                    lastKnownInputBoxPackage = ""
                }
                return
            }
            lastKnownInputBoxPackage = packageName
            lastKnownInputBoxTopPx = inputBoxTopPx
        }

        fun resolveInputBoxTopHintForPackage(expectedPackage: String): Int {
            if (expectedPackage.isBlank()) return -1
            return if (expectedPackage == lastKnownInputBoxPackage && lastKnownInputBoxTopPx > 0) {
                lastKnownInputBoxTopPx
            } else {
                -1
            }
        }

        fun clearInputBoxTopHint() {
            lastKnownInputBoxTopPx = -1
            lastKnownInputBoxPackage = ""
        }

        /**
         * Determines `(shouldProcess, allowMultiWindowScan)` for incoming accessibility events.
         * - `TYPE_WINDOW_CONTENT_CHANGED` is ignored completely when the floating bubble is disabled,
         *   throttled to `>= 180ms`, and strictly forbidden from invoking `getWindows()` multi-window IPC.
         */
        fun shouldProcessAccessibilityEvent(
            eventType: Int,
            bubbleEnabled: Boolean,
            nowMs: Long,
            lastContentChangedMs: Long
        ): Pair<Boolean, Boolean> {
            return when (eventType) {
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                    if (!bubbleEnabled) {
                        false to false
                    } else if (nowMs - lastContentChangedMs < CONTENT_CHANGED_THROTTLE_MS) {
                        false to false
                    } else {
                        true to false
                    }
                }
                AccessibilityEvent.TYPE_VIEW_FOCUSED,
                AccessibilityEvent.TYPE_VIEW_CLICKED,
                AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                AccessibilityEvent.TYPE_WINDOWS_CHANGED -> true to true
                else -> false to false
            }
        }

        @Volatile
        var debugSimulatedNodesForTest: Pair<String, List<RawScreenTextNode>>? = null

        @Volatile
        var debugSimulatedScreenshotBase64ForTest: String? = null

        fun captureChatContextIfAvailable(
            expectedPackage: String,
            appName: String,
            settings: AppSettings,
            isIncognitoMode: Boolean,
            isPasswordInput: Boolean,
            ignoreChatContextForTurn: Boolean,
            isFullScreenPeek: Boolean = false
        ): CapturedChatContext {
            val sim = debugSimulatedNodesForTest
            if (sim != null) {
                val (simWindowPkg, simNodes) = sim
                val hasPasswordNode = ChatScreenContextExtractor.hasAnyVisiblePasswordNode(simNodes)
                val gateAllowed = ChatScreenContextExtractor.shouldAllowChatContextCapture(
                    settings = settings,
                    isIncognitoMode = isIncognitoMode,
                    isPasswordInput = isPasswordInput,
                    ignoreChatContextForTurn = ignoreChatContextForTurn,
                    activeWindowPackage = simWindowPkg,
                    targetInputPackage = expectedPackage,
                    hasVisiblePasswordNode = hasPasswordNode
                )
                if (!gateAllowed) {
                    return CapturedChatContext()
                }
                val maxMessages = if (isFullScreenPeek) 12 else 10
                val maxTotalChars = if (isFullScreenPeek) 1100 else 800
                val editableTop = simNodes.firstOrNull { it.isEditable }?.boundsTop ?: -1
                val effectiveInputBoxTop = if (editableTop > 0) {
                    val cropRect = ChatScreenContextExtractor.computeChatRegionCropRect(
                        bitmapWidth = 1080,
                        bitmapHeight = 2400,
                        inputBoxTop = editableTop,
                        allowFullScreenViewport = isFullScreenPeek
                    )
                    cropRect[1] + cropRect[3]
                } else {
                    -1
                }
                val baseCtx = ChatScreenContextExtractor.extractChatContext(
                    nodes = simNodes,
                    screenWidth = 1080,
                    screenHeight = 2400,
                    inputBoxTop = effectiveInputBoxTop,
                    packageName = expectedPackage,
                    appName = appName,
                    maxMessages = maxMessages,
                    maxTotalChars = maxTotalChars,
                    redactPii = true
                )
                val simShot = debugSimulatedScreenshotBase64ForTest.orEmpty()
                val dropShot = ImagePrivacyGuard.shouldDropScreenshot(
                    chatContextSendScreenshot = settings.chatContextSendScreenshot,
                    hasHighRiskCredentials = baseCtx.hasHighRiskRedaction,
                    hasPasswordNode = hasPasswordNode,
                    isIncognito = isIncognitoMode || settings.manualIncognitoMode,
                    isBlacklistedPackage = ChatScreenContextExtractor.isSensitiveBlacklistedPackage(expectedPackage)
                )
                return if (simShot.isNotBlank() && !dropShot) {
                    baseCtx.copy(
                        screenshotJpegBase64 = simShot,
                        screenshotWidth = 720,
                        screenshotHeight = 960,
                        latestMessagePreview = baseCtx.latestMessagePreview.ifBlank { "📸 已截屏捕获聊天画面与图片" }
                    )
                } else {
                    baseCtx
                }
            }
            val instance = activeInstance ?: return CapturedChatContext()
            return instance.captureVisibleChatContextOnDemand(
                expectedPackage = expectedPackage,
                appName = appName,
                settings = settings,
                isIncognitoMode = isIncognitoMode,
                isPasswordInput = isPasswordInput,
                ignoreChatContextForTurn = ignoreChatContextForTurn,
                isFullScreenPeek = isFullScreenPeek
            )
        }
    }
}
