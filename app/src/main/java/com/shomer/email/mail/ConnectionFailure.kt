package com.shomer.email.mail

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import java.util.IdentityHashMap
import javax.mail.AuthenticationFailedException
import javax.mail.FolderNotFoundException
import javax.mail.MessagingException
import javax.net.ssl.SSLException

/** Display useful problem categories, never provider-supplied response text. */
internal enum class ConnectionFailure {
    SIGN_IN, SECURITY, NETWORK, INBOX, SERVER;

    companion object {
        fun from(error: Throwable): ConnectionFailure {
            val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            val todo = ArrayDeque<Throwable>()
            val kinds = mutableSetOf<ConnectionFailure>()
            todo.add(error)
            while (todo.isNotEmpty()) {
                val e = todo.removeFirst()
                if (!seen.add(e)) continue
                when (e) {
                    is SSLException -> kinds.add(SECURITY)
                    is AuthenticationFailedException -> kinds.add(SIGN_IN)
                    is UnknownHostException, is SocketTimeoutException, is ConnectException,
                    is NoRouteToHostException -> kinds.add(NETWORK)
                    is FolderNotFoundException -> kinds.add(INBOX)
                }
                e.cause?.let(todo::add)
                if (e is MessagingException) e.nextException?.let(todo::add)
            }
            return listOf(SECURITY, SIGN_IN, NETWORK, INBOX).firstOrNull { it in kinds } ?: SERVER
        }
    }
}
