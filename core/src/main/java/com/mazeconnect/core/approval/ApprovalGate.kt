package com.mazeconnect.core.approval

/**
 * What to do with an approval request while another may be on screen
 * (audit MCN2).
 *
 * The code a terminal shows is two digits. If a program on the computer
 * starts its own sudo in the background while the owner is answering theirs,
 * all it needs is for the phone to show ITS prompt when the owner types THEIR
 * code: one time in ninety the codes match, and it can keep trying. So two
 * administrator requests at once are never resolved by showing the newer one —
 * both are refused and the owner is told. One the owner already signed is past
 * the point where it could be swapped; then only the newcomer is refused.
 *
 * Unlocks are only ever ones this phone asked for, so they keep the simpler
 * rule: a computer's newer request replaces its own older one, and another
 * computer waits.
 */
object ApprovalGate {
    enum class Decision { SHOW, REFUSE_NEW, REFUSE_BOTH }

    /** The live prompt, if any: who it is from, what for, and whether it is signed. */
    data class Live(val deviceId: String, val purpose: ApprovalPurpose, val signed: Boolean)

    fun decide(current: Live?, deviceId: String, purpose: ApprovalPurpose): Decision {
        if (current == null) return Decision.SHOW
        val admin = purpose != ApprovalPurpose.UNLOCK && current.purpose != ApprovalPurpose.UNLOCK
        if (!admin) {
            return if (current.deviceId == deviceId) Decision.SHOW else Decision.REFUSE_NEW
        }
        return if (current.signed) Decision.REFUSE_NEW else Decision.REFUSE_BOTH
    }

    const val CONFLICT_REASON =
        "two administrator requests arrived at once, so both were refused — if you ran " +
            "only one command, something else on the computer asked too"
}
