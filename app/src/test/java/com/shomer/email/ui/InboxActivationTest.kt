package com.shomer.email.ui

import org.junit.Assert.*
import org.junit.Test

class InboxActivationTest {
    private data class Mail(val account: String, val folder: String, val epoch: Long, val uid: Long)
    private fun mail(uid: Long) = Mail("local", "INBOX", 41, uid)
    private fun action(head: Long, members: List<Long> = emptyList(),
                       scope: InboxActivationScope = InboxActivationScope.MAILBOX, marked: Boolean = false) =
        InboxAction(mail(head), members.map(::mail), scope, marked)

    @Test fun sameOldestKeyDoesNotAuthorizeChangedHeadOrConversationScope() {
        val tokens = InboxActivationTokens<Mail, InboxAction<Mail>>()
        val oldest = mail(1)
        val first = tokens.publish(listOf(oldest to action(5, listOf(5, 2, 1)))).single()
        val changedMemberSameHead = tokens.publish(listOf(oldest to action(5, listOf(5, 3, 1)))).single()
        val newHead = tokens.publish(listOf(oldest to action(6, listOf(6, 3, 1)))).single()
        assertNotEquals(first, changedMemberSameHead)
        assertNotEquals(changedMemberSameHead, newHead)
    }

    @Test fun unchangedActionSurvivesPositionalReorder() {
        val tokens = InboxActivationTokens<Mail, InboxAction<Mail>>()
        val a = mail(1) to action(1)
        val b = mail(2) to action(2)
        val original = tokens.publish(listOf(a, b))
        assertEquals(original.reversed(), tokens.publish(listOf(b, a)))
    }

    @Test fun removedAndReappearingOrTemporarilyChangedRowsCannotReviveAnOldPress() {
        val tokens = InboxActivationTokens<Mail, InboxAction<Mail>>()
        val row = mail(1) to action(1)
        val original = tokens.publish(listOf(row)).single()
        tokens.publish(emptyList())
        val returned = tokens.publish(listOf(row)).single()
        tokens.publish(listOf(mail(1) to action(5, listOf(5, 1))))
        val reverted = tokens.publish(listOf(row)).single()
        assertNotEquals(original, returned)
        assertNotEquals(returned, reverted)
    }

    @Test fun accountFolderAndGenerationArePartOfTheExactKey() {
        val tokens = InboxActivationTokens<Mail, InboxAction<Mail>>()
        val initial = mail(1)
        val rows = listOf(initial, initial.copy(account = "other"), initial.copy(folder = "Archive"),
            initial.copy(epoch = 42L)).map { it to InboxAction(it, emptyList(), InboxActivationScope.MAILBOX, false) }
        assertEquals(4, tokens.publish(rows).toSet().size)
    }

    @Test fun selectionAndPanelChangesInvalidateThePendingAction() {
        val tokens = InboxActivationTokens<Mail, InboxAction<Mail>>()
        val normal = tokens.publish(listOf(mail(1) to action(1))).single()
        val selected = tokens.publish(listOf(mail(1) to action(1, scope = InboxActivationScope.SELECTION))).single()
        val marked = tokens.publish(listOf(mail(1) to action(1, scope = InboxActivationScope.SELECTION, marked = true))).single()
        assertNotEquals(normal, selected)
        assertNotEquals(selected, marked)
    }

    @Test fun ambiguousKeysAreUnactionableAndRetireThePreviousToken() {
        val tokens = InboxActivationTokens<Mail, InboxAction<Mail>>()
        val row = mail(1) to action(1)
        val original = tokens.publish(listOf(row)).single()
        assertEquals(listOf(null, null), tokens.publish(listOf(row, row)))
        assertNotEquals(original, tokens.publish(listOf(row)).single())
    }
}
