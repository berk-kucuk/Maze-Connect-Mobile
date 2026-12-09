package com.mazeconnect.core.filetransfer

import android.util.Log
import com.mazeconnect.core.Limits
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Receives incoming files into a confined inbox.
 *
 * The Kotlin counterpart of the desktop's `FileTransferReceiver`, with the
 * same layered defences — because a filename and a byte count from a peer are
 * fully attacker-controlled, and one check is never enough:
 *
 *  1. The name is reduced to a safe single component ([PathSanitizer]).
 *  2. Bytes go to a randomly-named temp file, never straight to the final
 *     name, so a partly-received transfer cannot be mistaken for a complete
 *     one and a race on the final name has nothing to win.
 *  3. Bytes written are counted independently of the announced size; a peer
 *     that sends more than it declared is cut off mid-stream.
 *  4. After the rename the resulting path is re-resolved and checked to still
 *     be inside the inbox. This is the one that catches a pre-existing
 *     symlink, which no amount of name inspection can see.
 *
 * The inbox is the app's own external files directory. That needs no runtime
 * permission on any supported API, is visible to a file manager so a received
 * file is actually reachable, and goes away when the app is uninstalled.
 */
class FileTransferReceiver(private val inboxRoot: File) {

    /** One transfer, registered when accepted; its file opens with the
     *  first chunk, so a batch of a thousand accepted files holds a
     *  thousand small records and not a thousand open files. */
    private class Incoming(
        val transferId: Long,
        val requestedName: String,
        val sanitizedName: String,
        val relativeDir: String,
        val declaredSize: Long,
        var tempFile: File? = null,
        var stream: FileOutputStream? = null,
        var receivedBytes: Long = 0,
        val digest: MessageDigest = MessageDigest.getInstance("SHA-256"),
    )

    private val transfers = HashMap<Long, Incoming>()

    val root: File get() = inboxRoot

    @Synchronized
    fun has(transferId: Long): Boolean = transfers.containsKey(transferId)

    val activeCount: Int @Synchronized get() = transfers.size

    private fun openCount(): Int = transfers.values.count { it.stream != null }

    /**
     * Check an offer without creating anything.
     *
     * Accepting is a decision for the user; this only establishes that the
     * offer is one we *could* accept. Returns the reason it is not, or null.
     */
    @Synchronized
    fun validateOffer(
        transferId: Long,
        filename: String,
        sizeBytes: Long,
        relativeDir: String? = null,
    ): String? {
        if (transfers.containsKey(transferId)) return "that transfer id is already in use"
        if (sizeBytes < 0 || sizeBytes > Limits.MAX_FILE_BYTES) return "file is too large"
        if (transfers.size >= MAX_REGISTERED) return "too many transfers already running"
        PathSanitizer.sanitizeFilename(filename) ?: return "unsafe filename"
        sanitizeRelativeDir(relativeDir) ?: return "unsafe folder"
        return null
    }

    /** Register an offer the user accepted. The file opens on first data. */
    @Synchronized
    fun begin(
        transferId: Long,
        filename: String,
        sizeBytes: Long,
        relativeDir: String? = null,
    ): String? {
        validateOffer(transferId, filename, sizeBytes, relativeDir)?.let { return it }
        val safe = PathSanitizer.sanitizeFilename(filename) ?: return "unsafe filename"
        val dir = sanitizeRelativeDir(relativeDir) ?: return "unsafe folder"
        if (!inboxRoot.exists() && !inboxRoot.mkdirs()) return "could not create the inbox"
        transfers[transferId] = Incoming(transferId, filename, safe, dir, sizeBytes)
        return null
    }

    private fun openTemp(incoming: Incoming): String? {
        if (incoming.stream != null) return null
        if (openCount() >= MAX_OPEN) return "too many files arriving at once"
        // Random temp name: the final name is only taken at the very end, so
        // there is no window in which a half-written file wears it.
        val suffix = ByteArray(9).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        val temp = File(inboxRoot, ".part-$suffix")
        val stream = try {
            if (!temp.createNewFile()) return "could not open the file"
            FileOutputStream(temp)
        } catch (e: Exception) {
            return e.message ?: "could not open the file"
        }
        incoming.tempFile = temp
        incoming.stream = stream
        return null
    }

    /**
     * Append a chunk. Returns the reason it was refused, or null.
     *
     * A refusal aborts the transfer and removes the partial file: there is no
     * state in which some of a rejected transfer survives on disk.
     */
    @Synchronized
    fun appendChunk(transferId: Long, chunk: ByteArray): String? {
        val incoming = transfers[transferId] ?: return "no such transfer"

        // Counted here rather than trusted from the offer. A peer that
        // declared 1 KB and streams a gigabyte is cut off at 1 KB.
        if (incoming.receivedBytes + chunk.size > incoming.declaredSize) {
            abort(transferId)
            return "sender exceeded the size it declared"
        }
        openTemp(incoming)?.let {
            abort(transferId)
            return it
        }
        return try {
            incoming.stream!!.write(chunk)
            incoming.digest.update(chunk)
            incoming.receivedBytes += chunk.size
            null
        } catch (e: Exception) {
            abort(transferId)
            e.message ?: "could not write"
        }
    }

    /** The folder below the inbox, made component by component, refusing a
     *  link anywhere on the way. Null with the reason when it cannot be. */
    private fun ensureFolder(relativeDir: String): Pair<File?, String?> {
        if (relativeDir.isEmpty()) return inboxRoot to null
        var dir = inboxRoot
        for (part in relativeDir.split('/')) {
            dir = File(dir, part)
            if (Files.isSymbolicLink(dir.toPath())) return null to "a link is in the way of the folder"
            if (dir.exists()) {
                if (!dir.isDirectory) return null to "a file is in the way of the folder"
            } else if (!dir.mkdir()) {
                return null to "could not create the folder"
            }
        }
        val resolved = runCatching { dir.canonicalFile }.getOrNull()
        val rootResolved = runCatching { inboxRoot.canonicalFile }.getOrNull()
        if (resolved == null || rootResolved == null ||
            !resolved.path.startsWith(rootResolved.path + File.separator)
        ) {
            return null to "the folder escaped the inbox"
        }
        return dir to null
    }

    /**
     * Finalise: verify the size and, when the sender gave one, the checksum;
     * take a free name, rename, re-check confinement.
     */
    @Synchronized
    fun finish(transferId: Long, expectedSha256: ByteArray? = null): Result<File> {
        val incoming = transfers[transferId]
            ?: return Result.failure(IllegalStateException("no such transfer"))

        val failure = { reason: String ->
            abort(transferId)
            Result.failure<File>(IllegalStateException(reason))
        }

        // Short is a truncated transfer, not a complete small one.
        if (incoming.receivedBytes != incoming.declaredSize) {
            return failure("transfer ended early")
        }
        if (expectedSha256 != null &&
            !MessageDigest.isEqual(incoming.digest.digest(), expectedSha256)
        ) {
            return failure("the file arrived damaged (checksum mismatch)")
        }
        // An empty file never saw a chunk, so nothing was opened yet.
        openTemp(incoming)?.let { return failure(it) }
        runCatching { incoming.stream?.close() }

        val (folder, folderError) = ensureFolder(incoming.relativeDir)
        if (folder == null) return failure(folderError ?: "could not create the folder")

        val name = PathSanitizer.uniqueName(incoming.sanitizedName) { candidate ->
            File(folder, candidate).exists()
        } ?: return failure("could not find a free filename")

        val target = File(folder, name)
        if (incoming.tempFile?.renameTo(target) != true) {
            return failure("could not move the file into place")
        }
        transfers.remove(transferId)

        // Re-resolved *after* the rename. A name check cannot see a symlink
        // that was already sitting at the destination; comparing the resolved
        // path against the inbox can.
        val resolved = runCatching { target.canonicalFile }.getOrNull()
        val rootResolved = runCatching { inboxRoot.canonicalFile }.getOrNull()
        if (resolved == null || rootResolved == null ||
            !resolved.path.startsWith(rootResolved.path + File.separator)
        ) {
            runCatching { target.delete() }
            Log.w(TAG, "received file resolved outside the inbox; deleted")
            return Result.failure(IllegalStateException("file landed outside the inbox"))
        }
        return Result.success(target)
    }

    /** Abort one transfer and delete whatever was written. */
    @Synchronized
    fun abort(transferId: Long) {
        val incoming = transfers.remove(transferId) ?: return
        runCatching { incoming.stream?.close() }
        runCatching { incoming.tempFile?.delete() }
    }

    @Synchronized
    fun abortAll() {
        for (id in transfers.keys.toList()) abort(id)
    }

    /** Bytes received so far, for progress. */
    @Synchronized
    fun progressOf(transferId: Long): Pair<Long, Long>? =
        transfers[transferId]?.let { it.receivedBytes to it.declaredSize }

    companion object {
        private const val TAG = "MazeFileReceiver"

        /** Accepted transfers registered at once — a big batch. */
        const val MAX_REGISTERED = 2000
        /** Files actually open at once. */
        const val MAX_OPEN = 16
        /** Kept for callers and tests that ask how many may run together. */
        const val MAX_CONCURRENT = MAX_OPEN
        const val MAX_FOLDER_DEPTH = 16
        const val MAX_FOLDER_PATH_CHARS = 1024

        /**
         * A '/'-separated folder below the inbox, each part held to the
         * filename rule. "" for none; null when any part is unsafe.
         */
        fun sanitizeRelativeDir(raw: String?): String? {
            if (raw.isNullOrEmpty()) return ""
            if (raw.length > MAX_FOLDER_PATH_CHARS || raw.contains('\\') || raw.startsWith('/')) {
                return null
            }
            val parts = raw.split('/')
            if (parts.size > MAX_FOLDER_DEPTH) return null
            // Each part reduced by the filename rule — "..", separators and
            // control characters cannot survive it, so what is left is one
            // plain name. A part that reduces to nothing refuses the offer.
            val clean = parts.map { part ->
                if (part.isEmpty() || part == "." || part == "..") return null
                PathSanitizer.sanitizeFilename(part) ?: return null
            }
            return clean.joinToString("/")
        }
    }
}
