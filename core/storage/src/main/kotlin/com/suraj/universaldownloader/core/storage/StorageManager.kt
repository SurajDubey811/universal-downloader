package com.suraj.universaldownloader.core.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.suraj.universaldownloader.core.common.AppLogger
import com.suraj.universaldownloader.core.common.Clock
import com.suraj.universaldownloader.core.common.FilenameSanitizer
import com.suraj.universaldownloader.core.model.AppSettings
import com.suraj.universaldownloader.core.model.DownloadItem
import com.suraj.universaldownloader.core.model.DuplicatePolicy
import com.suraj.universaldownloader.core.model.OrganisationScheme
import com.suraj.universaldownloader.core.model.ProviderId
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

class InsufficientStorageException(
    val requiredBytes: Long,
    val availableBytes: Long,
) : IOException("Insufficient storage: need $requiredBytes bytes, only $availableBytes bytes free")

class DestinationUnavailableException(
    message: String,
    val permissionRevoked: Boolean = false,
) : IOException(message)

data class StagingHashResult(
    val sizeBytes: Long,
    val sha256Hex: String,
    val md5Hex: String?,
)

data class CommittedDestination(
    val destinationUri: String,
    val finalFileName: String,
    val finalSizeBytes: Long,
)

@Singleton
class StorageManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clock: Clock,
    private val logger: AppLogger,
) {
    private val stagingRoot: File
        get() = File(context.filesDir, "uad_staging").apply { mkdirs() }

    private val fallbackDownloadsRoot: File
        get() = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
            "UniversalDownloader",
        ).apply { mkdirs() }

    fun partFileFor(itemId: String, existingPartPath: String? = null): File {
        if (!existingPartPath.isNullOrBlank()) {
            val f = File(existingPartPath)
            if (f.parentFile?.absolutePath == stagingRoot.absolutePath) {
                return f
            }
        }
        val safeId = FilenameSanitizer.sanitizeFileName(itemId, fallback = "item")
        return File(stagingRoot, "$safeId.part")
    }

    fun availableStagingBytes(): Long = availableBytesForDir(stagingRoot)

    fun availableDestinationBytes(destinationTreeUri: String?): Long {
        if (destinationTreeUri.isNullOrBlank()) {
            return availableBytesForDir(fallbackDownloadsRoot)
        }
        val uri = Uri.parse(destinationTreeUri)
        if (uri.scheme == "file") {
            val dir = File(uri.path ?: return 0L)
            return availableBytesForDir(dir)
        }
        return runCatching {
            val doc = DocumentFile.fromTreeUri(context, uri)
            if (doc == null || !doc.exists()) return@runCatching availableBytesForDir(fallbackDownloadsRoot)
            context.contentResolver.openFileDescriptor(doc.uri, "r")?.use { pfd ->
                val vfs = android.system.Os.fstatvfs(pfd.fileDescriptor)
                vfs.f_bavail * vfs.f_frsize
            } ?: availableBytesForDir(fallbackDownloadsRoot)
        }.getOrElse { availableBytesForDir(fallbackDownloadsRoot) }
    }

    fun ensureSufficientStorage(expectedBytes: Long?, settings: AppSettings, destinationTreeUri: String?) {
        val reserveBytes = settings.minFreeSpaceMb.coerceAtLeast(32L) * 1024L * 1024L
        val needed = (expectedBytes?.coerceAtLeast(0L) ?: 0L) + reserveBytes
        val stagingAvail = availableStagingBytes()
        if (stagingAvail in 1 until needed) {
            throw InsufficientStorageException(needed, stagingAvail)
        }
        if (stagingAvail <= 0L) {
            throw InsufficientStorageException(needed, 0L)
        }
        val destAvail = availableDestinationBytes(destinationTreeUri)
        if (destAvail > 0L && destAvail < needed) {
            throw InsufficientStorageException(needed, destAvail)
        }
    }

    fun hasPersistedTreePermission(treeUriString: String): Boolean {
        val uri = Uri.parse(treeUriString)
        if (uri.scheme == "file") {
            val dir = File(uri.path ?: return false)
            return dir.exists() && dir.canWrite()
        }
        val persisted = context.contentResolver.persistedUriPermissions
        val granted = persisted.any { it.uri == uri && it.isReadPermission && it.isWritePermission }
        if (!granted) return false
        val rootDoc = DocumentFile.fromTreeUri(context, uri) ?: return false
        return rootDoc.exists() && rootDoc.isDirectory && rootDoc.canWrite()
    }

    fun takePersistableTreePermission(treeUri: Uri): String {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        context.contentResolver.takePersistableUriPermission(treeUri, flags)
        val doc = DocumentFile.fromTreeUri(context, treeUri)
        return doc?.name ?: treeUri.lastPathSegment ?: "Selected Folder"
    }

    fun buildSubfolderSegments(
        item: DownloadItem,
        scheme: OrganisationScheme,
    ): List<String> {
        val segments = mutableListOf<String>()
        when (scheme) {
            OrganisationScheme.FLAT -> Unit
            OrganisationScheme.DATE_BASED -> {
                segments += yearMonthFolder(item.createdAtMillis)
            }
            OrganisationScheme.PROVIDER_ONLY -> {
                segments += item.providerId.defaultFolderName
            }
            OrganisationScheme.PROVIDER_AND_ALBUM -> {
                segments += item.providerId.defaultFolderName
                if (item.providerId == ProviderId.DIRECT && item.albumTitle.isNullOrBlank()) {
                    segments += yearMonthFolder(item.createdAtMillis)
                } else if (!item.albumTitle.isNullOrBlank()) {
                    segments += FilenameSanitizer.sanitizeFolderSegment(item.albumTitle, fallback = "Album")
                }
                if (item.relativeFolderPath.isNotBlank()) {
                    val safeRelative = FilenameSanitizer.sanitizeRelativePath(item.relativeFolderPath)
                    if (safeRelative.isNotBlank()) {
                        segments += safeRelative.split('/')
                    }
                }
            }
        }
        return segments.filter { it.isNotBlank() }
    }

    fun computeStagingHashes(partFile: File, computeMd5: Boolean): StagingHashResult {
        if (!partFile.exists()) {
            throw IOException("Staging file missing before verification: ${partFile.name}")
        }
        val sha256Digest = MessageDigest.getInstance("SHA-256")
        val md5Digest = if (computeMd5) MessageDigest.getInstance("MD5") else null
        var totalBytes = 0L
        val buffer = ByteArray(32 * 1024)
        FileInputStream(partFile).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                totalBytes += read
                sha256Digest.update(buffer, 0, read)
                md5Digest?.update(buffer, 0, read)
            }
        }
        return StagingHashResult(
            sizeBytes = totalBytes,
            sha256Hex = sha256Digest.digest().toHex(),
            md5Hex = md5Digest?.digest()?.toHex(),
        )
    }

    fun commitPartToDestination(
        partFile: File,
        item: DownloadItem,
        settings: AppSettings,
    ): CommittedDestination {
        if (!partFile.exists()) {
            throw IOException("Staging file does not exist: ${partFile.absolutePath}")
        }
        val sourceSize = partFile.length()
        val rawSafeName = FilenameSanitizer.sanitizeFileName(item.fileName, fallback = "download")
        val safeName = if (FilenameSanitizer.isMeaningfulFilename(rawSafeName)) {
            rawSafeName
        } else {
            val existingExt = FilenameSanitizer.extensionOf(rawSafeName)
            val fallbackBase = FilenameSanitizer.fileNameFromUrl(item.resolvedDownloadUrl ?: item.originalUrl, fallback = "download")
            if (FilenameSanitizer.isRecognizedExtension(existingExt) && !FilenameSanitizer.isRecognizedExtension(FilenameSanitizer.extensionOf(fallbackBase))) {
                FilenameSanitizer.sanitizeFileName("$fallbackBase.$existingExt")
            } else {
                fallbackBase
            }
        }
        val fileExt = FilenameSanitizer.extensionOf(safeName)
        val mimeType = when {
            FilenameSanitizer.isRecognizedExtension(fileExt) -> {
                val fromExt = FilenameSanitizer.mimeTypeForExtension(fileExt)
                if (item.mimeType.isNullOrBlank() ||
                    FilenameSanitizer.isGenericBinaryMime(item.mimeType) ||
                    FilenameSanitizer.isHtmlMime(item.mimeType)
                ) {
                    fromExt
                } else {
                    item.mimeType!!.substringBefore(';').trim()
                }
            }
            !item.mimeType.isNullOrBlank() -> item.mimeType!!.substringBefore(';').trim()
            else -> "application/octet-stream"
        }
        val folderSegments = buildSubfolderSegments(item, settings.organisationScheme)

        val rootUri = item.destinationRootUri ?: settings.destinationTreeUri
        if (rootUri.isNullOrBlank()) {
            return commitToLocalDirectory(
                partFile = partFile,
                baseDir = fallbackDownloadsRoot,
                segments = folderSegments,
                desiredName = safeName,
                duplicatePolicy = settings.duplicatePolicy,
                expectedSize = sourceSize,
            )
        }

        val parsed = Uri.parse(rootUri)
        if (parsed.scheme == "file") {
            val baseDir = File(parsed.path ?: throw DestinationUnavailableException("Invalid destination path"))
            if (!baseDir.exists() && !baseDir.mkdirs()) {
                throw DestinationUnavailableException("Destination directory cannot be created")
            }
            return commitToLocalDirectory(
                partFile = partFile,
                baseDir = baseDir,
                segments = folderSegments,
                desiredName = safeName,
                duplicatePolicy = settings.duplicatePolicy,
                expectedSize = sourceSize,
            )
        }

        if (!hasPersistedTreePermission(rootUri)) {
            throw DestinationUnavailableException(
                "Storage folder permission was revoked or folder is unavailable. Please re-select destination folder in Settings.",
                permissionRevoked = true,
            )
        }

        val rootDoc = DocumentFile.fromTreeUri(context, parsed)
            ?: throw DestinationUnavailableException("Selected SAF folder is unreachable", permissionRevoked = true)

        var targetDir = rootDoc
        for (segment in folderSegments) {
            val existingDir = targetDir.findFile(segment)
            targetDir = when {
                existingDir != null && existingDir.isDirectory -> existingDir
                existingDir != null -> targetDir.createDirectory("${segment}_dir")
                    ?: throw DestinationUnavailableException("Unable to create folder $segment in SAF destination")
                else -> targetDir.createDirectory(segment)
                    ?: throw DestinationUnavailableException("Unable to create folder $segment in SAF destination")
            }
        }

        val existingNames = targetDir.listFiles().mapNotNull { it.name }.toSet()
        val existingDoc = targetDir.findFile(safeName)
        val finalName: String
        val targetDoc: DocumentFile

        if (existingDoc != null) {
            when (settings.duplicatePolicy) {
                DuplicatePolicy.REPLACE -> {
                    existingDoc.delete()
                    finalName = safeName
                    targetDoc = targetDir.createFile(mimeType, finalName)
                        ?: throw IOException("Failed to create SAF file $finalName")
                }
                DuplicatePolicy.RENAME, DuplicatePolicy.SKIP -> {
                    finalName = FilenameSanitizer.uniqueFileName(existingNames, safeName)
                    targetDoc = targetDir.createFile(mimeType, finalName)
                        ?: throw IOException("Failed to create SAF file $finalName")
                }
            }
        } else {
            finalName = safeName
            targetDoc = targetDir.createFile(mimeType, finalName)
                ?: throw IOException("Failed to create SAF file $finalName")
        }

        try {
            val out = context.contentResolver.openOutputStream(targetDoc.uri, "w")
                ?: throw IOException("Cannot open output stream for SAF URI ${targetDoc.uri}")
            out.use { output ->
                FileInputStream(partFile).use { input ->
                    input.copyTo(output, bufferSize = 32 * 1024)
                }
                output.flush()
            }
            val writtenLength = targetDoc.length()
            if (writtenLength >= 0 && writtenLength != sourceSize) {
                throw IOException("Committed SAF size mismatch ($writtenLength != $sourceSize)")
            }
            return CommittedDestination(
                destinationUri = targetDoc.uri.toString(),
                finalFileName = targetDoc.name ?: finalName,
                finalSizeBytes = sourceSize,
            )
        } catch (t: Throwable) {
            runCatching { targetDoc.delete() }
            throw t
        }
    }

    private fun commitToLocalDirectory(
        partFile: File,
        baseDir: File,
        segments: List<String>,
        desiredName: String,
        duplicatePolicy: DuplicatePolicy,
        expectedSize: Long,
    ): CommittedDestination {
        var dir = baseDir
        for (segment in segments) {
            dir = File(dir, segment)
        }
        if (!dir.exists() && !dir.mkdirs()) {
            throw DestinationUnavailableException("Cannot create download directory: ${dir.absolutePath}")
        }
        val existingNames = dir.list()?.toSet() ?: emptySet()
        val finalName = when {
            desiredName !in existingNames -> desiredName
            duplicatePolicy == DuplicatePolicy.REPLACE -> desiredName
            else -> FilenameSanitizer.uniqueFileName(existingNames, desiredName)
        }
        val finalFile = File(dir, finalName)
        val tempInTarget = File(dir, ".${finalName}.${clock.nowEpochMillis()}.part")
        try {
            FileInputStream(partFile).use { input ->
                tempInTarget.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 32 * 1024)
                    output.fd.sync()
                }
            }
            if (finalFile.exists() && duplicatePolicy == DuplicatePolicy.REPLACE) {
                finalFile.delete()
            }
            if (!tempInTarget.renameTo(finalFile)) {
                tempInTarget.copyTo(finalFile, overwrite = (duplicatePolicy == DuplicatePolicy.REPLACE))
                tempInTarget.delete()
            }
            if (!finalFile.exists() || finalFile.length() != expectedSize) {
                throw IOException("Committed file verification failed at ${finalFile.absolutePath}")
            }
            return CommittedDestination(
                destinationUri = Uri.fromFile(finalFile).toString(),
                finalFileName = finalName,
                finalSizeBytes = expectedSize,
            )
        } catch (t: Throwable) {
            runCatching { tempInTarget.delete() }
            throw t
        }
    }

    fun deletePartFileSafely(partFile: File?) {
        if (partFile == null) return
        runCatching {
            if (partFile.exists() && !partFile.delete()) {
                logger.w("Storage", "Failed to delete staging partial file ${partFile.name}")
            }
        }.onFailure { err ->
            logger.w("Storage", "Cleanup warning for ${partFile.name}", throwable = err)
        }
    }

    fun deleteCommittedDestination(destinationUriString: String): Boolean {
        val uri = Uri.parse(destinationUriString)
        return if (uri.scheme == "file") {
            val file = File(uri.path ?: return false)
            !file.exists() || file.delete()
        } else {
            val doc = DocumentFile.fromSingleUri(context, uri) ?: return false
            !doc.exists() || doc.delete()
        }
    }

    fun openUriForViewingOrSharing(destinationUriString: String, mimeType: String?): Uri? {
        val uri = Uri.parse(destinationUriString)
        if (uri.scheme == "file") {
            val file = File(uri.path ?: return null)
            if (!file.exists()) return null
            return runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            }.getOrNull()
        }
        return uri
    }

    fun totalUsedBytes(): Long = dirSizeBytes(fallbackDownloadsRoot) + dirSizeBytes(stagingRoot)

    private fun dirSizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private fun availableBytesForDir(dir: File): Long = runCatching {
        if (!dir.exists()) dir.mkdirs()
        val statBytes = runCatching { StatFs(dir.absolutePath).availableBytes }.getOrDefault(0L)
        if (statBytes > 0L) statBytes else dir.usableSpace
    }.getOrDefault(0L)

    private fun yearMonthFolder(epochMillis: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM", Locale.US)
        return fmt.format(Date(epochMillis))
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
