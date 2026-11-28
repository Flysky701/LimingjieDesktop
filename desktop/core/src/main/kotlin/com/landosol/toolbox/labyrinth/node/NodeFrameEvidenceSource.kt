package com.landosol.toolbox.labyrinth.node

import kotlinx.serialization.Serializable

/** How this frame obtained node evidence. A memo may cache search geometry, never click proof. */
@Serializable
enum class NodeFrameEvidenceSource(val currentFrameVerified: Boolean) {
    NONE(false),
    SEARCH(true),
    TRACKED(true),
    MEMO_REVALIDATED(true),
    FINAL_BOSS_PLATFORM(true),
}
