package app.termsail

import android.util.Log
import net.schmizz.sshj.Config
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.common.SecurityUtils

/**
 * SSHJ crypto wiring for Android.
 *
 * Android already ships a JCA provider named "BC" (a trimmed Bouncy Castle, 105 services on
 * Android 14) and the JCA refuses a second provider with the same name, so the Bouncy Castle
 * bundled in this APK never installs. SSHJ by default registers "BC" itself and then pins every
 * single JCA lookup to it, which on Android means the trimmed provider that has no X25519, no
 * EC/ECDH, no Ed25519 and no RSA-SHA2. That is where
 * "[Protocol error: no such algorithm: X25519 for provider BC]" comes from.
 *
 * Two parts, both measured on the target device:
 *  1. install() stops SSHJ from pinning, so each lookup resolves against whichever installed
 *     provider can serve it. AndroidOpenSSL (Conscrypt) then supplies X25519, XDH, Ed25519,
 *     EC/ECDH and RSA-SHA2, and the platform BC still covers diffie-hellman-group algorithms.
 *  2. newConfig() drops algorithm entries the device actually cannot execute, so a device
 *     without X25519 negotiates ecdh/diffie-hellman instead of dying mid handshake. SSHJ's
 *     own factories report this: Curve25519SHA256.Factory.create() and the ECDHPxxxSHAxxx
 *     factories throw when the JCA call inside them fails.
 */
object SshCrypto {

    private const val TAG = "TermSailCrypto"

    @Volatile
    private var reported = false

    /** Call once, before any SSHClient is built. */
    fun install() {
        SecurityUtils.setRegisterBouncyCastle(false)
    }

    fun newConfig(): Config {
        val cfg = DefaultConfig()

        val droppedKex = mutableListOf<String>()
        val kex = cfg.keyExchangeFactories.filter { f ->
            val usable = runCatching { f.create() }.isSuccess
            if (!usable) droppedKex += f.name
            usable
        }
        if (kex.isNotEmpty()) {
            cfg.keyExchangeFactories = kex
        }

        val droppedKeys = mutableListOf<String>()
        val keyAlgorithms = cfg.keyAlgorithms.filter { f ->
            val usable = jcaReady(f.name)
            if (!usable) droppedKeys += f.name
            usable
        }
        if (keyAlgorithms.isNotEmpty()) {
            cfg.keyAlgorithms = keyAlgorithms
        }

        if (!reported) {
            reported = true
            Log.i(
                TAG,
                "provider pinned to " + SecurityUtils.getSecurityProvider()
                    + ", BC registered = " + SecurityUtils.isBouncyCastleRegistered()
            )
            if (droppedKex.isNotEmpty()) {
                Log.w(TAG, "key exchange unusable on this device, dropped: " + droppedKex.joinToString())
            }
            if (droppedKeys.isNotEmpty()) {
                Log.w(TAG, "host key algorithms unusable on this device, dropped: " + droppedKeys.joinToString())
            }
            Log.i(TAG, "offering " + droppedKex.size + "/" + (droppedKex.size + kex.size) + " kex, "
                + "host key algorithms " + keyAlgorithms.joinToString(",") { it.name })
        }

        return cfg
    }

    /**
     * Host key algorithms are not self reporting: their factories build lazily, so
     * create() succeeds even when the signature algorithm is missing. Check the JCA
     * directly instead. Names matched here are the ones SSHJ advertises.
     */
    private fun jcaReady(name: String): Boolean {
        val n = name.lowercase()
        return when {
            n.contains("ed25519") -> sig("Ed25519") || sig("EdDSA")
            n.contains("ed448") -> sig("Ed448") || sig("EdDSA")
            n.startsWith("ecdsa-sha2-nistp256") -> keyFactory("EC") && sig("SHA256withECDSA")
            n.startsWith("ecdsa-sha2-nistp384") -> keyFactory("EC") && sig("SHA384withECDSA")
            n.startsWith("ecdsa-sha2-nistp521") -> keyFactory("EC") && sig("SHA512withECDSA")
            n.contains("rsa-sha2-256") -> sig("SHA256withRSA")
            n.contains("rsa-sha2-512") -> sig("SHA512withRSA")
            n == "ssh-rsa" -> sig("SHA1withRSA")
            else -> true
        }
    }

    private fun sig(name: String) = runCatching { SecurityUtils.getSignature(name) }.isSuccess

    private fun keyFactory(name: String) = runCatching { SecurityUtils.getKeyFactory(name) }.isSuccess
}
