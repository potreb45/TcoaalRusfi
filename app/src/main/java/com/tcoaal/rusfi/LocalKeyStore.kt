package com.tcoaal.rusfi

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

object LocalKeyStore {

    private const val KEYSTORE_FILE = "tcoaal_rusfi_signing.p12"
    private const val ALIAS = "tcoaal_rusfi"
    private val PASSWORD = charArrayOf('t', 'c', 'o', 'a', 'a', 'l', '-', 'r', 'u', 's', 'f', 'i')

    data class SigningIdentity(
        val privateKey: PrivateKey,
        val certificate: X509Certificate,
    )

    fun getExistingCertSha256(context: Context): ByteArray? {
        val file = File(context.filesDir, KEYSTORE_FILE)
        if (!file.exists()) return null
        return try {
            val ks = KeyStore.getInstance("PKCS12")
            file.inputStream().use { ks.load(it, PASSWORD) }
            val cert = ks.getCertificate(ALIAS) as? X509Certificate ?: return null
            sha256(cert.encoded)
        } catch (_: Exception) {
            null
        }
    }

    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun getOrCreate(context: Context): SigningIdentity {
        val file = File(context.filesDir, KEYSTORE_FILE)
        val ks = KeyStore.getInstance("PKCS12")
        if (file.exists()) {
            try {
                file.inputStream().use { ks.load(it, PASSWORD) }
                val key = ks.getKey(ALIAS, PASSWORD) as? PrivateKey
                val cert = ks.getCertificate(ALIAS) as? X509Certificate
                if (key != null && cert != null) {
                    return SigningIdentity(key, cert)
                }
            } catch (_: Exception) {
                file.delete()
            }
        }

        val identity = generateIdentity()

        ks.load(null, null)
        ks.setKeyEntry(ALIAS, identity.privateKey, PASSWORD, arrayOf(identity.certificate))
        file.outputStream().use { ks.store(it, PASSWORD) }
        return identity
    }

    fun generateIdentity(): SigningIdentity {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val keyPair = kpg.generateKeyPair()
        val cert = buildSelfSignedCert(keyPair.public.encoded, keyPair.private)
        return SigningIdentity(keyPair.private, cert)
    }

    private fun buildSelfSignedCert(spkiDer: ByteArray, privateKey: PrivateKey): X509Certificate {
        val serialBytes = ByteArray(8).also { SecureRandom().nextBytes(it) }
        serialBytes[0] = (serialBytes[0].toInt() and 0x7F).toByte()
        if (serialBytes[0].toInt() == 0) serialBytes[0] = 0x01
        val serial = BigInteger(1, serialBytes)

        val sigAlgId = derSeq(
            derOid(byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B)),
            byteArrayOf(0x05, 0x00)
        )

        val cnBytes = "TcoaalRusfi".toByteArray(StandardCharsets.UTF_8)
        val dn = derSeq(
            derSet(
                derSeq(
                    derOid(byteArrayOf(0x55, 0x04, 0x03)),
                    derTag(0x0C, cnBytes)
                )
            )
        )

        val validity = derSeq(
            derTag(0x17, "250101000000Z".toByteArray(StandardCharsets.US_ASCII)),
            derTag(0x17, "490101000000Z".toByteArray(StandardCharsets.US_ASCII))
        )

        val version = derTag(0xA0, derInteger(BigInteger.valueOf(2)))

        val tbs = derSeq(
            version,
            derInteger(serial),
            sigAlgId,
            dn,
            validity,
            dn,
            spkiDer
        )

        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(privateKey)
        signer.update(tbs)
        val sigBytes = signer.sign()

        val bitString = ByteArray(sigBytes.size + 1)
        bitString[0] = 0x00
        System.arraycopy(sigBytes, 0, bitString, 1, sigBytes.size)

        val certDer = derSeq(
            tbs,
            sigAlgId,
            derTag(0x03, bitString)
        )

        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        writeLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun derSeq(vararg items: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (item in items) body.write(item)
        return derTag(0x30, body.toByteArray())
    }

    private fun derSet(vararg items: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (item in items) body.write(item)
        return derTag(0x31, body.toByteArray())
    }

    private fun derOid(oidBytes: ByteArray): ByteArray = derTag(0x06, oidBytes)

    private fun derInteger(value: BigInteger): ByteArray = derTag(0x02, value.toByteArray())

    private fun writeLength(out: ByteArrayOutputStream, len: Int) {
        if (len < 0x80) {
            out.write(len)
        } else {
            val bytes = mutableListOf<Int>()
            var n = len
            while (n > 0) {
                bytes.add(0, n and 0xFF)
                n = n ushr 8
            }
            out.write(0x80 or bytes.size)
            for (b in bytes) out.write(b)
        }
    }
}
