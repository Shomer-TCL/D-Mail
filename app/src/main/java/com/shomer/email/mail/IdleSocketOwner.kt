package com.shomer.email.mail

import java.io.Closeable
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import javax.net.SocketFactory

/**
 * JavaMail uses createSocket() then applies its ordinary connect/TLS settings. Track the raw
 * transport so cancellation also interrupts implicit TLS, STARTTLS, and blocked IDLE reads.
 */
internal class IdleSocketOwner : SocketFactory(), Closeable {
    private val lock = Any()
    private val owned = mutableListOf<Socket>()
    @Volatile var closed: Boolean = false
        private set

    override fun createSocket(): Socket = synchronized(lock) {
        if (closed) throw SocketException("IDLE transport closed")
        // JavaMail may use one selected-folder connection plus a control connection.
        owned.removeAll { it.isClosed }
        if (owned.size >= 2) throw SocketException("IDLE socket limit")
        Socket().also(owned::add)
    }

    // Our pinned JavaMail implementation only uses the unconnected overload. Fail closed otherwise.
    override fun createSocket(host: String, port: Int): Socket = unsupported()
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()
    override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()
    private fun unsupported(): Nothing = throw SocketException("Unexpected IDLE socket factory request")

    override fun close() {
        val sockets = synchronized(lock) {
            if (closed) return
            closed = true
            owned.toList().also { owned.clear() }
        }
        sockets.forEach { runCatching { it.close() } }
    }
}
