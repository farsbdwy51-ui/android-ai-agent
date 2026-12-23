package com.example.service

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityEvent
import android.util.Log

class AndroidAgentAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "AgentAccessibility"
        private var instanceRef: AndroidAgentAccessibilityService? = null

        fun getInstance(): AndroidAgentAccessibilityService? = instanceRef
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = this
        Log.d(TAG, "AndroidAgentAccessibilityService connected successfully")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // We can capture window state changes or click events if needed
    }

    override fun onInterrupt() {
        instanceRef = null
        Log.d(TAG, "AndroidAgentAccessibilityService interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instanceRef == this) {
            instanceRef = null
        }
    }

    fun getScreenTreeDescription(): String {
        val rootNode = rootInActiveWindow ?: return "No active window content available"
        val sb = StringBuilder()
        traverseNode(rootNode, 0, sb)
        rootNode.recycle()
        val result = sb.toString()
        return if (result.length > 8000) result.substring(0, 8000) + "...(truncated)" else result
    }

    private fun traverseNode(node: AccessibilityNodeInfo, depth: Int, sb: StringBuilder) {
        val indent = "  ".repeat(depth.coerceAtMost(10))
        val className = node.className?.toString()?.substringAfterLast('.') ?: "Unknown"
        val text = node.text?.toString()?.trim() ?: ""
        val contentDesc = node.contentDescription?.toString()?.trim() ?: ""
        val viewId = node.viewIdResourceName ?: ""
        val isClickable = node.isClickable
        val isEditable = node.isEditable

        if (text.isNotEmpty() || contentDesc.isNotEmpty() || isClickable || isEditable) {
            sb.append(indent).append("[$className]")
            if (viewId.isNotEmpty()) sb.append(" id: $viewId")
            if (text.isNotEmpty()) sb.append(" text: \"$text\"")
            if (contentDesc.isNotEmpty()) sb.append(" desc: \"$contentDesc\"")
            if (isClickable) sb.append(" [clickable]")
            if (isEditable) sb.append(" [editable]")
            sb.append("\n")
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                traverseNode(child, depth + 1, sb)
                child.recycle()
            }
        }
    }

    fun performActionOnText(targetText: String, actionType: String, inputParam: String? = null): Boolean {
        val rootNode = rootInActiveWindow ?: return false
        val foundNode = findNodeByTextOrDesc(rootNode, targetText)
        val success = if (foundNode != null) {
            when (actionType) {
                "click" -> {
                    var clicked = foundNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (!clicked) {
                        var parent = foundNode.parent
                        while (parent != null && !clicked) {
                            if (parent.isClickable) {
                                clicked = parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                parent.recycle()
                                break
                            }
                            val p = parent.parent
                            parent.recycle()
                            parent = p
                        }
                    }
                    clicked
                }
                "type" -> {
                    if (foundNode.isEditable || foundNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
                        val arguments = Bundle().apply {
                            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, inputParam ?: "")
                        }
                        foundNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
                    } else {
                        false
                    }
                }
                else -> false
            }
        } else {
            false
        }
        rootNode.recycle()
        foundNode?.recycle()
        return success
    }

    private fun findNodeByTextOrDesc(node: AccessibilityNodeInfo, target: String): AccessibilityNodeInfo? {
        val text = node.text?.toString() ?: ""
        val desc = node.contentDescription?.toString() ?: ""
        if (text.contains(target, ignoreCase = true) || desc.contains(target, ignoreCase = true)) {
            if (node.isClickable || node.isEditable || node.childCount == 0) {
                return node
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                val matched = findNodeByTextOrDesc(child, target)
                if (matched != null) {
                    if (child != matched) child.recycle()
                    node.recycle()
                    return matched
                }
                child.recycle()
            }
        }
        return null
    }

    fun performScroll(direction: String): Boolean {
        val rootNode = rootInActiveWindow ?: return false
        val action = if (direction == "up") AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        val success = performScrollOnNode(rootNode, action)
        rootNode.recycle()
        return success
    }

    private fun performScrollOnNode(node: AccessibilityNodeInfo, action: Int): Boolean {
        if (node.isScrollable && node.performAction(action)) {
            return true
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                if (performScrollOnNode(child, action)) {
                    child.recycle()
                    return true
                }
                child.recycle()
            }
        }
        return false
    }

    fun goHome(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_HOME)
    }

    fun goBack(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_BACK)
    }

    fun openRecents(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_RECENTS)
    }
}
