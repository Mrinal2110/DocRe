package docre.eval

import docre.engine.PdfReader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.text.PDFTextStripper
import java.io.File

/** Desktop twin of the app's PdfBoxReader (Apache PDFBox 2.0, the code PdfBox-Android is ported from). */
object PdfBoxDesktop : PdfReader {
    override fun pages(file: File): List<String> = PDDocument.load(file).use { doc ->
        val stripper = PDFTextStripper().apply { paragraphStart = "\n\n"; sortByPosition = true }
        (1..doc.numberOfPages).map { p -> stripper.startPage = p; stripper.endPage = p; stripper.getText(doc) }
    }
}
