package app.termsail

import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.pkcs.RSAPrivateKey as Asn1Rsa
import org.bouncycastle.asn1.sec.ECPrivateKey
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.jce.ECNamedCurveTable
import org.bouncycastle.asn1.ASN1Null
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter
import org.bouncycastle.openssl.jcajce.JceOpenSSLPKCS8DecryptorProviderBuilder
import org.bouncycastle.openssl.PEMKeyPair
import org.bouncycastle.openssl.PEMParser
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.StringReader
import java.math.BigInteger
import java.security.SecureRandom

/**
 * Converts any private key the app can read into plain OpenSSH format (openssh-key-v1, cipher
 * "none"). sshj parses OpenSSH keys natively for every algorithm it supports, but its PKCS#8
 * loader throws "Unsupported Algorithm [1.3.101.112]" on Ed25519 PKCS#8 (PEM "PRIVATE KEY") files.
 * Normalizing to OpenSSH format at import time removes that whole failure class.
 */
object KeyFormat {

    private const val OID_ED25519 = "1.3.101.112"
    private const val OID_RSA = "1.2.840.113549.1.1.1"
    private const val OID_EC = "1.2.840.10045.2.1"
    private val CURVES = mapOf(
        "1.2.840.10045.3.1.7" to "nistp256",
        "1.3.132.0.34" to "nistp384",
        "1.3.132.0.35" to "nistp521"
    )

    fun isOpenSshFormat(bytes: ByteArray): Boolean {
        if (bytes.size < 15) return false
        return String(bytes, 0, 15, Charsets.ISO_8859_1) == "openssh-key-v1\u0000"
    }

    /** Returns plain OpenSSH bytes, or null when the input cannot be parsed/converted. */
    fun toOpenSshPlain(bytes: ByteArray, passphrase: String?): ByteArray? {
        return try {
            if (isOpenSshFormat(bytes)) return bytes
            val info = readPrivateKeyInfo(bytes, passphrase) ?: return null
            when (info.privateKeyAlgorithm.algorithm.id) {
                OID_ED25519 -> wrapOpenSsh(ed25519Parts(info))
                OID_RSA -> wrapOpenSsh(rsaParts(info))
                OID_EC -> wrapOpenSsh(ecdsaParts(info))
                else -> null
            }
        } catch (t: Throwable) {
            null
        }
    }

    /** Human name for the import toast: ED25519, RSA, ECDSA, or OpenSSH. */
    fun algorithmLabel(bytes: ByteArray): String {
        return try {
            if (isOpenSshFormat(bytes)) return "OpenSSH"
            val info = readPrivateKeyInfo(bytes, null) ?: return "Private key"
            when (info.privateKeyAlgorithm.algorithm.id) {
                OID_ED25519 -> "ED25519"
                OID_RSA -> "RSA"
                OID_EC -> "ECDSA"
                else -> "Private key"
            }
        } catch (t: Throwable) { "Private key" }
    }

    private fun readPrivateKeyInfo(bytes: ByteArray, passphrase: String?): PrivateKeyInfo? {
        val text = bytes.toString(Charsets.ISO_8859_1).removePrefix("\uFEFF")
        if (text.contains("-----BEGIN")) {
            val parsed = PEMParser(StringReader(text)).readObject()
            return when (parsed) {
                is PEMKeyPair -> parsed.privateKeyInfo
                is PrivateKeyInfo -> parsed
                else -> null
            }
        }
        // raw DER PKCS#8
        return try {
            PrivateKeyInfo.getInstance(ASN1Primitive.fromByteArray(bytes))
        } catch (t: Throwable) {
            null
        }
    }

    private fun innerOctets(info: PrivateKeyInfo): ByteArray =
        ASN1OctetString.getInstance(info.privateKey).octets

    private fun ed25519Parts(info: PrivateKeyInfo): KeyParts {
        val raw = innerOctets(info)
        // RFC 8410 stores the seed directly; some writers double-wrap it in an OCTET STRING.
        val seed = if (raw.size == 32) raw else raw.copyOfRange(raw.size - 32, raw.size)
        val pub: ByteArray = Ed25519PrivateKeyParameters(seed, 0)
            .generatePublicKey().let { it as Ed25519PublicKeyParameters }.encoded
        return KeyParts(
            "ssh-ed25519",
            listOf(str(pub)),
            listOf(str(pub), str(seed + pub))
        )
    }

    private fun rsaParts(info: PrivateKeyInfo): KeyParts {
        val rsa = Asn1Rsa.getInstance(ASN1Primitive.fromByteArray(innerOctets(info)))
        var p = rsa.prime1
        var q = rsa.prime2
        var iqmp = rsa.coefficient
        if (p > q) { val t = p; p = q; q = t; iqmp = q.modInverse(p) }
        return KeyParts(
            "ssh-rsa",
            listOf(mp(rsa.publicExponent), mp(rsa.modulus)),
            listOf(mp(rsa.publicExponent), mp(rsa.modulus), mp(rsa.privateExponent), mp(iqmp), mp(p), mp(q))
        )
    }

    private val CURVE_JCA = mapOf(
        "nistp256" to "secp256r1",
        "nistp384" to "secp384r1",
        "nistp521" to "secp521r1"
    )

    private fun ecdsaParts(info: PrivateKeyInfo): KeyParts {
        val curveName = CURVES[
            (info.privateKeyAlgorithm.parameters as? ASN1ObjectIdentifier)?.id
        ] ?: return KeyParts("?", emptyList(), emptyList())
        val ec = ECPrivateKey.getInstance(ASN1Primitive.fromByteArray(innerOctets(info)))
        val d = ec.key
        val pub: ByteArray = ec.publicKey?.bytes
            ?: ECNamedCurveTable.getParameterSpec(CURVE_JCA[curveName] ?: curveName).g.multiply(d).getEncoded(false)
        val type = "ecdsa-sha2-$curveName"
        return KeyParts(
            type,
            listOf(str(curveName.toByteArray(Charsets.US_ASCII)), str(pub)),
            listOf(str(curveName.toByteArray(Charsets.US_ASCII)), str(pub), mp(d))
        )
    }

    private class KeyParts(val type: String, val pubFields: List<ByteArray>, val privFields: List<ByteArray>)

    private fun wrapOpenSsh(parts: KeyParts): ByteArray {
        val pubBlob = baos { w ->
            w.write(str(parts.type.toByteArray(Charsets.US_ASCII)))
            parts.pubFields.forEach { w.write(it) }
        }
        val check = ByteArray(4).also { SecureRandom().nextBytes(it) }
        val privBlob = baos { w ->
            w.write(str(parts.type.toByteArray(Charsets.US_ASCII)))
            parts.privFields.forEach { w.write(it) }
        }
        var section = check + check + privBlob
        // OpenSSH requires 1..8 bytes of sequential padding (never zero).
        val pad = 8 - (section.size % 8)
        section += ByteArray(pad) { (it + 1).toByte() }
        return baos { w ->
            w.write("openssh-key-v1\u0000".toByteArray(Charsets.US_ASCII))
            w.write(str("none".toByteArray(Charsets.US_ASCII)))
            w.write(str("none".toByteArray(Charsets.US_ASCII)))
            w.write(str(ByteArray(0)))
            w.writeInt(1)
            w.write(str(pubBlob))
            w.write(str(section))
        }
    }

    private fun str(bytes: ByteArray): ByteArray =
        baos { it.writeInt(bytes.size); it.write(bytes) }

    private fun mp(value: BigInteger): ByteArray {
        var mag = value.toByteArray()
        if (mag.size > 1 && mag[0] == 0.toByte()) mag = mag.copyOfRange(1, mag.size)
        val out = if (mag.isNotEmpty() && mag[0].toInt() and 0x80 != 0) byteArrayOf(0) + mag else mag
        return str(out)
    }

    private inline fun baos(block: (DataOutputStream) -> Unit): ByteArray {
        val buf = ByteArrayOutputStream()
        DataOutputStream(buf).use { block(it) }
        return buf.toByteArray()
    }
}
