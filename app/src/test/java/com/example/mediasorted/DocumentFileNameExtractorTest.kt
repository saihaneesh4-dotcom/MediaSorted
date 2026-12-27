package com.example.mediasorted

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DocumentFileNameExtractorTest {

    @Test
    fun extractsPdfFromWhatsAppSentTypeWithoutExtension() {
        assertEquals(
            "BJAP101L-FAT-E1-2024-2025.pdf",
            extractDocumentFileName(
                "\uD83D\uDCC4 Sent a PDF: \u2068BJAP101L-FAT-E1-2024-2025\u2069 (2 pages)"
            )
        )
    }

    @Test
    fun preservesFilenameThatAlreadyHasAnExtension() {
        assertEquals(
            "Quarterly Report.PDF",
            extractDocumentFileName("\uD83D\uDCC4 Sent a PDF: \u2068Quarterly Report.PDF\u2069 (2 pages)")
        )
    }

    @Test
    fun derivesNonPdfExtensionFromExplicitDocumentType() {
        assertEquals(
            "Budget Forecast.xlsx",
            extractDocumentFileName("\uD83D\uDCC4 Sent an XLSX: \u2068Budget Forecast\u2069 (1 page)")
        )
    }

    @Test
    fun doesNotAppendInferredExtensionWhenFilenameHasUnsupportedExtension() {
        assertNull(extractDocumentFileName("\uD83D\uDCC4 Sent a PDF: report.pages"))
    }

    @Test
    fun returnsNullForNonDocumentMessage() {
        assertNull(extractDocumentFileName("I'll send the notes later"))
        assertNull(extractDocumentFileName("\uD83D\uDCC4 Sent this message to you.pdf"))
    }
}
