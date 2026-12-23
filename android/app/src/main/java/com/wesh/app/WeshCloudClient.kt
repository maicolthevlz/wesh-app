package com.wesh.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import org.json.JSONArray
import java.net.URL
import java.net.HttpURLConnection
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

/** Only auth and explicitly permitted account records; never called by mesh or chat. */
internal class WeshCloudClient(private val context: Context) {
    private val config = runCatching { JSONObject(context.assets.open("public/cloud-config.json").bufferedReader().use { it.readText() }) }.getOrDefault(JSONObject())
    private val url = config.optString("url").trimEnd('/')
    val configured = Regex("https://[a-z0-9-]+\\.compute\\.[a-z0-9-]+\\.[a-z0-9-]+\\.aws\\.neon\\.tech").matches(url)
    private val vault = SessionVault(context)
    var session: JSONObject? = vault.read()?.takeIf { it.optString("project") == url && configured }
        private set
    fun save(value: JSONObject) {
        val user=value.getJSONObject("user")
        val secret=value.getString("session")
        require(secret.length in 20..4096 && secret.matches(Regex("[A-Za-z0-9_-]+")))
        val data=JSONObject().put("session",secret).put("id",user.getString("id"))
            .put("email",user.getString("email")).put("project",url)
        vault.write(data); session=data
    }
    fun clear() { vault.clear(); session=null }
    fun state()=JSONObject().put("configured",configured).put("signedIn",session!=null)
        .put("email",session?.optString("email") ?: "").put("id",session?.optString("id") ?: "")
    fun token(): String = session?.getString("session") ?: error("Inicia sesión primero.")
    fun userId() = session?.getString("id") ?: error("Inicia sesión primero.")
    fun json(method: String, path: String, body: JSONObject? = null, token: String? = null, headers: Map<String,String> = emptyMap()): String =
        request(method,path,body?.toString()?.toByteArray(),token,"application/json",headers).decodeToString()
    fun request(method: String, path: String, body: ByteArray?, token: String?, mime: String, headers: Map<String,String> = emptyMap()): ByteArray {
        check(configured) { "Cuenta remota pendiente de configuración. WESH local sigue disponible." }
        require(path.startsWith("/") && !path.startsWith("//") && !path.contains(".."))
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork ?: error("Sin Internet")
        val caps = manager.getNetworkCapabilities(network) ?: error("Sin Internet")
        check(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        val connection = network.openConnection(URL(url+path)) as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10000
            connection.readTimeout = 15000
            connection.requestMethod = method
            connection.setRequestProperty("Accept","application/json")
            if (token != null) connection.setRequestProperty("Authorization","Bearer "+token)
            headers.forEach { (name,value) -> connection.setRequestProperty(name,value) }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type",mime)
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            if (status !in 200..299) { if(status==401 && token!=null) clear(); throw CloudException(status) }
            return connection.inputStream?.use { stream ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    check(out.size()+read <= 5*1024*1024)
                    out.write(buffer,0,read)
                }
                out.toByteArray()
            } ?: ByteArray(0)
        } finally { connection.disconnect() }
    }
    fun records(table: String, query: String = "", token: String = token()): JSONArray =
        JSONArray(json("GET","/rest/v1/$table?$query",token=token))
    fun putRecord(table: String, data: JSONObject, query: String? = null) {
        json(if (query == null) "POST" else "PATCH","/rest/v1/$table"+(query?.let { "?$it" } ?: ""), data,token())
    }
}
internal class CloudException(val status: Int) : Exception("Servicio de cuenta no disponible o solicitud rechazada.")

internal class SessionVault(context: Context) {
    private val prefs = context.getSharedPreferences("wesh.cloud.session.v1",Context.MODE_PRIVATE)
    private val alias = "wesh.cloud.aes.v1"
    private fun key(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias,null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }
    fun write(value: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE,key(true)); updateAAD(alias.toByteArray()) }
        val encrypted = cipher.iv + cipher.doFinal(value.toString().toByteArray())
        check(prefs.edit().putString("session",Base64.encodeToString(encrypted,Base64.NO_WRAP)).commit())
    }
    fun read(): JSONObject? {
        val encoded = prefs.getString("session",null) ?: return null
        return runCatching {
            val bytes = Base64.decode(encoded,Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,bytes.copyOfRange(0,12))); updateAAD(alias.toByteArray())
            }
            JSONObject(cipher.doFinal(bytes,12,bytes.size-12).decodeToString())
        }.getOrElse { clear(); null }
    }
    fun clear() { check(prefs.edit().remove("session").commit()) }
}
