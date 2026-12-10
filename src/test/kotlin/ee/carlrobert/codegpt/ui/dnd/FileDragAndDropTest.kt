package ee.carlrobert.codegpt.ui.dnd

import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.awt.datatransfer.StringSelection

class FileDragAndDropTest {
    @Test
    fun nativeUriListPreservesLiteralPercentAndPlusAndRejectsRemotePaths() {
        val local = File(System.getProperty("java.io.tmpdir"), "synthetic%20+folder").absoluteFile
        val uri = local.toURI().toASCIIString()
        val flavor = DataFlavor("text/uri-list;class=java.lang.String")
        val transfer = object : Transferable {
            override fun getTransferDataFlavors() = arrayOf(flavor)
            override fun isDataFlavorSupported(candidate: DataFlavor) = candidate == flavor
            override fun getTransferData(candidate: DataFlavor) =
                "# comment\r\n$uri\r\n$uri\r\nfile://remote.invalid/a\r\nhttps://remote.invalid/b"
        }
        assertTrue(FileDragAndDrop.isFileDrop(transfer))
        assertEquals(listOf(local), FileDragAndDrop.extractFiles(transfer))
        assertTrue(FileDragAndDrop.isFileDrop(StringSelection("file://remote.invalid/a")))
        assertFalse(FileDragAndDrop.isFileDrop(StringSelection("plain text")))
    }
}
