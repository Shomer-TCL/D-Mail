package com.shomer.email.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SentCopyPresentationTest {
    private class Owner : LifecycleOwner {
        override val lifecycle: LifecycleRegistry = LifecycleRegistry.createUnsafe(this)
        fun start() {
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        }
    }

    @Test fun uninterruptedVisitOwnsEmptyAndPopulatedResults() = runBlocking {
        val owner = Owner().also { it.start() }
        assertEquals(emptyList<String>(), loadForStartedSentCopyOwner(owner, { false }) { emptyList<String>() })
        assertEquals(listOf("fixture"), loadForStartedSentCopyOwner(owner, { false }) { listOf("fixture") })
        assertEquals(0, owner.lifecycle.observerCount)
    }

    @Test fun stoppedVisitCannotPresentAfterRestart() = runBlocking {
        for (copies in listOf(emptyList(), listOf("fixture"))) {
            val owner = Owner().also { it.start() }
            val release = CompletableDeferred<Unit>()
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                loadForStartedSentCopyOwner(owner, { false }) { release.await(); copies }
            }
            owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
            release.complete(Unit)
            assertNull(result.await())
            assertEquals(0, owner.lifecycle.observerCount)
        }
    }

    @Test fun finishingOrDestroyedOwnerCannotPresent() = runBlocking {
        val owner = Owner().also { it.start() }
        var ending = false
        val release = CompletableDeferred<Unit>()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            loadForStartedSentCopyOwner(owner, { ending }) { release.await(); listOf("fixture") }
        }
        ending = true
        release.complete(Unit)
        assertNull(result.await())
        assertNull(loadForStartedSentCopyOwner(owner, { ending }) { error("must not load after finish") })
        owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        assertNull(loadForStartedSentCopyOwner(owner, { false }) { error("must not load after destroy") })
    }
}
