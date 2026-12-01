package io.nekohasekai.sfa.vfs.relay

import io.nekohasekai.sfa.vfs.VfsEntry
import io.nekohasekai.sfa.vfs.VfsException
import io.nekohasekai.sfa.vfs.VfsRead
import io.nekohasekai.sfa.vfs.VirtualDirectorySource
import kotlinx.coroutines.CancellationException
import java.io.Closeable
import java.security.MessageDigest

data class SelectedDocument(
    val uri: String,
    val name: String,
    val size: Long,
    val mtimeMs: Long,
    val mimeType: String?,
    val isDirectory: Boolean = false,
    val treeUri: String? = null,
    val documentId: String? = null,
)

/** One open of a picked file. [read] returns the next bytes, or empty at EOF. */
interface SelectedTransfer : Closeable {
    fun read(max: Int): ByteArray
}

interface SelectedDocumentResolver {
    fun documents(uris: List<String>): List<SelectedDocument>

    /** Children of a selected directory tree; empty for a regular file. */
    fun children(document: SelectedDocument): List<SelectedDocument> = emptyList()

    fun read(
        uri: String,
        offset: Long,
        length: Int,
    ): VfsRead

    /**
     * Default reuses [read], so a preview stays correct. Bulk `get` overrides
     * this and keeps one descriptor open for the whole transfer.
     */
    fun openTransfer(
        uri: String,
        offset: Long,
    ): SelectedTransfer = LoopingSelectedTransfer(this, uri, offset)
}

private class LoopingSelectedTransfer(
    private val resolver: SelectedDocumentResolver,
    private val uri: String,
    private var offset: Long,
) : SelectedTransfer {
    private var eof = false

    override fun read(max: Int): ByteArray {
        if (eof || max <= 0) return ByteArray(0)
        val part = resolver.read(uri, offset, max)
        offset += part.data.size
        if (part.data.isEmpty() || part.eof) eof = true
        return part.data
    }

    override fun close() = Unit
}

class SelectedPermissionLostException(message: String) : Exception(message)

/**
 * Read-only SAF view under selected/. Files are never copied; names are
 * `<id>-<sanitized-name>`. Selected folders are exposed as directory trees
 * with the same top-level naming; children keep their sanitized names.
 * Permission loss is reported as `permission_lost`, not `not_found`, so the
 * CLI can tell the user to pick again.
 */
class UserSelectedVirtualDirectorySource(
    private val resolver: SelectedDocumentResolver,
    uris: List<String>,
    private val now: () -> Long = System::currentTimeMillis,
) : VirtualDirectorySource {
    private val roots: List<SelectedDocument>
    private val rootByName: Map<String, SelectedDocument>

    init {
        val resolved = runCatching { resolver.documents(uris) }.getOrDefault(emptyList())
        roots = uniqueNames(resolved.sortedWith(compareBy({ it.name }, { it.uri }))) { document ->
            "${idOf(document.uri)}-${sanitize(document.name)}"
        }
        rootByName = roots.associateBy { it.name }
    }

    override suspend fun stat(path: String): VfsEntry {
        val segments = segments(path)
        if (segments.isEmpty()) {
            return VfsEntry("selected", "selected", true, 0, now())
        }
        val document = resolve(segments)
        return entry(document, "selected/${segments.joinToString("/")}")
    }

    override suspend fun list(path: String): List<VfsEntry> {
        val segments = segments(path)
        if (segments.isEmpty()) {
            return roots.map { entry(it, "selected/${it.name}") }.sortedBy { it.name }
        }
        val document = resolve(segments)
        if (!document.isDirectory) throw notDirectory()
        val base = "selected/${segments.joinToString("/")}"
        return namedChildren(document).map { entry(it, "$base/${it.name}") }.sortedBy { it.name }
    }

    override suspend fun read(
        path: String,
        offset: Long,
        length: Int,
    ): VfsRead {
        if (offset < 0 || length < 0 || length > RelayWire.MAX_READ_BYTES) {
            throw VfsException(io.nekohasekai.sfa.vfs.VfsErrorCode.BAD_REQUEST, "Invalid read range.")
        }
        val segments = segments(path)
        if (segments.isEmpty()) throw notDirectory()
        val document = resolve(segments)
        if (document.isDirectory) throw notDirectory()
        return try {
            resolver.read(document.uri, offset, length)
        } catch (_: SelectedPermissionLostException) {
            throw permissionLost()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw VfsException(io.nekohasekai.sfa.vfs.VfsErrorCode.NOT_FOUND, "The shared file is no longer available.")
        }
    }

    /** One descriptor for the whole `get`. [length] is the byte budget, not a preview cap. */
    suspend fun transfer(
        path: String,
        offset: Long,
        length: Long,
        chunkBytes: Int,
        emit: suspend (ByteArray) -> Unit,
    ): Long {
        if (offset < 0 || length < 0 || chunkBytes <= 0) {
            throw VfsException(io.nekohasekai.sfa.vfs.VfsErrorCode.BAD_REQUEST, "Invalid read range.")
        }
        val segments = segments(path)
        if (segments.isEmpty()) throw notDirectory()
        val document = resolve(segments)
        if (document.isDirectory) throw notDirectory()
        return try {
            resolver.openTransfer(document.uri, offset).use { input ->
                var sent = 0L
                while (sent < length) {
                    val n = minOf(chunkBytes.toLong(), length - sent).toInt()
                    val data = input.read(n)
                    if (data.isEmpty()) break
                    emit(data)
                    sent += data.size
                }
                sent
            }
        } catch (error: VfsException) {
            throw error
        } catch (e: RelayStreamSendFailed) {
            // The Relay socket went away; the file itself is still there.
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (_: SelectedPermissionLostException) {
            throw permissionLost()
        } catch (_: Exception) {
            throw VfsException(io.nekohasekai.sfa.vfs.VfsErrorCode.NOT_FOUND, "The shared file is no longer available.")
        }
    }

    private fun resolve(segments: List<String>): SelectedDocument {
        var current = rootByName[segments[0]] ?: throw notFound()
        for (index in 1 until segments.size) {
            if (!current.isDirectory) throw notFound()
            current = namedChildren(current).firstOrNull { it.name == segments[index] } ?: throw notFound()
        }
        return current
    }

    private fun namedChildren(parent: SelectedDocument): List<SelectedDocument> {
        val children =
            try {
                resolver.children(parent)
            } catch (_: SelectedPermissionLostException) {
                throw permissionLost()
            }
        return uniqueNames(children.sortedWith(compareBy({ it.name }, { it.uri }))) { document ->
            sanitize(document.name)
        }
    }

    private fun uniqueNames(
        documents: List<SelectedDocument>,
        baseName: (SelectedDocument) -> String,
    ): List<SelectedDocument> {
        val used = HashMap<String, Int>()
        return documents.map { document ->
            val base = baseName(document)
            val count = used.getOrDefault(base, 0)
            used[base] = count + 1
            val name = if (count == 0) base else "$base-${count + 1}"
            document.copy(name = name)
        }
    }

    private fun entry(
        document: SelectedDocument,
        path: String,
    ): VfsEntry =
        VfsEntry(
            path = path,
            name = document.name,
            isDirectory = document.isDirectory,
            size = if (document.isDirectory) 0 else document.size,
            mtimeMs = document.mtimeMs.takeIf { it > 0 } ?: now(),
            mimeType = document.mimeType,
            etag =
            if (document.isDirectory) {
                "\"dir-${document.mtimeMs}\""
            } else {
                "\"${document.size}-${document.mtimeMs}\""
            },
        )

    private fun segments(path: String): List<String> {
        if (path.isEmpty() || path == "selected") return emptyList()
        val relative =
            when {
                path.startsWith("selected/") -> path.removePrefix("selected/")
                else -> throw notFound()
            }
        if (relative.contains("//")) throw notFound()
        val parts = relative.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) throw notFound()
        return parts
    }

    private fun idOf(uri: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(uri.toByteArray(Charsets.UTF_8))
            .take(4)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun sanitize(name: String): String {
        val cleaned = name.map { if (it.isLetterOrDigit() || it in "._- ") it else '_' }.joinToString("")
        val trimmed = cleaned.trim().take(80)
        return if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") "item" else trimmed
    }

    private fun notFound(): VfsException =
        VfsException(io.nekohasekai.sfa.vfs.VfsErrorCode.NOT_FOUND, "No such path.")

    private fun notDirectory(): VfsException =
        VfsException(io.nekohasekai.sfa.vfs.VfsErrorCode.NOT_SUPPORTED, "Not a regular file.")

    private fun permissionLost(): VfsException =
        VfsException(io.nekohasekai.sfa.vfs.VfsErrorCode.PERMISSION_LOST, "File permission was lost.")
}
