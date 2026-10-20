package com.beprajwal.entercom

import android.annotation.SuppressLint
import android.content.Context
import com.beprajwal.entercom.core.NodeId

/** Install identity, synchronously persisted before callers can use a new ID. */
class NodeIdStore(context: Context) {
    private val preferences = context.getSharedPreferences("entercom", Context.MODE_PRIVATE)

    fun load(): NodeId = preferences.getString("node-id", null)
        ?.let { NodeId(it.toULong(16)) }
        ?: regenerate()

    /** Used by the debug interop screen to choose a different election identity. */
    // The KTX edit helper discards commit's Boolean; durable identity needs that result.
    @SuppressLint("UseKtx")
    fun regenerate(): NodeId {
        val node = NodeId.random()
        check(preferences.edit().putString("node-id", node.toString()).commit()) {
            "Could not persist node identity"
        }
        return node
    }
}
