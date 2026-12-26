package dev.mishakov.pockethub.mediapc

import android.os.SystemClock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Proxy
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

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
    private fun trust(pin:String)=object:X509TrustManager {
        override fun getAcceptedIssuers()=emptyArray<X509Certificate>()
        override fun checkClientTrusted(chain:Array<X509Certificate>,authType:String) { throw java.security.cert.CertificateException("unexpected client certificate") }
        override fun checkServerTrusted(chain:Array<X509Certificate>,authType:String) {
            if(chain.isEmpty()||!matches(chain[0],pin)) throw java.security.cert.CertificateException("PC identity mismatch")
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
        val trust=trust(pin)
        val factory=SSLContext.getInstance("TLS").apply {init(null,arrayOf(trust),SecureRandom())}.socketFactory
        val callBudget=(deadline-now()).also {require(it>0)}.coerceAtMost(2500L)
        val oneWireRequest=AtomicBoolean()
        val client=OkHttpClient.Builder()
            .sslSocketFactory(factory,trust)
            .hostnameVerifier { expected,session ->
                expected==host && (session.peerCertificates.firstOrNull() as? X509Certificate)?.let { matches(it,pin) }==true
            }
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .protocols(listOf(Protocol.HTTP_1_1))
            .proxy(Proxy.NO_PROXY)
            .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
            .authenticator(okhttp3.Authenticator.NONE).proxyAuthenticator(okhttp3.Authenticator.NONE)
            .connectionPool(ConnectionPool(0,1,TimeUnit.SECONDS))
            .callTimeout(callBudget,TimeUnit.MILLISECONDS)
            .connectTimeout(minOf(callBudget,1400),TimeUnit.MILLISECONDS)
            .readTimeout(minOf(callBudget,1400),TimeUnit.MILLISECONDS)
            .writeTimeout(minOf(callBudget,1400),TimeUnit.MILLISECONDS)
            // Also reject any implicit follow-up request before writing a second HTTP request.
            .addNetworkInterceptor { chain ->
                if(!oneWireRequest.compareAndSet(false,true)||now()>=deadline)throw IOException("request expired")
                chain.proceed(chain.request())
            }.build()
        val builder=Request.Builder().url("https://$host:${MediaPcProtocol.PORT}/pw010/v1$path")
            .header("Accept","application/json").header("Accept-Encoding","identity").header("Connection","close")
        if(clientId!=null&&credential!=null) {
            require(MediaPcProtocol.uuid(clientId)&&MediaPcProtocol.secret(credential))
            builder.header("X-PW010-Client-Id",clientId).header("Authorization","Bearer $credential")
        }
        val bytes=body?.let{MediaPcProtocol.bytes(it,MediaPcProtocol.REQUEST_LIMIT)}
        if(bytes==null)builder.get() else builder.post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
        try {
            require(now()<deadline)
            client.newCall(builder.build()).execute().use { response ->
                if(response.code!=200)throw MediaPcHttpException(response.code)
                val source=requireNotNull(response.body)
                require(source.contentLength() in -1L..MediaPcProtocol.RESPONSE_LIMIT.toLong())
                require(source.contentType()?.let{it.type=="application"&&it.subtype=="json"}==true)
                val output=ByteArrayOutputStream()
                source.byteStream().use { src ->
                    val buffer=ByteArray(1024)
                    while(true) {
                        require(now()<deadline)
                        val count=src.read(buffer)
                        if(count<0)break
                        require(output.size()+count<=MediaPcProtocol.RESPONSE_LIMIT)
                        output.write(buffer,0,count)
                    }
                }
                require(now()<deadline)
                return MediaPcProtocol.obj(output.toByteArray(),MediaPcProtocol.RESPONSE_LIMIT)
            }
        } finally {
            bytes?.fill(0)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
}
