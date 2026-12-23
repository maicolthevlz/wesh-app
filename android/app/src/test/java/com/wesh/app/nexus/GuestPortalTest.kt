package com.wesh.app.nexus

import java.io.ByteArrayInputStream
import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GuestPortalTest {
    private var now = 1_000_000L
    private val host = "192.168.49.1:8080"
    private val room = GuestRoom("Feria", { now }, SecureRandom())
    private val router = GuestRouter(room, host) { name -> if (name == "index.html") "<html>".toByteArray() else null }

    private fun request(method: String, path: String, body: String = "", cookie: String? = null,
                        extra: Map<String, String> = emptyMap(), hostHeader: String = host): HttpRequest {
        val headers = StringBuilder("$method $path HTTP/1.1\r\nHost: $hostHeader\r\n")
        cookie?.let { headers.append("Cookie: a=b; ${GuestRouter.COOKIE}=$it\r\n") }
        if (method == "POST") headers.append("Content-Type: application/x-www-form-urlencoded\r\nContent-Length: ${body.toByteArray().size}\r\n")
        extra.forEach { (k, v) -> headers.append("$k: $v\r\n") }
        return HttpCodec.read(ByteArrayInputStream((headers.append("\r\n").toString() + body).toByteArray()))
    }

    private fun join(ip: String = "192.168.49.20", name: String = "Ana"): String {
        val response = router.handle(request("POST", "/api/join", "name=$name&pin=${room.pin}"), ip)
        assertEquals(200, response.status)
        val cookie = response.headers.first { it.first == "Set-Cookie" }.second
        assertTrue(cookie.contains("HttpOnly") && cookie.contains("SameSite=Strict"))
        return cookie.substringAfter("=").substringBefore(';')
    }

    private fun status(response: HttpResponse) = response.status
    private fun body(response: HttpResponse) = String(response.body)

    @Test fun parserRefusesWhatThePortalNeverNeeds() {
        fun refuses(raw: String, code: Int) = try { HttpCodec.read(ByteArrayInputStream(raw.toByteArray())); fail(raw) } catch (e: HttpError) { assertEquals(raw, code, e.status) }
        refuses("PUT / HTTP/1.1\r\n\r\n", 405)
        refuses("GET /../etc HTTP/1.1\r\n\r\n", 400)
        refuses("GET /a%2e HTTP/1.1\r\n\r\n", 400)
        refuses("POST /api/x HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n", 400)
        refuses("POST /api/x HTTP/1.1\r\nContent-Length: 999999\r\n\r\n", 413)
        refuses("GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n", 400)
        refuses("GET /" + "a".repeat(3000) + " HTTP/1.1\r\n\r\n", 414)
        refuses("GET / HTTP/1.1\r\n" + (1..50).joinToString("") { "X-$it: y\r\n" } + "\r\n", 431)
        val ok = HttpCodec.read(ByteArrayInputStream("GET /api/file?id=ab%20c&x=1 HTTP/1.1\r\nHost: h\r\n\r\n".toByteArray()))
        assertEquals("/api/file", ok.path)
        assertEquals("ab c", ok.query["id"])
        try { HttpCodec.head(200, "text/plain", 0, listOf("X" to "a\r\nSet-Cookie: evil")); fail() } catch (_: IllegalArgumentException) {}
    }

    @Test fun onlyTheRightHostOriginAndPinGetIn() {
        assertEquals(421, status(router.handle(request("GET", "/", hostHeader = "evil.example:8080"), "192.168.49.20")))
        assertEquals(200, status(router.handle(request("GET", "/"), "192.168.49.20")))
        assertEquals(401, status(router.handle(request("GET", "/api/state"), "192.168.49.20")))
        val wrong = router.handle(request("POST", "/api/join", "name=Eve&pin=000000"), "192.168.49.30")
        assertEquals(403, status(wrong))
        val crossSite = router.handle(request("POST", "/api/join", "name=Eve&pin=${room.pin}", extra = mapOf("Origin" to "http://evil.example")), "192.168.49.30")
        assertEquals(403, status(crossSite))
        val token = join()
        assertEquals(200, status(router.handle(request("GET", "/api/state", cookie = token), "192.168.49.20")))
        // A stolen cookie from another device on the network does not work.
        assertEquals(401, status(router.handle(request("GET", "/api/state", cookie = token), "192.168.49.21")))
        val headers = HttpCodec.head(200, "text/html", 0, emptyList()).toString(Charsets.ISO_8859_1)
        assertTrue(headers.contains("Content-Security-Policy: default-src 'self'; script-src 'self'"))
        assertTrue(headers.contains("Cache-Control: no-store"))
    }

    @Test fun pinGuessingIsSlowedAndThenLocked() {
        val ip = "192.168.49.40"
        repeat(GuestLimits.JOIN_ATTEMPTS) { assertEquals(403, status(router.handle(request("POST", "/api/join", "name=X&pin=1"), ip))) }
        assertEquals(429, status(router.handle(request("POST", "/api/join", "name=X&pin=${room.pin}"), ip)))
        repeat(2) { now += GuestLimits.JOIN_WINDOW_MS + 1; repeat(GuestLimits.JOIN_ATTEMPTS) { router.handle(request("POST", "/api/join", "name=X&pin=1"), ip) } }
        now += GuestLimits.JOIN_WINDOW_MS + 1
        assertEquals(429, status(router.handle(request("POST", "/api/join", "name=X&pin=${room.pin}"), ip)))
    }

    @Test fun guestsChatVoteAnswerAndSeeOnlyTheRoom() {
        val ana = join("192.168.49.20", "Ana")
        val luis = join("192.168.49.21", "Luis")
        room.announce("Bienvenidos")
        val poll = room.createPoll("¿Hora?", listOf("10", "11", "10"))
        val form = room.createForm("Asistencia", listOf("Colegio", "Curso"))
        room.addFile("guía \"final\".pdf", 1234, "application/pdf")
        assertEquals(200, status(router.handle(request("POST", "/api/message", "text=hola%20<b>", ana), "192.168.49.20")))
        assertEquals(429, status(router.handle(request("POST", "/api/message", "text=otra", ana), "192.168.49.20")))
        now += 2000
        assertEquals(200, status(router.handle(request("POST", "/api/vote", "poll=$poll&option=1", ana), "192.168.49.20")))
        assertEquals(200, status(router.handle(request("POST", "/api/vote", "poll=$poll&option=0", luis), "192.168.49.21")))
        assertEquals(200, status(router.handle(request("POST", "/api/vote", "poll=$poll&option=0", ana), "192.168.49.20")))
        assertEquals(400, status(router.handle(request("POST", "/api/vote", "poll=$poll&option=7", ana), "192.168.49.20")))
        assertEquals(200, status(router.handle(request("POST", "/api/form", "form=$form&a0=San%20Juan&a1=", luis), "192.168.49.21")))
        val view = body(router.handle(request("GET", "/api/state", cookie = ana), "192.168.49.20"))
        assertTrue(view.contains("\"text\":\"hola \\u003cb\\u003e\""))
        assertTrue(view.contains("\"votes\":[2,0]"))
        assertTrue(view.contains("\"options\":[\"10\",\"11\"]"))
        assertFalse("tokens never reach guests", view.contains(ana) || view.contains(luis))
        assertFalse("addresses never reach guests", view.contains("192.168"))
        val host = room.hostSnapshot()
        assertEquals(listOf("San Juan", ""), host.forms.single().second.single().second)
        assertEquals(2, host.polls.single().third)
        val file = host.files.single()
        val download = router.handle(request("GET", "/api/file?id=${file.id}", cookie = ana), "192.168.49.20")
        assertEquals(file.id, download.file)
        val disposition = download.headers.first { it.first == "Content-Disposition" }.second
        assertTrue(disposition.startsWith("attachment; filename=\"gua final.pdf\"") || disposition.startsWith("attachment; filename=\"gu"))
        assertFalse(disposition.substringBefore("filename*").contains("\"final\""))
        room.closePoll(poll)
        assertEquals(409, status(router.handle(request("POST", "/api/vote", "poll=$poll&option=1", luis), "192.168.49.21")))
    }

    @Test fun idleGuestsKickedGuestsAndEndedRoomsLoseAccess() {
        val ana = join("192.168.49.20", "Ana")
        val luis = join("192.168.49.21", "Luis")
        room.kick(room.hostSnapshot().guests.first { it.second == "Luis" }.first)
        assertEquals(401, status(router.handle(request("GET", "/api/state", cookie = luis), "192.168.49.21")))
        now += GuestLimits.IDLE_MS + 1
        assertEquals(401, status(router.handle(request("GET", "/api/state", cookie = ana), "192.168.49.20")))
        val bea = join("192.168.49.22", "Bea")
        room.close()
        assertEquals(410, status(router.handle(request("GET", "/api/state", cookie = bea), "192.168.49.22")))
        assertEquals(410, status(router.handle(request("POST", "/api/join", "name=Z&pin=${room.pin}"), "192.168.49.23")))
    }

    @Test fun roomsAreBoundedAndRequestFloodsAreRefused() {
        repeat(GuestLimits.MAX_GUESTS) { join("10.0.0.${it + 1}", "G$it") }
        assertEquals(503, status(router.handle(request("POST", "/api/join", "name=late&pin=${room.pin}"), "10.0.1.1")))
        repeat(GuestLimits.REQUESTS) { router.handle(request("GET", "/"), "10.0.2.2") }
        assertEquals(429, status(router.handle(request("GET", "/"), "10.0.2.2")))
        now += GuestLimits.REQUEST_WINDOW_MS + 1
        assertEquals(200, status(router.handle(request("GET", "/"), "10.0.2.2")))
        try { room.createPoll("¿?", listOf("solo")); fail() } catch (_: IllegalArgumentException) {}
    }

    @Test fun webSocketHandshakeAndFramesFollowRfc6455() {
        // Example from RFC 6455 section 1.3.
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", GuestSocket.accept("dGhlIHNhbXBsZSBub25jZQ=="))
        val token = join()
        val upgrade = router.handle(request("GET", "/api/live", cookie = token,
            extra = mapOf("Upgrade" to "websocket", "Origin" to "http://$host", "Sec-WebSocket-Key" to "dGhlIHNhbXBsZSBub25jZQ==")), "192.168.49.20")
        assertEquals(101, upgrade.status)
        val foreign = router.handle(request("GET", "/api/live", cookie = token,
            extra = mapOf("Upgrade" to "websocket", "Origin" to "http://evil.example", "Sec-WebSocket-Key" to "dGhlIHNhbXBsZSBub25jZQ==")), "192.168.49.20")
        assertEquals(403, foreign.status)
        assertTrue(upgrade.upgrade)
        assertEquals(listOf(0x81, 2, 'h'.code, 'i'.code), GuestSocket.text("hi").map { it.toInt() and 0xff })
        val masked = byteArrayOf(0x89.toByte(), 0x82.toByte(), 1, 2, 3, 4, ('o'.code xor 1).toByte(), ('k'.code xor 2).toByte())
        val frame = GuestSocket.read(ByteArrayInputStream(masked))
        assertNotNull(frame)
        assertEquals(0x9, frame!!.opcode)
        assertEquals("ok", String(frame.payload))
        try { GuestSocket.read(ByteArrayInputStream(byteArrayOf(0x81.toByte(), 2, 1, 1))); fail() } catch (e: HttpError) { assertEquals(400, e.status) }
        assertNull(GuestSocket.read(ByteArrayInputStream(ByteArray(0))))
    }
}
