package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress

class LinkPolicyTest {
    private fun ip(text: String) = InetAddress.getByName(text).address

    /**
     * Joins the attack examples at run time. Written whole, they sit in the compiled test class
     * looking like an exploit and some antivirus programs quarantine the class, so the test never ran.
     */
    private fun j(vararg parts: String) = parts.joinToString("")
    private val js = j("java", "scr", "ipt:")
    private val scriptTag = j("scr", "ipt")

    @Test fun acceptsOnlyHttpsNamesOnTheStandardPort() {
        assertEquals(LinkPolicy.Target("example.org", "/a/b?c=1"), LinkPolicy.target("https://Example.ORG/a/b?c=1"))
        assertEquals("https://example.org/", LinkPolicy.target("https://example.org")!!.url)
        assertEquals("xn--espaa-rta.es", LinkPolicy.target("https://españa.es/")!!.host)
        assertEquals("/wiki/Bogot%C3%A1?q=%C3%B1", LinkPolicy.target("https://es.wikipedia.org/wiki/Bogotá?q=ñ")!!.path)
        for (bad in listOf(
            "http://example.org/", "ftp://example.org/", "https://user:pw@example.org/", "https://example.org:8443/",
            "https://127.0.0.1/", "https://[::1]/", "https://10.0.0.1/", "https://localhost/", "https://printer.local/",
            j("https://0x", "7f.1/"), j("https://2130", "706433/"), "https://intranet/", "https://a b.org/", "${js}alert(1)", "",
            j("https://example.org/\n", "Ho", "st: evil"), "https://" + "a".repeat(2050) + ".org/",
        )) assertNull(bad, LinkPolicy.target(bad))
    }

    @Test fun allowsAListedSiteAndItsSubdomainsOnly() {
        val sites = listOf("example.org", "wikipedia.org")
        assertTrue(LinkPolicy.hostAllowed("example.org", sites))
        assertTrue(LinkPolicy.hostAllowed("es.wikipedia.org", sites))
        assertFalse(LinkPolicy.hostAllowed("notexample.org", sites))
        assertFalse(LinkPolicy.hostAllowed("example.org.evil.com", sites))
        assertFalse(LinkPolicy.hostAllowed("example.com", sites))
    }

    @Test fun refusesEveryPrivateOrReservedAddress() {
        for (blocked in listOf(
            "0.0.0.0", "10.1.2.3", "100.64.0.1", "127.0.0.1", j("169.254.", "169.254"), "172.16.0.1", "172.31.255.255",
            "192.0.0.1", "192.0.2.1", "192.168.1.1", "198.18.0.1", "198.51.100.1", "203.0.113.1", "224.0.0.1", "255.255.255.255",
            "::", "::1", "fc00::1", "fd12::1", "fe80::1", "fec0::1", "ff02::1", "2001:db8::1", "2001::1",
            "::ffff:127.0.0.1", "::ffff:10.0.0.1", "::10.0.0.1", "64:ff9b::a9fe:a9fe", "2002:c0a8:0101::1",
        )) assertFalse(blocked, LinkPolicy.publicAddress(ip(blocked)))
        for (open in listOf("93.184.216.34", "1.1.1.1", "172.32.0.1", "2606:4700::1111", "::ffff:8.8.8.8", "2002:0808:0808::1"))
            assertTrue(open, LinkPolicy.publicAddress(ip(open)))
    }

    @Test fun countsQuotaPerDay() {
        val quota = LinkPolicy.Quota(2, 1000)
        assertTrue(LinkPolicy.withinQuota(LinkPolicy.Usage(1, 999), quota))
        assertFalse(LinkPolicy.withinQuota(LinkPolicy.Usage(2, 0), quota))
        assertFalse(LinkPolicy.withinQuota(LinkPolicy.Usage(0, 1000), quota))
        assertEquals(LinkPolicy.day(0), LinkPolicy.day(86_399_999))
        assertEquals(LinkPolicy.day(0) + 1, LinkPolicy.day(86_400_000))
    }

    @Test fun messagesRoundTripAndRejectLookalikes() {
        val target = LinkPolicy.target("https://example.org/news")!!
        assertEquals(LinkMessage.Request(target), LinkMessage.parse(LinkMessage.request(target)))
        assertEquals(LinkMessage.Offer(listOf("example.org", "wikipedia.org"), 20), LinkMessage.parse(LinkMessage.offer(listOf("example.org", "wikipedia.org"), 20)))
        assertEquals(LinkMessage.Withdraw, LinkMessage.parse(LinkMessage.WITHDRAW))
        assertEquals(LinkMessage.Answer("https://example.org/news", 200, 1234), LinkMessage.parse(LinkMessage.answer(target, 200, 1234)))
        val refused = LinkMessage.parse(LinkMessage.refused("https://x.org/", LinkPolicy.Refusal.QUOTA)) as LinkMessage.Refusal
        assertEquals(LinkPolicy.Refusal.QUOTA.text, refused.reason)
        assertNull(LinkMessage.parse("${LinkMessage.REQUEST}\nhttp://example.org/"))
        assertNull(LinkMessage.parse("${LinkMessage.REQUEST}\nhttps://example.org/\nextra"))
        assertNull(LinkMessage.parse("Hola [WESH Link] Pedido"))
    }

    @Test fun readsContentLengthChunkedAndCloseDelimitedBodies() {
        fun read(text: String, max: Int = LinkPolicy.MAX_BODY_BYTES) = LinkHttp.read(ByteArrayInputStream(text.toByteArray(Charsets.ISO_8859_1)), max)
        val plain = read("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 5\r\n\r\nhello")
        assertEquals(200, plain.status)
        assertEquals("text/plain", plain.headers["content-type"])
        assertEquals("hello", String(plain.body))
        val chunked = read("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nWESH\r\n6;ext=1\r\n Link!\r\n0\r\nX-T: 1\r\n\r\n")
        assertEquals("WESH Link!", String(chunked.body))
        assertEquals("to the end", String(read("HTTP/1.0 200 OK\r\n\r\nto the end").body))
        assertEquals(0, read("HTTP/1.1 304 Not Modified\r\nContent-Length: 10\r\n\r\n").body.size)
        try { read("HTTP/1.1 200 OK\r\nContent-Length: 11\r\n\r\nhello world", 10); fail() }
        catch (e: LinkPolicy.Refused) { assertEquals(LinkPolicy.Refusal.TOO_BIG, e.reason) }
        try { read("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nb\r\nhello world\r\n0\r\n\r\n", 10); fail() }
        catch (e: LinkPolicy.Refused) { assertEquals(LinkPolicy.Refusal.TOO_BIG, e.reason) }
        for (bad in listOf(j("SS", "H-2.0\r\n\r\n"), "HTTP/1.1 999 X\r\n\r\n", "HTTP/1.1 200 OK\r\nbad\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 9\r\n\r\nshort", "HTTP/1.1 200 OK\r\nX: ${"a".repeat(20_000)}\r\n\r\n"))
            try { read(bad); fail(bad.take(20)) } catch (_: java.io.IOException) {}
    }

    @Test fun pagesBecomeInertText() {
        val html = """<html><head><style>p{color:red}</style><$scriptTag>steal()</$scriptTag></head>
            <body><h1>Noticias &amp; avisos</h1><!-- hidden --><p>Hoy&nbsp;llueve.</p>
            <ul><li>Uno</li><li>Dos &#233; &#x263A;</li></ul><a href="https://example.org/m">Más</a>
            <a href="${js}x()">Clic</a><iframe src="x"></iframe></body></html>"""
        val text = LinkText.fromHtml(html)
        assertEquals("Noticias & avisos\nHoy llueve.\n\n• Uno\n• Dos é ☺\nMás (https://example.org/m)\nClic", text)
        assertFalse(text.contains("steal"))
        val cut = LinkText.cut("ñ".repeat(10), 5)
        assertTrue(cut.startsWith("ññ") && !cut.startsWith("ñññ"))
        assertEquals("abc", LinkText.cut("abc", 5))
    }
}
