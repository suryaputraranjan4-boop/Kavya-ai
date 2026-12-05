package com.example.agent

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.util.Log
import androidx.core.content.FileProvider
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream

/**
 * File operations are limited to app-owned storage or an explicit SAF content:// URI.
 * Public shared storage is not accessed through deprecated unrestricted file paths.
 */
class FileAgent(private val context: Context) {

    companion object {
        private const val TAG = "FileAgent"
        private const val MAX_READ_BYTES = 64 * 1024
        private const val FILE_PROVIDER_SUFFIX = ".fileprovider"
    }

    fun openFile(fileName: String, stepId: Int = 0): StepExecutionResult {
        val target = fileName.trim()
        if (target.isBlank()) return failure(stepId, UniversalActionType.OPEN_FILE, "File name or URI is required.")

        return try {
            val uri = resolveUri(target)
                ?: return failure(stepId, UniversalActionType.OPEN_FILE, "File not found or not accessible. Select it through Android's file picker and pass its content URI.")
            val mimeType = context.contentResolver.getType(uri)
                ?: mimeTypeFor(target)
                ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            // Package visibility can make resolveActivity return null on Android 11+.
            // Let Android resolve the chooser/handler and report ActivityNotFoundException if none exists.
            context.startActivity(intent)
            StepExecutionResult(stepId, true, UniversalActionType.OPEN_FILE, "Opened '$target' in an installed viewer.")
        } catch (_: ActivityNotFoundException) {
            Log.w(TAG, "No installed viewer found to open requested file.")
            failure(stepId, UniversalActionType.OPEN_FILE, "No installed app can open '$target'.")
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Invalid file URI or FileProvider path: ${e.message}")
            failure(stepId, UniversalActionType.OPEN_FILE, "File '$target' is outside Kavya's shareable storage paths.")
        } catch (e: Exception) {
            Log.e(TAG, "Unable to open requested file (${e.javaClass.simpleName}).")
            failure(stepId, UniversalActionType.OPEN_FILE, "Could not open '$target': ${e.message ?: "unknown error"}")
        }
    }

    fun readFile(fileName: String, stepId: Int = 0): StepExecutionResult {
        val target = fileName.trim()
        if (target.isBlank()) return failure(stepId, UniversalActionType.READ_FILE, "File name or URI is required.")

        return try {
            val parsedUri = runCatching { Uri.parse(target) }.getOrNull()
            val isContentUri = parsedUri?.scheme.equals("content", ignoreCase = true)
            val localFile = if (isContentUri) null else resolveLocalFile(target)

            val mimeType: String?
            val input: InputStream
            if (isContentUri && parsedUri != null) {
                mimeType = context.contentResolver.getType(parsedUri) ?: mimeTypeFor(target)
                if (!isSupportedTextMime(mimeType)) {
                    return failure(
                        stepId, UniversalActionType.READ_FILE,
                        "This file is not plain text ($mimeType). Binary PDF/DOCX/image extraction is not implemented; the file was not misread as text."
                    )
                }
                input = context.contentResolver.openInputStream(parsedUri)
                    ?: return failure(stepId, UniversalActionType.READ_FILE, "Android could not open the selected file for reading.")
            } else if (localFile != null) {
                mimeType = mimeTypeFor(localFile.name) ?: mimeTypeFor(target)
                if (!isSupportedTextMime(mimeType)) {
                    return failure(
                        stepId, UniversalActionType.READ_FILE,
                        "This file is not plain text ($mimeType). Binary PDF/DOCX/image extraction is not implemented; the file was not misread as text."
                    )
                }
                input = FileInputStream(localFile)
            } else {
                return failure(stepId, UniversalActionType.READ_FILE, "File not found or not accessible. Select it through Android's file picker and pass its content URI.")
            }

            val bytes = input.use { readBounded(it, MAX_READ_BYTES + 1) }
            if (bytes.isEmpty()) {
                StepExecutionResult(stepId, true, UniversalActionType.READ_FILE, "File '$target' is empty.")
            } else if (looksLikeBinaryPayload(bytes)) {
                failure(
                    stepId, UniversalActionType.READ_FILE,
                    "This file contains binary data (${mimeType ?: "unknown binary format"}). Binary extraction is not supported; the file was not misread as text."
                )
            } else {
                val truncated = bytes.size > MAX_READ_BYTES
                val visibleBytes = if (truncated) bytes.copyOf(MAX_READ_BYTES) else bytes
                val text = visibleBytes.toString(Charsets.UTF_8)
                val suffix = if (truncated) "\n[Output limited to $MAX_READ_BYTES bytes.]" else ""
                StepExecutionResult(stepId, true, UniversalActionType.READ_FILE, "Contents of '$target':\n$text$suffix")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to read requested file (${e.javaClass.simpleName}).")
            failure(stepId, UniversalActionType.READ_FILE, "Could not read '$target': ${e.message ?: "unknown error"}")
        }
    }

    private fun isSupportedTextMime(mimeType: String?): Boolean {
        return mimeType == null ||
            mimeType.startsWith("text/") ||
            mimeType in setOf("application/json", "application/xml", "application/javascript")
    }

    private fun looksLikeBinaryPayload(bytes: ByteArray): Boolean {
        if (bytes.size >= 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            // PDF (%PDF), ZIP/DOCX/APK (PK\x03\x04), PNG (\x89PNG), JPEG (\xFF\xD8\xFF), ELF (\x7FELF)
            if (b0 == 0x25 && b1 == 0x50 && b2 == 0x44 && b3 == 0x46) return true
            if (b0 == 0x50 && b1 == 0x4B && b2 == 0x03 && b3 == 0x04) return true
            if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true
            if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true
            if (b0 == 0x7F && b1 == 0x45 && b2 == 0x4C && b3 == 0x46) return true
        }
        val sampleLimit = minOf(bytes.size, 512)
        for (i in 0 until sampleLimit) {
            if (bytes[i] == 0.toByte()) return true
        }
        return false
    }

    fun createFolder(folderName: String, stepId: Int = 0): StepExecutionResult {
        val safeName = validateRelativeName(folderName)
            ?: return failure(stepId, UniversalActionType.CREATE_FOLDER, "Folder name is invalid.")
        return try {
            val parent = downloadsDirectory()
            val folder = File(parent, safeName)
            if (folder.exists()) {
                if (folder.isDirectory) {
                    StepExecutionResult(stepId, true, UniversalActionType.CREATE_FOLDER, "Folder '$safeName' already exists in Kavya's app storage.")
                } else {
                    failure(stepId, UniversalActionType.CREATE_FOLDER, "'$safeName' exists but is not a folder.")
                }
            } else if (folder.mkdirs()) {
                StepExecutionResult(stepId, true, UniversalActionType.CREATE_FOLDER, "Created folder '$safeName' in Kavya's app-specific Downloads folder.")
            } else {
                failure(stepId, UniversalActionType.CREATE_FOLDER, "Android could not create folder '$safeName'.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error creating folder (${e.javaClass.simpleName}).")
            failure(stepId, UniversalActionType.CREATE_FOLDER, "Could not create folder: ${e.message ?: "unknown error"}")
        }
    }

    fun createFile(fileName: String, content: String = "", stepId: Int = 0): StepExecutionResult {
        val safeName = validateRelativeName(fileName)
            ?: return failure(stepId, UniversalActionType.CREATE_FILE, "File name is invalid.")
        return try {
            val parent = downloadsDirectory()
            if (!parent.exists() && !parent.mkdirs()) {
                return failure(stepId, UniversalActionType.CREATE_FILE, "Could not create Kavya's app-specific Downloads folder.")
            }
            val file = File(parent, safeName).canonicalFile
            if (file.parentFile != parent.canonicalFile) {
                return failure(stepId, UniversalActionType.CREATE_FILE, "File path must stay inside Kavya's app-specific Downloads folder.")
            }
            if (file.exists()) {
                return failure(stepId, UniversalActionType.CREATE_FILE, "File '$safeName' already exists. It was not overwritten.")
            }
            FileOutputStream(file, false).use { it.write(content.toByteArray(Charsets.UTF_8)) }
            StepExecutionResult(stepId, true, UniversalActionType.CREATE_FILE, "Created '$safeName' in Kavya's app-specific Downloads folder.")
        } catch (e: Exception) {
            Log.e(TAG, "Error creating file (${e.javaClass.simpleName}).")
            failure(stepId, UniversalActionType.CREATE_FILE, "Could not create file: ${e.message ?: "unknown error"}")
        }
    }

    fun executeFileAction(
        action: UniversalActionType,
        param: String,
        target: String,
        content: String = "",
        stepId: Int = 0
    ): StepExecutionResult {
        val name = target.ifBlank { param }
        return when (action) {
            UniversalActionType.OPEN_FILE -> openFile(name, stepId)
            UniversalActionType.READ_FILE -> readFile(name, stepId)
            UniversalActionType.CREATE_FOLDER -> createFolder(name, stepId)
            UniversalActionType.CREATE_FILE -> createFile(name, content, stepId)
            else -> failure(stepId, action, "This file operation is not implemented yet: $action")
        }
    }

    private fun downloadsDirectory(): File =
        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.filesDir, "Downloads")

    private fun validateRelativeName(value: String): String? {
        val trimmed = value.trim()
        if (trimmed.isBlank() || trimmed == "." || trimmed == "..") return null
        if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains('\u0000')) return null
        if (trimmed.startsWith("content:", ignoreCase = true) || trimmed.startsWith("file:", ignoreCase = true)) return null
        return trimmed
    }

    private fun resolveUri(value: String): Uri? {
        val parsed = runCatching { Uri.parse(value) }.getOrNull()
        if (parsed?.scheme.equals("content", ignoreCase = true)) {
            return parsed
        }
        val file = resolveLocalFile(value) ?: return null
        return runCatching {
            FileProvider.getUriForFile(context, context.packageName + FILE_PROVIDER_SUFFIX, file)
        }.onFailure { Log.e(TAG, "Unable to create content URI for shared file.") }.getOrNull()
    }

    internal fun resolveLocalFile(value: String): File? {
        val raw = runCatching {
            val uri = Uri.parse(value)
            if (uri.scheme.equals("file", ignoreCase = true)) uri.path else value
        }.getOrNull()?.trim() ?: return null
        if (raw.isBlank() || raw.contains('\u0000')) return null
        val normalizedSegments = raw.replace('\\', '/').split('/')
        if (normalizedSegments.any { it == ".." }) return null

        val requested = File(raw)
        val allowedRoots = listOfNotNull(
            downloadsDirectory(),
            File(context.filesDir, "Downloads"),
            File(context.filesDir, "visualizations"),
            File(context.filesDir, "shared_media"),
            File(context.cacheDir, "shared"),
            context.getExternalFilesDir(null)
        ).mapNotNull { runCatching { it.canonicalFile }.getOrNull() }.distinct()

        val dataRoot = context.filesDir.parentFile
        val forbiddenRoots = listOfNotNull(
            dataRoot?.let { File(it, "shared_prefs") },
            dataRoot?.let { File(it, "databases") },
            dataRoot?.let { File(it, "no_backup") },
            dataRoot?.let { File(it, "code_cache") }
        ).mapNotNull { runCatching { it.canonicalFile }.getOrNull() }

        val candidates = if (requested.isAbsolute) {
            listOf(requested)
        } else {
            allowedRoots.map { File(it, raw) }
        }
        return candidates.firstNotNullOfOrNull { candidate ->
            val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return@firstNotNullOfOrNull null
            val isForbidden = forbiddenRoots.any { forbidden ->
                canonical == forbidden || canonical.path.startsWith(forbidden.path + File.separator)
            }
            if (isForbidden) return@firstNotNullOfOrNull null
            val isAllowed = allowedRoots.any { root ->
                canonical.path.startsWith(root.path + File.separator)
            }
            canonical.takeIf { isAllowed && it.isFile && it.canRead() }
        }
    }

    private fun mimeTypeFor(fileName: String): String? {
        val extension = fileName.substringAfterLast('.', "").lowercase()
        return if (extension.isBlank()) null else MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
    }

    private fun readBounded(input: InputStream, limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var remaining = limit
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (count <= 0) break
            output.write(buffer, 0, count)
            remaining -= count
        }
        return output.toByteArray()
    }

    private fun failure(stepId: Int, action: UniversalActionType, message: String) =
        StepExecutionResult(stepId, false, action, message)
}
