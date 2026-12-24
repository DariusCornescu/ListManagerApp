package com.darius.listmanager.data.repository

import android.os.Environment
import com.darius.listmanager.R
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import java.io.File

/**
 * Where PDFs are kept on each side of Android 11, and that FileProvider is allowed to share them
 * from there. The roots are read from its XML because FileProvider itself only matches
 * '/'-separated paths, so under Robolectric on Windows it rejects every file.
 */
@RunWith(RobolectricTestRunner::class)
class PdfStorageTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    @Config(sdk = [26, 29])
    fun beforeAndroid11_pdfsStayInTheAppFolder_andCanBeShared() {
        assertKeptAndShareable(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)!!)
    }

    @Test
    @Config(sdk = [30])
    fun fromAndroid11_pdfsGoToTheSharedDocumentsFolder_andCanBeShared() {
        assertKeptAndShareable(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS))
    }

    private fun assertKeptAndShareable(documents: File) = runBlocking {
        val repository = PdfRepository(context)
        assertEquals(emptyList<File>(), repository.getAllPdfs()) // also creates the folder
        val pdf = File(documents, "ListManager_PDFs/Order_test.pdf").apply { writeText("pdf") }

        assertEquals(listOf(pdf), repository.getAllPdfs())
        assertTrue("$pdf is outside every FileProvider root", sharedRoots().any { pdf.startsWith(it) })
    }

    private fun sharedRoots(): List<File> {
        val xml = context.resources.getXml(R.xml.file_paths)
        val roots = mutableListOf<File>()
        while (xml.next() != XmlPullParser.END_DOCUMENT) {
            if (xml.eventType != XmlPullParser.START_TAG) continue
            val base = when (xml.name) {
                // The root of shared storage. Asked this way because Robolectric keeps the public
                // folders somewhere else than getExternalStorageDirectory(), unlike a device.
                "external-path" -> Environment.getExternalStoragePublicDirectory("")
                "external-files-path" -> context.getExternalFilesDir(null)
                else -> continue
            }
            roots += File(base, xml.getAttributeValue(null, "path"))
        }
        return roots
    }
}
