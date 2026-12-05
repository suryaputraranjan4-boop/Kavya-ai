package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.agent.FileAgent
import com.example.agent.UniversalActionType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.UUID

import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FileAgentTest {

    @Test
    fun createAndReadFileUsesRealStorage() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val agent = FileAgent(context)
        val fileName = "file-agent-${UUID.randomUUID()}.txt"

        val created = agent.createFile(fileName, "Kavya file read test", stepId = 11)
        assertTrue(created.success)
        assertTrue(created.output.contains(fileName))

        val read = agent.readFile(fileName, stepId = 12)
        assertTrue(read.success)
        assertTrue(read.output.contains("Kavya file read test"))
    }

    @Test
    fun unsupportedFileActionsNeverReportSuccess() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val result = FileAgent(context).executeFileAction(
            UniversalActionType.DELETE_FILE,
            "missing.txt",
            "",
            stepId = 13
        )

        assertFalse(result.success)
        assertTrue(result.output.contains("not implemented", ignoreCase = true))
    }

    @Test
    fun missingFileNeverReportsSuccessfulRead() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val result = FileAgent(context).readFile("missing-${UUID.randomUUID()}.txt", stepId = 14)

        assertFalse(result.success)
    }

    @Test
    fun resolveLocalFileRejectsSharedPrefsTraversalAndDataDirPaths() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val agent = FileAgent(context)

        val sharedPrefsDir = File(context.filesDir.parentFile, "shared_prefs").apply { mkdirs() }
        val vaultMeta = File(sharedPrefsDir, "kavya_encrypted_vault_meta.xml").apply {
            writeText("<map><string name=\"fallback_entropy_b64\">secret</string></map>")
        }
        val directFilesDirFile = File(context.filesDir, "private_internal_${UUID.randomUUID()}.txt").apply {
            writeText("private internal data")
        }

        // Relative traversal and direct absolute/file:// paths to private data directories must be rejected
        assertNull(agent.resolveLocalFile("../shared_prefs/kavya_encrypted_vault_meta.xml"))
        assertNull(agent.resolveLocalFile("../../shared_prefs/kavya_encrypted_vault_meta.xml"))
        assertNull(agent.resolveLocalFile(vaultMeta.absolutePath))
        assertNull(agent.resolveLocalFile("file://${vaultMeta.absolutePath}"))
        assertNull(agent.resolveLocalFile(directFilesDirFile.name))
        assertNull(agent.resolveLocalFile(directFilesDirFile.absolutePath))

        // Valid user-created file inside Downloads remains accessible
        val allowedName = "allowed-${UUID.randomUUID()}.txt"
        val created = agent.createFile(allowedName, "safe user content", stepId = 15)
        assertTrue(created.success)
        assertNotNull(agent.resolveLocalFile(allowedName))
    }
}
