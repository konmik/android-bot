package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.util.AppDispatchers
import android.content.Context
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.writeAtomically
import android.sun.security.x509.AlgorithmId
import android.sun.security.x509.CertificateAlgorithmId
import android.sun.security.x509.CertificateIssuerName
import android.sun.security.x509.CertificateSerialNumber
import android.sun.security.x509.CertificateSubjectName
import android.sun.security.x509.CertificateValidity
import android.sun.security.x509.CertificateVersion
import android.sun.security.x509.CertificateX509Key
import android.sun.security.x509.X500Name
import android.sun.security.x509.X509CertImpl
import android.sun.security.x509.X509CertInfo
import android.util.AtomicFile
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.util.Date
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class AdbIdentityStore(private val context: Context, private val dispatchers: AppDispatchers) {
    private val gate = Mutex()

    suspend fun load(): Result<Pair<PrivateKey, Certificate>, String> = withContext(dispatchers.io) {
        gate.withLock {
            captureResult({ it.message ?: "Could not read Android debugging identity." }) {
                val file = AtomicFile(File(context.noBackupFilesDir, "adb-identity.p12"))
                val store = KeyStore.getInstance("PKCS12")
                if (file.baseFile.exists()) file.openRead().use { store.load(it, CharArray(0)) }
                else {
                    store.load(null, CharArray(0))
                    val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
                    val name = X500Name("CN=${BuildConfig.APP_NAME}")
                    val info = X509CertInfo().apply {
                        set("version", CertificateVersion(2))
                        set("serialNumber", CertificateSerialNumber(SecureRandom().nextInt().and(Int.MAX_VALUE)))
                        set("algorithmID", CertificateAlgorithmId(AlgorithmId.get("SHA256withRSA")))
                        set("subject", CertificateSubjectName(name))
                        set("issuer", CertificateIssuerName(name))
                        set("key", CertificateX509Key(key.public))
                        set("validity", CertificateValidity(Date(System.currentTimeMillis() - 86_400_000),
                            Date(System.currentTimeMillis() + 315_360_000_000)))
                    }
                    val certificate = X509CertImpl(info).apply { sign(key.private, "SHA256withRSA") }
                    store.setKeyEntry("adb", key.private, CharArray(0), arrayOf(certificate))
                    file.writeAtomically({ it.message ?: "Could not read Android debugging identity." }) { output ->
                        store.store(output, CharArray(0))
                    }.handleFailure { return@withLock Result.Failure(it) }
                }
                (store.getKey("adb", CharArray(0)) as PrivateKey) to store.getCertificate("adb")
            }
        }
    }
}
