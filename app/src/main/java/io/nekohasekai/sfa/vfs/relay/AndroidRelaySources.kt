package io.nekohasekai.sfa.vfs.relay

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.log.AppLog
import io.nekohasekai.sfa.telemetry.ProfileRevision
import io.nekohasekai.sfa.vfs.InternalFilesVirtualDirectorySource
import io.nekohasekai.sfa.vfs.VfsEntry
import io.nekohasekai.sfa.vfs.VfsException
import io.nekohasekai.sfa.vfs.VfsRead
import io.nekohasekai.sfa.vfs.VirtualDirectorySource
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileInputStream

/** Wires the absolute Share view to the app's real directories and runtime files. */
object AndroidRelaySources {
    fun create(
        context: Context,
        share: VfsShareRecord,
        secret: ByteArray,
        shareCount: Int = 1,
        deviceId: String = "",
    ): VfsRelaySource {
        val app = context.applicationContext
        val externalDir = app.getExternalFilesDir(null)
        val workspaceSource =
            externalDir
                ?.let { RelayWorkspaceSource(it) }
                ?: EmptyVirtualDirectorySource
        val internalSource = RelayAppFilesSource(InternalFilesVirtualDirectorySource(app.filesDir))
        val telemetryDir = File(app.filesDir, "telemetry")
        val activityFile = File(app.filesDir, "activity/events.jsonl")
        val logFile = File(app.filesDir, "logs/app.log")
        val diagnostics: suspend () -> String =
            {
                buildJsonObject {
                    put("generated_at", System.currentTimeMillis())
                    put("app_version", BuildConfig.VERSION_NAME)
                    put("device_prefix", deviceId.take(8))
                    put("profile_rev", runCatching { ProfileRevision.current(app) }.getOrNull() ?: "")
                    put("app_log_entries", AppLog.entries().size)
                    put("activity_bytes", activityFile.length())
                    put("telemetry_bytes", telemetryDir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L)
                    put("log_bytes", logFile.length())
                    put("share_count", shareCount)
                    put("vfs", VfsRelayDiagnostics.snapshot())
                }.toString()
            }
        val appData =
            AppDataVirtualDirectorySource(
                filesDir = app.filesDir,
                diagnosticsJson = diagnostics,
                proxyGroupsJson = {
                    buildJsonObject {
                        put("generated_at", System.currentTimeMillis())
                        put("available", false)
                        put(
                            "groups",
                            buildJsonArray {
                            },
                        )
                    }.toString()
                },
            )
        val selected =
            if (RelayScope.USER_SELECTED !in share.concreteScopes) {
                null
            } else {
                UserSelectedVirtualDirectorySource(
                    AndroidSelectedDocumentResolver(app),
                    share.selectedUris,
                )
            }
        val linkIdRaw = RelayBase64.decodeUrl(share.linkId)
            ?: throw RelayStoreException("Link id is not valid base64url.")
        return RelayAbsoluteSource(
            scopes = share.concreteScopes,
            internalFiles = internalSource,
            workspace = workspaceSource,
            appData = appData,
            selected = selected,
            shareKey = RelayCrypto.shareKey(secret, linkIdRaw),
            linkIdRaw = linkIdRaw,
        )
    }
}

private object EmptyVirtualDirectorySource : VirtualDirectorySource {
    override suspend fun stat(path: String): VfsEntry = throw notFound()

    override suspend fun list(path: String): List<VfsEntry> = throw notFound()

    override suspend fun read(
        path: String,
        offset: Long,
        length: Int,
    ): VfsRead = throw notFound()

    private fun notFound(): VfsException =
        VfsException(io.nekohasekai.sfa.vfs.VfsErrorCode.NOT_FOUND, "No such path.")
}

/** SAF reads through persisted URIs; supports picked files and tree roots. */
class AndroidSelectedDocumentResolver(
    private val context: Context,
) : SelectedDocumentResolver {
    override fun documents(uris: List<String>): List<SelectedDocument> =
        uris.mapNotNull { raw ->
            val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return@mapNotNull null
            if (DocumentsContract.isTreeUri(uri)) return@mapNotNull treeRoot(uri)
            val name = displayName(uri) ?: uri.lastPathSegment ?: return@mapNotNull null
            val size =
                runCatching {
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                        ?.use { cursor ->
                            if (cursor.moveToFirst()) cursor.getLong(0).takeIf { it >= 0 } else null
                        }
                }.getOrNull() ?: probeSize(uri) ?: 0L
            SelectedDocument(
                uri = raw,
                name = name,
                size = size,
                mtimeMs = 0,
                mimeType = runCatching { context.contentResolver.getType(uri) }.getOrNull(),
            )
        }

    override fun children(document: SelectedDocument): List<SelectedDocument> {
        if (!document.isDirectory) return emptyList()
        val treeUri =
            document.treeUri?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return emptyList()
        val parentId = document.documentId ?: return emptyList()
        val childrenUri =
            runCatching {
                DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            }.getOrNull() ?: return emptyList()
        val projection =
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
        val cursor =
            try {
                context.contentResolver.query(childrenUri, projection, null, null, null)
            } catch (_: SecurityException) {
                throw SelectedPermissionLostException("Folder permission was lost.")
            } ?: return emptyList()
        return cursor.use { rows ->
            val out = ArrayList<SelectedDocument>()
            while (rows.moveToNext()) {
                val id = rows.stringColumn(DocumentsContract.Document.COLUMN_DOCUMENT_ID) ?: continue
                val name = rows.stringColumn(DocumentsContract.Document.COLUMN_DISPLAY_NAME) ?: id
                val mime = rows.stringColumn(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val size = rows.longColumn(DocumentsContract.Document.COLUMN_SIZE)?.coerceAtLeast(0) ?: 0L
                val mtime = rows.longColumn(DocumentsContract.Document.COLUMN_LAST_MODIFIED) ?: 0L
                val childUri =
                    runCatching {
                        DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                    }.getOrNull() ?: continue
                out.add(
                    SelectedDocument(
                        uri = childUri.toString(),
                        name = name,
                        size = if (isDir) 0 else size,
                        mtimeMs = mtime,
                        mimeType = mime,
                        isDirectory = isDir,
                        treeUri = treeUri.toString(),
                        documentId = id,
                    ),
                )
            }
            out
        }
    }

    private fun treeRoot(treeUri: Uri): SelectedDocument? {
        val documentId =
            runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
                ?: return null
        val rootUri =
            runCatching { DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId) }.getOrNull()
                ?: return null
        val meta = queryDocument(rootUri)
        return SelectedDocument(
            uri = treeUri.toString(),
            name = meta?.name ?: documentId,
            size = 0,
            mtimeMs = meta?.mtimeMs ?: 0,
            mimeType = DocumentsContract.Document.MIME_TYPE_DIR,
            isDirectory = true,
            treeUri = treeUri.toString(),
            documentId = documentId,
        )
    }

    private data class DocumentMeta(val name: String?, val size: Long, val mtimeMs: Long)

    private fun queryDocument(uri: Uri): DocumentMeta? =
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                DocumentMeta(
                    name = cursor.stringColumn(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    size = cursor.longColumn(DocumentsContract.Document.COLUMN_SIZE)?.coerceAtLeast(0) ?: 0L,
                    mtimeMs = cursor.longColumn(DocumentsContract.Document.COLUMN_LAST_MODIFIED) ?: 0L,
                )
            }
        }.getOrNull()

    override fun read(
        uri: String,
        offset: Long,
        length: Int,
    ): VfsRead {
        val parsed = runCatching { Uri.parse(uri) }.getOrNull()
            ?: throw SelectedPermissionLostException("Invalid content URI.")
        val descriptor =
            try {
                context.contentResolver.openFileDescriptor(parsed, "r")
            } catch (_: SecurityException) {
                throw SelectedPermissionLostException("File permission was lost.")
            } ?: throw SelectedPermissionLostException("File permission was lost.")
        descriptor.use {
            val size = it.statSize.takeIf { value -> value >= 0 } ?: 0L
            if (offset > size) {
                throw VfsException(io.nekohasekai.sfa.vfs.VfsErrorCode.RANGE_NOT_SATISFIABLE, "offset past end")
            }
            if (offset == size || length == 0) {
                if (offset < size) {
                    throw VfsException(io.nekohasekai.sfa.vfs.VfsErrorCode.BAD_REQUEST, "invalid read range")
                }
                return VfsRead(ByteArray(0), true)
            }
            val wanted = minOf(length.toLong(), size - offset).toInt()
            val data = ByteArray(wanted)
            val read = pread(it, data, offset)
            return VfsRead(data.copyOf(read), offset + read >= size)
        }
    }

    override fun openTransfer(
        uri: String,
        offset: Long,
    ): SelectedTransfer {
        val parsed = runCatching { Uri.parse(uri) }.getOrNull()
            ?: throw SelectedPermissionLostException("Invalid content URI.")
        val descriptor =
            try {
                context.contentResolver.openFileDescriptor(parsed, "r")
            } catch (_: SecurityException) {
                throw SelectedPermissionLostException("File permission was lost.")
            } ?: throw SelectedPermissionLostException("File permission was lost.")
        val size = descriptor.statSize.takeIf { it >= 0 } ?: 0L
        if (offset > size) {
            descriptor.close()
            throw VfsException(io.nekohasekai.sfa.vfs.VfsErrorCode.RANGE_NOT_SATISFIABLE, "offset past end")
        }
        return PfdTransfer(descriptor, offset, size)
    }

    private inner class PfdTransfer(
        private val descriptor: ParcelFileDescriptor,
        private var position: Long,
        private val size: Long,
    ) : SelectedTransfer {
        private var stream: FileInputStream? = null
        private var fallback = false

        override fun read(max: Int): ByteArray {
            if (max <= 0 || position >= size) return ByteArray(0)
            val wanted = minOf(max.toLong(), size - position).toInt()
            val data = ByteArray(wanted)
            val n =
                if (!fallback) {
                    val direct = preadAt(descriptor, data, position)
                    if (direct != null) {
                        direct
                    } else {
                        fallback = true
                        stream = sequential(descriptor, position)
                        readFully(stream!!, data)
                    }
                } else {
                    readFully(stream!!, data)
                }
            if (n <= 0) return ByteArray(0)
            position += n
            return if (n == data.size) data else data.copyOf(n)
        }

        override fun close() {
            try {
                stream?.close()
            } catch (_: Exception) {
            }
            try {
                descriptor.close()
            } catch (_: Exception) {
            }
        }
    }

    /** Null when the provider cannot seek. The caller opens one stream and stays there. */
    private fun preadAt(
        descriptor: ParcelFileDescriptor,
        data: ByteArray,
        offset: Long,
    ): Int? =
        runCatching {
            var total = 0
            while (total < data.size) {
                val n = Os.pread(descriptor.fileDescriptor, data, total, data.size - total, offset + total)
                if (n <= 0) break
                total += n
            }
            total
        }.getOrNull()

    private fun sequential(
        descriptor: ParcelFileDescriptor,
        offset: Long,
    ): FileInputStream {
        val input = FileInputStream(descriptor.fileDescriptor)
        var skipped = 0L
        while (skipped < offset) {
            val n = input.skip(offset - skipped)
            if (n <= 0) break
            skipped += n
        }
        return input
    }

    private fun readFully(
        input: FileInputStream,
        data: ByteArray,
    ): Int {
        var read = 0
        while (read < data.size) {
            val n = input.read(data, read, data.size - read)
            if (n <= 0) break
            read += n
        }
        return read
    }

    private fun pread(
        descriptor: ParcelFileDescriptor,
        data: ByteArray,
        offset: Long,
    ): Int {
        var total = 0
        val direct = runCatching {
            while (total < data.size) {
                val n = Os.pread(descriptor.fileDescriptor, data, total, data.size - total, offset + total)
                if (n <= 0) break
                total += n
            }
            total
        }.getOrNull()
        if (direct != null) return direct
        // Some providers do not support seekable descriptors; fall back to skip.
        FileInputStream(descriptor.fileDescriptor).use { input ->
            var skipped = 0L
            while (skipped < offset) {
                val n = input.skip(offset - skipped)
                if (n <= 0) break
                skipped += n
            }
            var read = 0
            while (read < data.size) {
                val n = input.read(data, read, data.size - read)
                if (n <= 0) break
                read += n
            }
            return read
        }
    }

    private fun Cursor.stringColumn(name: String): String? {
        val index = getColumnIndex(name)
        return if (index >= 0 && !isNull(index)) getString(index) else null
    }

    private fun Cursor.longColumn(name: String): Long? {
        val index = getColumnIndex(name)
        return if (index >= 0 && !isNull(index)) getLong(index) else null
    }

    private fun displayName(uri: Uri): String? =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
                }
        }.getOrNull()

    private fun probeSize(uri: Uri): Long? =
        runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
                descriptor.statSize.takeIf { it >= 0 }
            }
        }.getOrNull()
}
