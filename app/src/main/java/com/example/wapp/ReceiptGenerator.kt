package com.example.wapp

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.core.content.FileProvider
import com.example.wapp.data.local.entity.TransactionResponseEntity
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Generates plain-text and A4 PDF transaction receipts using Android PdfDocument + FileProvider
 * (zero storage permissions required). Never writes or includes PIN values.
 */
object ReceiptGenerator {

    private val REF_PATTERNS = listOf(
        Regex("(?i)(?:financial transaction id|external transaction id|transaction id|txnid|ref(?:erence)?)[:\\s#-]*([A-Z0-9-]{4,32})"),
        Regex("(?i)id[:\\s#]+([A-Z0-9-]{6,32})")
    )

    fun extractNetworkReference(responseText: String, explicitRef: String = ""): String {
        if (explicitRef.isNotBlank()) return explicitRef.trim()
        if (responseText.isBlank()) return ""
        for (pattern in REF_PATTERNS) {
            val match = pattern.find(responseText)
            val group = match?.groupValues?.getOrNull(1)?.trim()
            if (!group.isNullOrBlank()) return group
        }
        return ""
    }

    fun shortReceiptId(transactionId: String): String {
        return transactionId.take(8).uppercase(Locale.US)
    }

    private const val RECEIPT_CACHE_MAX_AGE_MS = 24L * 60L * 60L * 1000L
    private const val RECEIPT_CACHE_MAX_FILES = 25

    private val timestampFormatter = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat {
            return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        }
    }

    fun formatTimestamp(timestampMillis: Long): String {
        val formatter = timestampFormatter.get()
            ?: SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        return formatter.format(Date(timestampMillis))
    }

    /**
     * Deletes expired or excess temporary receipt, report, and backup export files from cacheDir/receipts.
     */
    fun pruneReceiptCache(
        context: Context,
        maxAgeMillis: Long = RECEIPT_CACHE_MAX_AGE_MS,
        maxKeepFiles: Int = RECEIPT_CACHE_MAX_FILES,
        nowMillis: Long = System.currentTimeMillis()
    ): Int {
        val dir = File(context.cacheDir, "receipts")
        if (!dir.exists() || !dir.isDirectory) return 0
        val files = dir.listFiles()?.filter { it.isFile } ?: return 0
        var deleted = 0
        val remaining = mutableListOf<File>()
        for (file in files) {
            if ((nowMillis - file.lastModified()) > maxAgeMillis) {
                if (runCatching { file.delete() }.getOrDefault(false)) deleted++
            } else {
                remaining.add(file)
            }
        }
        if (remaining.size > maxKeepFiles) {
            remaining.sortByDescending { it.lastModified() }
            for (extra in remaining.drop(maxKeepFiles)) {
                if (runCatching { extra.delete() }.getOrDefault(false)) deleted++
            }
        }
        return deleted
    }

    fun buildPlainTextReceipt(
        record: TransactionRecord,
        businessName: String,
        operatorLabel: String,
        responses: List<TransactionResponseEntity> = emptyList()
    ): String {
        val amountGhs = InputValidator.formatPesewas(record.amountPesewas)
        val networkRef = extractNetworkReference(record.responseText, record.reference)
        val cleanBusiness = businessName.ifBlank { "Wapp Agent Workspace" }
        val cleanOperator = operatorLabel.ifBlank { record.operatorUid.ifBlank { "Agent" } }

        return buildString {
            appendLine("=== WAPP TRANSACTION RECEIPT ===")
            appendLine("Business: $cleanBusiness")
            appendLine("Receipt ID: ${shortReceiptId(record.id)} (${record.id})")
            appendLine("Status: ${record.status.name}")
            appendLine("Date/Time: ${formatTimestamp(record.timestampMillis)}")
            appendLine("--------------------------------")
            appendLine("Type: ${record.type}")
            appendLine("Number / Merchant: ${record.phone.ifBlank { "-" }}")
            appendLine("Amount: GHS $amountGhs")
            appendLine("SIM & Network: SIM ${record.simSlot + 1} (${record.network.ifBlank { "MTN Ghana" }})")
            appendLine("Operator: $cleanOperator")
            if (networkRef.isNotBlank()) {
                appendLine("Network Ref: $networkRef")
            }
            if (record.responseText.isNotBlank()) {
                appendLine("--------------------------------")
                appendLine("Network Response:")
                appendLine(record.responseText.trim())
            }
            if (responses.isNotEmpty()) {
                appendLine("--------------------------------")
                appendLine("USSD Steps (${responses.size}):")
                responses.forEach { step ->
                    val sentText = when (step.stepType) {
                        StepType.PIN, StepType.MANUAL, StepType.REFERENCE -> "[Manual entry - not recorded]"
                        StepType.AUTO -> step.selectionSent ?: "-"
                    }
                    appendLine("  #${step.stepIndex + 1} [${step.stepType.name}] -> $sentText")
                }
            }
            appendLine("================================")
        }.trimEnd()
    }

    fun generatePdfReceipt(
        context: Context,
        record: TransactionRecord,
        businessName: String,
        operatorLabel: String,
        responses: List<TransactionResponseEntity> = emptyList()
    ): File {
        pruneReceiptCache(context)
        val receiptsDir = File(context.cacheDir, "receipts").apply { mkdirs() }
        val outFile = File(receiptsDir, "wapp_receipt_${shortReceiptId(record.id)}.pdf")

        val networkRef = extractNetworkReference(record.responseText, record.reference)
        val rows = mutableListOf(
            "Receipt ID" to "${shortReceiptId(record.id)} (${record.id})",
            "Status" to record.status.name,
            "Date & Time" to formatTimestamp(record.timestampMillis),
            "Type" to record.type,
            "Number / Merchant" to record.phone.ifBlank { "-" },
            "Amount" to "GHS ${InputValidator.formatPesewas(record.amountPesewas)}",
            "SIM & Network" to "SIM ${record.simSlot + 1} · ${record.network.ifBlank { "MTN Ghana" }}",
            "Operator" to operatorLabel.ifBlank { record.operatorUid.ifBlank { "Agent" } }
        )
        if (networkRef.isNotBlank()) {
            rows.add("Network Ref" to networkRef)
        }

        val renderedNative = try {
            val pdf = PdfDocument()
            try {
                val pageInfo = PdfDocument.PageInfo.Builder(595, 842, 1).create()
                val page = pdf.startPage(pageInfo)
                val canvas = page.canvas

                val titlePaint = Paint().apply {
                    color = Color.parseColor("#212121")
                    textSize = 18f
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    isAntiAlias = true
                }
                val headerBgPaint = Paint().apply {
                    color = Color.parseColor("#FFB300")
                    style = Paint.Style.FILL
                }
                val sectionPaint = Paint().apply {
                    color = Color.parseColor("#212121")
                    textSize = 13f
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    isAntiAlias = true
                }
                val labelPaint = Paint().apply {
                    color = Color.parseColor("#5F6368")
                    textSize = 11.5f
                    isAntiAlias = true
                }
                val valuePaint = Paint().apply {
                    color = Color.parseColor("#212121")
                    textSize = 11.5f
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    isAntiAlias = true
                }
                val bodyPaint = Paint().apply {
                    color = Color.parseColor("#212121")
                    textSize = 11f
                    isAntiAlias = true
                }
                val dividerPaint = Paint().apply {
                    color = Color.parseColor("#E0E0E0")
                    strokeWidth = 1f
                }

                // Top amber bar
                canvas.drawRect(0f, 0f, 595f, 14f, headerBgPaint)

                var y = 52f
                val leftMargin = 40f
                val valueCol = 195f
                val rightEdge = 555f

                canvas.drawText("Wapp Transaction Receipt", leftMargin, y, titlePaint)
                y += 20f
                canvas.drawText(businessName.ifBlank { "Wapp Agent Workspace" }, leftMargin, y, valuePaint)
                y += 16f
                canvas.drawLine(leftMargin, y, rightEdge, y, dividerPaint)
                y += 24f

                for ((label, value) in rows) {
                    canvas.drawText(label, leftMargin, y, labelPaint)
                    val clippedValue = if (value.length > 52) value.take(49) + "..." else value
                    canvas.drawText(clippedValue, valueCol, y, valuePaint)
                    y += 20f
                }

                y += 6f
                canvas.drawLine(leftMargin, y, rightEdge, y, dividerPaint)
                y += 22f

                canvas.drawText("Network Response", leftMargin, y, sectionPaint)
                y += 18f
                val responseLines = wrapText(
                    record.responseText.ifBlank { "No network response recorded." },
                    maxChars = 76
                )
                for (line in responseLines.take(10)) {
                    canvas.drawText(line, leftMargin, y, bodyPaint)
                    y += 15f
                }

                if (responses.isNotEmpty() && y < 740f) {
                    y += 10f
                    canvas.drawLine(leftMargin, y, rightEdge, y, dividerPaint)
                    y += 22f
                    canvas.drawText("USSD Prompt Audit Trail (PINs never recorded)", leftMargin, y, sectionPaint)
                    y += 18f
                    for (step in responses.take(8)) {
                        if (y > 790f) break
                        val sent = when (step.stepType) {
                            StepType.PIN, StepType.MANUAL, StepType.REFERENCE -> "[Manual entry - not recorded]"
                            StepType.AUTO -> step.selectionSent ?: "-"
                        }
                        val summary = "#${step.stepIndex + 1} [${step.stepType.name}] -> $sent"
                        canvas.drawText(summary.take(76), leftMargin, y, bodyPaint)
                        y += 15f
                    }
                }

                pdf.finishPage(page)

                FileOutputStream(outFile).use { stream ->
                    pdf.writeTo(stream)
                }
                true
            } finally {
                try {
                    pdf.close()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
            false
        }

        if (!renderedNative || !outFile.exists() || outFile.length() == 0L) {
            writeFallbackPdf(
                outFile = outFile,
                plainText = buildPlainTextReceipt(record, businessName, operatorLabel, responses)
            )
        }
        return outFile
    }

    private fun writeFallbackPdf(outFile: File, plainText: String) {
        val lines = plainText.lines().take(42).map { line ->
            line.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
        }
        val contentBuilder = StringBuilder()
        contentBuilder.append("BT\n/F1 11 Tf\n40 790 Td\n15 TL\n")
        for ((index, line) in lines.withIndex()) {
            if (index > 0) contentBuilder.append("T*\n")
            contentBuilder.append("(").append(line).append(") Tj\n")
        }
        contentBuilder.append("ET\n")
        val contentBytes = contentBuilder.toString().toByteArray(Charsets.US_ASCII)

        val objects = listOf(
            "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n",
            "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n",
            "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>\nendobj\n",
            "4 0 obj\n<< /Length ${contentBytes.size} >>\nstream\n${String(contentBytes, Charsets.US_ASCII)}endstream\nendobj\n",
            "5 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n"
        )

        val pdfText = StringBuilder("%PDF-1.4\n")
        val offsets = mutableListOf(0)
        for (obj in objects) {
            offsets.add(pdfText.length)
            pdfText.append(obj)
        }
        val xrefStart = pdfText.length
        pdfText.append("xref\n0 ${objects.size + 1}\n")
        pdfText.append("0000000000 65535 f \n")
        for (i in 1..objects.size) {
            pdfText.append(String.format(Locale.US, "%010d 00000 n \n", offsets[i]))
        }
        pdfText.append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xrefStart\n%%EOF\n")
        outFile.writeBytes(pdfText.toString().toByteArray(Charsets.US_ASCII))
    }

    fun getShareablePdfUri(context: Context, file: File): Uri {
        return FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
    }

    private fun wrapText(text: String, maxChars: Int): List<String> {
        val result = mutableListOf<String>()
        for (paragraph in text.lines()) {
            val trimmed = paragraph.trim()
            if (trimmed.isEmpty()) continue
            var start = 0
            while (start < trimmed.length) {
                val end = (start + maxChars).coerceAtMost(trimmed.length)
                result.add(trimmed.substring(start, end))
                start = end
            }
        }
        return if (result.isEmpty()) listOf("-") else result
    }
}
