package app.termsail

import android.content.Context
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface

/** Wake-on-LAN magic packets, Moonlight/Termux-style: limited broadcast plus the
 *  wlan0 subnet broadcast so home APs that forward directed broadcasts also wake. */
object Wol {

    fun parseMac(mac: String): ByteArray? {
        val hex = mac.replace(Regex("[^0-9A-Fa-f]"), "")
        if (hex.length != 12) return null
        return ByteArray(6) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun sendWol(ctx: Context, mac: String): String {
        val target = parseMac(mac) ?: return "invalid MAC: $mac"
        val packet = ByteArray(6 + 16 * 6).also { p ->
            for (i in 0 until 6) p[i] = 0xFF.toByte()
            for (copy in 0 until 16) for (i in 0 until 6) p[6 + copy * 6 + i] = target[i]
        }
        val addrs = ArrayList<InetAddress>()
        addrs.add(InetAddress.getByName("255.255.255.255"))
        runCatching {
            val nif = NetworkInterface.getByName("wlan0") ?: return@runCatching
            for (addr in nif.inetAddresses) {
                if (addr.isSiteLocalAddress) {
                    val b = addr.address
                    addrs.add(InetAddress.getByAddress(byteArrayOf(b[0], b[1], b[2], -1)))
                    break
                }
            }
        }
        var sent = 0
        runCatching {
            DatagramSocket().use { s ->
                s.broadcast = true
                for (a in addrs) {
                    runCatching { s.send(DatagramPacket(packet, packet.size, a, 9)); sent++ }
                        .onFailure { Log.w("TermSail", "wol send to $a failed", it) }
                }
            }
        }.onFailure { Log.w("TermSail", "wol socket failed", it) }
        Log.i("TermSail", "wol sent=$sent targets=${addrs.size}")
        return if (sent > 0) "magic packet sent to ${addrs.size} broadcast address(es)" else "send failed"
    }
}
