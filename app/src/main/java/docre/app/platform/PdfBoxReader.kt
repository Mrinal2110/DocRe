package docre.app.platform

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import docre.engine.PdfReader
import java.io.File

/** Text PDFs via PdfBox-Android (Apache-2.0). Scanned PDFs give no text and are rejected at ingest. */
class PdfBoxReader(context: Context) : PdfReader {
    init { PDFBoxResourceLoader.init(context.applicationContext) }

    override fun pages(file: File): List<String> = PDDocument.load(file).use { doc ->
        val stripper = PDFTextStripper().apply { paragraphStart = "\n\n"; sortByPosition = true }
        (1..doc.numberOfPages).map { p ->
            stripper.startPage = p; stripper.endPage = p
            stripper.getText(doc)
        }
    }
}
