package dev.mishakov.pockethub.mediapc

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class MediaPcProtocolTest {
    private val pc="11111111-1111-4111-8111-111111111111"
    private val other="22222222-2222-4222-8222-222222222222"
    private val id="33333333-3333-4333-8333-333333333333"
    private val instance="44444444-4444-4444-8444-444444444444"
    private val session="55555555-5555-4555-8555-555555555555"
    private val token="A".repeat(43)
    private val pin="a".repeat(64)
    private val peer=MediaPcPeer(pc,"Тестовый ПК","192.168.1.2",pin,other,token)
    private fun qr(host:String="192.168.1.2")="pockethub-media://pair?v=1&host=$host&port=47610&pc=$pc&pin=$pin&proof=$token"
    private fun state(status:String="ready")=JSONObject().put("pcId",pc).put("pcName","Тестовый ПК")
        .put("instanceId",instance).put("available",status=="ready")
        .put("sessionId",if(status=="ready")session else "").put("revision",if(status=="ready")"1" else "")
        .put("stateToken",if(status=="ready")token else "").put("playing",false)
        .put("title","Синтетический трек").put("artist","Автор")
        .put("capabilities",JSONObject().put("playPause",status=="ready").put("previous",status=="ready").put("next",status=="ready"))
        .put("status",status)
    private fun request(op:String,command:Boolean=false)=JSONObject().put("v",1).put("requestId",id).put("op",op).apply {
        if(op!="list")put("pcId",pc)
        if(command)put("command",JSONObject().put("requestId",id).put("pcId",pc).put("instanceId",instance).put("sessionId",session)
            .put("revision","1").put("stateToken",token).put("action","setPlaying").put("playing",true))
    }
    private fun bytes(j:JSONObject)=MediaPcProtocol.bytes(j,4096)
    @Test fun sharedAppShelfGoldenContractMatchesExactPcFixture() {
        val raw=javaClass.getResourceAsStream("/pw010/pw010-wire.json")!!.use {it.readBytes()}
        val fixture=MediaPcProtocol.obj(raw,8192)
        val code=MediaPcProtocol.parseQr(fixture.getString("qr"))
        assertEquals("192.168.10.20",code.host)
        val before=MediaPcProtocol.state(fixture.getJSONObject("state"),code.pcId)
        val command=fixture.getJSONObject("command")
        val id=command.getString("requestId")
        val request=JSONObject().put("v",1).put("requestId",id).put("op","command").put("pcId",code.pcId).put("command",command)
        assertEquals(id,MediaPcProtocol.request(bytes(request)).id)
        val result=fixture.getJSONObject("response")
        assertEquals("accepted",result.getString("result"))
        val after=MediaPcProtocol.state(result.getJSONObject("state"),code.pcId)
        assertEquals("7",before.getString("revision"));assertFalse(before.getBoolean("playing"))
        assertEquals("8",after.getString("revision"));assertTrue(after.getBoolean("playing"))
        request.put("requestId",fixture.getJSONObject("invalid").getString("badRequestId"))
        assertTrue(runCatching {MediaPcProtocol.request(bytes(request))}.isFailure)
        assertTrue(runCatching {MediaPcProtocol.request(ByteArray(fixture.getJSONObject("invalid").getInt("oversizedBodyBytes")))}.isFailure)
        val invalid=fixture.getJSONObject("invalid")
        assertFalse(MediaPcProtocol.uuid(invalid.getString("nilUuid")))
        assertEquals(invalid.getString("normalizedLabel"),MediaPcProtocol.label(invalid.getString("formatLabel"),64))
        for(key in listOf("invalidUtf8Hex","utf8BomHex","utf16LeHex")) {
            val malformed=invalid.getString(key).chunked(2).map{it.toInt(16).toByte()}.toByteArray()
            assertTrue(key,runCatching {MediaPcProtocol.obj(malformed,8192)}.isFailure)
        }
        assertEquals("A B C",MediaPcProtocol.label("A\tB\u00A0C\u202E",64))
    }

    @Test fun strictPairUriAndCanonicalCredentials() {
        assertEquals(pc,MediaPcProtocol.parseQr(qr()).pcId)
        for(h in listOf("127.0.0.1","8.8.8.8","169.254.1.1","192.168.001.2","[::1]","host.local","192.168.0.999","172.32.0.1")) {
            assertTrue(h,runCatching {MediaPcProtocol.parseQr(qr(h))}.isFailure)
        }
        for(raw in listOf(qr()+"&host=10.0.0.1",qr()+"#x",qr().replace("://pair","://me@pair"),qr().replace("://pair","://pair/x"),
            qr().replace("47610","443"),qr().replace(pin,pin.uppercase()),qr().replace(token,"B".repeat(43)),qr().replace(pc,"bad"),qr().replace("v=1","v=2"))) {
            assertTrue(runCatching {MediaPcProtocol.parseQr(raw)}.isFailure)
        }
    }
    @Test fun strictWireAndStateRejectsMismatchesDuplicateFieldsAndWrongTypes() {
        assertEquals(id,MediaPcProtocol.request(bytes(request("command",true))).id)
        assertEquals("ready",MediaPcProtocol.state(state(),pc).getString("status"))
        assertFalse(MediaPcProtocol.state(state("noSession"),pc).getBoolean("available"))
        assertTrue(runCatching {MediaPcProtocol.request(bytes(request("command",true).apply {
            getJSONObject("command").put("pcId",other)
        }))}.isFailure)
        assertTrue(runCatching {MediaPcProtocol.request(bytes(request("command",true).apply {
            getJSONObject("command").put("playing","true")
        }))}.isFailure)
        assertTrue(runCatching {MediaPcProtocol.request("""{"v":1,"requestId":"$id","op":"list","op":"state"}""".encodeToByteArray())}.isFailure)
        assertTrue(runCatching {MediaPcProtocol.state(state("busy").put("stateToken",token),pc)}.isFailure)
        assertTrue(runCatching {MediaPcProtocol.state(state().put("pcId",other),pc)}.isFailure)
        assertTrue(runCatching {MediaPcProtocol.request(ByteArray(4097))}.isFailure)
    }
    @Test fun relayAuthorizationNoQueueNoRetryAndNoCredentialInResponses() {
        var cfg=MediaPcConfig(false,"watch",listOf(peer))
        val access=object:MediaPcConfigAccess{
            override fun read()=cfg
            override fun update(change:(MediaPcConfig)->MediaPcConfig)=change(cfg).also {cfg=it}
        }
        var calls=0;var fail=false
        val transport=object:MediaPcTransport {
            override fun get(peer:MediaPcPeer,path:String,deadline:Long)=state().also{calls++}
            override fun post(peer:MediaPcPeer,path:String,body:JSONObject,deadline:Long):JSONObject{
                calls++;if(fail)throw IOException()
                return JSONObject().put("result","accepted").put("state",state().put("playing",true))
            }
            override fun start(code:MediaPcProtocol.PairCode,clientId:String,name:String,credential:String,deadline:Long)=error("not used")
        }
        val seen=mutableSetOf<String>()
        var near=true
        val relay=MediaPcRelay(access,transport,{node,_->near&&node=="watch"},{100},{key,_->!seen.add(key)})
        fun send(op:String,from:String="watch",deadline:Long=3000)=MediaPcProtocol.obj(relay.handle(from,bytes(request(op,op=="command")),deadline),8192)
        assertEquals("disabled",send("state").getString("status"))
        cfg=MediaPcConfig(true,"watch",listOf(peer))
        assertEquals("denied",send("state","other-watch").getString("status"))
        near=false;assertEquals("offline",send("state").getString("status"));near=true
        assertEquals("offline",send("command",deadline=100).getString("status"))
        val list=send("list");assertEquals(pc,list.getJSONArray("pcs").getJSONObject(0).getString("pcId"))
        assertFalse(list.toString().contains(token));assertFalse(list.toString().contains(pin));assertEquals(0,calls)
        assertEquals("ok",send("state").getString("status"));assertEquals(1,calls)
        fail=true;assertEquals("unknown",send("command").getString("status"));assertEquals(2,calls)
        fail=false;assertEquals("unknown",send("command").getString("status"));assertEquals(2,calls)
        cfg=MediaPcConfig(true,"other-watch",listOf(peer))
        assertEquals("denied",send("command").getString("status"));assertEquals(2,calls)
    }
}
