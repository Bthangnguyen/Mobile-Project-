package com.lttbdd.socialagent.data.source

import java.net.Inet6Address
import java.net.InetAddress
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test chống SSRF (Issue #58, review PR #154): chỉ dùng IP literal nên không phân giải DNS thật.
 */
class PublicAddressPolicyTest {

    private fun ip(literal: String): InetAddress = InetAddress.getByName(literal)

    @Test
    fun `tên miền nội bộ bị chặn`() {
        listOf(
            "",
            "localhost",
            "LOCALHOST",
            "localhost.",
            "api.localhost",
            "printer.local",
            "nas.home.arpa",
            "db.internal",
        ).forEach { host -> assertTrue(host, PublicAddressPolicy.isBlockedHost(host)) }
    }

    @Test
    fun `tên miền công khai không bị chặn ở bước kiểm tra host`() {
        listOf(
            "example.com",
            "www.vnexpress.net",
            "local.example.com",
            "localhost.example.com",
            "internal-news.com",
        ).forEach { host -> assertFalse(host, PublicAddressPolicy.isBlockedHost(host)) }
    }

    @Test
    fun `IPv4 loopback, mạng riêng, link-local, CGNAT và dải dành riêng bị chặn`() {
        listOf(
            "0.0.0.0",
            "127.0.0.1",
            "127.255.255.254",
            "10.1.2.3",
            "172.16.0.1",
            "172.31.255.255",
            "192.168.0.1",
            "169.254.169.254",
            "100.64.0.1",
            "100.127.255.255",
            "192.0.0.8",
            "192.0.2.1",
            "198.18.0.1",
            "198.51.100.7",
            "203.0.113.9",
            "224.0.0.1",
            "239.255.255.250",
            "240.0.0.1",
            "255.255.255.255",
        ).forEach { address ->
            assertTrue(address, PublicAddressPolicy.isBlockedHost(address))
            assertFalse(address, PublicAddressPolicy.isPublicAddress(ip(address)))
        }
    }

    @Test
    fun `IPv6 loopback, ULA, link-local, multicast, tài liệu bị chặn`() {
        listOf(
            "::",
            "::1",
            "[::1]",
            "fe80::1",
            "fc00::1",
            "fd12:3456::1",
            "fec0::1",
            "ff02::1",
            "2001:db8::1",
            "64:ff9b:1::1",
            "100::1",
        ).forEach { address -> assertTrue(address, PublicAddressPolicy.isBlockedHost(address)) }
    }

    @Test
    fun `IPv6 nhúng IPv4 nội bộ (IPv4-mapped, NAT64, 6to4) bị chặn`() {
        listOf(
            "::ffff:127.0.0.1",
            "::ffff:10.0.0.1",
            "64:ff9b::7f00:1",
            "64:ff9b::a9fe:a9fe",
            "2002:7f00:1::1",
            "2002:c0a8:101::1",
        ).forEach { address -> assertTrue(address, PublicAddressPolicy.isBlockedHost(address)) }

        // Java giữ nguyên kiểu Inet6Address khi tạo bằng Inet6Address.getByAddress: vẫn phải xét IPv4 bên trong.
        val mappedLoopback = Inet6Address.getByAddress(null, ByteArray(10) + byteArrayOf(-1, -1, 127, 0, 0, 1), -1)
        assertFalse(PublicAddressPolicy.isPublicAddress(mappedLoopback))
    }

    @Test
    fun `IPv4 viết dạng số không chuẩn bị chặn vì OkHttp kết nối thẳng không qua Dns`() {
        listOf(
            "2130706433",
            "127.1",
            "0x7f.0.0.1",
            "0x7F000001",
            "0177.0.0.1",
            "127.0.0.01",
            "017700000001",
        ).forEach { host -> assertTrue(host, PublicAddressPolicy.isBlockedHost(host)) }
    }

    @Test
    fun `IP công khai, kể cả sát biên các dải bị chặn, được phép`() {
        listOf(
            "8.8.8.8",
            "1.1.1.1",
            "93.184.216.34",
            "11.0.0.1",
            "172.15.255.255",
            "172.32.0.1",
            "100.63.255.255",
            "100.128.0.1",
            "169.255.0.1",
            "192.169.0.1",
            "223.255.255.254",
            "2606:4700:4700::1111",
            "2001:4860:4860::8888",
            "64:ff9b::808:808",
            "2002:808:808::1",
        ).forEach { address ->
            assertFalse(address, PublicAddressPolicy.isBlockedHost(address))
            assertTrue(address, PublicAddressPolicy.isPublicAddress(ip(address)))
        }
    }

    @Test
    fun `PublicOnlyDns - tên miền phân giải ra IP công khai thì cho qua`() {
        val dns = PublicOnlyDns(FakeDns("93.184.216.34", "2606:2800:220:1:248:1893:25c8:1946"))
        assertEquals(2, dns.lookup("example.com").size)
    }

    @Test
    fun `PublicOnlyDns - tên miền công khai trỏ về IP nội bộ thì chặn, thông điệp không lộ host`() {
        listOf("127.0.0.1", "10.0.0.1", "192.168.1.1", "169.254.169.254", "::1", "fd00::1").forEach { address ->
            val error = assertThrows(address, NonPublicAddressException::class.java) {
                PublicOnlyDns(FakeDns(address)).lookup("attacker.example.com")
            }
            assertEquals("NON_PUBLIC_ADDRESS", error.message)
        }
    }

    @Test
    fun `PublicOnlyDns - chỉ cần một IP không công khai trong kết quả là chặn`() {
        assertThrows(NonPublicAddressException::class.java) {
            PublicOnlyDns(FakeDns("93.184.216.34", "192.168.1.10")).lookup("mixed.example.com")
        }
    }

    @Test
    fun `PublicOnlyDns - host nội bộ bị chặn trước khi phân giải`() {
        val delegate = FakeDns("93.184.216.34")
        listOf("localhost", "printer.local", "2130706433").forEach { host ->
            assertThrows(host, NonPublicAddressException::class.java) { PublicOnlyDns(delegate).lookup(host) }
        }
        assertEquals(0, delegate.calls)
    }

    /** Dns giả trả danh sách IP literal cố định, đếm số lần được gọi. */
    private class FakeDns(private vararg val addresses: String) : Dns {
        var calls = 0
            private set

        override fun lookup(hostname: String): List<InetAddress> {
            calls++
            return addresses.map { InetAddress.getByName(it) }
        }
    }
}
