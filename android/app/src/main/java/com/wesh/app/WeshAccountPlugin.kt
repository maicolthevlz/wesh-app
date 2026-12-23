package com.wesh.app

import android.app.ActivityManager
import android.app.Activity
import androidx.activity.result.ActivityResult
import com.getcapacitor.annotation.ActivityCallback
import java.util.UUID
import android.content.Intent
import android.provider.Settings
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import org.json.JSONObject
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

@CapacitorPlugin(name="WeshAccount")
class WeshAccountPlugin : Plugin() {
    private lateinit var cloud: WeshCloudClient
    private val worker = Executors.newSingleThreadExecutor()
    override fun load() { cloud = WeshCloudClient(context.applicationContext) }
    private fun run(call: PluginCall, f: () -> JSONObject) {
        worker.execute {
            try { call.resolve(JSObject(f().toString())) }
            catch (e: CloudException) {
                call.reject(if (e.status == 429) "Demasiados intentos. Inténtalo más tarde." else "La solicitud no pudo completarse. Revisa tus datos, conexión o confirmación de correo.","ACCOUNT")
            } catch (_: Exception) { call.reject("Operación no disponible. Verifica la conexión, configuración o los datos introducidos.","ACCOUNT") }
        }
    }
    private fun email(call: PluginCall): String = call.getString("email")?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty().also {
        require(it.length in 3..254 && it.contains("@") && !it.any(Char::isISOControl))
    }
    private fun password(call: PluginCall, new: Boolean = false): String = call.getString("password").orEmpty().also {
        require(it.length in (if (new) 12 else 1)..128)
    }
    private fun credentials(call: PluginCall, new: Boolean = false) = JSONObject().put("email",email(call)).put("password",password(call,new))
    @PluginMethod fun status(call: PluginCall) = run(call) { cloud.state() }
    @PluginMethod fun register(call: PluginCall) = run(call) {
        check(WeshReleasePolicy.experimental(context))
        cloud.json("POST","/auth/register",credentials(call,true))
        JSONObject().put("checkEmail",true)
    }
    @PluginMethod fun verifyEmail(call: PluginCall) = run(call) {
        val otp=call.getString("code").orEmpty()
        require(otp.matches(Regex("[0-9]{6,10}")))
        cloud.json("POST","/auth/verify",JSONObject().put("email",email(call)).put("code",otp))
        JSONObject().put("verified",true)
    }
    @PluginMethod fun login(call: PluginCall) = run(call) {
        val identifier=call.getString("email").orEmpty().trim().lowercase(java.util.Locale.ROOT)
        require(identifier.contains("@") || identifier.matches(Regex("[a-z0-9_]{3,24}")))
        cloud.save(JSONObject(cloud.json("POST","/auth/login",JSONObject().put("email",identifier).put("password",password(call)))))
        cloud.state()
    }
    @PluginMethod fun recovery(call: PluginCall) = run(call) {
        cloud.json("POST","/auth/recovery",JSONObject().put("email",email(call)))
        JSONObject().put("checkEmail",true)
    }
    @PluginMethod fun resetPassword(call: PluginCall) = run(call) {
        val otp=call.getString("code").orEmpty()
        require(otp.matches(Regex("[0-9]{6,10}")))
        val pass=password(call,true)
        cloud.json("POST","/auth/reset",JSONObject().put("email",email(call)).put("code",otp).put("password",pass))
        cloud.clear()
        JSONObject().put("changed",true)
    }
    @PluginMethod fun logout(call: PluginCall) = run(call) {
        val revoked=if (cloud.session != null) runCatching { cloud.json("POST","/logout",token=cloud.token()) }.isSuccess else true
        cloud.clear(); JSONObject().put("revoked",revoked)
    }
    private fun profile(): JSONObject? = cloud.records("profiles","select=id,username,display_name,bio,avatar_path").optJSONObject(0)
    @PluginMethod fun getProfile(call: PluginCall) = run(call) {
        val me=profile()
        val result=JSONObject().put("profile",me ?: JSONObject.NULL)
        val path=me?.optString("avatar_path").orEmpty()
        if(path == cloud.userId()+"/avatar.png") runCatching {
            val bytes=Base64.decode(JSONObject(cloud.json("GET","/avatar",token=cloud.token())).getString("base64"),Base64.DEFAULT)
            require(bytes.size in 1..2*1024*1024)
            val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }; BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
            require(bounds.outWidth in 1..512 && bounds.outHeight in 1..512 && bounds.outMimeType=="image/png")
            result.put("avatar","data:image/png;base64,"+Base64.encodeToString(bytes,Base64.NO_WRAP))
        }
        result
    }
    @PluginMethod fun saveProfile(call: PluginCall) = run(call) {
        val username=call.getString("username").orEmpty().lowercase(java.util.Locale.ROOT).trim()
        val name=call.getString("displayName").orEmpty().trim()
        val bio=call.getString("bio").orEmpty().trim()
        require(username.matches(Regex("[a-z0-9_]{3,24}")) && name.length in 1..60 && bio.length <=240)
        val data=JSONObject().put("username",username).put("display_name",name).put("bio",bio)
        if (profile()==null) cloud.putRecord("profiles",data.put("id",cloud.userId()))
        else cloud.putRecord("profiles",data,"id=eq."+cloud.userId())
        JSONObject().put("profile",profile())
    }
    @PluginMethod fun uploadAvatar(call: PluginCall) = run(call) {
        require(profile()!=null)
        val raw=call.getString("base64").orEmpty()
        require(raw.length <= 2800000)
        val bytes=Base64.decode(raw,Base64.DEFAULT)
        require(bytes.size in 1..2000000)
        val opts=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeByteArray(bytes,0,bytes.size,opts)
        require(opts.outWidth in 1..4096 && opts.outHeight in 1..4096)
        var sample=1
        while (maxOf(opts.outWidth,opts.outHeight)/sample > 512) sample*=2
        val bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size,BitmapFactory.Options().apply { inSampleSize=sample })
            ?: error("Imagen inválida")
        val sanitized=ByteArrayOutputStream().use { output ->
            try { check(bitmap.compress(Bitmap.CompressFormat.PNG,100,output)); output.toByteArray() }
            finally { bitmap.recycle() }
        }
        require(sanitized.size <= 2*1024*1024)
        val path=cloud.userId()+"/avatar.png"
        cloud.json("POST","/avatar",JSONObject().put("base64",Base64.encodeToString(sanitized,Base64.NO_WRAP)),cloud.token())
        cloud.putRecord("profiles",JSONObject().put("avatar_path",path),"id=eq."+cloud.userId())
        JSONObject().put("avatar","data:image/png;base64,"+Base64.encodeToString(sanitized,Base64.NO_WRAP))
    }
    @PluginMethod fun deleteAccount(call: PluginCall) = run(call) {
        require(call.getString("confirmation")=="ELIMINAR")
        val result=JSONObject(cloud.json("POST","/delete-account",JSONObject().put("password",password(call)),cloud.token()))
        check(result.optBoolean("deleted"))
        cloud.clear(); JSONObject().put("deleted",true)
    }
    @PluginMethod fun linkedDevices(call: PluginCall) = run(call) {
        JSONObject().put("devices",cloud.records("linked_devices","select=*&limit=100"))
    }
    @PluginMethod fun linkDevice(call: PluginCall) = run(call) {
        val label=call.getString("label").orEmpty().trim()
        require(label.length in 1..60)
        val prefs=context.getSharedPreferences("wesh.installation",0)
        val installation=prefs.getString("id",null) ?: UUID.randomUUID().toString().also { check(prefs.edit().putString("id",it).commit()) }
        val existing=cloud.records("linked_devices","installation_id=eq.$installation&select=id").optJSONObject(0)
        val row=JSONObject().put("label",label)
        if(existing==null) cloud.putRecord("linked_devices",row.put("user_id",cloud.userId()).put("installation_id",installation).put("platform","android"))
        else cloud.putRecord("linked_devices",row,"id=eq."+existing.getString("id"))
        JSONObject().put("linked",true)
    }
    @PluginMethod fun unlinkDevice(call: PluginCall) = run(call) {
        val id=UUID.fromString(call.getString("id")).toString()
        cloud.json("DELETE","/rest/v1/linked_devices?id=eq.$id",token=cloud.token())
        JSONObject().put("unlinked",true)
    }
    @PluginMethod fun linkIdentity(call: PluginCall) = run(call) {
        require(call.getBoolean("confirmed")==true)
        val pair=WeshDatabase(context).use { db ->
            db.readableDatabase.rawQuery("SELECT fingerprint,public_key FROM local_identity",null).use { row ->
                check(row.moveToFirst())
                row.getString(0) to Base64.encodeToString(row.getBlob(1),Base64.NO_WRAP)
            }
        }
        if(cloud.records("authorized_public_identities","fingerprint=eq."+pair.first).length()==0)
            cloud.putRecord("authorized_public_identities",JSONObject().put("user_id",cloud.userId()).put("fingerprint",pair.first).put("public_key",pair.second))
        JSONObject().put("linked",true)
    }
    @PluginMethod fun unlinkIdentity(call: PluginCall) = run(call) {
        val fingerprint=call.getString("fingerprint").orEmpty()
        require(fingerprint.matches(Regex("[0-9a-f]{64}")))
        cloud.json("DELETE","/rest/v1/authorized_public_identities?fingerprint=eq.$fingerprint",token=cloud.token())
        JSONObject().put("unlinked",true)
    }
    @PluginMethod fun identities(call: PluginCall) = run(call) {
        JSONObject().put("identities",cloud.records("authorized_public_identities","select=fingerprint,authorized_at"))
    }
    @PluginMethod fun legalVersions(call: PluginCall) = run(call) {
        val docs=JSONArray(cloud.json("GET","/legal"))
        val unique=JSONArray(); val kinds=HashSet<String>()
        for(i in 0 until docs.length()) { val row=docs.getJSONObject(i); if(kinds.add(row.getString("kind"))) unique.put(row) }
        JSONObject().put("documents",unique)
    }
    @PluginMethod fun readLegalVersion(call: PluginCall) = run(call) {
        val kind=call.getString("kind").orEmpty(); val version=call.getString("version").orEmpty()
        require(kind.matches(Regex("[a-z0-9_-]{1,40}")) && version.matches(Regex("[a-zA-Z0-9._-]{1,40}")))
        val docs=JSONArray(cloud.json("GET","/legal"))
        val doc=(0 until docs.length()).mapNotNull { docs.optJSONObject(it) }.firstOrNull { it.optString("kind")==kind && it.optString("version")==version }
        JSONObject().put("document",doc ?: JSONObject.NULL)
    }
    @PluginMethod fun acceptLegal(call: PluginCall) = run(call) {
        require(call.getBoolean("confirmed")==true)
        val kind=call.getString("kind").orEmpty(); val version=call.getString("version").orEmpty()
        require(kind.matches(Regex("[a-z0-9_-]{1,40}")) && version.matches(Regex("[a-zA-Z0-9._-]{1,40}")))
        if(cloud.records("legal_acceptances","kind=eq.$kind&version=eq.$version&select=kind").length()==0)
            cloud.putRecord("legal_acceptances",JSONObject().put("user_id",cloud.userId()).put("kind",kind).put("version",version))
        JSONObject().put("accepted",true)
    }
    @PluginMethod fun savePrivacy(call: PluginCall) = run(call) {
        val values=JSONObject().put("advertising_opt_in",call.getBoolean("advertisingOptIn")==true)
        val row=JSONObject().put("values",values)
        if (cloud.records("privacy","select=user_id").length()==0) cloud.putRecord("privacy",row.put("user_id",cloud.userId()))
        else cloud.putRecord("privacy",row,"user_id=eq."+cloud.userId())
        JSONObject().put("saved",true)
    }
    @PluginMethod fun report(call: PluginCall) = run(call) {
        val category=call.getString("category").orEmpty()
        val details=call.getString("details").orEmpty().trim()
        require(category in listOf("bug","abuse","security","support","other") && details.length in 1..2000)
        cloud.putRecord("reports",JSONObject().put("user_id",cloud.userId()).put("category",category).put("details",details))
        JSONObject().put("submitted",true)
    }
    private fun accountData(): JSONObject {
        val result=JSONObject().put("account",cloud.state())
        for (table in listOf("profiles","preferences","privacy","linked_devices","authorized_public_identities","legal_acceptances","reports")) {
            result.put(table,cloud.records(table,"select=*&limit=1000"))
        }
        return result
    }

    // Explicit export only. Content never enters the cloud or advertising SDK.
    private fun localData(): JSONObject = WeshDatabase(context).use { helper ->
        val db=helper.readableDatabase
        val result=JSONObject()
        db.rawQuery("SELECT fingerprint,display_name,created_at_ms FROM local_identity",null).use { row ->
            if(row.moveToFirst()) result.put("identity",JSONObject().put("fingerprint",row.getString(0)).put("alias",row.getString(1)).put("timestamp",row.getLong(2)))
        }
        val contacts=JSONArray()
        db.rawQuery("SELECT fingerprint,display_name,verified_at_ms,blocked_at_ms FROM contacts",null).use { row ->
            while(row.moveToNext()) contacts.put(JSONObject().put("fingerprint",row.getString(0)).put("alias",row.getString(1))
              .put("verified", !row.isNull(2)).put("blocked", !row.isNull(3)))
        }
        result.put("contacts",contacts)
        val messages=JSONArray(); var size=0
        db.rawQuery("SELECT m.conversation_id,m.id,m.direction,m.body,m.recorded_at_ms,c.peer_fingerprint FROM messages m JOIN conversations c ON c.id=m.conversation_id ORDER BY m.recorded_at_ms",null).use { row ->
            while(row.moveToNext()) {
                val body=ChatCipher.decrypt(row.getBlob(3),row.getString(0),row.getString(1),row.getString(2)).decodeToString()
                size+=body.length*4+512
                check(size <= 20*1024*1024)
                messages.put(JSONObject().put("id",row.getString(1)).put("direction",row.getString(2)).put("body",body).put("timestamp",row.getLong(4)).put("peer",row.getString(5)))
            }
        }
        result.put("messages",messages)
        val zones=JSONArray()
        db.rawQuery("SELECT id,name,notes,created_at_ms FROM private_zones",null).use { row ->
            while(row.moveToNext()) {
                val notes=if(row.isNull(2)) "" else ChatCipher.decrypt(row.getBlob(2),"private-zone",row.getString(0),"notes").decodeToString()
                size+=notes.length*4+512; check(size <= 20*1024*1024)
                zones.put(JSONObject().put("id",row.getString(0)).put("name",row.getString(1)).put("notes",notes).put("timestamp",row.getLong(3)))
            }
        }
        result.put("zones",zones)
    }

    private var exportBytes: ByteArray? = null
    @PluginMethod fun exportData(call: PluginCall) {
        if(call.getBoolean("confirmed")!=true) { call.reject("Confirmación requerida"); return }
        worker.execute {
            try {
                check(exportBytes==null)
                val mode=call.getString("mode")
                val data=if(mode=="local") localData() else if(mode=="account") accountData() else error("Modo inválido")
                exportBytes=data.toString(2).toByteArray()
                val intent=Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json")
                    .putExtra(Intent.EXTRA_TITLE,"WESH-"+mode+"-export.json")
                activity.runOnUiThread { startActivityForResult(call,intent,"finishExport") }
            } catch (_: Exception) { exportBytes?.fill(0); exportBytes=null; call.reject("No se pudo exportar; revisa la sesión o el tamaño de los datos.") }
        }
    }
    @ActivityCallback fun finishExport(call: PluginCall, result: ActivityResult) {
        worker.execute {
            val bytes=exportBytes
            try {
                val uri=result.data?.data
                if(result.resultCode!=Activity.RESULT_OK || uri==null || bytes==null) { call.resolve(JSObject().put("saved",false)); return@execute }
                context.contentResolver.openOutputStream(uri,"w")!!.use { it.write(bytes) }
                call.resolve(JSObject().put("saved",true))
            } catch (_: Exception) { call.reject("No se pudo guardar el archivo.") }
            finally { bytes?.fill(0); exportBytes=null }
        }
    }
    @PluginMethod fun openPermissions(call: PluginCall) {
        activity.runOnUiThread {
            runCatching { activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+context.packageName))) }
            call.resolve()
        }
    }
    @PluginMethod fun clearLocal(call: PluginCall) {
        if(call.getString("confirmation")!="BORRAR") { call.reject("Confirmación requerida"); return }
        activity.runOnUiThread { context.getSystemService(ActivityManager::class.java).clearApplicationUserData() }
    }
    override fun handleOnDestroy() { exportBytes?.fill(0); exportBytes=null; worker.shutdownNow() }
}
