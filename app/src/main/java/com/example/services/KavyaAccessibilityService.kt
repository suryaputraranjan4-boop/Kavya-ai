package com.example.services

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

class KavyaAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "KavyaAccessibility"
        private const val MIN_BROWSER_CONTENT_SCAN_INTERVAL_MS = 750L
        @Volatile
        var instance: KavyaAccessibilityService? = null
            private set
        @Volatile
        var currentForegroundPackage: String = "com.example"
            private set
    }

    private val lastBrowserContentScanAt = ConcurrentHashMap<String, Long>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.d(TAG, "Kavya Accessibility Service Connected")
        instance = this
    }

    private fun safeGetRootInActiveWindow(): AccessibilityNodeInfo? {
        return try {
            rootInActiveWindow
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query the active accessibility window (${e.javaClass.simpleName}).")
            null
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !pkg.isNullOrBlank()) {
            currentForegroundPackage = pkg
            com.example.visual.ScreenAnnotationManager.onForegroundWindowChanged(pkg)
            val browserUrl = if (isBrowserPackage(pkg)) extractBrowserUrlAndTitle().first else ""
            ScreenShareManager.updateForegroundAppContext(pkg, browserUrl)
            Log.d(TAG, "Foreground window changed: $pkg url=$browserUrl")
        } else if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            !pkg.isNullOrBlank() &&
            isBrowserPackage(pkg) &&
            ScreenShareManager.isScreenSharingActive
        ) {
            val nowMs = SystemClock.elapsedRealtime()
            val prevMs = lastBrowserContentScanAt[pkg] ?: 0L
            if (nowMs - prevMs < MIN_BROWSER_CONTENT_SCAN_INTERVAL_MS) return
            lastBrowserContentScanAt[pkg] = nowMs
            val (browserUrl, _) = extractBrowserUrlAndTitle()
            if (browserUrl.isNotBlank()) {
                ScreenShareManager.updateForegroundAppContext(pkg, browserUrl)
            }
        }
    }

    private fun isBrowserPackage(pkg: String): Boolean {
        val lower = pkg.lowercase(Locale.ROOT)
        return lower.contains("chrome") ||
            lower.contains("browser") ||
            lower.contains("edge") ||
            lower.contains("firefox") ||
            lower.contains("brave") ||
            lower.contains("opera") ||
            lower.contains("samsung.android.app.sbrowser")
    }

    /**
     * Extracts the active URL / omnibox query & page title when Chrome or a supported browser is active.
     */
    fun extractBrowserUrlAndTitle(): Pair<String, String> {
        val root = safeGetRootInActiveWindow() ?: return Pair("", "")
        val urlKeywords = listOf("url_bar", "location_bar", "omnibox", "address_bar", "search_box_text")
        var foundUrl = ""
        var foundTitle = ""

        fun scan(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 8 || (foundUrl.isNotBlank() && foundTitle.isNotBlank())) return
            val resId = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()

            if (foundUrl.isBlank() && urlKeywords.any { resId.contains(it) }) {
                val candidate = text.ifBlank { desc }
                if (candidate.isNotBlank() && !candidate.equals("Search or type URL", ignoreCase = true)) {
                    foundUrl = candidate
                }
            }
            if (foundTitle.isBlank() && (resId.contains("title") || resId.contains("tab_title"))) {
                val candidate = text.ifBlank { desc }
                if (candidate.isNotBlank()) {
                    foundTitle = candidate
                }
            }
            for (i in 0 until node.childCount) {
                scan(node.getChild(i), depth + 1)
                if (foundUrl.isNotBlank() && foundTitle.isNotBlank()) break
            }
        }
        scan(root, 0)
        return Pair(foundUrl, foundTitle)
    }

    suspend fun captureScreenBitmap(): android.graphics.Bitmap? = kotlinx.coroutines.suspendCancellableCoroutine { cont ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: android.accessibilityservice.AccessibilityService.ScreenshotResult) {
                        var hardwareBitmap: android.graphics.Bitmap? = null
                        try {
                            hardwareBitmap = android.graphics.Bitmap.wrapHardwareBuffer(
                                screenshot.hardwareBuffer,
                                screenshot.colorSpace
                            )
                            val softwareCopy = hardwareBitmap?.let { bmp ->
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bmp.config == android.graphics.Bitmap.Config.HARDWARE) {
                                    bmp.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                                } else {
                                    bmp
                                }
                            }
                            if (softwareCopy !== hardwareBitmap && hardwareBitmap != null && !hardwareBitmap.isRecycled) {
                                hardwareBitmap.recycle()
                            }
                            if (cont.isActive) {
                                cont.resumeWith(Result.success(softwareCopy))
                            } else if (softwareCopy != null && !softwareCopy.isRecycled) {
                                softwareCopy.recycle()
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed converting accessibility screenshot buffer: ${e.message}")
                            if (hardwareBitmap != null && !hardwareBitmap.isRecycled) {
                                hardwareBitmap.recycle()
                            }
                            if (cont.isActive) {
                                cont.resumeWith(Result.success(null))
                            }
                        } finally {
                            try {
                                screenshot.hardwareBuffer.close()
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) {
                            cont.resumeWith(Result.success(null))
                        }
                    }
                }
            )
        } else {
            cont.resumeWith(Result.success(null))
        }
    }

    fun getForegroundPackage(): String {
        val root = safeGetRootInActiveWindow()
        val rootPkg = root?.packageName?.toString()
        if (!rootPkg.isNullOrBlank()) {
            currentForegroundPackage = rootPkg
            return rootPkg
        }
        return currentForegroundPackage
    }

    fun safeRootPackage(): String? {
        return safeGetRootInActiveWindow()?.packageName?.toString()
    }

    fun isForegroundPackage(expectedPackage: String): Boolean {
        val current = getForegroundPackage().lowercase(Locale.ROOT)
        val expected = expectedPackage.lowercase(Locale.ROOT)

        if (current.equals(expected, ignoreCase = true) ||
            current.contains(expected, ignoreCase = true) ||
            expected.contains(current, ignoreCase = true)
        ) {
            return true
        }

        return when {
            expected.contains("youtube") && current.contains("youtube") -> true
            expected.contains("spotify") && current.contains("spotify") -> true
            expected.contains("whatsapp") && current.contains("whatsapp") -> true
            (expected.contains("chrome") || expected.contains("browser")) && (current.contains("chrome") || current.contains("browser")) -> true
            expected.contains("free fire") && (current.contains("freefire") || current.contains("dts")) -> true
            else -> false
        }
    }

    override fun onInterrupt() {
        Log.d(TAG, "Kavya Accessibility Service Interrupted")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    fun getScreenContext(): String {
        val root = safeGetRootInActiveWindow() ?: return "Cannot read screen. Root node is null (Screen off or accessibility not bound)."
        val sb = StringBuilder()
        val pkg = root.packageName ?: currentForegroundPackage
        sb.append("Active Foreground App: $pkg\n")
        sb.append("Visible UI Elements:\n")
        traverseNode(root, sb, 0, 0, 40)
        return sb.toString()
    }

    /**
     * Extracts readable summary list of detected UI elements for automation debugging.
     */
    fun getVisibleElementSummaries(): List<String> {
        val root = safeGetRootInActiveWindow() ?: return listOf("Accessibility root node is null")
        val summaries = mutableListOf<String>()
        collectElementSummaries(root, summaries, 0, 35)
        return summaries
    }

    private fun collectElementSummaries(node: AccessibilityNodeInfo?, list: MutableList<String>, depth: Int, max: Int) {
        if (node == null || list.size >= max) return
        val text = node.text?.toString()?.trim()
        val desc = node.contentDescription?.toString()?.trim()
        val resId = node.viewIdResourceName?.substringAfterLast("/")
        val className = node.className?.toString()?.substringAfterLast(".")

        if (!text.isNullOrEmpty() || !desc.isNullOrEmpty() || !resId.isNullOrEmpty() || node.isEditable) {
            val label = listOfNotNull(text, desc).filter { it.isNotBlank() }.joinToString(" | ")
            val display = if (label.isNotBlank()) label else "[$className]"
            val tags = mutableListOf<String>()
            if (node.isClickable) tags.add("clickable")
            if (node.isEditable) tags.add("editable")
            if (node.isScrollable) tags.add("scrollable")
            if (resId != null) tags.add("id:$resId")
            
            val entry = "$display (${tags.joinToString(", ")})"
            if (!list.contains(entry)) {
                list.add(entry)
            }
        }

        for (i in 0 until node.childCount) {
            if (list.size >= max) break
            collectElementSummaries(node.getChild(i), list, depth + 1, max)
        }
    }

    private fun traverseNode(node: AccessibilityNodeInfo?, sb: StringBuilder, depth: Int, count: Int, maxNodes: Int): Int {
        if (node == null || count >= maxNodes) return count
        var currentCount = count
        val text = node.text?.toString()?.trim()
        val desc = node.contentDescription?.toString()?.trim()
        val resId = node.viewIdResourceName?.substringAfterLast("/")
        val className = node.className?.toString()?.substringAfterLast(".")

        if (!text.isNullOrEmpty() || !desc.isNullOrEmpty() || !resId.isNullOrEmpty() || node.isEditable) {
            val indent = "  ".repeat(depth)
            val flags = mutableListOf<String>()
            if (node.isClickable) flags.add("[Clickable]")
            if (node.isEditable) flags.add("[Editable Input]")
            if (node.isFocused) flags.add("[Focused]")
            if (node.isScrollable) flags.add("[Scrollable]")
            if (resId != null) flags.add("[ID:$resId]")
            if (className != null && (className.contains("Button", true) || className.contains("Edit", true) || className.contains("Search", true))) {
                flags.add("[$className]")
            }

            val label = listOfNotNull(text, desc).filter { it.isNotBlank() }.joinToString(" | ")
            val displayLabel = if (label.isNotBlank()) label else "Element ($className)"
            sb.append("$indent- $displayLabel ${flags.joinToString(" ")}\n")
            currentCount++
        }

        for (i in 0 until node.childCount) {
            if (currentCount >= maxNodes) break
            currentCount = traverseNode(node.getChild(i), sb, depth + 1, currentCount, maxNodes)
        }
        return currentCount
    }

    private fun displaySizePx(): Pair<Int, Int> {
        val dm = resources?.displayMetrics
        val w = dm?.widthPixels?.takeIf { it > 0 } ?: 1080
        val h = dm?.heightPixels?.takeIf { it > 0 } ?: 1920
        return w to h
    }

    private fun isGiantBounds(b: Rect): Boolean {
        val (w, h) = displaySizePx()
        return b.width() >= (w * 0.92f).toInt() && b.height() >= (h * 0.78f).toInt()
    }

    fun findNodeRecursively(node: AccessibilityNodeInfo?, targetText: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val lowerTarget = targetText.lowercase(Locale.ROOT).trim()
        if (lowerTarget.isEmpty()) return null

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val isGiant = isGiantBounds(bounds)

        if (!isGiant && bounds.width() > 0 && bounds.height() > 0) {
            val text = node.text?.toString()?.trim()?.lowercase(Locale.ROOT) ?: ""
            val desc = node.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT) ?: ""
            val resId = node.viewIdResourceName?.substringAfterLast("/")?.lowercase(Locale.ROOT) ?: ""

            val wordPattern = Regex("\\b${Regex.escape(lowerTarget)}\\b")
            val isMatch = text == lowerTarget || desc == lowerTarget || resId == lowerTarget ||
                    wordPattern.containsMatchIn(text) || wordPattern.containsMatchIn(desc) ||
                    (lowerTarget.length >= 4 && (text.contains(lowerTarget) || desc.contains(lowerTarget)))

            if (isMatch) {
                return node
            }
        }

        for (i in 0 until node.childCount) {
            val child = findNodeRecursively(node.getChild(i), targetText)
            if (child != null) return child
        }
        return null
    }

    /**
     * Finds the primary search bar or input field dynamically on screen.
     */
    fun findSearchField(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        val rootNode = root ?: safeGetRootInActiveWindow() ?: return null

        // 1. Check currently focused input
        val focused = rootNode.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) return focused

        // 2. Scan for editable fields or nodes with search keywords
        return findFirstMatchingSearchNode(rootNode)
    }

    private fun findFirstMatchingSearchNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val resId = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""
        val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT) ?: ""
        val text = node.text?.toString()?.lowercase(Locale.ROOT) ?: ""
        val className = node.className?.toString()?.lowercase(Locale.ROOT) ?: ""

        // EXPLICIT FILTER: Never return microphone, voice search, clear query, or profile avatar as search field!
        val isForbiddenSearchControl = resId.contains("voice") || resId.contains("mic") || resId.contains("clear") ||
                desc.contains("voice") || desc.contains("mic") || desc.contains("speak") || desc.contains("clear") ||
                desc.contains("search with your voice") || text.contains("clear") || resId.contains("avatar") || resId.contains("photo")
        if (isForbiddenSearchControl) {
            for (i in 0 until node.childCount) {
                val child = findFirstMatchingSearchNode(node.getChild(i))
                if (child != null) return child
            }
            return null
        }

        val isSearchHint = text.contains("search") || text.contains("khoje") || text.contains("type url") || text.contains("find")
        val isSearchRes = resId.contains("search") || resId.contains("query") || resId.contains("input") || resId.contains("url_bar")
        val isSearchDesc = desc.contains("search") || desc.contains("find") || desc.contains("magnify")

        if (node.isEditable && (isSearchRes || isSearchDesc || isSearchHint || resId.isNotBlank())) {
            return node
        }

        if (node.isClickable && (isSearchRes || isSearchDesc || isSearchHint) && !className.contains("button") && !className.contains("imageview")) {
            return node
        }

        if (node.isEditable) {
            return node
        }

        for (i in 0 until node.childCount) {
            val child = findFirstMatchingSearchNode(node.getChild(i))
            if (child != null) return child
        }
        return null
    }

    /**
     * Identifies content results (e.g. search result links, video cards, news cards)
     * and selects by ordinal index (0 = 1st, 1 = 2nd, 2 = 3rd, -1 = last).
     */
    fun findOrdinalContentNode(root: AccessibilityNodeInfo?, ordinal: Int): AccessibilityNodeInfo? {
        val rootNode = root ?: safeGetRootInActiveWindow() ?: return null
        val rawCandidates = mutableListOf<OrdinalCandidate>()
        collectContentCandidates(rootNode, rawCandidates, 0)

        if (rawCandidates.isEmpty()) return null

        // Deduplicate overlapping candidates (e.g. parent card container and child title text)
        val deduplicated = mutableListOf<OrdinalCandidate>()
        for (cand in rawCandidates) {
            val duplicate = deduplicated.any { existing ->
                val verticalDiff = Math.abs(existing.bounds.top - cand.bounds.top)
                val horizontalDiff = Math.abs(existing.bounds.left - cand.bounds.left)
                val heightDiff = Math.abs(existing.bounds.height() - cand.bounds.height())
                // If they start at virtually the same position or one is contained in another
                (verticalDiff < 40 && horizontalDiff < 40) ||
                (cand.bounds.top >= existing.bounds.top && cand.bounds.bottom <= existing.bounds.bottom && heightDiff < 80)
            }
            if (!duplicate) {
                deduplicated.add(cand)
            }
        }

        // Sort candidates top-to-bottom so ordinal matches visual order on screen
        deduplicated.sortWith(compareBy({ it.bounds.top }, { it.bounds.left }))

        return when {
            ordinal == -1 -> deduplicated.lastOrNull()?.node
            ordinal in 0 until deduplicated.size -> deduplicated[ordinal].node
            else -> deduplicated.firstOrNull()?.node
        }
    }

    private data class OrdinalCandidate(
        val node: AccessibilityNodeInfo,
        val bounds: Rect,
        val text: String
    )

    private fun collectContentCandidates(node: AccessibilityNodeInfo?, list: MutableList<OrdinalCandidate>, depth: Int) {
        if (node == null || depth > 15 || list.size >= 25) return

        val b = Rect()
        node.getBoundsInScreen(b)

        // Ignore zero bounds, off-screen nodes, or nodes in status bar (< 80)
        if (b.width() < 40 || b.height() < 25 || b.top < 80) {
            for (i in 0 until node.childCount) {
                collectContentCandidates(node.getChild(i), list, depth + 1)
            }
            return
        }

        val isGiant = isGiantBounds(b)
        if (isGiant) {
            // Container wrapper: do not add as candidate, but inspect children
            for (i in 0 until node.childCount) {
                collectContentCandidates(node.getChild(i), list, depth + 1)
            }
            return
        }

        val resId = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""
        val text = node.text?.toString()?.trim() ?: ""
        val desc = node.contentDescription?.toString()?.trim() ?: ""
        val lowerText = text.lowercase(Locale.ROOT)
        val lowerDesc = desc.lowercase(Locale.ROOT)

        // Filter out header, search bar, back button, nav tabs, clear query, and avatar / photo icons!
        val isAvatarOrPhoto = resId.contains("avatar") || resId.contains("photo") || resId.contains("picture") ||
                resId.contains("contact_photo") || desc.contains("profile photo") || desc.contains("avatar") ||
                desc.contains("photo")

        // AD & SPONSORED FILTERING: Never select ads or promoted content as organic results!
        val isAdOrSponsored = resId.contains("ad_badge") || resId.contains("promoted_anchor") ||
                resId.contains("ad_view") || resId.contains("sponsor") || resId.contains("commercial") ||
                lowerText == "ad" || lowerDesc == "ad" || lowerText == "ad ·" || lowerDesc == "ad ·" ||
                lowerText.startsWith("ad ·") || lowerDesc.startsWith("ad ·") ||
                lowerText.startsWith("sponsored") || lowerDesc.startsWith("sponsored") ||
                lowerText.contains("विज्ञापन") || lowerDesc.contains("प्रायोजित") ||
                lowerText.contains("visit site") || lowerDesc.contains("visit site") ||
                lowerText.contains("install now") || lowerDesc.contains("install now")

        val isClearOrClose = resId.contains("clear") || resId.contains("close") ||
                resId.contains("cancel") || resId.contains("dismiss") ||
                lowerText == "clear" || lowerDesc == "clear" ||
                lowerText == "close" || lowerDesc == "close" ||
                lowerText == "x" || lowerDesc == "x" ||
                lowerText == "cancel" || lowerDesc == "cancel" ||
                lowerText == "clear query" || lowerDesc == "clear query"

        val isHeaderOrNav = resId.contains("toolbar") || resId.contains("search_box") ||
                resId.contains("search_src_text") || resId.contains("search_button") ||
                resId.contains("nav_bar") || resId.contains("bottom_nav") ||
                resId.contains("tab_layout") || resId.contains("filter_bar") ||
                resId.contains("action_bar") || resId.contains("shorts_shelf") ||
                lowerText == "search" || lowerDesc == "search" ||
                lowerText == "navigate up" || lowerDesc == "navigate up" ||
                lowerText == "voice search" || lowerDesc == "voice search" ||
                lowerText.contains("search with your voice") || lowerDesc.contains("search with your voice") ||
                lowerText == "more options" || lowerDesc == "more options" ||
                lowerText == "filter" || lowerDesc == "filter" ||
                lowerText == "subscribe" || lowerDesc == "subscribe" ||
                isAvatarOrPhoto || isAdOrSponsored || isClearOrClose

        val (_, screenH) = displaySizePx()
        val isPositionValid = b.top >= (screenH * 0.07f).toInt() && b.bottom <= (screenH * 0.90f).toInt()

        if (!isHeaderOrNav && isPositionValid) {
            val subtreeText = getSubtreeText(node)
            val lowerSubtree = subtreeText.lowercase(Locale.ROOT)
            val subtreeIsAd = lowerSubtree.contains("sponsored") || lowerSubtree.startsWith("ad ·") ||
                    lowerSubtree.startsWith("ad •") || lowerSubtree.startsWith("ad ") ||
                    lowerSubtree.contains("प्रायोजित") || lowerSubtree.contains("विज्ञापन")

            if (!subtreeIsAd) {
                val isClickableSelf = node.isClickable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                val isClickableParent = node.parent?.isClickable == true || node.parent?.actionList?.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } == true

                if ((isClickableSelf || isClickableParent) && subtreeText.length >= 3) {
                    val targetNode = if (isClickableSelf) node else (node.parent ?: node)
                    list.add(OrdinalCandidate(targetNode, b, subtreeText))
                }
            }
        }

        for (i in 0 until node.childCount) {
            collectContentCandidates(node.getChild(i), list, depth + 1)
        }
    }

    private fun getSubtreeText(node: AccessibilityNodeInfo, maxDepth: Int = 3): String {
        val sb = StringBuilder()
        fun walk(curr: AccessibilityNodeInfo?, d: Int) {
            if (curr == null || d > maxDepth) return
            val t = curr.text?.toString()?.trim()
            val cd = curr.contentDescription?.toString()?.trim()
            if (!t.isNullOrEmpty()) sb.append(t).append(" ")
            if (!cd.isNullOrEmpty() && cd != t) sb.append(cd).append(" ")
            for (i in 0 until curr.childCount) {
                walk(curr.getChild(i), d + 1)
            }
        }
        walk(node, 0)
        return sb.toString().trim()
    }

    private fun requireAuthorizedDispatch(actionName: String): Boolean {
        val authorized = com.example.orchestrator.AiAuthorityGateway.hasActiveAuthorizedDispatch()
        if (!authorized) {
            Log.w(TAG, "SECURITY BLOCK: Rejected unpermitted Accessibility execution '$actionName'. No active AI Authority permit.")
        }
        return authorized
    }

    suspend fun performAuthorizedTap(
        permit: com.example.orchestrator.ActionAuthorizationPermit,
        x: Float,
        y: Float
    ): Boolean {
        if (!com.example.orchestrator.AiAuthorityGateway.isInFlightPermitValid(permit)) {
            Log.w(TAG, "Rejected performAuthorizedTap: invalid or expired permit ${permit.permitId}")
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val path = android.graphics.Path().apply { moveTo(x, y) }
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0L, 90L))
            .build()
        return dispatchGestureAndAwait(gesture)
    }

    /**
     * Section 7: Multi-Signal Action Precision.
     * Prefers stable resourceId -> semantic description / visible text -> revalidated node bounds
     * before falling back to calibrated coordinates.
     */
    suspend fun performAuthorizedMultiSignalTap(
        permit: com.example.orchestrator.ActionAuthorizationPermit,
        selectorHint: String,
        descriptionHint: String,
        fallbackPoint: com.example.orchestrator.CalibratedPoint?
    ): Pair<Boolean, String> {
        if (!com.example.orchestrator.AiAuthorityGateway.isInFlightPermitValid(permit)) {
            return false to "Invalid or expired AI authorization permit"
        }
        val root = safeGetRootInActiveWindow()
        if (root != null) {
            // 1. Try stable resource-id / selector match first
            val bySelector = if (selectorHint.isNotBlank()) findNodeRecursively(root, selectorHint) else null
            if (bySelector != null && clickNodeAndAwait(bySelector)) {
                return true to "Clicked target via resourceId/selector '$selectorHint'"
            }
            // 2. Try semantic description / visible label match
            val byDesc = if (descriptionHint.isNotBlank()) findNodeRecursively(root, descriptionHint) else null
            if (byDesc != null && clickNodeAndAwait(byDesc)) {
                return true to "Clicked target via semantic node '$descriptionHint'"
            }
            // 3. Spatial + semantic Accessibility match around calibrated consensus point before gesture tap
            if (fallbackPoint != null) {
                val metrics = resources.displayMetrics
                val screenW = metrics.widthPixels.coerceAtLeast(1)
                val screenH = metrics.heightPixels.coerceAtLeast(1)
                val normCenter = com.example.visual.NormalizedPoint(
                    fallbackPoint.xPx / screenW.toFloat(),
                    fallbackPoint.yPx / screenH.toFloat()
                ).clamped()
                val spatiallyMatched = findBestNodeForVisionTarget(
                    targetLabel = descriptionHint.ifBlank { selectorHint },
                    predictedBox = null,
                    predictedCenter = normCenter,
                    screenWidth = screenW,
                    screenHeight = screenH
                )
                if (spatiallyMatched != null && clickNodeAndAwait(spatiallyMatched)) {
                    return true to "Clicked Accessibility node spatially+semantically matched to vision consensus (${fallbackPoint.xPx.toInt()}, ${fallbackPoint.yPx.toInt()})"
                }
            }
        }
        // 4. Fallback to calibrated screen coordinates
        if (fallbackPoint != null) {
            val ok = performAuthorizedTap(permit, fallbackPoint.xPx, fallbackPoint.yPx)
            return ok to if (ok) {
                "Tapped at calibrated coordinates (${fallbackPoint.xPx.toInt()}, ${fallbackPoint.yPx.toInt()})"
            } else {
                "Coordinate tap gesture failed"
            }
        }
        return false to "Target '$descriptionHint' not found in UI hierarchy and no calibrated coordinates provided"
    }

    suspend fun performAuthorizedLongPress(
        permit: com.example.orchestrator.ActionAuthorizationPermit,
        x: Float,
        y: Float,
        durationMs: Long = 900L
    ): Boolean {
        if (!com.example.orchestrator.AiAuthorityGateway.isInFlightPermitValid(permit)) {
            Log.w(TAG, "Rejected performAuthorizedLongPress: invalid or expired permit ${permit.permitId}")
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val path = android.graphics.Path().apply { moveTo(x, y) }
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        return dispatchGestureAndAwait(gesture)
    }

    suspend fun performAuthorizedSwipe(
        permit: com.example.orchestrator.ActionAuthorizationPermit,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 320L
    ): Boolean {
        if (!com.example.orchestrator.AiAuthorityGateway.isInFlightPermitValid(permit)) {
            Log.w(TAG, "Rejected performAuthorizedSwipe: invalid or expired permit ${permit.permitId}")
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val path = android.graphics.Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        return dispatchGestureAndAwait(gesture)
    }

    suspend fun performAuthorizedType(
        permit: com.example.orchestrator.ActionAuthorizationPermit,
        textToType: String,
        selectorHint: String = "",
        descriptionHint: String = "",
        fallbackPoint: com.example.orchestrator.CalibratedPoint? = null
    ): Boolean {
        if (!com.example.orchestrator.AiAuthorityGateway.isInFlightPermitValid(permit)) {
            Log.w(TAG, "Rejected performAuthorizedType: invalid or expired permit ${permit.permitId}")
            return false
        }
        val root = safeGetRootInActiveWindow()
        if (root != null) {
            // 1. Prefer an already-focused editable node
            val focusedEditable = findFocusedEditableNode(root)
            if (focusedEditable != null && typeInNode(focusedEditable, textToType)) {
                return true
            }

            // 2. Locate target node by selectorHint, descriptionHint, or search field heuristics
            val candidateNode = when {
                selectorHint.isNotBlank() -> findNodeRecursively(root, selectorHint)
                else -> null
            } ?: when {
                descriptionHint.isNotBlank() -> findNodeRecursively(root, descriptionHint)
                else -> null
            } ?: findSearchField(root)

            if (candidateNode != null) {
                if (typeInNode(candidateNode, textToType)) {
                    return true
                }
                // If candidateNode is a non-editable search bar trigger (e.g. YouTube search icon or Chrome search box),
                // click it to open the editable search input field, then set text on the newly focused editable node.
                if (clickNode(candidateNode)) {
                    kotlinx.coroutines.delay(260L)
                    val refreshedRoot = safeGetRootInActiveWindow()
                    if (refreshedRoot != null) {
                        val editableAfterClick = findFocusedEditableNode(refreshedRoot) ?: findSearchField(refreshedRoot)
                        if (editableAfterClick != null && typeInNode(editableAfterClick, textToType)) {
                            return true
                        }
                    }
                }
            }
        }

        // 3. Fallback: tap calibrated coordinates to focus the input field, then type into the focused editable node
        if (fallbackPoint != null && clickByCoordinates(fallbackPoint.xPx, fallbackPoint.yPx)) {
            kotlinx.coroutines.delay(280L)
            val refreshedRoot = safeGetRootInActiveWindow()
            if (refreshedRoot != null) {
                val editableAfterTap = findFocusedEditableNode(refreshedRoot) ?: findSearchField(refreshedRoot)
                if (editableAfterTap != null && typeInNode(editableAfterTap, textToType)) {
                    return true
                }
            }
        }
        return false
    }

    fun performAuthorizedGlobal(
        permit: com.example.orchestrator.ActionAuthorizationPermit,
        globalAction: Int
    ): Boolean {
        if (!com.example.orchestrator.AiAuthorityGateway.isInFlightPermitValid(permit)) {
            Log.w(TAG, "Rejected performAuthorizedGlobal: invalid or expired permit ${permit.permitId}")
            return false
        }
        return performGlobalAction(globalAction)
    }

    /**
     * Dispatches a real Android accessibility gesture and waits for the system callback.
     * A true return means onCompleted was received, not merely that dispatchGesture accepted it.
     */
    suspend fun dispatchGestureAndAwait(
        gesture: android.accessibilityservice.GestureDescription,
        timeoutMs: Long = 5000L
    ): Boolean {
        if (!requireAuthorizedDispatch("dispatchGestureAndAwait")) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
            kotlinx.coroutines.withTimeoutOrNull(timeoutMs.coerceIn(250L, 10000L)) {
                kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
                    val accepted = dispatchGesture(
                        gesture,
                        object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(
                                gestureDescription: android.accessibilityservice.GestureDescription
                            ) {
                                if (continuation.isActive) continuation.resume(true)
                            }

                            override fun onCancelled(
                                gestureDescription: android.accessibilityservice.GestureDescription
                            ) {
                                if (continuation.isActive) continuation.resume(false)
                            }
                        },
                        null
                    )
                    if (!accepted && continuation.isActive) continuation.resume(false)
                }
            } ?: false
        }
    }

    /**
     * Returns true when ACTION_CLICK is accepted or its fallback gesture completes.
     * This is dispatch acknowledgement, not proof that the app's visible state changed.
     */
    suspend fun clickNodeAndAwait(node: AccessibilityNodeInfo?): Boolean {
        if (!requireAuthorizedDispatch("clickNodeAndAwait")) return false
        return performNodeActionAndAwait(node, AccessibilityNodeInfo.ACTION_CLICK, 80L)
    }

    suspend fun longClickNodeAndAwait(node: AccessibilityNodeInfo?): Boolean {
        if (!requireAuthorizedDispatch("longClickNodeAndAwait")) return false
        return performNodeActionAndAwait(node, AccessibilityNodeInfo.ACTION_LONG_CLICK, 700L)
    }

    private suspend fun performNodeActionAndAwait(
        node: AccessibilityNodeInfo?,
        action: Int,
        fallbackDurationMs: Long
    ): Boolean {
        if (!requireAuthorizedDispatch("performNodeActionAndAwait")) return false
        if (node == null) return false
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 3) {
            val supportsAction = when (action) {
                AccessibilityNodeInfo.ACTION_CLICK ->
                    current.isClickable || current.actionList.any { it.id == action }
                AccessibilityNodeInfo.ACTION_LONG_CLICK ->
                    current.isLongClickable || current.actionList.any { it.id == action }
                else -> false
            }
            if (supportsAction && current.performAction(action)) return true

            val bounds = Rect()
            current.getBoundsInScreen(bounds)
            val isGiant = isGiantBounds(bounds)
            if (!isGiant && bounds.width() > 0 && bounds.height() > 0) {
                val path = android.graphics.Path().apply {
                    moveTo(bounds.centerX().toFloat(), bounds.centerY().toFloat())
                    lineTo(bounds.centerX().toFloat(), bounds.centerY().toFloat())
                }
                val gesture = android.accessibilityservice.GestureDescription.Builder()
                    .addStroke(
                        android.accessibilityservice.GestureDescription.StrokeDescription(
                            path, 0L, fallbackDurationMs
                        )
                    )
                    .build()
                return dispatchGestureAndAwait(gesture)
            }
            current = current.parent
            depth++
        }
        return false
    }

    fun clickByCoordinates(x: Float, y: Float): Boolean {
        if (!requireAuthorizedDispatch("clickByCoordinates")) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val path = android.graphics.Path()
            path.moveTo(x, y)
            val gesture = android.accessibilityservice.GestureDescription.Builder()
                .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 100))
                .build()
            return dispatchGesture(gesture, null, null)
        }
        return false
    }

    fun doubleClickByCoordinates(x: Float, y: Float): Boolean {
        if (!requireAuthorizedDispatch("doubleClickByCoordinates")) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val path1 = android.graphics.Path().apply { moveTo(x, y) }
            val path2 = android.graphics.Path().apply { moveTo(x, y) }
            val gesture = android.accessibilityservice.GestureDescription.Builder()
                .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path1, 0, 80))
                .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path2, 140, 80))
                .build()
            return dispatchGesture(gesture, null, null)
        }
        return false
    }

    fun longClickByCoordinates(x: Float, y: Float, durationMs: Long = 1000L): Boolean {
        if (!requireAuthorizedDispatch("longClickByCoordinates")) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val path = android.graphics.Path()
            path.moveTo(x, y)
            val gesture = android.accessibilityservice.GestureDescription.Builder()
                .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, durationMs))
                .build()
            return dispatchGesture(gesture, null, null)
        }
        return false
    }

    fun swipeGesture(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long = 300L): Boolean {
        if (!requireAuthorizedDispatch("swipeGesture")) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val path = android.graphics.Path().apply {
                moveTo(startX, startY)
                lineTo(endX, endY)
            }
            val gesture = android.accessibilityservice.GestureDescription.Builder()
                .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, durationMs))
                .build()
            return dispatchGesture(gesture, null, null)
        }
        return false
    }

    fun clickNode(node: AccessibilityNodeInfo?): Boolean {
        if (!requireAuthorizedDispatch("clickNode")) return false
        if (node == null) return false
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 3) {
            val isActionClickable = current.isClickable || current.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            if (isActionClickable) {
                val b = Rect()
                current.getBoundsInScreen(b)
                val isGiant = isGiantBounds(b)
                if (!isGiant && b.width() > 0 && b.height() > 0) {
                    val clicked = current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (clicked) return true
                    // Fallback to simulated touch gesture at node center
                    if (clickByCoordinates(b.centerX().toFloat(), b.centerY().toFloat())) {
                        return true
                    }
                }
            }
            current = current.parent
            depth++
        }
        val b = Rect()
        node.getBoundsInScreen(b)
        val isGiant = isGiantBounds(b)
        if (!isGiant && b.width() > 0 && b.height() > 0) {
            val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (clicked) return true
            return clickByCoordinates(b.centerX().toFloat(), b.centerY().toFloat())
        }
        return false
    }

    fun longClickNode(node: AccessibilityNodeInfo?): Boolean {
        if (!requireAuthorizedDispatch("longClickNode")) return false
        if (node == null) return false
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 3) {
            if (current.isLongClickable) {
                val b = Rect()
                current.getBoundsInScreen(b)
                val isGiant = isGiantBounds(b)
                if (!isGiant && b.width() > 0 && b.height() > 0) {
                    return current.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
                }
            }
            current = current.parent
            depth++
        }
        val b = Rect()
        node.getBoundsInScreen(b)
        val isGiant = isGiantBounds(b)
        return if (!isGiant && b.width() > 0 && b.height() > 0) {
            node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
        } else {
            false
        }
    }

    fun typeInNode(node: AccessibilityNodeInfo?, textToType: String): Boolean {
        if (!requireAuthorizedDispatch("typeInNode")) return false
        if (node == null) return false
        var current: AccessibilityNodeInfo? = node
        var typed = false
        while (current != null) {
            if (current.isEditable) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToType)
                }
                val setSuccess = current.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (setSuccess) {
                    typed = true
                    current.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    // Attempt IME enter if supported via AccessibilityAction (API 30+)
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        current.performAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                    }
                }
                return setSuccess
            }
            if (current.isClickable) {
                current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent
        }
        return false
    }

    fun clearNodeText(node: AccessibilityNodeInfo?): Boolean {
        if (!requireAuthorizedDispatch("clearNodeText")) return false
        if (node == null) return false
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isEditable) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                }
                return current.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
            current = current.parent
        }
        return false
    }

    fun clickNodeByText(text: String): Boolean {
        if (!requireAuthorizedDispatch("clickNodeByText")) return false
        val root = safeGetRootInActiveWindow() ?: return false
        val targetNode = findNodeRecursively(root, text) ?: return false
        return clickNode(targetNode)
    }

    fun typeInNodeByText(textToFind: String, textToType: String): Boolean {
        if (!requireAuthorizedDispatch("typeInNodeByText")) return false
        val root = safeGetRootInActiveWindow() ?: return false
        val targetNode = if (textToFind.isBlank() || textToFind.equals("search", true)) {
            findSearchField(root) ?: findNodeRecursively(root, "search")
        } else {
            findNodeRecursively(root, textToFind) ?: findSearchField(root)
        }
        return typeInNode(targetNode, textToType)
    }

    fun typeInFocusedNode(textToType: String): Boolean {
        if (!requireAuthorizedDispatch("typeInFocusedNode")) return false
        val root = safeGetRootInActiveWindow() ?: return false
        val focused = findFocusedEditableNode(root)
        return typeInNode(focused, textToType)
    }

    private fun findFocusedEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isFocused && node.isEditable) return node
        for (i in 0 until node.childCount) {
            val child = findFocusedEditableNode(node.getChild(i))
            if (child != null) return child
        }
        return null
    }

    fun clickSearchOrSubmitButton(targetNode: AccessibilityNodeInfo? = null): Boolean {
        // 1. Dispatch IME action directly on the input node or focused node
        val candidate = targetNode ?: findFocusedEditableNode(safeGetRootInActiveWindow())
        var imeDispatched = false
        if (candidate != null) {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                imeDispatched = candidate.performAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
        }

        // 2. Search for explicit search or submit button
        val root = safeGetRootInActiveWindow()
        if (root != null) {
            val searchNode = findSubmitButton(root, "Search")
                ?: findSubmitButton(root, "Go")
                ?: findSubmitButton(root, "Submit")
                ?: findSubmitButton(root, "Send")
                ?: findSubmitButton(root, "खोजें")
                ?: findSubmitButton(root, "search_go_btn")
                ?: findSubmitButton(root, "search_button")
            if (searchNode != null) {
                val clicked = clickNode(searchNode)
                if (clicked) return true
            }
        }

        return imeDispatched || candidate != null
    }

    /**
     * Performs an in-app search by finding the search bar or search button,
     * typing the query, and submitting.
     */
    suspend fun performAppSearch(query: String): Boolean {
        if (!requireAuthorizedDispatch("performAppSearch")) return false
        var root = safeGetRootInActiveWindow()
        val currentPkg = getForegroundPackage().lowercase(Locale.ROOT)
        var targetField = findSearchField(root)

        // 1. App-specific search activations
        if (currentPkg.contains("spotify") && (targetField == null || !targetField.isEditable)) {
            val spotifySearchTab = findSpotifySearchTab(root)
            if (spotifySearchTab != null) {
                clickNode(spotifySearchTab)
                kotlinx.coroutines.delay(400)
                root = safeGetRootInActiveWindow()
                targetField = findSearchField(root)
                if (targetField != null && !targetField.isFocused) {
                    clickNode(targetField)
                    kotlinx.coroutines.delay(200)
                    root = safeGetRootInActiveWindow()
                    targetField = findSearchField(root)
                }
            }
        } else if (currentPkg.contains("whatsapp") && (targetField == null || !targetField.isEditable)) {
            val waSearch = findWhatsAppSearchButton(root)
            if (waSearch != null) {
                clickNode(waSearch)
                kotlinx.coroutines.delay(350)
                root = safeGetRootInActiveWindow()
                targetField = findSearchField(root)
            }
        } else if (currentPkg.contains("youtube") && (targetField == null || !targetField.isEditable)) {
            val ytSearch = findYouTubeSearchButton(root)
            if (ytSearch != null) {
                clickNode(ytSearch)
                kotlinx.coroutines.delay(350)
                root = safeGetRootInActiveWindow()
                targetField = findSearchField(root)
            }
        }

        // 2. Generic fallback if no editable field is immediately visible
        if (targetField == null || !targetField.isEditable) {
            val searchBtn = findSearchButtonOrIcon(root)
            if (searchBtn != null) {
                clickNode(searchBtn)
                kotlinx.coroutines.delay(350)
                root = safeGetRootInActiveWindow()
                targetField = findSearchField(root)
            }
        }

        // 3. Type into the detected search field
        if (targetField != null) {
            val typed = typeInNode(targetField, query)
            if (typed) {
                kotlinx.coroutines.delay(250)
                return clickSearchOrSubmitButton(targetField)
            }
        }

        // 4. Try typing in currently focused input
        if (typeInFocusedNode(query)) {
            kotlinx.coroutines.delay(250)
            return clickSearchOrSubmitButton()
        }

        // 5. Try generic search text resolution
        if (typeInNodeByText("search", query)) {
            kotlinx.coroutines.delay(250)
            return clickSearchOrSubmitButton()
        }

        return false
    }

    fun findSpotifySearchTab(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        val root = node ?: safeGetRootInActiveWindow() ?: return null
        return findSpotifySearchTabRecursive(root)
    }

    private fun findSpotifySearchTabRecursive(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT) ?: ""
        val text = node.text?.toString()?.lowercase(Locale.ROOT) ?: ""
        val resId = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""

        val isSearchTab = (desc == "search" || desc.startsWith("search,") || text == "search" ||
                desc == "खोजें" || text == "खोजें" || resId.contains("search_tab")) &&
                !desc.contains("voice") && !resId.contains("voice")
        if (isSearchTab && (node.isClickable || node.parent?.isClickable == true)) {
            return if (node.isClickable) node else node.parent
        }
        for (i in 0 until node.childCount) {
            val child = findSpotifySearchTabRecursive(node.getChild(i))
            if (child != null) return child
        }
        return null
    }

    fun findWhatsAppSearchButton(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        val root = node ?: safeGetRootInActiveWindow() ?: return null
        return findWhatsAppSearchButtonRecursive(root)
    }

    private fun findWhatsAppSearchButtonRecursive(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT) ?: ""
        val text = node.text?.toString()?.lowercase(Locale.ROOT) ?: ""
        val resId = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""

        val isWaSearch = (resId.contains("menuitem_search") || resId.contains("action_search") ||
                resId.contains("search_button") || desc == "search" || desc == "खोजें") &&
                !desc.contains("voice") && !resId.contains("voice") && !desc.contains("clear")
        if (isWaSearch && (node.isClickable || node.parent?.isClickable == true)) {
            return if (node.isClickable) node else node.parent
        }
        for (i in 0 until node.childCount) {
            val child = findWhatsAppSearchButtonRecursive(node.getChild(i))
            if (child != null) return child
        }
        return null
    }

    fun findYouTubeSearchButton(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        val root = node ?: safeGetRootInActiveWindow() ?: return null
        return findYouTubeSearchButtonRecursive(root)
    }

    private fun findYouTubeSearchButtonRecursive(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT) ?: ""
        val text = node.text?.toString()?.lowercase(Locale.ROOT) ?: ""
        val resId = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""

        val isYtSearch = (resId.contains("menu_item_search") || resId.contains("search_button") ||
                desc.contains("search youtube") || desc == "search" || desc == "खोजें") &&
                !desc.contains("voice") && !resId.contains("voice") && !desc.contains("clear") &&
                !desc.contains("account") && !desc.contains("notification")
        if (isYtSearch && (node.isClickable || node.parent?.isClickable == true)) {
            return if (node.isClickable) node else node.parent
        }
        for (i in 0 until node.childCount) {
            val child = findYouTubeSearchButtonRecursive(node.getChild(i))
            if (child != null) return child
        }
        return null
    }

    private fun findSearchButtonOrIcon(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT) ?: ""
        val text = node.text?.toString()?.lowercase(Locale.ROOT) ?: ""
        val resId = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""

        // EXPLICIT FILTER: Do not select voice search / microphone or clear button
        val isVoiceOrClear = desc.contains("voice") || desc.contains("mic") || desc.contains("speak") ||
                resId.contains("voice") || resId.contains("mic") || desc.contains("search with your voice") ||
                desc.contains("clear") || resId.contains("clear")
        if (isVoiceOrClear) {
            for (i in 0 until node.childCount) {
                val child = findSearchButtonOrIcon(node.getChild(i))
                if (child != null) return child
            }
            return null
        }

        val isSearchHint = desc.contains("search") || desc.contains("खोजें") || desc.contains("find") ||
                text.contains("search") || text.contains("खोजें") || text.contains("find") ||
                resId.contains("search") || resId.contains("action_search") || resId.contains("menu_search") || resId.contains("btn_search")

        if (node.isClickable && isSearchHint && !node.isEditable) {
            return node
        }

        for (i in 0 until node.childCount) {
            val child = findSearchButtonOrIcon(node.getChild(i))
            if (child != null) return child
        }
        return null
    }

    fun findSubmitButton(node: AccessibilityNodeInfo?, targetText: String = "Submit"): AccessibilityNodeInfo? {
        if (node == null) return null
        val lowerTarget = targetText.lowercase(Locale.ROOT).trim()

        val text = node.text?.toString()?.trim()?.lowercase(Locale.ROOT)
        val desc = node.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT)
        val resId = node.viewIdResourceName?.substringAfterLast("/")?.lowercase(Locale.ROOT)
        val className = node.className?.toString()?.lowercase(Locale.ROOT) ?: ""

        // Filter out microphone / voice buttons from submit buttons
        val isVoice = desc?.contains("voice") == true || desc?.contains("mic") == true ||
                resId?.contains("voice") == true || resId?.contains("mic") == true ||
                desc?.contains("search with your voice") == true
        if (isVoice) {
            for (i in 0 until node.childCount) {
                val child = findSubmitButton(node.getChild(i), targetText)
                if (child != null) return child
            }
            return null
        }

        val matchesTarget = text?.contains(lowerTarget) == true || desc?.contains(lowerTarget) == true || resId?.contains(lowerTarget) == true
        
        // We want a button or imageview, not the editable text box
        if (matchesTarget && !node.isEditable) {
            // Further heuristic: usually clickable
            if (node.isClickable || className.contains("button") || className.contains("imageview")) {
                return node
            }
        }

        for (i in 0 until node.childCount) {
            val child = findSubmitButton(node.getChild(i), targetText)
            if (child != null) return child
        }
        return null
    }

    /**
     * Finds WhatsApp or messaging editable input field.
     */
    fun findWhatsAppMessageInput(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        val rootNode = root ?: safeGetRootInActiveWindow() ?: return null
        return findWhatsAppMessageInputRecursive(rootNode)
    }

    private fun findWhatsAppMessageInputRecursive(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) {
            val resId = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""
            val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT) ?: ""
            val text = node.text?.toString()?.lowercase(Locale.ROOT) ?: ""
            val isSearch = resId.contains("search") || desc.contains("search") || text.contains("search") ||
                    desc.contains("खोजें") || text.contains("खोजें") || text.startsWith("search…")

            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            val isNearTop = bounds.top > 0 && bounds.top < 450 // Search bar lives at the top header

            if (!isSearch && !isNearTop) {
                val isMsgInput = resId.contains("entry") || resId.contains("input") || resId.contains("caption") ||
                        resId.contains("message") || desc.contains("message") || text.contains("message") ||
                        desc.contains("type a message") || text.contains("type a message") ||
                        resId.contains("conversation")
                if (isMsgInput) {
                    return node
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = findWhatsAppMessageInputRecursive(node.getChild(i))
            if (child != null) return child
        }
        // Strict fallback: only return editable node if located in bottom half and not search
        if (node.isEditable) {
            val resId = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""
            val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT) ?: ""
            val text = node.text?.toString()?.lowercase(Locale.ROOT) ?: ""
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            val isSearch = resId.contains("search") || desc.contains("search") || text.contains("search")
            if (!isSearch && bounds.top > 600) {
                return node
            }
        }
        return null
    }

    /**
     * Verifies if WhatsApp is currently showing an active chat / conversation screen.
     */
    fun isWhatsAppChatScreen(root: AccessibilityNodeInfo?): Boolean {
        val rootNode = root ?: safeGetRootInActiveWindow() ?: return false
        val screenContext = getScreenContext().lowercase(Locale.ROOT)

        // If tabs like "Chats", "Updates" or "Calls" are present, we are on the main WhatsApp dashboard!
        val hasMainTabs = (screenContext.contains("chats") && screenContext.contains("updates")) ||
                (screenContext.contains("chats") && screenContext.contains("calls")) ||
                (screenContext.contains("chats") && screenContext.contains("communities"))
        if (hasMainTabs) return false

        // Check for back navigation button ("Navigate up", "Back", "वापस जाएं")
        val hasBackNav = findNodeRecursively(rootNode, "Navigate up") != null ||
                findNodeRecursively(rootNode, "Back") != null ||
                findNodeRecursively(rootNode, "वापस जाएं") != null

        // Check for message composer or in-chat call icons
        val hasComposer = findWhatsAppMessageInput(rootNode) != null
        val hasCallActions = screenContext.contains("voice call") || screenContext.contains("video call") ||
                screenContext.contains("audio call")

        return hasBackNav && (hasComposer || hasCallActions)
    }

    /**
     * Checks if WhatsApp profile photo preview popup / quick contact dialog is currently showing.
     */
    fun isWhatsAppProfileDialogVisible(root: AccessibilityNodeInfo?): Boolean {
        val rootNode = root ?: safeGetRootInActiveWindow() ?: return false
        val screenContext = getScreenContext().lowercase(Locale.ROOT)
        return (screenContext.contains("view profile") || screenContext.contains("profile photo")) &&
                (screenContext.contains("message") || screenContext.contains("audio call") || screenContext.contains("voice call"))
    }

    /**
     * Finds action button (Message or Voice Call) inside WhatsApp Quick Contact popup dialog.
     */
    fun getWhatsAppProfileDialogAction(root: AccessibilityNodeInfo?, actionType: String): AccessibilityNodeInfo? {
        val rootNode = root ?: safeGetRootInActiveWindow() ?: return null
        val target = actionType.lowercase(Locale.ROOT)
        return findWhatsAppDialogActionRecursive(rootNode, target)
    }

    private fun findWhatsAppDialogActionRecursive(node: AccessibilityNodeInfo?, target: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val resId = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""
        val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT) ?: ""
        val isMatch = if (target.contains("call") || target.contains("voice")) {
            (resId.contains("call") || desc.contains("call") || desc.contains("voice call") || desc.contains("audio call")) &&
                    !resId.contains("video") && !desc.contains("video")
        } else {
            resId.contains("message") || desc.contains("message") || resId.contains("conversation") || desc.contains("chat")
        }
        if (isMatch && (node.isClickable || node.parent?.isClickable == true)) {
            return if (node.isClickable) node else node.parent
        }
        for (i in 0 until node.childCount) {
            val child = findWhatsAppDialogActionRecursive(node.getChild(i), target)
            if (child != null) return child
        }
        return null
    }

    /**
     * Finds audio / voice call button specifically, explicitly excluding video call buttons.
     */
    fun findAudioCallButton(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        val rootNode = root ?: safeGetRootInActiveWindow() ?: return null
        return findAudioCallButtonRecursive(rootNode)
    }

    private fun findAudioCallButtonRecursive(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val resId = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""
        val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT) ?: ""
        val text = node.text?.toString()?.lowercase(Locale.ROOT) ?: ""

        val isVideo = resId.contains("video") || desc.contains("video") || text.contains("video")
        if (!isVideo) {
            val isAudioCall = resId.contains("voice_call") || resId.contains("call_btn") || resId.contains("dial") ||
                    desc == "voice call" || desc == "audio call" || desc == "call" || desc == "phone" ||
                    text == "call" || text == "voice call" || text == "audio call"
            if (isAudioCall && (node.isClickable || node.parent?.isClickable == true)) {
                return if (node.isClickable) node else node.parent
            }
        }
        for (i in 0 until node.childCount) {
            val child = findAudioCallButtonRecursive(node.getChild(i))
            if (child != null) return child
        }
        return null
    }

    fun scroll(direction: String): Boolean {
        if (!requireAuthorizedDispatch("scroll")) return false
        val root = safeGetRootInActiveWindow() ?: return false
        val isForward = direction.equals("FORWARD", true) ||
                direction.equals("DOWN", true) ||
                direction.equals("BOTTOM", true)

        // Prefer semantic Accessibility scrolling when the app exposes a scroll container.
        val scrollableNode = findScrollableNode(root)
        if (scrollableNode != null) {
            val semanticResult = if (isForward) {
                scrollableNode.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            } else {
                scrollableNode.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            }
            if (semanticResult) return true
        }

        // Real touch fallback for apps/games/webviews that do not expose a scrollable node.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val metrics = resources.displayMetrics
            val width = metrics.widthPixels.toFloat()
            val height = metrics.heightPixels.toFloat()
            val x = width * 0.5f
            val startY = if (isForward) height * 0.78f else height * 0.25f
            val endY = if (isForward) height * 0.25f else height * 0.78f
            return swipeGesture(x, startY, x, endY, 420L)
        }

        return false
    }

    private fun findScrollableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val child = findScrollableNode(node.getChild(i))
            if (child != null) return child
        }
        return null
    }

    fun takeScreenshot(): Boolean {
        if (!requireAuthorizedDispatch("takeScreenshot")) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        } else {
            false
        }
    }

    fun performGlobal(action: Int): Boolean {
        if (!requireAuthorizedDispatch("performGlobal")) return false
        return performGlobalAction(action)
    }

    data class InteractiveElement(
        val text: String,
        val contentDescription: String,
        val viewIdResourceName: String,
        val className: String,
        val bounds: Rect,
        val isClickable: Boolean,
        val isEditable: Boolean,
        val isScrollable: Boolean,
        val isEnabled: Boolean = true,
        val isVisibleToUser: Boolean = true
    )

    fun extractInteractiveElements(): List<InteractiveElement> {
        val root = safeGetRootInActiveWindow() ?: return emptyList()
        val result = mutableListOf<InteractiveElement>()
        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || result.size >= 220 || depth > 18) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val txt = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.trim().orEmpty()
            val cls = node.className?.toString()?.trim().orEmpty()
            val clickable = node.isClickable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            val editable = node.isEditable
            val scrollable = node.isScrollable
            val visible = node.isVisibleToUser
            val enabled = node.isEnabled
            if (rect.width() > 0 && rect.height() > 0 && (txt.isNotEmpty() || desc.isNotEmpty() || viewId.isNotEmpty() || clickable || editable || scrollable)) {
                result.add(
                    InteractiveElement(
                        text = txt,
                        contentDescription = desc,
                        viewIdResourceName = viewId,
                        className = cls,
                        bounds = rect,
                        isClickable = clickable,
                        isEditable = editable,
                        isScrollable = scrollable,
                        isEnabled = enabled,
                        isVisibleToUser = visible
                    )
                )
            }
            for (i in 0 until node.childCount) {
                if (result.size >= 220) break
                traverse(node.getChild(i), depth + 1)
            }
        }
        traverse(root, 0)
        return result
    }

    fun extractAnalyzedNodes(maxNodes: Int = 220): List<com.example.agent.AnalyzedNode> {
        val root = safeGetRootInActiveWindow() ?: return emptyList()
        val result = mutableListOf<com.example.agent.AnalyzedNode>()
        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || result.size >= maxNodes || depth > 18) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val txt = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.trim().orEmpty()
            val cls = node.className?.toString()?.trim().orEmpty()
            val clickable = node.isClickable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
            val editable = node.isEditable
            val scrollable = node.isScrollable
            if (rect.width() > 0 && rect.height() > 0 && (txt.isNotEmpty() || desc.isNotEmpty() || viewId.isNotEmpty() || clickable || editable || scrollable)) {
                result.add(
                    com.example.agent.AnalyzedNode(
                        node = node,
                        text = txt,
                        contentDescription = desc,
                        resourceId = viewId,
                        className = cls,
                        bounds = rect,
                        isClickable = clickable,
                        isEditable = editable,
                        isScrollable = scrollable
                    )
                )
            }
            for (i in 0 until node.childCount) {
                if (result.size >= maxNodes) break
                traverse(node.getChild(i), depth + 1)
            }
        }
        traverse(root, 0)
        return result
    }

    /**
     * Matches normalized vision consensus coordinates/boxes + target label against live Android Accessibility nodes.
     */
    fun findBestNodeForVisionTarget(
        targetLabel: String,
        predictedBox: com.example.visual.NormalizedBox?,
        predictedCenter: com.example.visual.NormalizedPoint?,
        screenWidth: Int,
        screenHeight: Int
    ): AccessibilityNodeInfo? {
        val analyzed = extractAnalyzedNodes()
        if (analyzed.isEmpty()) return null
        val match = com.example.visual.VisionConsensusEngine.matchAccessibilityTarget(
            nodes = analyzed,
            targetLabel = targetLabel,
            predictedBox = predictedBox,
            predictedCenter = predictedCenter,
            screenWidth = screenWidth,
            screenHeight = screenHeight
        )
        if (!match.matched || match.matchedBounds == null) return null
        return analyzed.firstOrNull { it.bounds == match.matchedBounds }?.node
    }
}

