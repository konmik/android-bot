package com.zoffl.mybot.device

import android.content.Context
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

internal class AdbIdentityStore(private val context: Context) {
    @Synchronized
    fun load(): Pair<PrivateKey, Certificate> {
        val file = AtomicFile(File(context.noBackupFilesDir, "adb-identity.p12"))
        val store = KeyStore.getInstance("PKCS12")
        if (file.baseFile.exists()) file.openRead().use { store.load(it, CharArray(0)) }
        else {
            store.load(null, CharArray(0))
            val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val name = X500Name("CN=MyBot")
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
            val output = file.startWrite()
            try { store.store(output, CharArray(0)); file.finishWrite(output) }
            catch (error: Throwable) { file.failWrite(output); throw error }
        }
        return (store.getKey("adb", CharArray(0)) as PrivateKey) to store.getCertificate("adb")
    }
}
