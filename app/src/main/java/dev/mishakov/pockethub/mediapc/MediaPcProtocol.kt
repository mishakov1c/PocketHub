package dev.mishakov.pockethub.mediapc

import org.json.JSONObject
import java.net.URI
import java.util.UUID

internal object MediaPcProtocol {
    const val PATH = "/pockethub-media-pc/v1/rpc"
    const val CAPABILITY = "pockethub_media_pc_v1"
    const val PORT = 47610
    const val REQUEST_LIMIT = 4096
    const val RESPONSE_LIMIT = 8192
    const val MAX_PCS = 8
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val secret = Regex("[A-Za-z0-9_-]{43}")
    private val sha = Regex("[0-9a-f]{64}")
    private val revision = Regex("[1-9][0-9]{0,18}")
    private fun validRevision(value:String)=revision.matches(value)&&value.toLongOrNull()?.let { it>0 }==true
    fun uuid(value: String) = value!="00000000-0000-0000-0000-000000000000" && value.matches(uuid) && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
    fun secret(value: String): Boolean {
        if (!value.matches(secret)) return false
        return runCatching {
            val data = java.util.Base64.getUrlDecoder().decode(value)
            data.size == 32 && java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(data) == value
        }.getOrDefault(false)
    }
    fun secret() = java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also(java.security.SecureRandom()::nextBytes))
    fun pin(value: String) = value.matches(sha)
    fun privateHost(value: String): Boolean {
        val pieces = value.split('.')
        if (pieces.size != 4 || pieces.any { it.isEmpty() || it.length > 3 || it.any { c -> c !in '0'..'9' } || it.length > 1 && it[0] == '0' }) return false
        val a = pieces.map { it.toInt() }
        if (a.any { it !in 0..255 }) return false
        return a[0] == 10 || a[0] == 192 && a[1] == 168 || a[0] == 172 && a[1] in 16..31
    }
    fun label(value: String, max: Int): String {
        val safe=StringBuilder()
        var i=0
        while(i<value.length) {
            val point=value.codePointAt(i)
            i+=Character.charCount(point)
            when {
                Character.getType(point)==Character.FORMAT.toInt() -> Unit
                Character.isISOControl(point)||Character.isWhitespace(point)||Character.isSpaceChar(point) -> safe.append(' ')
                point in 0xd800..0xdfff -> Unit
                else -> safe.appendCodePoint(point)
            }
        }
        return safe.toString().trim().take(max).trimEnd {it.isHighSurrogate()}
    }
    fun obj(data: ByteArray, max: Int): JSONObject {
        require(data.size in 1..max)
        val raw = data.decodeToString(throwOnInvalidSequence = true)
        require(raw.firstOrNull()!='\uFEFF')
        val reader = android.util.JsonReader(raw.reader()).apply { isLenient = false }
        fun value(depth:Int):Any {
            require(depth<=12)
            return when(reader.peek()) {
                android.util.JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    val out=JSONObject()
                    val seen=HashSet<String>()
                    while(reader.hasNext()) {
                        val key=reader.nextName()
                        require(seen.add(key)&&seen.size<=64)
                        out.put(key,value(depth+1))
                    }
                    reader.endObject();out
                }
                android.util.JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    val out=org.json.JSONArray()
                    while(reader.hasNext()) {require(out.length()<64);out.put(value(depth+1))}
                    reader.endArray();out
                }
                android.util.JsonToken.STRING -> reader.nextString()
                android.util.JsonToken.BOOLEAN -> reader.nextBoolean()
                android.util.JsonToken.NUMBER -> reader.nextString().also { require(it.matches(Regex("0|[1-9][0-9]{0,8}"))) }.toInt()
                else -> error("invalid JSON")
            }
        }
        return reader.use { val out=value(0) as? JSONObject ?: error("invalid object");require(reader.peek()==android.util.JsonToken.END_DOCUMENT);out }
    }
    fun bytes(json: JSONObject, max: Int): ByteArray =
        json.toString().encodeToByteArray(throwOnInvalidSequence = true).also { require(it.size in 1..max) }
    fun JSONObject.requireKeys(required: Set<String>, optional: Set<String> = emptySet()) {
        val keys = keys().asSequence().toSet()
        require(keys.containsAll(required) && keys.all { it in required || it in optional })
    }
    fun JSONObject.text(name: String, max: Int): String = (get(name) as? String ?: error("invalid field")).also { require(it.length <= max) }
    fun JSONObject.bool(name: String) = get(name) as? Boolean ?: error("invalid boolean")
    fun JSONObject.version() { require(get("v") is Int && getInt("v") == 1) }

    class PairCode(val host: String, val pcId: String, val pin: String, val proof: String) {
        override fun toString() = "PairCode([redacted])"
    }
    fun parseQr(raw: String): PairCode {
        require(raw.length in 1..500 && raw.all { it in '!'..'~' })
        val uri = URI(raw)
        require(uri.scheme == "pockethub-media" && uri.rawAuthority == "pair" && uri.rawPath.isEmpty() &&
            uri.rawFragment == null && uri.userInfo == null)
        val pairs = requireNotNull(uri.rawQuery).split('&').map { it.split('=', limit = 2) }
        require(pairs.size == 6 && pairs.all { it.size == 2 })
        val p = pairs.associate { it[0] to it[1] }
        require(p.keys == setOf("v","host","port","pc","pin","proof") && p["v"] == "1" && p["port"] == PORT.toString())
        val host = p.getValue("host"); val id = p.getValue("pc"); val pin = p.getValue("pin"); val proof = p.getValue("proof")
        require(privateHost(host) && uuid(id) && MediaPcProtocol.pin(pin) && secret(proof))
        return PairCode(host,id,pin,proof)
    }
    class Command(val json: JSONObject)
    class Request(val id: String, val op: String, val pcId: String?, val command: Command?)
    fun request(data: ByteArray): Request {
        val j = obj(data, REQUEST_LIMIT)
        j.requireKeys(setOf("v","requestId","op"),setOf("pcId","command"))
        j.version()
        val id = j.text("requestId",36); require(uuid(id))
        val op = j.text("op",12)
        return when(op) {
            "list" -> { require(!j.has("pcId") && !j.has("command")); Request(id,op,null,null) }
            "state" -> { require(!j.has("command")); val pc=j.text("pcId",36); require(uuid(pc)); Request(id,op,pc,null) }
            "command" -> {
                val pc=j.text("pcId",36); require(uuid(pc))
                val c=j.getJSONObject("command")
                c.requireKeys(setOf("requestId","pcId","instanceId","sessionId","revision","stateToken","action"),setOf("playing"))
                require(c.text("requestId",36)==id && c.text("pcId",36)==pc &&
                    uuid(c.text("instanceId",36)) && uuid(c.text("sessionId",36)) &&
                    validRevision(c.text("revision",19)) && secret(c.text("stateToken",43)))
                when(c.text("action",12)) {
                    "setPlaying" -> c.bool("playing")
                    "previous","next" -> require(!c.has("playing"))
                    else -> error("invalid action")
                }
                Request(id,op,pc,Command(c))
            }
            else -> error("invalid operation")
        }
    }
    fun envelope(id: String, status: String) = JSONObject().put("v",1).put("requestId",id).put("status",status)
    fun state(j: JSONObject, pcId: String): JSONObject {
        val fields=setOf("pcId","pcName","instanceId","available","sessionId","revision","stateToken","playing","title","artist","capabilities","status")
        j.requireKeys(fields,setOf("source"))
        require(j.text("pcId",36)==pcId && uuid(j.text("instanceId",36)))
        val status=j.text("status",16); require(status in setOf("ready","noSession","disabled","unavailable","busy"))
        val available=j.bool("available")
        val session=j.text("sessionId",36); val rev=j.text("revision",19); val token=j.text("stateToken",43)
        if (status=="ready") require(available && uuid(session) && validRevision(rev) && secret(token))
        else require(!available && session.isEmpty() && rev.isEmpty() && token.isEmpty())
        j.bool("playing")
        val cap=j.getJSONObject("capabilities"); cap.requireKeys(setOf("playPause","previous","next"))
        for (k in listOf("playPause","previous","next")) require(!cap.bool(k) || status=="ready")
        return JSONObject(j.toString()).apply {
            put("pcName", label(j.text("pcName",64),64))
            put("title", label(j.text("title",128),128))
            put("artist", label(j.text("artist",128),128))
            put("source", if(j.has("source")) label(j.text("source",128),128) else "")
        }
    }
}
