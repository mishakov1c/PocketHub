package dev.mishakov.pockethub.mediapc

import android.os.SystemClock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

internal class MediaPcHttpException(val status:Int): Exception("PC request rejected")
internal interface MediaPcTransport {
    fun get(peer:MediaPcPeer,path:String,deadline:Long):JSONObject
    fun post(peer:MediaPcPeer,path:String,body:JSONObject,deadline:Long):JSONObject
    fun start(code:MediaPcProtocol.PairCode,clientId:String,name:String,credential:String,deadline:Long):JSONObject
}
internal class PinnedMediaPcTransport(private val now:()->Long=SystemClock::elapsedRealtime):MediaPcTransport {
    private fun matches(cert:X509Certificate,pin:String):Boolean {
        val hash=MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it.toInt() and 255) }
        return hash==pin && runCatching { cert.checkValidity();true }.getOrDefault(false)
    }
    private fun factory(pin:String):SSLSocketFactory {
        val trust=object:X509TrustManager {
            override fun getAcceptedIssuers()=emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain:Array<X509Certificate>,authType:String) { throw java.security.cert.CertificateException("unexpected client certificate") }
            override fun checkServerTrusted(chain:Array<X509Certificate>,authType:String) {
                if(chain.isEmpty()||!matches(chain[0],pin)) throw java.security.cert.CertificateException("PC identity mismatch")
            }
        }
        val delegate=SSLContext.getInstance("TLS").apply {init(null,arrayOf(trust),SecureRandom())}.socketFactory
        return object:SSLSocketFactory() {
            fun restrict(socket:Socket):Socket = (socket as SSLSocket).apply {
                enabledProtocols=supportedProtocols.filter { it=="TLSv1.2"||it=="TLSv1.3" }.toTypedArray()
            }
            override fun getDefaultCipherSuites()=delegate.defaultCipherSuites
            override fun getSupportedCipherSuites()=delegate.supportedCipherSuites
            override fun createSocket()=restrict(delegate.createSocket())
            override fun createSocket(s:Socket,host:String,port:Int,autoClose:Boolean)=restrict(delegate.createSocket(s,host,port,autoClose))
            override fun createSocket(host:String,port:Int)=restrict(delegate.createSocket(host,port))
            override fun createSocket(host:String,port:Int,localHost:InetAddress,localPort:Int)=restrict(delegate.createSocket(host,port,localHost,localPort))
            override fun createSocket(host:InetAddress,port:Int)=restrict(delegate.createSocket(host,port))
            override fun createSocket(address:InetAddress,port:Int,localAddress:InetAddress,localPort:Int)=restrict(delegate.createSocket(address,port,localAddress,localPort))
        }
    }
    override fun get(peer:MediaPcPeer,path:String,deadline:Long):JSONObject {
        require(path in setOf("/pair/status","/state"))
        return request(peer.host,peer.pin,path,peer.clientId,peer.credential,null,deadline)
    }
    override fun post(peer:MediaPcPeer,path:String,body:JSONObject,deadline:Long):JSONObject {
        require(path=="/command")
        return request(peer.host,peer.pin,path,peer.clientId,peer.credential,body,deadline)
    }
    override fun start(code:MediaPcProtocol.PairCode,clientId:String,name:String,credential:String,deadline:Long):JSONObject {
        require(MediaPcProtocol.uuid(clientId)&&MediaPcProtocol.secret(credential))
        val body=JSONObject().put("proof",code.proof).put("clientId",clientId).put("clientName",MediaPcProtocol.label(name,64).ifEmpty { "PocketHub" }).put("credential",credential)
        return request(code.host,code.pin,"/pair/start",null,null,body,deadline)
    }
    private fun request(host:String,pin:String,path:String,clientId:String?,credential:String?,body:JSONObject?,deadline:Long):JSONObject {
        require(MediaPcProtocol.privateHost(host)&&MediaPcProtocol.pin(pin))
        fun remaining()=(deadline-now()).also { require(it>0) }.coerceAtMost(1400L).toInt()
        val url=URL("https://$host:${MediaPcProtocol.PORT}/pw010/v1$path")
        val c=url.openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        try {
            c.sslSocketFactory=factory(pin)
            c.hostnameVerifier=javax.net.ssl.HostnameVerifier { expected,session ->
                expected==host && (session.peerCertificates.firstOrNull() as? X509Certificate)?.let { matches(it,pin) }==true
            }
            c.instanceFollowRedirects=false
            c.useCaches=false
            c.requestMethod=if(body==null) "GET" else "POST"
            c.connectTimeout=remaining();c.readTimeout=remaining()
            c.setRequestProperty("Accept","application/json")
            c.setRequestProperty("Connection","close")
            if(clientId!=null&&credential!=null) {
                require(MediaPcProtocol.uuid(clientId)&&MediaPcProtocol.secret(credential))
                c.setRequestProperty("X-PW010-Client-Id",clientId)
                c.setRequestProperty("Authorization","Bearer $credential")
            }
            if(body!=null) {
                val bytes=MediaPcProtocol.bytes(body,MediaPcProtocol.REQUEST_LIMIT)
                try {
                    c.doOutput=true;c.setRequestProperty("Content-Type","application/json; charset=utf-8")
                    c.setFixedLengthStreamingMode(bytes.size)
                    c.outputStream.use { out -> require(now()<deadline);out.write(bytes) }
                } finally { bytes.fill(0) }
            }
            c.readTimeout=remaining()
            val code=c.responseCode
            if(code!=200) throw MediaPcHttpException(code)
            require(c.contentLength in -1..MediaPcProtocol.RESPONSE_LIMIT)
            require(c.contentType?.substringBefore(';')?.trim()?.equals("application/json",ignoreCase=true)==true)
            val output=ByteArrayOutputStream()
            c.inputStream.use { src ->
                val buffer=ByteArray(1024)
                while(true) {
                    c.readTimeout=remaining()
                    val count=src.read(buffer)
                    if(count<0) break
                    require(output.size()+count<=MediaPcProtocol.RESPONSE_LIMIT)
                    output.write(buffer,0,count)
                }
            }
            require(now()<deadline)
            return MediaPcProtocol.obj(output.toByteArray(),MediaPcProtocol.RESPONSE_LIMIT)
        } finally { c.disconnect() }
    }
}
