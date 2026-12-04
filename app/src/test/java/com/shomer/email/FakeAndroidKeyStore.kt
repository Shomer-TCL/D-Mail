package com.shomer.email

import android.security.keystore.KeyGenParameterSpec
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import javax.crypto.KeyGenerator
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey

/**
 * Robolectric has no Android Keystore, which EncryptedSharedPreferences (AccountStore) needs.
 * This in-memory stand-in lets the account screens open in tests. Tests only.
 */
object FakeAndroidKeyStore {
    val keys = HashMap<String, Key>()

    fun install() {
        if (Security.getProvider("AndroidKeyStore") == null) {
            Security.insertProviderAt(FakeProvider(), 1)
        }
    }

    class FakeProvider : @Suppress("DEPRECATION") Provider("AndroidKeyStore", 1.0, "test stand-in") {
        init {
            put("KeyStore.AndroidKeyStore", FakeKeyStoreSpi::class.java.name)
            put("KeyGenerator.AES", FakeAesKeyGenerator::class.java.name)
        }
    }

    class FakeKeyStoreSpi : KeyStoreSpi() {
        override fun engineGetKey(alias: String, password: CharArray?): Key? = keys[alias]
        override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String): Certificate? = null
        override fun engineGetCreationDate(alias: String): Date = Date()
        override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<out Certificate>?) {
            keys[alias] = key
        }
        override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<out Certificate>?) = throw UnsupportedOperationException()
        override fun engineSetCertificateEntry(alias: String, cert: Certificate) = throw UnsupportedOperationException()
        override fun engineDeleteEntry(alias: String) { keys.remove(alias) }
        override fun engineAliases(): Enumeration<String> = Collections.enumeration(keys.keys)
        override fun engineContainsAlias(alias: String) = keys.containsKey(alias)
        override fun engineSize() = keys.size
        override fun engineIsKeyEntry(alias: String) = keys.containsKey(alias)
        override fun engineIsCertificateEntry(alias: String) = false
        override fun engineGetCertificateAlias(cert: Certificate): String? = null
        override fun engineStore(stream: OutputStream?, password: CharArray?) {}
        override fun engineLoad(stream: InputStream?, password: CharArray?) {}
    }

    class FakeAesKeyGenerator : KeyGeneratorSpi() {
        private val real = KeyGenerator.getInstance("AES", "SunJCE")
        private var alias: String? = null

        override fun engineInit(random: SecureRandom?) = real.init(256)
        override fun engineInit(keysize: Int, random: SecureRandom?) = real.init(keysize)
        override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) {
            val spec = params as KeyGenParameterSpec
            alias = spec.keystoreAlias
            real.init(spec.keySize)
        }
        override fun engineGenerateKey(): SecretKey = real.generateKey().also { k -> alias?.let { keys[it] = k } }
    }
}
