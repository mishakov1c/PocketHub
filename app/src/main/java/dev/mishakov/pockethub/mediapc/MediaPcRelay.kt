package dev.mishakov.pockethub.mediapc

import android.content.Context
import android.os.SystemClock
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import dev.mishakov.pockethub.mediapc.MediaPcProtocol.text
import dev.mishakov.pockethub.mediapc.MediaPcProtocol.requireKeys

internal class MediaPcRelay(
    private val store:MediaPcConfigAccess,
    private val transport:MediaPcTransport,
    private val nearby:(String,Long)->Boolean,
    private val now:()->Long,
    private val duplicate:(String,Long)->Boolean
) {
    fun handle(node:String,raw:ByteArray,deadline:Long):ByteArray {
        val req=runCatching { MediaPcProtocol.request(raw) }.getOrElse { return byteArrayOf() }
        fun reply(status:String,fill:(JSONObject)->Unit={}):ByteArray =
            MediaPcProtocol.bytes(MediaPcProtocol.envelope(req.id,status).also(fill),MediaPcProtocol.RESPONSE_LIMIT)
        val cfg=runCatching {store.read()}.getOrElse { return reply("disabled") }
        if(!cfg.enabled) return reply("disabled")
        if(node!=cfg.watchId||node.isBlank())return reply("denied")
        if(now()>=deadline||!runCatching {nearby(node,deadline)}.getOrDefault(false))return reply("offline")
        if(req.op=="list") {
            val latest=runCatching {store.read()}.getOrElse {return reply("disabled")}
            if(!latest.enabled||latest.watchId!=node)return reply("denied")
            val pcs=JSONArray();latest.pcs.forEach {p->pcs.put(JSONObject().put("pcId",p.pcId).put("pcName",p.pcName))}
            return reply("ok") { it.put("pcs",pcs) }
        }
        val peer=cfg.pcs.firstOrNull {it.pcId==req.pcId}?:return reply("denied")
        val latest=runCatching {store.read()}.getOrElse {return reply("disabled")}
        fun authorized(config:MediaPcConfig)=config.enabled&&config.watchId==node&&config.pcs.any{it.same(peer)}
        fun stillAuthorized()=runCatching{authorized(store.read())}.getOrDefault(false)
        if(!authorized(latest))return reply("denied")
        if(now()>=deadline)return reply("offline")
        return try {
            if(req.op=="state") {
                val state=MediaPcProtocol.state(transport.get(peer,"/state",deadline),peer.pcId)
                if(!stillAuthorized()) reply("denied") else reply("ok"){it.put("state",state)}
            } else {
                // Never repeat a mutation when the response was lost. PC also deduplicates request IDs.
                if(duplicate(req.id,now())) return reply("unknown")
                val j=transport.post(peer,"/command",requireNotNull(req.command).json,deadline)
                j.requireKeys(setOf("result","state"))
                val result=j.text("result",16)
                require(result in setOf("accepted","already","stale","unavailable","busy","denied","failed"))
                val state=MediaPcProtocol.state(j.getJSONObject("state"),peer.pcId)
                if(!stillAuthorized()) reply("unknown") else reply("ok"){it.put("result",result).put("state",state)}
            }
        } catch(e:MediaPcHttpException) {
            reply(when(e.status){401->"denied";429->"busy";400->"invalid";else->if(req.op=="command")"unknown" else "offline"})
        } catch(_:Exception) { reply(if(req.op=="command")"unknown" else "offline") }
    }
}

/** A short manifest-bound RPC, no foreground service, timer, work queue, or persistent connection. */
class MediaPcListenerService:WearableListenerService() {
    companion object {
        private val active=AtomicBoolean()
        private val worker=Executors.newSingleThreadExecutor()
        private val seen=linkedMapOf<String,Long>()
        @Synchronized private fun duplicate(id:String,now:Long):Boolean {
            seen.entries.removeAll { now-it.value>30_000 }
            if(seen.containsKey(id))return true
            if(seen.size>=128)return true
            seen[id]=now
            return false
        }
    }
    override fun onRequest(nodeId:String,path:String,request:ByteArray):Task<ByteArray> {
        if(path!=MediaPcProtocol.PATH||request.size !in 1..MediaPcProtocol.REQUEST_LIMIT)return Tasks.forResult(byteArrayOf())
        if(!active.compareAndSet(false,true)) {
            val reply=runCatching {
                val req=MediaPcProtocol.request(request)
                MediaPcProtocol.bytes(MediaPcProtocol.envelope(req.id,"busy"),MediaPcProtocol.RESPONSE_LIMIT)
            }.getOrDefault(byteArrayOf())
            return Tasks.forResult(reply)
        }
        val copy=request.copyOf()
        val completion=TaskCompletionSource<ByteArray>()
        val deadline=SystemClock.elapsedRealtime()+2500
        try {
            worker.execute {
                try {
                    val relay=MediaPcRelay(MediaPcStore(applicationContext),PinnedMediaPcTransport(),{ node,until->
                        val left=(until-SystemClock.elapsedRealtime()).coerceAtMost(650)
                        if(left<=0)false else Tasks.await(Wearable.getNodeClient(applicationContext).connectedNodes,left,TimeUnit.MILLISECONDS)
                            .any {it.id==node&&it.isNearby}
                    },SystemClock::elapsedRealtime,::duplicate)
                    completion.trySetResult(relay.handle(nodeId,copy,deadline))
                } catch(_:Exception) { completion.trySetResult(byteArrayOf()) }
                finally {copy.fill(0);active.set(false)}
            }
        } catch(_:Exception) {copy.fill(0);active.set(false);completion.trySetResult(byteArrayOf())}
        return completion.task
    }
}

internal object MediaPcCapability {
    private fun task(context:Context,config:MediaPcConfig):Task<Void> {
        val client=Wearable.getCapabilityClient(context.applicationContext)
        return if(config.enabled&&config.watchId.isNotBlank())client.addLocalCapability(MediaPcProtocol.CAPABILITY)
        else client.removeLocalCapability(MediaPcProtocol.CAPABILITY)
    }
    fun reconcile(context:Context,config:MediaPcConfig) { runCatching { task(context,config) } }
    fun announce(context:Context,config:MediaPcConfig):Boolean =
        runCatching { Tasks.await(task(context,config),2,TimeUnit.SECONDS);true }.getOrDefault(false)
}
