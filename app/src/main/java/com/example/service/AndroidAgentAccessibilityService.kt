package com.example.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.nova.TouchFx

/**
 * خدمة إمكانية الوصول: عين ويد NOVA على الشاشة.
 * بتقرأ شجرة العناصر وتنفذ لمس/سحب/كتابة/فتح تطبيقات — كل ده بعد موافقة المستخدم من إعدادات النظام.
 */
class AndroidAgentAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "NovaAccessibility"
        private var instanceRef: AndroidAgentAccessibilityService? = null

        fun getInstance(): AndroidAgentAccessibilityService? = instanceRef
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = this
        Log.d(TAG, "NovaAccessibility connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // مش محتاجين نتابع الأحداث هنا؛ القراءة بتحصل وقت الطلب.
    }

    override fun onInterrupt() {
        instanceRef = null
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instanceRef == this) instanceRef = null
    }

    // ---------- قراءة الشاشة ----------

    /** وصف الشجرة مع الحدود — ده اللي بيتبعت للنموذج. */
    fun getScreenTreeForModel(maxChars: Int = 7000): String {
        val root = rootInActiveWindow ?: return "الشاشة فاضية أو مش مقروءة (مفيش نافذة نشطة)."
        val sb = StringBuilder()
        val size = screenSize()
        sb.append("أبعاد الشاشة: ").append(size.first).append("x").append(size.second).append("\n")
        try {
            walk(root, 0, sb)
        } catch (e: Exception) {
            Log.w(TAG, "walk failed", e)
        }
        try {
            root.recycle()
        } catch (_: Exception) {
        }
        val text = sb.toString()
        return if (text.length > maxChars) text.substring(0, maxChars) + "\n...(الباقي مختصر)" else text
    }

    /** الوصف القديم (متوافق مع الكود القديم). */
    fun getScreenTreeDescription(): String = getScreenTreeForModel(8000)

    private fun walk(node: AccessibilityNodeInfo, depth: Int, sb: StringBuilder) {
        val indent = "  ".repeat(depth.coerceAtMost(8))
        val cls = node.className?.toString()?.substringAfterLast('.') ?: "View"
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val bounds = Rect().also { node.getBoundsInScreen(it) }

        val interesting = text.isNotEmpty() || desc.isNotEmpty() || node.isClickable ||
            node.isEditable || node.isScrollable
        if (interesting) {
            sb.append(indent).append('[').append(cls).append(']')
            if (text.isNotEmpty()) sb.append(" text=\"").append(text.take(120)).append('"')
            if (desc.isNotEmpty()) sb.append(" desc=\"").append(desc.take(120)).append('"')
            if (node.isClickable) sb.append(" clickable")
            if (node.isEditable) sb.append(" editable")
            if (node.isScrollable) sb.append(" scrollable")
            sb.append(" bounds=[").append(bounds.left).append(',').append(bounds.top)
                .append("][").append(bounds.right).append(',').append(bounds.bottom).append(']')
            sb.append('\n')
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            walk(child, depth + 1, sb)
            try {
                child.recycle()
            } catch (_: Exception) {
            }
        }
    }

    fun screenSize(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return Pair(dm.widthPixels, dm.heightPixels)
    }

    fun foregroundPackage(): String? {
        return try {
            rootInActiveWindow?.packageName?.toString()
        } catch (e: Exception) {
            null
        }
    }

    // ---------- أفعال ----------

    fun tapAt(x: Int, y: Int): Boolean {
        return try {
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val stroke = GestureDescription.StrokeDescription(path, 0, 60)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "tapAt failed", e)
            false
        }
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 300): Boolean {
        return try {
            val path = Path().apply {
                moveTo(x1.toFloat(), y1.toFloat())
                lineTo(x2.toFloat(), y2.toFloat())
            }
            val stroke = GestureDescription.StrokeDescription(path, 0, durationMs.toLong().coerceAtLeast(50L))
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "swipe failed", e)
            false
        }
    }

    /** الضغط على عنصر بنصه أو وصفه، مع رسم مؤشر في مكانه. */
    fun tapText(target: String): Boolean {
        if (target.isBlank()) return false
        val root = rootInActiveWindow ?: return false
        val node = findByText(root, target)
        val result = if (node != null) {
            val rect = Rect().also { node.getBoundsInScreen(it) }
            TouchFx.tap(rect.exactCenterX(), rect.exactCenterY())
            var clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (!clicked) {
                var parent = node.parent
                var hops = 0
                while (parent != null && !clicked && hops < 4) {
                    if (parent.isClickable) {
                        clicked = parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        break
                    }
                    val next = parent.parent
                    parent = next
                    hops += 1
                }
            }
            if (!clicked) {
                // مفيش click على العنصر: نضغط بإحداثياته.
                clicked = tapAt(rect.centerX(), rect.centerY())
            }
            try {
                node.recycle()
            } catch (_: Exception) {
            }
            clicked
        } else {
            false
        }
        try {
            root.recycle()
        } catch (_: Exception) {
        }
        return result
    }

    /** كتابة نص في الحقل النشط (أو أول حقل إدخال ظاهر). */
    fun typeText(value: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = findEditable(root)
        var ok = false
        if (target != null) {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
            ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            try {
                target.recycle()
            } catch (_: Exception) {
            }
        }
        try {
            root.recycle()
        } catch (_: Exception) {
        }
        return ok
    }

    /** فتح تطبيق بالاسم أو باسم الحزمة. */
    fun launchApp(query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return false
        return try {
            val pm = packageManager
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val activities = pm.queryIntentActivities(main, 0)
            var exact: String? = null
            var partial: String? = null
            for (info in activities) {
                val pkg = info.activityInfo.packageName
                val label = info.loadLabel(pm).toString()
                if (pkg.equals(q, true) || label.equals(q, true)) {
                    exact = pkg
                    break
                }
                if (partial == null && (label.contains(q, true) || pkg.contains(q, true))) {
                    partial = pkg
                }
            }
            val target = exact ?: partial ?: return false
            val launch = pm.getLaunchIntentForPackage(target) ?: return false
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launch)
            true
        } catch (e: Exception) {
            Log.w(TAG, "launchApp failed", e)
            false
        }
    }

    fun openUrl(url: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "openUrl failed", e)
            false
        }
    }

    fun performScroll(direction: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val action = if (direction.equals("up", true)) {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }
        val ok = scrollNode(root, action)
        try {
            root.recycle()
        } catch (_: Exception) {
        }
        return ok
    }

    private fun scrollNode(node: AccessibilityNodeInfo, action: Int): Boolean {
        if (node.isScrollable && node.performAction(action)) return true
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val done = scrollNode(child, action)
            try {
                child.recycle()
            } catch (_: Exception) {
            }
            if (done) return true
        }
        return false
    }

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun openRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    /** متوافق مع الكود القديم. */
    fun performActionOnText(targetText: String, actionType: String, inputParam: String? = null): Boolean {
        return when (actionType) {
            "click" -> tapText(targetText)
            "type" -> typeText(inputParam ?: "")
            else -> false
        }
    }

    // ---------- بحث ----------

    private fun findByText(node: AccessibilityNodeInfo, target: String): AccessibilityNodeInfo? {
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        if (text.contains(target, ignoreCase = true) || desc.contains(target, ignoreCase = true)) {
            if (node.isClickable || node.isEditable || node.childCount == 0) return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findByText(child, target)
            if (found != null) {
                if (found !== child) {
                    try {
                        child.recycle()
                    } catch (_: Exception) {
                    }
                }
                return found
            }
            try {
                child.recycle()
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun findEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findEditable(child)
            if (found != null) {
                if (found !== child) {
                    try {
                        child.recycle()
                    } catch (_: Exception) {
                    }
                }
                return found
            }
            try {
                child.recycle()
            } catch (_: Exception) {
            }
        }
        return null
    }
}
