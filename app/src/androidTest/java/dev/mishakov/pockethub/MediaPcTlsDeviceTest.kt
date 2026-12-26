package dev.mishakov.pockethub

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mishakov.pockethub.mediapc.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** CI host-only synthetic endpoint. No real pair or real MediaSession. */
@RunWith(AndroidJUnit4::class)
class MediaPcTlsDeviceTest {
    @Test fun actualTlsPinPairAndCommandRejectsWrongCertificate()=runBlocking {
        val pin=requireNotNull(InstrumentationRegistry.getArguments().getString("pw010Pin"))
        val pc="11111111-1111-4111-8111-111111111111"
        val token="A".repeat(43)
        fun qr(p:String)=MediaPcProtocol.parseQr("pockethub-media://pair?v=1&host=10.0.2.2&port=47610&pc=$pc&pin=$p&proof=$token")
        val transport=PinnedMediaPcTransport()
        val pair=MediaPcPairing(transport).pair(qr(pin)){}
        assertEquals(pc,pair.pcId)
        assertEquals("Синтетический ПК",pair.pcName)
        val state=MediaPcProtocol.state(transport.get(pair,"/state",SystemClock.elapsedRealtime()+2500),pc)
        assertFalse(state.getBoolean("playing"))
        val command=JSONObject().put("requestId",UUID.randomUUID().toString()).put("pcId",pc)
            .put("instanceId",state.getString("instanceId")).put("sessionId",state.getString("sessionId"))
            .put("revision",state.getString("revision")).put("stateToken",state.getString("stateToken"))
            .put("action","setPlaying").put("playing",true)
        val reply=transport.post(pair,"/command",command,SystemClock.elapsedRealtime()+2500)
        assertEquals("accepted",reply.getString("result"))
        assertTrue(MediaPcProtocol.state(reply.getJSONObject("state"),pc).getBoolean("playing"))
        val wrong=MediaPcPeer(pair.pcId,pair.pcName,pair.host,if(pin=="a".repeat(64))"b".repeat(64)else"a".repeat(64),pair.clientId,pair.credential)
        assertTrue(runCatching {transport.get(wrong,"/state",SystemClock.elapsedRealtime()+2500)}.isFailure)
        // Test the same relay core with the real encrypted store and HTTPS while
        // the disposable device screen is off. Synthetic nearby transport only.
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val store=MediaPcStore(instrumentation.targetContext)
        val pm=requireNotNull(instrumentation.targetContext.getSystemService(android.os.PowerManager::class.java))
        val automation=instrumentation.uiAutomation
        fun shell(command:String) { android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use {it.readBytes()} }
        store.update {MediaPcConfig(true,"ci-synthetic-watch",listOf(pair))}
        try {
            shell("input keyevent 223")
            repeat(40) {if(pm.isInteractive)Thread.sleep(100)}
            assertFalse("synthetic phone screen is off",pm.isInteractive)
            var nearby=true
            val seen=mutableSetOf<String>()
            val relay=MediaPcRelay(store,transport,{node,_->nearby&&node=="ci-synthetic-watch"},SystemClock::elapsedRealtime,{id,_->!seen.add(id)})
            val nextId=UUID.randomUUID().toString()
            val request=MediaPcProtocol.envelope(nextId,"unused").apply {
                remove("status");put("op","command");put("pcId",pc)
                put("command",JSONObject(command.toString()).put("requestId",nextId).put("playing",false))
            }
            fun invoke()=MediaPcProtocol.obj(relay.handle("ci-synthetic-watch",MediaPcProtocol.bytes(request,4096),SystemClock.elapsedRealtime()+2500),8192)
            val relayed=invoke()
            assertEquals("ok",relayed.getString("status"));assertFalse(relayed.getJSONObject("state").getBoolean("playing"))
            assertEquals("unknown",invoke().getString("status"))
            nearby=false
            val disconnectedId=UUID.randomUUID().toString()
            request.put("requestId",disconnectedId);request.getJSONObject("command").put("requestId",disconnectedId).put("playing",true)
            assertEquals("offline",invoke().getString("status"))
            assertFalse(transport.get(pair,"/state",SystemClock.elapsedRealtime()+2500).getBoolean("playing"))
        } finally {
            store.update {MediaPcConfig()}
            shell("input keyevent 224")
            shell("wm dismiss-keyguard")
        }

    }
}
