package com.mazeconnect.core.protocol

import com.mazeconnect.core.PROTOCOL_VERSION
import org.json.JSONArray
import org.json.JSONObject
// java.util.Base64, not android.util.Base64: it is available from API 26
// (minSdk here is 28), produces the same standard padded, unwrapped output
// Qt's toBase64() does, and keeps this protocol layer free of Android
// imports so it stays testable on a plain JVM.
import java.util.Base64

/** Control-plane message types. Anything not listed here is rejected. */
enum class MessageType(val wire: String) {
    HELLO("hello"),
    PAIR_REQUEST("pairRequest"),
    PAIR_RESPONSE("pairResponse"),
    PAIR_REVEAL("pairReveal"),
    PAIR_RESULT("pairResult"),
    UNPAIR("unpair"),
    FILE_OFFER("fileOffer"),
    FILE_ACCEPT("fileAccept"),
    FILE_REJECT("fileReject"),
    FILE_COMPLETE("fileComplete"),
    FILE_CANCEL("fileCancel"),
    STATUS_REQUEST("statusRequest"),
    STATUS_REPORT("statusReport"),
    STATUS_UNCHANGED("statusUnchanged"),
    COMMAND_LIST("commandList"),
    COMMAND_CATALOG("commandCatalog"),
    COMMAND_RUN("commandRun"),
    COMMAND_RESULT("commandResult"),
    AI_MODELS("aiModels"),
    AI_MODEL_LIST("aiModelList"),
    AI_PROMPT("aiPrompt"),
    AI_CHUNK("aiChunk"),
    AI_DONE("aiDone"),
    GUARD_STATUS("guardStatus"),
    GUARD_REPORT("guardReport"),
    GUARD_REQUEST("guardRequest"),
    GUARD_RESULT("guardResult"),

    /** Transport-level liveness probe; Connection answers/consumes it directly. */
    PING("ping"),
    PONG("pong"),

    /** Computer -> phone only: clipboard text to open there. */
    OPEN_ON_PHONE("openOnPhone"),

    /** Phone -> computer: send the players now, and (un)subscribe to changes. */
    MEDIA_REQUEST("mediaRequest"),

    /** Computer -> phone: the players, their track and position. */
    MEDIA_STATE("mediaState"),

    /** Phone -> computer: one action from a fixed table. */
    MEDIA_COMMAND("mediaCommand"),

    /** Computer -> phone: send your battery/storage/network reading. */
    PHONE_STATUS_REQUEST("phoneStatusRequest"),

    /** Phone -> computer: that reading, or why there isn't one. */
    PHONE_STATUS("phoneStatus"),

    /** Computer -> phone: start or stop ringing. */
    FIND_PHONE("findPhone"),

    /** Phone -> computer: whether it is ringing now, or why not. */
    FIND_PHONE_RESULT("findPhoneResult"),

    /** Phone -> computer: text or a link for the clipboard. */
    SHARE_TEXT("shareText"),

    /** Phone -> computer: start or stop controlling, in a mode. */
    INPUT_SESSION("inputSession"),

    /** Phone -> computer: one pointer, key or text event. */
    INPUT_EVENT("inputEvent"),

    /** Computer -> phone: whether this phone is controlling now, or why not. */
    INPUT_STATE("inputState"),

    /** Phone -> computer: list one folder of the shared folder. */
    FOLDER_LIST("folderList"),

    /** Computer -> phone: its entries, or why not. */
    FOLDER_LISTING("folderListing"),

    /** Phone -> computer: send me this file from the shared folder. */
    FOLDER_FETCH("folderFetch"),

    /** Computer -> phone: the transfer id about to be offered, or why not. */
    FOLDER_FETCH_RESULT("folderFetchResult"),

    /** Either way: the sender's clipboard changed. */
    CLIPBOARD_SYNC("clipboardSync"),

    /** Phone -> computer: a small picture of this shared file. */
    FOLDER_PREVIEW("folderPreview"),

    /** Computer -> phone: that picture (JPEG, base64), or why not. */
    FOLDER_PREVIEW_RESULT("folderPreviewResult"),

    /** Phone -> computer: this phone's approval key, or its withdrawal. */
    APPROVAL_KEY("approvalKey"),

    /** Phone -> computer: "I want to unlock you" — answered with a challenge. */
    UNLOCK_REQUEST("unlockRequest"),

    /** Computer -> phone: a challenge to sign after the owner's fingerprint. */
    APPROVAL_REQUEST("approvalRequest"),

    /** Phone -> computer: the signature, or that the owner declined. */
    APPROVAL_RESPONSE("approvalResponse"),

    /** Computer -> phone: whether the signature did what it was for. */
    APPROVAL_RESULT("approvalResult"),

    /** Computer -> phone: that challenge is no longer open. */
    APPROVAL_CANCEL("approvalCancel"),

    /** Computer -> phone: lock your screen now. */
    LOCK_PHONE("lockPhone"),

    /** Phone -> computer: whether it locked, or why not. */
    LOCK_PHONE_RESULT("lockPhoneResult");

    companion object {
        fun from(wire: String?): MessageType? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * A parsed control message.
 *
 * Parsing is strict: [parse] validates the envelope (version, counter, known
 * type) and every accessor re-validates the field it returns. Nothing here
 * hands back an unchecked peer-supplied value, so a caller cannot
 * accidentally use a field that was never validated.
 *
 * Mirrors the desktop client's `Message`.
 */
class Message private constructor(
    val type: MessageType,
    val counter: Long,
    private val body: JSONObject,
) {

    fun toJson(): ByteArray {
        val obj = JSONObject(body.toString())
        obj.put(KEY_VERSION, PROTOCOL_VERSION)
        obj.put(KEY_TYPE, type.wire)
        obj.put(KEY_COUNTER, counter)
        return obj.toString().toByteArray(Charsets.UTF_8)
    }

    // ---- Validated accessors -------------------------------------------

    /** Bounded, control-character-free display string, or null. */
    fun string(key: String, maxChars: Int): String? {
        val value = body.opt(key) as? String ?: return null
        if (value.length > maxChars) return null
        if (value.any { it.code < 0x20 || it.code == 0x7F || it.code in 0x80..0x9F }) return null
        return value
    }

    /**
     * Free text — a clipboard, a shared note — bounded like [string] but
     * allowing tab, line feed and carriage return, which ordinary text is made
     * of. Every other control character, and the bidirectional overrides that
     * make a link display as somewhere it does not go, still reject the field
     * rather than being stripped. Mirrors the desktop's `Message::text()`.
     */
    fun text(key: String, maxChars: Int): String? {
        val value = body.opt(key) as? String ?: return null
        if (value.length > maxChars) return null
        if (!isAllowedText(value)) return null
        return value
    }

    /** Non-negative integer within [0, max], or null. */
    fun integer(key: String, max: Long): Long? {
        if (!body.has(key)) return null
        val value = when (val raw = body.opt(key)) {
            null -> return null
            is Int -> raw.toLong()
            is Long -> raw
            is Number -> {
                val d = raw.toDouble()
                if (d != Math.floor(d) || d.isInfinite()) return null
                d.toLong()
            }
            else -> return null
        }
        return if (value in 0..max) value else null
    }

    fun boolean(key: String, fallback: Boolean = false): Boolean =
        if (body.opt(key) is Boolean) body.getBoolean(key) else fallback

    /** Base64 field decoded to exactly [expectedSize] bytes, or null. */
    fun binary(key: String, expectedSize: Int): ByteArray? {
        val encoded = body.opt(key) as? String ?: return null
        val decoded = try {
            // Strict decoder: malformed base64 is rejected rather than
            // silently truncated to whatever prefix happened to parse.
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return if (decoded.size == expectedSize) decoded else null
    }

    /**
     * Base64 field decoded to between [minSize] and [maxSize] bytes, or null —
     * for values with no fixed length, a DER signature or an SPKI key. The
     * encoded text is bounded before it is decoded.
     */
    fun binary(key: String, minSize: Int, maxSize: Int): ByteArray? {
        val encoded = body.opt(key) as? String ?: return null
        if (encoded.length > ((maxSize + 2) / 3) * 4) return null
        val decoded = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return if (decoded.size in minSize..maxSize) decoded else null
    }

    /** String array, each element bounded; capped in length. */
    fun stringList(key: String, maxItems: Int, maxChars: Int): List<String> {
        val array = body.opt(key) as? JSONArray ?: return emptyList()
        if (array.length() > maxItems) return emptyList()
        val out = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val item = array.opt(i) as? String ?: return emptyList()
            if (item.length > maxChars) return emptyList()
            if (item.any { it.code < 0x20 || it.code == 0x7F || it.code in 0x80..0x9F }) {
                return emptyList()
            }
            out.add(item)
        }
        return out
    }

    /**
     * A nested object, returned **unchecked**, for payloads this class has no
     * business knowing the shape of.
     *
     * Named so it cannot be reached for by accident. Every other accessor
     * above re-validates what it returns; this one confirms only that the
     * field is present and is an object. Its contents are whatever the peer
     * sent, bounded solely by the control-frame cap — see [SystemStatus] for
     * how the dashboard snapshot is actually validated before it is shown.
     */
    fun unvalidatedObject(key: String): JSONObject? = body.opt(key) as? JSONObject

    /**
     * A string returned **unchecked** — for bulk data (a base64 preview) far
     * past what [string] bounds, which the caller validates itself. Named so
     * it cannot be reached for by accident.
     */
    fun unvalidatedString(key: String): String? = body.opt(key) as? String

    /**
     * A nested array, returned **unchecked**, with the same caveat as
     * [unvalidatedObject]: presence and type only. Callers bound each element
     * themselves.
     */
    fun unvalidatedArray(key: String): JSONArray? = body.opt(key) as? JSONArray

    /** Signed integer within [min, max], or null. Distinct from [integer],
     *  which refuses negatives — an exit code may legitimately be -1. */
    fun signedInteger(key: String, min: Long, max: Long): Long? {
        val value = when (val raw = body.opt(key)) {
            // Spelled out rather than left to `else`, matching [integer]:
            // over a nullable subject the compiler wants the null branch
            // named before it will treat the rest as exhaustive.
            null -> return null
            is Int -> raw.toLong()
            is Long -> raw
            is Number -> {
                val d = raw.toDouble()
                if (d != Math.floor(d) || d.isInfinite()) return null
                d.toLong()
            }
            else -> return null
        }
        return if (value in min..max) value else null
    }

    companion object {
        /** See [text]. Public so the sending side can refuse the same
         *  strings before they ever reach the wire. */
        fun isAllowedText(value: String): Boolean = value.none { c ->
            val code = c.code
            if (c == '\t' || c == '\n' || c == '\r') {
                false
            } else {
                code < 0x20 || code == 0x7F || code in 0x80..0x9F ||
                    code in 0x202A..0x202E || code in 0x2066..0x2069
            }
        }

        private const val KEY_VERSION = "v"
        private const val KEY_TYPE = "t"
        private const val KEY_COUNTER = "c"

        /**
         * Parse a Control frame payload. Returns null if the JSON is
         * malformed, the envelope is invalid, the protocol version does not
         * match, or the type is unrecognised — all of which callers must
         * treat as protocol violations.
         */
        fun parse(json: ByteArray): Message? {
            val obj = try {
                JSONObject(String(json, Charsets.UTF_8))
            } catch (_: Exception) {
                return null
            }

            // No negotiation to an older dialect: a version mismatch is a
            // hard stop, not something to work around.
            if (obj.optInt(KEY_VERSION, -1) != PROTOCOL_VERSION) return null

            // 0 is reserved so a missing or zeroed counter is never a valid
            // first message (see ReplayWindow).
            val counter = obj.optLong(KEY_COUNTER, -1L)
            if (counter < 1L) return null

            // optString's default parameter is non-null in the Java API;
            // an absent key yields "" here, which MessageType.from rejects.
            val type = MessageType.from(obj.optString(KEY_TYPE)) ?: return null

            return Message(type, counter, obj)
        }

        private fun build(
            type: MessageType,
            counter: Long,
            build: JSONObject.() -> Unit = {},
        ): Message = Message(type, counter, JSONObject().apply(build))

        fun hello(
            counter: Long,
            deviceId: String,
            deviceName: String,
            deviceType: String,
            capabilities: List<String>,
            appVersion: String,
        ) = build(MessageType.HELLO, counter) {
            put("deviceId", deviceId)
            put("deviceName", deviceName)
            put("deviceType", deviceType)
            put("appVersion", appVersion)
            put("capabilities", JSONArray(capabilities))
        }

        /** Carries commit(nonce), never the nonce itself — see Sas. */
        fun pairRequest(counter: Long, commitment: ByteArray) =
            build(MessageType.PAIR_REQUEST, counter) {
                put("commitment", Base64.getEncoder().encodeToString(commitment))
            }

        fun pairResponse(counter: Long, nonce: ByteArray) =
            build(MessageType.PAIR_RESPONSE, counter) {
                put("nonce", Base64.getEncoder().encodeToString(nonce))
            }

        /** Opens the initiator's commitment, after the responder is committed. */
        fun pairReveal(counter: Long, nonce: ByteArray) =
            build(MessageType.PAIR_REVEAL, counter) {
                put("nonce", Base64.getEncoder().encodeToString(nonce))
            }

        fun pairResult(counter: Long, accepted: Boolean) =
            build(MessageType.PAIR_RESULT, counter) { put("accepted", accepted) }

        fun unpair(counter: Long) = build(MessageType.UNPAIR, counter)

        fun fileOffer(counter: Long, transferId: Long, filename: String, sizeBytes: Long) =
            build(MessageType.FILE_OFFER, counter) {
                put("transferId", transferId)
                put("filename", filename)
                put("size", sizeBytes)
            }

        /**
         * An offer that is one of a batch, and may go into a folder. Every
         * extra field is optional on the wire: an older receiver reads it as
         * a plain offer and asks once per file.
         */
        fun fileOffer(
            counter: Long,
            transferId: Long,
            filename: String,
            sizeBytes: Long,
            batchId: String?,
            batchCount: Int,
            batchBytes: Long,
            relativeDir: String?,
        ) = build(MessageType.FILE_OFFER, counter) {
            put("transferId", transferId)
            put("filename", filename)
            put("size", sizeBytes)
            if (!batchId.isNullOrEmpty()) {
                put("batch", batchId)
                put("batchCount", batchCount)
                put("batchSize", batchBytes)
            }
            if (!relativeDir.isNullOrEmpty()) put("path", relativeDir)
        }

        fun fileAccept(counter: Long, transferId: Long) =
            build(MessageType.FILE_ACCEPT, counter) { put("transferId", transferId) }

        fun fileReject(counter: Long, transferId: Long, reason: String) =
            build(MessageType.FILE_REJECT, counter) {
                put("transferId", transferId)
                put("reason", reason)
            }

        fun fileComplete(counter: Long, transferId: Long, sha256: ByteArray? = null) =
            build(MessageType.FILE_COMPLETE, counter) {
                put("transferId", transferId)
                // Lets the far side check what arrived; an older one ignores it.
                if (sha256 != null) put("sha256", java.util.Base64.getEncoder().encodeToString(sha256))
            }

        fun fileCancel(counter: Long, transferId: Long, reason: String) =
            build(MessageType.FILE_CANCEL, counter) {
                put("transferId", transferId)
                put("reason", reason)
            }

        /**
         * Ask the computer for a dashboard snapshot.
         *
         * Carries nothing but the envelope. There is no probe to name and no
         * argument to pass — a request decides *whether* the desktop's status
         * helper runs, never *how*.
         */
        fun statusRequest(counter: Long) = build(MessageType.STATUS_REQUEST, counter)

        /**
         * A snapshot, nested whole under "status" so no field of it can
         * collide with an envelope key. Sent by the desktop; this exists on
         * mobile for the interop vectors to build the same bytes.
         */
        fun statusReport(counter: Long, status: JSONObject) =
            build(MessageType.STATUS_REPORT, counter) { put("status", status) }

        /** The same type carrying why there is no snapshot. */
        fun statusUnavailable(counter: Long, reason: String) =
            build(MessageType.STATUS_REPORT, counter) { put("error", reason) }

        /**
         * Nothing has changed since this device's last report.
         *
         * Sent by the computer; here so the interop vectors can build it.
         */
        fun statusUnchanged(counter: Long) = build(MessageType.STATUS_UNCHANGED, counter)

        /** Ask which commands the computer's owner has defined. */
        fun commandList(counter: Long) = build(MessageType.COMMAND_LIST, counter)

        /**
         * Ask to run one entry, **by id**.
         *
         * [id] is matched exactly against the computer's own file. It is not
         * a command and is never treated as one: there is no argv here to
         * send, because the phone is not trusted to choose it.
         */
        fun commandRun(counter: Long, requestId: Long, id: String) =
            build(MessageType.COMMAND_RUN, counter) {
                put("requestId", requestId)
                put("id", id)
            }

        /**
         * Sent by the computer; here so the interop vectors can build it.
         *
         * [error] distinguishes "no commands defined" from "not telling you"
         * — an empty list alone cannot, and showing "no commands" for a
         * capability the computer switched off would be wrong.
         */
        fun commandCatalog(counter: Long, entries: JSONArray, error: String? = null) =
            build(MessageType.COMMAND_CATALOG, counter) {
                put("commands", entries)
                if (!error.isNullOrEmpty()) put("error", error)
            }

        fun commandResult(
            counter: Long,
            requestId: Long,
            id: String,
            exitCode: Int,
            output: String,
        ) = build(MessageType.COMMAND_RESULT, counter) {
            put("requestId", requestId)
            put("id", id)
            put("exitCode", exitCode)
            put("output", output)
        }

        /** Ask which models the computer's Ollama has. */
        fun aiModels(counter: Long) = build(MessageType.AI_MODELS, counter)

        /**
         * One turn of conversation.
         *
         * Carries the user's text and nothing else — no history, no system
         * prompt. The conversation lives on the computer, so this phone can
         * neither replace Maze AI's persona nor invent turns that never
         * happened.
         */
        fun aiPrompt(counter: Long, requestId: Long, model: String, text: String) =
            build(MessageType.AI_PROMPT, counter) {
                put("requestId", requestId)
                put("model", model)
                put("text", text)
            }

        /** Sent by the computer; here so the interop vectors can build it. */
        fun aiChunk(counter: Long, requestId: Long, text: String) =
            build(MessageType.AI_CHUNK, counter) {
                put("requestId", requestId)
                put("text", text)
            }

        fun aiDone(counter: Long, requestId: Long, error: String?) =
            build(MessageType.AI_DONE, counter) {
                put("requestId", requestId)
                if (!error.isNullOrEmpty()) put("error", error)
            }

        /** Ask the state of every killswitch. */
        fun guardStatus(counter: Long) = build(MessageType.GUARD_STATUS, counter)

        /**
         * Turn one killswitch on or off.
         *
         * A device name from a fixed table and a boolean — there is no verb
         * field. PANIC and RESTORE are not refused on the far side so much as
         * unexpressible from here: this message has nowhere to put them.
         */
        fun guardRequest(counter: Long, device: String, on: Boolean) =
            build(MessageType.GUARD_REQUEST, counter) {
                put("device", device)
                put("on", on)
            }

        /** Sent by the computer; here so the interop vectors can build it. */
        fun guardResult(counter: Long, device: String, state: String, error: String?) =
            build(MessageType.GUARD_RESULT, counter) {
                put("device", device)
                put("state", state)
                if (!error.isNullOrEmpty()) put("error", error)
            }

        /** A liveness probe. Handled entirely inside [com.mazeconnect.core.transport.Connection]
         *  and never seen by DeviceManager. */
        fun ping(counter: Long) = build(MessageType.PING, counter)
        fun pong(counter: Long) = build(MessageType.PONG, counter)

        /** Sent by the computer; here so the interop vectors can build it. */
        fun openOnPhone(counter: Long, text: String) =
            build(MessageType.OPEN_ON_PHONE, counter) { put("text", text) }

        /**
         * Ask for the computer's players. Always answered once; with
         * [subscribe] the computer also pushes every change until a request
         * with false, or until the link drops.
         */
        fun mediaRequest(counter: Long, subscribe: Boolean) =
            build(MessageType.MEDIA_REQUEST, counter) { put("subscribe", subscribe) }

        /**
         * One action on one player. [action] must be one of [MediaAction];
         * [player] is an id the computer handed out in mediaState. The
         * computer looks both up — neither is ever used to build anything.
         */
        fun mediaCommand(counter: Long, player: String, action: String, value: Long) =
            build(MessageType.MEDIA_COMMAND, counter) {
                put("player", player)
                put("action", action)
                put("value", value)
            }

        /** Sent by the computer; here so the interop vectors can build it. */
        fun mediaState(counter: Long, media: JSONObject) =
            build(MessageType.MEDIA_STATE, counter) { put("media", media) }

        /** Sent by the computer; here so the interop vectors can build it. */
        fun phoneStatusRequest(counter: Long) = build(MessageType.PHONE_STATUS_REQUEST, counter)

        /**
         * This phone's reading, nested whole under "status" so no field of it
         * can collide with an envelope key — the same shape as the computer's
         * statusReport.
         */
        fun phoneStatus(counter: Long, status: JSONObject) =
            build(MessageType.PHONE_STATUS, counter) { put("status", status) }

        /** The same type carrying why there is no reading. */
        fun phoneStatusUnavailable(counter: Long, reason: String) =
            build(MessageType.PHONE_STATUS, counter) { put("error", reason) }

        /** Sent by the computer; here so the interop vectors can build it. */
        fun findPhone(counter: Long, ring: Boolean) =
            build(MessageType.FIND_PHONE, counter) { put("ring", ring) }

        /** Whether this phone is ringing now — sent in answer to [findPhone],
         *  and again when the person holding it silences it. */
        fun findPhoneResult(counter: Long, ringing: Boolean, error: String? = null) =
            build(MessageType.FIND_PHONE_RESULT, counter) {
                put("ringing", ringing)
                if (!error.isNullOrEmpty()) put("error", error)
            }

        /** Text or a link for the computer's clipboard. */
        fun shareText(counter: Long, text: String) =
            build(MessageType.SHARE_TEXT, counter) { put("text", text) }

        /** [mode] is "presenter" or "full". */
        fun inputSession(counter: Long, start: Boolean, mode: String) =
            build(MessageType.INPUT_SESSION, counter) {
                put("start", start)
                put("mode", mode)
            }

        /** One event: [event] carries `kind` and its fields — see PROTOCOL.md. */
        fun inputEvent(counter: Long, event: JSONObject) =
            build(MessageType.INPUT_EVENT, counter) {
                for (key in event.keys()) put(key, event.get(key))
            }

        /** Sent by the computer; here so the interop vectors can build it. */
        fun inputState(counter: Long, active: Boolean, mode: String, error: String? = null) =
            build(MessageType.INPUT_STATE, counter) {
                put("active", active)
                put("mode", mode)
                if (!error.isNullOrEmpty()) put("error", error)
            }

        fun folderList(counter: Long, requestId: Long, path: String) =
            build(MessageType.FOLDER_LIST, counter) {
                put("requestId", requestId)
                put("path", path)
            }

        fun folderFetch(counter: Long, requestId: Long, path: String) =
            build(MessageType.FOLDER_FETCH, counter) {
                put("requestId", requestId)
                put("path", path)
            }

        /** [large]: the full preview for the viewer; otherwise a list thumbnail. */
        fun folderPreview(counter: Long, requestId: Long, path: String, large: Boolean) =
            build(MessageType.FOLDER_PREVIEW, counter) {
                put("requestId", requestId)
                put("path", path)
                put("size", if (large) "large" else "thumb")
            }

        fun clipboardSync(counter: Long, text: String) =
            build(MessageType.CLIPBOARD_SYNC, counter) { put("text", text) }

        /** This phone's approval key (SPKI DER), or null to withdraw it. */
        fun approvalKey(counter: Long, key: ByteArray?) =
            build(MessageType.APPROVAL_KEY, counter) {
                if (key != null) put("key", Base64.getEncoder().encodeToString(key))
            }

        fun unlockRequest(counter: Long) = build(MessageType.UNLOCK_REQUEST, counter)

        /** Exactly one of [signature] and [error]. */
        fun approvalResponse(counter: Long, requestId: Long, signature: ByteArray?, error: String?) =
            build(MessageType.APPROVAL_RESPONSE, counter) {
                put("requestId", requestId)
                if (signature != null) {
                    put("signature", Base64.getEncoder().encodeToString(signature))
                } else {
                    put("error", error ?: "declined on the phone")
                }
            }

        /** Sent by the computer; here so the tests can build it. */
        fun approvalRequest(
            counter: Long,
            requestId: Long,
            purpose: String,
            host: String,
            user: String,
            detail: String,
            nonce: ByteArray,
            issuedAt: Long,
            codeRequired: Boolean,
        ) = build(MessageType.APPROVAL_REQUEST, counter) {
            put("requestId", requestId)
            put("purpose", purpose)
            put("host", host)
            put("user", user)
            put("detail", detail)
            put("nonce", Base64.getEncoder().encodeToString(nonce))
            put("issuedAt", issuedAt)
            put("codeRequired", codeRequired)
        }

        /** Sent by the computer; here so the tests can build it. */
        fun approvalResult(counter: Long, requestId: Long, ok: Boolean, error: String? = null) =
            build(MessageType.APPROVAL_RESULT, counter) {
                put("requestId", requestId)
                put("ok", ok)
                if (!error.isNullOrEmpty()) put("error", error)
            }

        /** Sent by the computer; here so the tests can build it. */
        fun approvalCancel(counter: Long, requestId: Long, reason: String? = null) =
            build(MessageType.APPROVAL_CANCEL, counter) {
                put("requestId", requestId)
                if (!reason.isNullOrEmpty()) put("reason", reason)
            }

        /** Sent by the computer; here so the tests can build it. */
        fun lockPhone(counter: Long) = build(MessageType.LOCK_PHONE, counter)

        fun lockPhoneResult(counter: Long, locked: Boolean, error: String? = null) =
            build(MessageType.LOCK_PHONE_RESULT, counter) {
                put("locked", locked)
                if (!error.isNullOrEmpty()) put("error", error)
            }
    }
}

/**
 * Data-frame helpers. A Data frame carries
 *     [4 bytes big-endian transferId][chunk bytes]
 * so several transfers can interleave without a per-chunk JSON envelope.
 */
object DataChunk {
    fun encode(transferId: Long, chunk: ByteArray): ByteArray {
        val out = ByteArray(4 + chunk.size)
        out[0] = ((transferId ushr 24) and 0xFF).toByte()
        out[1] = ((transferId ushr 16) and 0xFF).toByte()
        out[2] = ((transferId ushr 8) and 0xFF).toByte()
        out[3] = (transferId and 0xFF).toByte()
        chunk.copyInto(out, 4)
        return out
    }

    /** Returns null if the frame is too short to carry a transfer id. */
    fun decode(payload: ByteArray): Pair<Long, ByteArray>? {
        if (payload.size < 4) return null
        val id = ((payload[0].toLong() and 0xFF) shl 24) or
            ((payload[1].toLong() and 0xFF) shl 16) or
            ((payload[2].toLong() and 0xFF) shl 8) or
            (payload[3].toLong() and 0xFF)
        return id to payload.copyOfRange(4, payload.size)
    }
}
