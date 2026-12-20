package com.shomer.email.attach

import com.shomer.email.ui.ReaderAttachmentAction
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ReaderAttachmentActionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun anotherOpenOrSaveCannotStartWhileTheOriginalIsPending() {
        val gate = ReaderAttachmentAction()
        val request = gate.begin()!!
        assertTrue(gate.busy)
        assertNull(gate.begin())

        // Focus belongs to the action dialog until it is dismissed.
        gate.windowLost()
        assertFalse(gate.claimForeground(request, false))
        assertTrue(gate.claimForeground(request, true))
        assertTrue(gate.mayDeliver(request, true))
        assertNull(gate.begin())

        gate.finish(request)
        val next = gate.begin()!!
        gate.finish(request) // Late completion cannot clear a new action.
        assertTrue(gate.claimForeground(next, true))
        assertFalse(gate.mayDeliver(request, true))
        assertTrue(gate.mayDeliver(next, true))
    }

    @Test fun attachmentCompletionCannotOpenAfterWindowLossEvenOnReturn() {
        val gate = ReaderAttachmentAction()
        val request = gate.begin()!!
        assertTrue(gate.claimForeground(request, true))
        gate.windowLost()
        assertFalse(gate.mayDeliver(request, false))
        assertFalse(gate.mayDeliver(request, true))
        assertFalse(gate.claimForeground(request, true))
        assertNull(gate.begin()) // Wait for the invalidated transfer to finish.
        gate.finish(request)
        assertNotNull(gate.begin())
    }

    @Test fun leavingDuringDialogDismissalCannotStartAHiddenRequest() {
        val gate = ReaderAttachmentAction()
        val request = gate.begin()!!
        gate.pause()
        assertTrue(gate.invalidated(request))
        assertFalse(gate.claimForeground(request, true))
        assertFalse(gate.mayDeliver(request, true))
    }

    @Test fun legacySaveAllocatesAUniqueFilenameWithoutReplacingExistingBytes() {
        val existing = File(temp.root, "report.pdf").apply { writeText("first download") }
        val another = AttachmentOps.reserveDownloadName(temp.root, "report.pdf")!!
        assertEquals("report (1).pdf", another.name)
        another.writeText("new download")
        assertEquals("first download", existing.readText())
        assertEquals("new download", another.readText())
        assertEquals("report (2).pdf", AttachmentOps.reserveDownloadName(temp.root, "report.pdf")!!.name)
    }
}
