package com.lttbdd.socialagent.data.source

import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns

/**
 * Chống SSRF khi đọc bài từ URL (Issue #58): chỉ cho tải trang ở địa chỉ Internet công khai.
 *
 * Chặn loopback, mạng LAN, link-local (gồm `169.254.169.254`), CGNAT `100.64.0.0/10`, IPv6 ULA `fc00::/7`,
 * multicast, các dải dành riêng/tài liệu và các tên miền nội bộ như `localhost`, `*.local`.
 * Địa chỉ IPv6 có nhúng IPv4 (IPv4-mapped, NAT64 `64:ff9b::/96`, 6to4 `2002::/16`) được xét theo IPv4 bên trong.
 *
 * Các hàm đều thuần: không phân giải DNS, không mở kết nối.
 */
object PublicAddressPolicy {

    /**
     * `true` nếu [host] (host của [okhttp3.HttpUrl]) chắc chắn không phải địa chỉ công khai:
     * tên miền nội bộ, IP literal thuộc dải bị chặn, hoặc IPv4 viết dạng số không chuẩn (`2130706433`, `127.1`, `0x7f.1`).
     * Tên miền thường trả `false`; địa chỉ thật sau khi phân giải do [PublicOnlyDns] kiểm tra.
     *
     * Bắt buộc gọi cho URL đầu vào và mỗi bước chuyển hướng: OkHttp kết nối thẳng tới host dạng IP
     * (kể cả dạng số như `2130706433`) mà không đi qua [okhttp3.Dns].
     */
    fun isBlockedHost(host: String): Boolean {
        val name = host.lowercase().removePrefix("[").removeSuffix("]").trimEnd('.')
        if (name.isEmpty()) return true
        if (name == LOCALHOST || BLOCKED_SUFFIXES.any { name.endsWith(it) }) return true
        if (':' in name) return ipv6Literal(name)?.let { !isPublicAddress(it) } ?: true
        parseDottedQuad(name)?.let { return !isPublicAddress(InetAddress.getByAddress(it)) }
        // Nhãn cuối là số (hoặc 0x...) mà không phải IPv4 chuẩn: dạng IP viết tắt/bát phân/thập lục phân.
        val lastLabel = name.substringAfterLast('.')
        return lastLabel.all { it.isDigit() } || lastLabel.startsWith("0x")
    }

    /** `true` nếu [address] là địa chỉ Internet công khai, được phép kết nối. */
    fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) {
            return false
        }
        val bytes = address.address
        return when (bytes.size) {
            IPV4_BYTES -> isPublicIpv4(bytes)
            IPV6_BYTES -> isPublicIpv6(bytes)
            else -> false
        }
    }

    private fun isPublicIpv4(bytes: ByteArray): Boolean = BLOCKED_IPV4.none { it.contains(bytes) }

    private fun isPublicIpv6(bytes: ByteArray): Boolean {
        embeddedIpv4(bytes)?.let { return isPublicAddress(InetAddress.getByAddress(it)) }
        return BLOCKED_IPV6.none { it.contains(bytes) }
    }

    /** IPv4 nằm trong IPv6 kiểu IPv4-mapped/IPv4-compatible (`::/96`), NAT64 (`64:ff9b::/96`) hoặc 6to4 (`2002::/16`). */
    private fun embeddedIpv4(bytes: ByteArray): ByteArray? = when {
        IPV4_MAPPED.contains(bytes) || IPV4_COMPATIBLE.contains(bytes) || NAT64.contains(bytes) ->
            bytes.copyOfRange(12, 16)
        SIX_TO_FOUR.contains(bytes) -> bytes.copyOfRange(2, 6)
        else -> null
    }

    /** IPv4 dạng chuẩn `a.b.c.d`, mỗi phần 0–255 viết thập phân không có số 0 ở đầu. */
    private fun parseDottedQuad(name: String): ByteArray? {
        val parts = name.split('.')
        if (parts.size != IPV4_BYTES) return null
        val bytes = ByteArray(IPV4_BYTES)
        parts.forEachIndexed { index, part ->
            if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return null
            if (part.length > 1 && part[0] == '0') return null
            val value = part.toInt()
            if (value > 255) return null
            bytes[index] = value.toByte()
        }
        return bytes
    }

    /**
     * IPv6 literal (OkHttp đã chuẩn hoá). Chuỗi có `:` nên Java/Android chỉ parse, không phân giải DNS.
     * IPv4-mapped (`::ffff:a.b.c.d`) được Java trả về dạng IPv4.
     */
    private fun ipv6Literal(name: String): InetAddress? = try {
        InetAddress.getByName(name)
    } catch (_: UnknownHostException) {
        null
    }

    private const val IPV4_BYTES = 4
    private const val IPV6_BYTES = 16
    private const val LOCALHOST = "localhost"

    /** Tên miền dành cho mạng nội bộ (RFC 6761, RFC 6762, RFC 8375, ICANN `.internal`). */
    private val BLOCKED_SUFFIXES = listOf(".localhost", ".local", ".internal", ".home.arpa")

    private val BLOCKED_IPV4 = listOf(
        Cidr("0.0.0.0", 8), // "Mạng này"
        Cidr("10.0.0.0", 8), // Mạng riêng
        Cidr("100.64.0.0", 10), // CGNAT
        Cidr("127.0.0.0", 8), // Loopback
        Cidr("169.254.0.0", 16), // Link-local, metadata đám mây
        Cidr("172.16.0.0", 12), // Mạng riêng
        Cidr("192.0.0.0", 24), // Dành cho giao thức IETF
        Cidr("192.0.2.0", 24), // Tài liệu
        Cidr("192.88.99.0", 24), // Relay 6to4 (đã bỏ)
        Cidr("192.168.0.0", 16), // Mạng riêng
        Cidr("198.18.0.0", 15), // Đo hiệu năng
        Cidr("198.51.100.0", 24), // Tài liệu
        Cidr("203.0.113.0", 24), // Tài liệu
        Cidr("224.0.0.0", 4), // Multicast
        Cidr("240.0.0.0", 4), // Dành riêng và broadcast
    )

    private val BLOCKED_IPV6 = listOf(
        Cidr("64:ff9b:1::", 48), // NAT64 dùng nội bộ
        Cidr("100::", 64), // Discard
        Cidr("2001:db8::", 32), // Tài liệu
        Cidr("fc00::", 7), // Unique local (ULA)
        Cidr("fe80::", 10), // Link-local
        Cidr("fec0::", 10), // Site-local (đã bỏ)
        Cidr("ff00::", 8), // Multicast
    )

    private val IPV4_MAPPED = Cidr("::ffff:0:0", 96)
    private val IPV4_COMPATIBLE = Cidr("::", 96)
    private val NAT64 = Cidr("64:ff9b::", 96)
    private val SIX_TO_FOUR = Cidr("2002::", 16)

    /** Dải địa chỉ dạng CIDR. Địa chỉ gốc là literal nên tạo [InetAddress] không cần DNS. */
    private class Cidr(network: String, private val prefixBits: Int) {
        private val prefix: ByteArray = InetAddress.getByName(network).address.let { bytes ->
            // Java đổi IPv4-mapped (::ffff:0:0) thành Inet4Address: dựng lại 16 byte cho đúng họ địa chỉ.
            if (':' in network && bytes.size == IPV4_BYTES) ByteArray(10) + byteArrayOf(-1, -1) + bytes else bytes
        }

        fun contains(address: ByteArray): Boolean {
            if (address.size != prefix.size) return false
            val fullBytes = prefixBits / 8
            for (i in 0 until fullBytes) {
                if (address[i] != prefix[i]) return false
            }
            val remainingBits = prefixBits % 8
            if (remainingBits == 0) return true
            val mask = (0xFF shl (8 - remainingBits)) and 0xFF
            return (address[fullBytes].toInt() and mask) == (prefix[fullBytes].toInt() and mask)
        }
    }
}

/**
 * Bị chặn vì host hoặc địa chỉ đã phân giải không phải địa chỉ công khai (xem [PublicAddressPolicy]).
 * Thông điệp không chứa tên miền hay IP để không lộ URL trong log.
 */
class NonPublicAddressException : UnknownHostException("NON_PUBLIC_ADDRESS")

/**
 * [Dns] chỉ trả địa chỉ công khai: kiểm tra **mọi** địa chỉ sau khi phân giải, trước khi OkHttp mở socket.
 * Chặn cả tên miền công khai trỏ về IP nội bộ (DNS rebinding). OkHttp kết nối đúng tới các địa chỉ trả về ở đây,
 * nên không có lần phân giải thứ hai để lách kiểm tra.
 */
class PublicOnlyDns(private val delegate: Dns = Dns.SYSTEM) : Dns {

    override fun lookup(hostname: String): List<InetAddress> {
        if (PublicAddressPolicy.isBlockedHost(hostname)) throw NonPublicAddressException()
        val addresses = delegate.lookup(hostname)
        if (addresses.any { !PublicAddressPolicy.isPublicAddress(it) }) throw NonPublicAddressException()
        return addresses
    }
}
