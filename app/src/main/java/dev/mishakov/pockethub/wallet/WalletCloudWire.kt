package dev.mishakov.pockethub.wallet

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// Experimental branch only. The private account can read BOTH files. This is not zero knowledge.
internal const val WALLET_MAX_KEYS = 16
internal const val WALLET_MAX_EVENTS = 4_096
internal const val WALLET_BYTE_BUDGET = 16 * 1024 * 1024
internal const val WALLET_OBJECT_BUDGET = 160 * 1024
private const val MAX_PARENTS = 64
private const val MAX_ICON = 80 * 1024
private val random = SecureRandom()
private val encoder = Base64.getUrlEncoder().withoutPadding()
private val decoder = Base64.getUrlDecoder()
private const val DOMAIN = "pockethub/experimental-wallet/1"

internal enum class WalletArea(val folder: String, private val pattern: Regex, val limit: Int) {
    KEYS("wallet-keys-v1", Regex("wk1-[a-f0-9]{64}\\.dat"), WALLET_MAX_KEYS),
    EVENTS("wallet-events-v1", Regex("we1-[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}\\.dat"), WALLET_MAX_EVENTS);
    fun accepts(name: String) = pattern.matches(name)
}

internal fun walletDigest(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
        (it.toInt() and 255).toString(16).padStart(2, '0')
    }

internal fun walletBase64(bytes: ByteArray): String = encoder.encodeToString(bytes)
internal fun walletBytes(value: String, bound: Int): ByteArray {
    require(value.length <= (bound + 2) / 3 * 4)
    val raw = decoder.decode(value)
    require(raw.size <= bound && walletBase64(raw) == value)
    return raw
}

// Only a freshly rendered 128x128 thumbnail is transferable, never source photos or EXIF.
private fun checkIcon(bytes: ByteArray) {
    val input = DataInputStream(ByteArrayInputStream(bytes))
    require(input.readLong() == 0x89504e470d0a1a0aUL.toLong())
    var header = false
    var data = false
    while (true) {
        val size = input.readInt()
        require(size in 0..MAX_ICON && size <= input.available() - 8)
        val type = ByteArray(4).also(input::readFully)
        val chunk = ByteArray(size).also(input::readFully)
        val crc = CRC32().apply { update(type); update(chunk) }.value.toInt()
        require(input.readInt() == crc)
        val tag = type.decodeToString(throwOnInvalidSequence = true)
        if (!header) require(tag == "IHDR")
        when (tag) {
            "IHDR" -> { require(!header && size == 13); header = true }
            "IDAT" -> data = true
            "sRGB", "sBIT", "gAMA", "cHRM", "pHYs", "PLTE", "tRNS" -> Unit
            "IEND" -> { require(data && size == 0 && input.available() == 0); break }
            else -> error("Unsupported thumbnail metadata")
        }
    }
    decodeWalletThumbnail(bytes.inputStream()).recycle()
}

internal data class WalletReplica(
    val name: String, val format: CardFormat, val payload: String,
    val favorite: Boolean, val position: Long, val updated: Instant, val icon: String? = null
) {
    init {
        require(validCardName(name) && position in 1 until Long.MAX_VALUE)
        name.encodeToByteArray(throwOnInvalidSequence = true)
        WalletCode(format, payload).modules()
        icon?.let { checkIcon(walletBytes(it, MAX_ICON)) }
    }
    override fun toString() = "WalletReplica([redacted])"
}

internal data class WalletEvent(
    val id: UUID, val card: UUID, val parents: List<UUID>, val value: WalletReplica?
) {
    init {
        require(parents.size <= MAX_PARENTS && parents == parents.distinct().sortedBy { it.toString() })
        require(id !in parents && (value != null || parents.isNotEmpty()))
    }
    val filename: String get() = "we1-$id.dat"
    override fun toString() = "WalletEvent([redacted])"
}

private fun DataOutputStream.id(id: UUID) {
    writeLong(id.mostSignificantBits); writeLong(id.leastSignificantBits)
}
private fun DataInputStream.id() = UUID(readLong(), readLong())
private fun DataOutputStream.text(value: String) {
    val bytes = value.encodeToByteArray(throwOnInvalidSequence = true)
    writeInt(bytes.size); write(bytes)
}
private fun DataInputStream.text(max: Int): String {
    val size = readInt()
    require(size in 0..minOf(max, available()))
    return ByteArray(size).also(::readFully).decodeToString(throwOnInvalidSequence = true)
}
private fun DataInputStream.flag(): Boolean = when (readUnsignedByte()) {
    0 -> false
    1 -> true
    else -> error("Invalid wallet flag")
}

internal fun WalletEvent.encode(): ByteArray {
    val buffer = ByteArrayOutputStream()
    DataOutputStream(buffer).use { out ->
        out.writeByte(1); out.id(id); out.id(card)
        out.writeInt(parents.size)
        parents.forEach { out.id(it) }
        out.writeBoolean(value != null)
        if (value != null) with(value) {
            out.text(name); out.text(format.name); out.text(payload)
            out.writeBoolean(favorite); out.writeLong(position); out.text(updated.toString())
            out.writeBoolean(icon != null)
            if (icon != null) out.text(icon)
        }
    }
    return buffer.toByteArray()
}

internal fun decodeWalletEvent(bytes: ByteArray): WalletEvent =
    DataInputStream(bytes.inputStream()).use { src ->
        require(src.readUnsignedByte() == 1)
        val id = src.id()
        val card = src.id()
        val count = src.readInt()
        require(count in 0..MAX_PARENTS)
        val parents = List(count) { src.id() }
        val value = if (!src.flag()) null else WalletReplica(
            src.text(240), CardFormat.valueOf(src.text(16)), src.text(2048),
            src.flag(), src.readLong(), Instant.parse(src.text(64)),
            if (src.flag()) src.text((MAX_ICON + 2) / 3 * 4) else null
        )
        require(src.available() == 0)
        WalletEvent(id, card, parents, value)
    }

/**
 * Independent account-readable key records, never a shared mutable "current key".
 * Two devices racing on an empty space create distinct, usable and verifiable keys.
 * New phones fetch these after validating the existing account / space binding.
 */
internal class WalletKey private constructor(private val space: UUID, private val material: ByteArray) : AutoCloseable {
    private var closed = false
    val name = "wk1-" + walletDigest("$DOMAIN/key/$space/".encodeToByteArray() + material) + ".dat"
    override fun toString() = "WalletKey([redacted])"
    override fun close() { material.fill(0); closed = true }
    fun export(): String {
        check(!closed)
        return "wk1." + walletBase64(material)
    }

    companion object {
        fun fresh(space: UUID) = WalletKey(space, ByteArray(32).also(random::nextBytes))
        fun read(space: UUID, name: String, record: String): WalletKey {
            require(WalletArea.KEYS.accepts(name) && record.startsWith("wk1.") && record.length == 47)
            val bytes = walletBytes(record.substring(4), 32)
            require(bytes.size == 32)
            val key = WalletKey(space, bytes)
            if (key.name != name) { key.close(); error("Wrong wallet key") }
            return key
        }
    }

    private fun crypt(mode: Int, event: String, nonce: ByteArray, input: ByteArray): ByteArray {
        check(!closed)
        require(WalletArea.EVENTS.accepts(event) && nonce.size == 12)
        val context = "$DOMAIN/object/$space/$name/$event".encodeToByteArray()
        // HMAC PRF over a random 256-bit root; never derive keys from credentials.
        val key = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(material, "HmacSHA256"))
        }.doFinal(context)
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(context)
                doFinal(input)
            }
        } finally { key.fill(0) }
    }

    fun seal(event: WalletEvent): String {
        val nonce = ByteArray(12).also(random::nextBytes)
        val raw = event.encode()
        val encrypted = try { crypt(Cipher.ENCRYPT_MODE, event.filename, nonce, raw) }
            finally { raw.fill(0) }
        return "we1.$name." + walletBase64(nonce + encrypted)
    }

    fun open(filename: String, record: String): WalletEvent {
        val prefix = "we1.$name."
        require(record.length <= WALLET_OBJECT_BUDGET && record.startsWith(prefix))
        val bytes = walletBytes(record.substring(prefix.length), WALLET_OBJECT_BUDGET)
        require(bytes.size > 28)
        val raw = crypt(Cipher.DECRYPT_MODE, filename, bytes.copyOfRange(0, 12), bytes.copyOfRange(12, bytes.size))
        val event = try { decodeWalletEvent(raw) } finally { raw.fill(0) }
        require(event.filename == filename)
        return event
    }
}
