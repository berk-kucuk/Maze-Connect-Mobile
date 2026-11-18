package com.mazeconnect.core

import com.mazeconnect.core.approval.ApprovalGate
import com.mazeconnect.core.approval.ApprovalGate.Decision
import com.mazeconnect.core.approval.ApprovalGate.Live
import com.mazeconnect.core.approval.ApprovalPurpose.POLKIT
import com.mazeconnect.core.approval.ApprovalPurpose.SUDO
import com.mazeconnect.core.approval.ApprovalPurpose.UNLOCK
import org.junit.Assert.assertEquals
import org.junit.Test

/** MCN2: a background sudo must not be able to swap its prompt in. */
class ApprovalGateTest {
    @Test
    fun nothingOpenShows() {
        assertEquals(Decision.SHOW, ApprovalGate.decide(null, "pc", SUDO))
    }

    @Test
    fun aSecondAdminRequestFromTheSameComputerRefusesBoth() {
        // This used to replace the owner's prompt with the newcomer.
        assertEquals(Decision.REFUSE_BOTH, ApprovalGate.decide(Live("pc", SUDO, false), "pc", SUDO))
        assertEquals(Decision.REFUSE_BOTH, ApprovalGate.decide(Live("pc", SUDO, false), "pc", POLKIT))
    }

    @Test
    fun aSecondAdminRequestFromAnotherComputerRefusesBoth() {
        assertEquals(Decision.REFUSE_BOTH, ApprovalGate.decide(Live("pc", SUDO, false), "laptop", SUDO))
    }

    @Test
    fun aSignedPromptStays() {
        assertEquals(Decision.REFUSE_NEW, ApprovalGate.decide(Live("pc", SUDO, true), "pc", SUDO))
    }

    @Test
    fun unlocksKeepTheirRule() {
        assertEquals(Decision.SHOW, ApprovalGate.decide(Live("pc", UNLOCK, false), "pc", UNLOCK))
        assertEquals(Decision.REFUSE_NEW, ApprovalGate.decide(Live("pc", UNLOCK, false), "laptop", UNLOCK))
        assertEquals(Decision.REFUSE_NEW, ApprovalGate.decide(Live("pc", SUDO, false), "laptop", UNLOCK))
    }
}
