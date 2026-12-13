package com.openminis.app.accessibility

import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Short-lived cache mapping opaque string IDs (e.g. "a3f2") to live
 * AccessibilityNodeInfo references. AccessibilityNodeInfo has no durable
 * identity across calls — `ui dump` allocates fresh objects every time
 * the framework re-enumerates the tree, but the AI agent expects to
 * reference a node by id seconds later in `tap node a3f2`.
 *
 * Entries expire after [TTL_MS] or when [clear] is called (e.g. on
 * service destroy).
 */
class NodeRegistry {
    private data class Entry(val node: AccessibilityNodeInfo, val createdAt: Long)

    private val map = ConcurrentHashMap<String, Entry>()
    // [B2] `ui dump` and `ui find` used to allocate a fresh id for the same
    // on-screen node on every call, so find's nodeIds were never a subset of
    // dump's and `tap node <find-id>` could not be reasoned about. Reuse an
    // id while the node's fingerprint (window + view id + class + text +
    // bounds) is unchanged.
    private val byFingerprint = ConcurrentHashMap<String, String>()
    private val seq = AtomicLong(0)

    fun put(node: AccessibilityNodeInfo): String {
        evictExpired()
        val id = nextId()
        map[id] = Entry(node, System.currentTimeMillis())
        return id
    }

    /** Register [node], reusing the id of an identical node seen recently. */
    fun putReusable(node: AccessibilityNodeInfo): String {
        evictExpired()
        val fp = fingerprint(node)
        val now = System.currentTimeMillis()
        byFingerprint[fp]?.let { id ->
            val e = map[id]
            if (e != null && now - e.createdAt <= REUSE_MS) return id
            byFingerprint.remove(fp)
        }
        val id = nextId()
        map[id] = Entry(node, now)
        byFingerprint[fp] = id
        return id
    }

    fun get(id: String): AccessibilityNodeInfo? {
        val e = map[id] ?: return null
        if (System.currentTimeMillis() - e.createdAt > TTL_MS) {
            map.remove(id)
            return null
        }
        // Refresh so a stale dump-time object either reflects the current
        // tree or reports itself gone (instead of acting on an old screen).
        if (!e.node.refresh()) {
            map.remove(id)
            return null
        }
        return e.node
    }

    fun clear() {
        map.clear()
        byFingerprint.clear()
    }

    private fun fingerprint(n: AccessibilityNodeInfo): String {
        val r = android.graphics.Rect()
        n.getBoundsInScreen(r)
        return buildString {
            append(n.windowId).append('|')
            append(n.viewIdResourceName ?: "").append('|')
            append(n.className ?: "").append('|')
            append(n.text ?: "").append('|')
            append(n.contentDescription ?: "").append('|')
            append(r.left).append(',').append(r.top).append(',').append(r.right).append(',').append(r.bottom)
        }
    }

    private fun evictExpired() {
        val now = System.currentTimeMillis()
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now - e.value.createdAt > TTL_MS) it.remove()
        }
        if (byFingerprint.isNotEmpty()) {
            byFingerprint.entries.removeIf { map[it.value] == null }
        }
    }

    private fun nextId(): String {
        return java.lang.Long.toString(seq.incrementAndGet() and 0xFFFFFL, 36).padStart(4, '0')
    }

    companion object {
        const val TTL_MS = 60_000L
        /** How long a fingerprint may keep handing back its original node. */
        const val REUSE_MS = 30_000L
    }
}
