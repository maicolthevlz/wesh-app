package com.wesh.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.activity.result.ActivityResult
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.PermissionState
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback
import com.wesh.app.nexus.GuestLimits
import com.wesh.app.nexus.GuestRoom
import com.wesh.app.nexus.GuestRouter
import com.wesh.app.nexus.GuestSocket
import com.wesh.app.nexus.HttpCodec
import com.wesh.app.nexus.HttpError
import com.wesh.app.nexus.HttpResponse
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/**
 * WESH Universal Access: a guest room served over Android's local-only hotspot to phones that do
 * not have WESH. Plain HTTP on a local network, never presented as a private WESH session. The
 * room, its guests and what they post live in memory only and end when the host closes it.
 */
@CapacitorPlugin(
    name = "WeshGuest",
    permissions = [
        Permission(alias = "wifiNearby", strings = [Manifest.permission.NEARBY_WIFI_DEVICES]),
        Permission(alias = "wifiLocation", strings = [Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION])
    ]
)
class WeshGuestPlugin : Plugin() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    override fun load() {
        WeshGuest.listener = { notifyListeners("guestChanged", state()) }
    }

    private fun alias() = if (Build.VERSION.SDK_INT >= 33) "wifiNearby" else "wifiLocation"

    @PluginMethod
    fun start(call: PluginCall) {
        if (WeshGuest.room != null) return call.resolve(state())
        val name = call.getString("name")?.trim()?.take(GuestLimits.MAX_NAME).orEmpty()
        if (name.isEmpty()) return call.reject("Ponle un nombre a la sala.", "GUEST_INPUT")
        if (getPermissionState(alias()) == PermissionState.GRANTED) open(call) else requestPermissionForAlias(alias(), call, "onPermission")
    }

    @PermissionCallback
    private fun onPermission(call: PluginCall) {
        if (getPermissionState(alias()) != PermissionState.GRANTED) {
            call.reject("Sin el permiso de dispositivos Wi-Fi cercanos el teléfono no puede abrir su propia red.", "PERMISSION_DENIED")
        } else open(call)
    }

    private fun open(call: PluginCall) {
        val minutes = (call.getInt("minutes") ?: 120).coerceIn(10, (GuestLimits.MAX_ROOM_MS / 60_000).toInt())
        val name = call.getString("name")!!.trim().take(GuestLimits.MAX_NAME)
        WeshGuest.open(context.applicationContext, name, minutes * 60_000L, main) { error ->
            if (error == null) call.resolve(state()) else call.reject(error, "GUEST_START")
        }
    }

    @PluginMethod fun stop(call: PluginCall) { WeshGuest.close(); call.resolve(state()) }
    @PluginMethod fun state(call: PluginCall) = call.resolve(state())

    @PluginMethod fun announce(call: PluginCall) = host(call) { it.announce(call.getString("text")) }
    @PluginMethod fun hostMessage(call: PluginCall) = host(call) { it.post(null, call.getString("text")) }
    @PluginMethod fun createPoll(call: PluginCall) = host(call) {
        it.createPoll(call.getString("question"), call.getArray("options")?.toList<String>().orEmpty())
    }
    @PluginMethod fun closePoll(call: PluginCall) = host(call) { it.closePoll(call.getString("id").orEmpty()) }
    @PluginMethod fun createForm(call: PluginCall) = host(call) {
        it.createForm(call.getString("title"), call.getArray("questions")?.toList<String>().orEmpty())
    }
    @PluginMethod fun closeForm(call: PluginCall) = host(call) { it.closeForm(call.getString("id").orEmpty()) }
    @PluginMethod fun kick(call: PluginCall) = host(call) { it.kick(call.getString("id").orEmpty()) }
    @PluginMethod fun removeFile(call: PluginCall) = host(call) {
        val id = call.getString("id").orEmpty()
        it.removeFile(id); WeshGuest.files.remove(id)
    }

    @PluginMethod
    fun shareFile(call: PluginCall) {
        if (WeshGuest.room == null) return call.reject("Abre la sala primero.", "GUEST_CLOSED")
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        startActivityForResult(call, intent, "filePicked")
    }

    @ActivityCallback
    fun filePicked(call: PluginCall, result: ActivityResult) {
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null) return call.resolve(JSObject().put("shared", false))
        host(call) { room ->
            val resolver = context.contentResolver
            var name = "archivo"
            var size = -1L
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) { name = it.getString(0) ?: name; if (!it.isNull(1)) size = it.getLong(1) }
            }
            require(size >= 0) { "No se pudo saber el tamaño del archivo." }
            runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val id = room.addFile(name, size, resolver.getType(uri) ?: "application/octet-stream")
            WeshGuest.files[id] = uri
        }
    }

    private fun host(call: PluginCall, action: (GuestRoom) -> Unit) {
        worker.execute {
            val room = WeshGuest.room ?: return@execute call.reject("La sala está cerrada.", "GUEST_CLOSED")
            try {
                action(room)
                call.resolve(state())
            } catch (error: IllegalArgumentException) {
                call.reject(error.message?.takeIf { it.length < 140 && !it.contains("Failed requirement") } ?: "Revisa los datos.", "GUEST_INPUT")
            } catch (error: HttpError) {
                call.reject(error.message ?: "No se pudo publicar.", "GUEST_INPUT")
            } catch (_: Exception) {
                call.reject("No se pudo completar.", "GUEST_FAILED")
            }
        }
    }

    private fun state(): JSObject {
        val room = WeshGuest.room ?: return JSObject().put("open", false).put("error", WeshGuest.lastError)
        val snapshot = room.hostSnapshot()
        return JSObject().put("open", !room.ended).put("name", room.name).put("pin", room.pin)
            .put("url", WeshGuest.url).put("ssid", WeshGuest.ssid).put("passphrase", WeshGuest.passphrase)
            .put("endsAt", room.endsAt)
            .put("guests", JSArray().apply { snapshot.guests.forEach { (id, name) -> put(JSObject().put("id", id).put("name", name)) } })
            .put("messages", JSArray().apply { snapshot.messages.takeLast(60).forEach {
                put(JSObject().put("author", it.author).put("host", it.host).put("text", it.text).put("time", it.time)) } })
            .put("announcements", JSArray().apply { snapshot.announcements.forEach { put(JSObject().put("text", it.text).put("time", it.time)) } })
            .put("polls", JSArray().apply { snapshot.polls.forEach { (poll, tally, voters) ->
                put(JSObject().put("id", poll.id).put("question", poll.question).put("closed", poll.closed).put("voters", voters)
                    .put("options", JSArray(poll.options)).put("votes", JSArray(tally))) } })
            .put("forms", JSArray().apply { snapshot.forms.forEach { (form, answers) ->
                put(JSObject().put("id", form.id).put("title", form.title).put("closed", form.closed).put("questions", JSArray(form.questions))
                    .put("answers", JSArray().apply { answers.forEach { (who, values) -> put(JSObject().put("name", who).put("values", JSArray(values))) } })) } })
            .put("files", JSArray().apply { snapshot.files.forEach { put(JSObject().put("id", it.id).put("name", it.name).put("size", it.size)) } })
    }
}

/** The one guest room this phone can host at a time, its hotspot and its HTTP server. */
object WeshGuest {
    private const val PORT = 8080
    @Volatile var room: GuestRoom? = null; private set
    @Volatile var url: String? = null; private set
    @Volatile var ssid: String? = null; private set
    @Volatile var passphrase: String? = null; private set
    @Volatile var lastError: String? = null; private set
    @Volatile var listener: (() -> Unit)? = null
    val files = ConcurrentHashMap<String, Uri>()
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var server: ServerSocket? = null
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val live = ConcurrentHashMap.newKeySet<Pair<Socket, OutputStream>>()
    private val slots = Semaphore(64)
    private var pool = Executors.newCachedThreadPool()
    private val assets = ConcurrentHashMap<String, ByteArray>()

    @Synchronized
    fun open(context: Context, name: String, durationMs: Long, main: Handler, done: (String?) -> Unit) {
        if (room != null) return done(null)
        val wifi = context.getSystemService(WifiManager::class.java) ?: return done("Este teléfono no tiene Wi-Fi.")
        lastError = null
        try {
            wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(value: WifiManager.LocalOnlyHotspotReservation) {
                    synchronized(this@WeshGuest) { reservation = value }
                    readCredentials(value)
                    pool.execute {
                        val address = hotspotAddress()
                        if (address == null) {
                            fail("El teléfono abrió su red, pero no se encontró su dirección local.")
                            main.post { done(lastError) }
                            return@execute
                        }
                        try {
                            serve(context.applicationContext, name, durationMs, address)
                            main.post { done(null) }
                        } catch (_: Exception) {
                            fail("No se pudo abrir el portal local.")
                            main.post { done(lastError) }
                        }
                    }
                }
                override fun onStopped() { close() }
                override fun onFailed(reason: Int) {
                    lastError = if (reason == ERROR_INCOMPATIBLE_MODE) "Apaga el punto de acceso Wi-Fi del teléfono e inténtalo de nuevo."
                        else "Android no permitió abrir la red local en este momento."
                    done(lastError)
                }
            }, main)
        } catch (_: SecurityException) {
            done("Falta el permiso para abrir la red local.")
        } catch (_: IllegalStateException) {
            done("Android ya tiene una red local abierta para otra app.")
        }
    }

    private fun fail(message: String) { lastError = message; close() }

    @Suppress("DEPRECATION")
    private fun readCredentials(value: WifiManager.LocalOnlyHotspotReservation) {
        if (Build.VERSION.SDK_INT >= 30) {
            val config = value.softApConfiguration
            ssid = if (Build.VERSION.SDK_INT >= 33) config.wifiSsid?.toString()?.removeSurrounding("\"") else config.ssid
            passphrase = config.passphrase
        } else {
            ssid = value.wifiConfiguration?.SSID?.removeSurrounding("\"")
            passphrase = value.wifiConfiguration?.preSharedKey?.removeSurrounding("\"")
        }
    }

    /** The hotspot interface's IPv4 address. Mobile data, VPN and the phone's own Wi-Fi client are skipped. */
    private fun hotspotAddress(): Inet4Address? {
        repeat(20) {
            val candidates = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { runCatching { it.isUp && !it.isLoopback && !it.isVirtual }.getOrDefault(false) }
                .filterNot { iface -> listOf("rmnet", "ccmni", "tun", "dummy", "p2p", "v4-", "ipsec").any { iface.name.startsWith(it) } }
                .flatMap { iface -> iface.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }.map { iface.name to it } }
            (candidates.firstOrNull { (name, _) -> name.startsWith("ap") || name.startsWith("swlan") || name.contains("softap") }
                ?: candidates.firstOrNull { (name, _) -> name != "wlan0" && name.startsWith("wlan") })?.let { return it.second }
            Thread.sleep(150)
        }
        return null
    }

    private fun serve(context: Context, name: String, durationMs: Long, address: Inet4Address) {
        val socket = ServerSocket()
        socket.reuseAddress = true
        try { socket.bind(InetSocketAddress(address, PORT), 32) } catch (_: Exception) { socket.bind(InetSocketAddress(address, 0), 32) }
        val hostHeader = "${address.hostAddress}:${socket.localPort}"
        val created = GuestRoom(name, durationMs = durationMs)
        created.onChange = { broadcast(created.version); listener?.invoke() }
        val router = GuestRouter(created, hostHeader) { file -> asset(context, file) }
        synchronized(this) { server = socket; room = created; url = "http://$hostHeader" }
        listener?.invoke()
        if (pool.isShutdown) pool = Executors.newCachedThreadPool()
        pool.execute {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                if (created.ended || !sameSubnet(address, client.inetAddress) || !slots.tryAcquire()) { runCatching { client.close() }; continue }
                sockets += client
                pool.execute { try { handle(context, client, router) } finally { sockets -= client; slots.release(); runCatching { client.close() } } }
            }
        }
    }

    private fun sameSubnet(server: Inet4Address, client: InetAddress): Boolean {
        if (client !is Inet4Address) return false
        val a = server.address; val b = client.address
        return a[0] == b[0] && a[1] == b[1] && a[2] == b[2]
    }

    private fun asset(context: Context, file: String): ByteArray? = assets.getOrPut(file) {
        runCatching { context.assets.open("guest/$file").use { it.readBytes() } }.getOrNull() ?: return null
    }

    private fun handle(context: Context, client: Socket, router: GuestRouter) {
        client.soTimeout = 15_000
        val input = BufferedInputStream(client.getInputStream(), 8192)
        val output = client.getOutputStream()
        val ip = (client.inetAddress as? Inet4Address)?.hostAddress ?: return
        val response = try { router.handle(HttpCodec.read(input), ip) } catch (error: HttpError) {
            HttpResponse.error(error.status, "Solicitud no válida.")
        } catch (_: SocketTimeoutException) { return }
        when {
            response.upgrade -> {
                output.write(HttpCodec.head(101, null, null, response.headers)); output.flush()
                val entry = client to output
                live += entry
                try {
                    synchronized(output) { output.write(GuestSocket.text("""{"version":${room?.version ?: 0}}""")); output.flush() }
                    client.soTimeout = 90_000
                    while (true) {
                        val frame = GuestSocket.read(input) ?: break
                        when (frame.opcode) {
                            0x8 -> { synchronized(output) { output.write(GuestSocket.close()) }; break }
                            0x9 -> synchronized(output) { output.write(GuestSocket.pong(frame.payload)); output.flush() }
                        }
                    }
                } catch (_: Exception) {
                } finally { live -= entry }
            }
            response.file != null -> {
                val uri = files[response.file] ?: return HttpCodec.write(output, HttpResponse.error(404, "Ese archivo ya no está."))
                val size = room?.file(response.file)?.size ?: return
                val stream = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
                    ?: return HttpCodec.write(output, HttpResponse.error(404, "Ese archivo ya no está."))
                client.soTimeout = 60_000
                stream.use {
                    output.write(HttpCodec.head(200, response.type, size, response.headers))
                    val buffer = ByteArray(64 * 1024)
                    var left = size
                    while (left > 0) {
                        val n = it.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        left -= n
                    }
                    output.flush()
                }
            }
            else -> HttpCodec.write(output, response)
        }
    }

    private fun broadcast(version: Long) {
        val frame = GuestSocket.text("""{"version":$version}""")
        for (entry in live) pool.execute {
            try { synchronized(entry.second) { entry.second.write(frame); entry.second.flush() } } catch (_: Exception) { live -= entry; runCatching { entry.first.close() } }
        }
    }

    @Synchronized
    fun close() {
        room?.close()
        room = null; url = null; ssid = null; passphrase = null
        runCatching { server?.close() }; server = null
        for (socket in sockets) runCatching { socket.close() }
        sockets.clear(); live.clear(); files.clear(); assets.clear()
        runCatching { reservation?.close() }; reservation = null
        listener?.invoke()
    }
}
