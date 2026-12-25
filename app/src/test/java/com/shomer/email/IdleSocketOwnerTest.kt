package com.shomer.email

import com.shomer.email.mail.IdleSocketOwner
import com.shomer.email.mail.ImapService
import com.shomer.email.mail.MailAccount
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.mail.Session
import org.junit.Assert.*
import org.junit.Test

class IdleSocketOwnerTest {
    @Test fun rawSocketOwnershipBoundsConnectionsAndCancelsEverySocket() {
        IdleSocketOwner().use { owner ->
            val first = owner.createSocket()
            val second = owner.createSocket()
            assertThrows(SocketException::class.java) { owner.createSocket() }
            owner.close()
            assertTrue(owner.closed && first.isClosed && second.isClosed)
            owner.close()
            assertThrows(SocketException::class.java) { owner.createSocket() }
        }
    }

    @Test fun renewalOrStopClosesBlockedLoopbackReadWithoutWaitingForServer() {
        val loopback = InetAddress.getLoopbackAddress()
        val pool = Executors.newSingleThreadExecutor()
        val timer = Executors.newSingleThreadScheduledExecutor()
        try {
            ServerSocket(0, 1, loopback).use { server ->
                IdleSocketOwner().use { owner ->
                    val client = owner.createSocket()
                    client.connect(java.net.InetSocketAddress(loopback, server.localPort), 2000)
                    server.accept().use {
                        val reading = CountDownLatch(1)
                        val read = pool.submit(Callable {
                            reading.countDown()
                            try { client.getInputStream().read(); false }
                            catch (_: java.io.IOException) { true }
                        })
                        assertTrue(reading.await(2, TimeUnit.SECONDS))
                        // Same owned-transport close operation used by the independent renewal timer.
                        timer.schedule({ owner.close() }, 50, TimeUnit.MILLISECONDS)
                        assertTrue(read.get(3, TimeUnit.SECONDS))
                        assertTrue(client.isClosed)
                    }
                }
            }
        } finally {
            timer.shutdownNow()
            pool.shutdownNow()
        }
    }

    @Test fun idleSharesExactTlsAndHostnameValidationWithOrdinaryImapAndNoUnownedFallback() {
        val method = ImapService::class.java.getDeclaredMethod("session", IdleSocketOwner::class.java).apply {
            isAccessible = true
        }
        for (tls in listOf(true, false)) {
            val account = MailAccount("fixture", "", "fixture@example.test", "unused",
                "imap.example.test", if (tls) 993 else 143, tls, "smtp.example.test", 465, true)
            val imap = ImapService(account)
            val ordinary = method.invoke(imap, null) as Session
            IdleSocketOwner().use { owner ->
                val idle = method.invoke(imap, owner) as Session
                for (key in listOf("mail.imap.ssl.checkserveridentity", "mail.imap.ssl.enable",
                    "mail.imap.starttls.enable", "mail.imap.starttls.required", "mail.imap.port")) {
                    assertEquals(ordinary.properties[key], idle.properties[key])
                }
                assertEquals("true", idle.properties["mail.imap.ssl.checkserveridentity"])
                assertEquals("true", idle.properties[if (tls) "mail.imap.ssl.enable" else "mail.imap.starttls.required"])
                assertSame(owner, idle.properties["mail.imap.socketFactory"])
                assertEquals("false", idle.properties["mail.imap.socketFactory.fallback"])
                assertNull(idle.properties["mail.imap.ssl.trust"])
                assertNull(idle.properties["mail.imap.ssl.socketFactory"])
            }
        }
    }
}
