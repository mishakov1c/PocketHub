package dev.mishakov.pockethub.mediapc

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject
import org.json.JSONArray

internal class MediaPcPeer(val pcId:String,val pcName:String,val host:String,val pin:String,val clientId:String,val credential:String) {
    override fun toString() = "MediaPcPeer([redacted])"
    fun same(other:MediaPcPeer) = pcId==other.pcId && host==other.host && pin==other.pin && clientId==other.clientId && credential==other.credential
}
internal class MediaPcConfig(val enabled:Boolean=false,val watchId:String="",val pcs:List<MediaPcPeer> = emptyList(),val watchLabel:String="") {
    override fun toString() = "MediaPcConfig([redacted])"
}
internal interface MediaPcConfigAccess { fun read(): MediaPcConfig; fun update(change:(MediaPcConfig)->MediaPcConfig): MediaPcConfig }
internal class MediaPcStore(context:Context) : MediaPcConfigAccess {
    private val file=AtomicFile(File(context.applicationContext.noBackupFilesDir,"pw010-media-pc-v1"))
    companion object { private val lock=Any(); private const val ALIAS="ph-pw010-media-pc-local-1"; private val aad="pw010-media-pc-v1".encodeToByteArray() }
    private fun key(create:Boolean):SecretKey {
        val ks=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val current=ks.getKey(ALIAS,null)
        if(current!=null) return current as SecretKey
        require(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    private fun validate(c:MediaPcConfig):MediaPcConfig {
        require(c.watchLabel.length<=64 && c.watchLabel==MediaPcProtocol.label(c.watchLabel,64))
        require(c.watchId.length<=128 && c.watchId.none { it.isISOControl() } && (!c.enabled || c.watchId.isNotBlank()))
        require(c.pcs.size<=MediaPcProtocol.MAX_PCS && c.pcs.map { it.pcId }.distinct().size==c.pcs.size)
        for(p in c.pcs) require(MediaPcProtocol.uuid(p.pcId)&&MediaPcProtocol.uuid(p.clientId)&&MediaPcProtocol.privateHost(p.host)&&MediaPcProtocol.pin(p.pin)&&MediaPcProtocol.secret(p.credential)&&p.pcName.length in 1..64)
        return c
    }
    override fun read()=synchronized(lock) {
        if(!file.baseFile.exists()&&!File(file.baseFile.path+".bak").exists()) MediaPcConfig()
        else {
            val encrypted=file.openRead().use { src ->
                val out=java.io.ByteArrayOutputStream()
                val buffer=ByteArray(1024)
                while(true) {
                    val n=src.read(buffer)
                    if(n<0)break
                    require(out.size()+n<=32768)
                    out.write(buffer,0,n)
                }
                out.toByteArray()
            }
            require(encrypted.size in 29..32768 && encrypted[0].toInt()==1)
            val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,encrypted.copyOfRange(1,13)));updateAAD(aad) }
            val raw=cipher.doFinal(encrypted,13,encrypted.size-13)
            try {
                val j=MediaPcProtocol.obj(raw,32768); require(j.getInt("v")==1)
                val pcs=j.getJSONArray("pcs");require(pcs.length()<=MediaPcProtocol.MAX_PCS)
                validate(MediaPcConfig(j.getBoolean("enabled"),j.getString("watchId"), List(pcs.length()){ i->
                    pcs.getJSONObject(i).let { p-> MediaPcPeer(p.getString("pcId"),p.getString("pcName"),p.getString("host"),p.getString("pin"),p.getString("clientId"),p.getString("credential")) }
                },j.optString("watchLabel","")))
            } finally { raw.fill(0) }
        }
    }
    override fun update(change:(MediaPcConfig)->MediaPcConfig)=synchronized(lock) {
        val exists=file.baseFile.exists()||File(file.baseFile.path+".bak").exists()
        val next=validate(change(read()))
        val pcs=JSONArray();next.pcs.forEach { p->pcs.put(JSONObject().put("pcId",p.pcId).put("pcName",p.pcName).put("host",p.host).put("pin",p.pin).put("clientId",p.clientId).put("credential",p.credential)) }
        val raw=JSONObject().put("v",1).put("enabled",next.enabled).put("watchId",next.watchId).put("watchLabel",next.watchLabel).put("pcs",pcs).toString().encodeToByteArray()
        val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE,key(!exists));updateAAD(aad) }
        val encrypted=try { byteArrayOf(1)+cipher.iv+cipher.doFinal(raw) } finally { raw.fill(0) }
        require(cipher.iv.size==12 && encrypted.size<=32768)
        val out=file.startWrite()
        try { out.write(encrypted);file.finishWrite(out) } catch(e:Exception) { file.failWrite(out);throw e }
        next
    }
}
