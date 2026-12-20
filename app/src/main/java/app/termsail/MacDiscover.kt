package app.termsail

import java.io.File

/**
 * MAC discovery without manual entry. The phone's ARP table is tried first: the SSH
 * connect itself refreshes the neighbor entry, so /proc/net/arp usually knows the MAC
 * the instant we are CONNECTED. Fallback is a one-liner over the live session asking
 * the remote host for the interface that owns the connected IP.
 */
object MacDiscover {

    private val MAC_RE = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

    fun localArpMac(ip: String): String? = runCatching {
        for (line in File("/proc/net/arp").readLines().drop(1)) {
            val f = line.trim().split(Regex("\\s+"))
            if (f.size >= 4 && f[0] == ip && MAC_RE.matches(f[3])) return@runCatching f[3].uppercase()
        }
        null
    }.getOrNull()

    fun remoteCommand(ip: String): String =
        "IF=$(ip route get " + ip + " 2>/dev/null | sed -n 's/.* dev \\([^ ]*\\).*/\\1/p' | head -1); " +
            "[ -z \"\$IF\" ] && IF=$(ls /sys/class/net | grep -vE '^(lo|docker|veth|br-|virbr|tun|tap)' | head -1); " +
            "[ -n \"\$IF\" ] && cat /sys/class/net/\$IF/address"

    fun parseMac(text: String): String? {
        val m = MAC_RE.find(text) ?: return null
        return m.value.uppercase()
    }
}