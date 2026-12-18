package com.phoneuse.app

/** One instance per runner. The run slot serializes start and finish, the mic reads from another thread. */
class VoiceTurns {
    class Session
    private data class Turn(val owner: Session, val conversation: Long)
    @Volatile private var completed: Turn? = null

    fun start() {
        completed = null
    }

    fun finish(owner: Session?, conversation: Long?, outcome: RunOutcome, interrupted: Boolean) {
        completed = if (owner != null && conversation != null && outcome == RunOutcome.FINISHED && !interrupted) {
            Turn(owner, conversation)
        } else null
    }

    fun conversation(owner: Session): Long? = completed?.takeIf { it.owner === owner }?.conversation
}
