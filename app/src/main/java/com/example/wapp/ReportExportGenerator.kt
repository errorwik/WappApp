package com.example.wapp

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.core.content.FileProvider
import com.example.wapp.data.repository.ReportsRepository
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Exports filtered or period-scoped Wapp transaction reports as RFC 4180 CSV or A4 PDF
 * via zero-permission Android SAF / FileProvider. Never includes PINs.
 */
object ReportExportGenerator {

    private val csvDateFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat {
            return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        }
    }

    private val SAFE_PHONE_OR_NUMBER_REGEX = Regex("^[+-]\\d+(?:\\.\\d+)?$")

    fun buildCsv(records: List<TransactionRecord>): String {
        val dateFormat = csvDateFormat.get()
            ?: SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder(records.size * 128 + 128)
        sb.appendLine("id,timestamp,type,number,amount_ghs,status,sim_slot,network,reference,operator_uid,description,response_text")
        for (tx in records) {
            val formattedTime = dateFormat.format(Date(tx.timestampMillis))
            val amountGhs = InputValidator.formatPesewas(tx.amountPesewas)
            val ref = ReceiptGenerator.extractNetworkReference(tx.responseText, tx.reference)
            val cols = listOf(
                tx.id,
                formattedTime,
                tx.type,
                tx.phone,
                amountGhs,
                tx.status.name,
                "SIM ${tx.simSlot + 1}",
                tx.network.ifBlank { "MTN Ghana" },
                ref,
                tx.operatorUid,
                tx.description,
                tx.responseText
            )
            sb.appendLine(cols.joinToString(",") { escapeCsv(it) })
        }
        return sb.toString()
    }

    internal fun escapeCsv(raw: String): String {
        val collapsed = raw.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')
        val neutralized = neutralizeCsvFormula(collapsed)
        return if (neutralized.contains(',') || neutralized.contains('"')) {
            "\"" + neutralized.replace("\"", "\"\"") + "\""
        } else {
            neutralized
        }
    }

    private fun neutralizeCsvFormula(value: String): String {
        if (value.isEmpty()) return value
        val first = value[0]
        val isDangerousPrefix = when (first) {
            '=', '@', '\t' -> true
            '+', '-' -> !SAFE_PHONE_OR_NUMBER_REGEX.matches(value.trim())
            else -> false
        }
        return if (isDangerousPrefix) "'$value" else value
    }

    fun writeCsvToCacheFile(
        context: Context,
        records: List<TransactionRecord>,
        filePrefix: String = "wapp_report"
    ): File {
        ReceiptGenerator.pruneReceiptCache(context)
        val dir = File(context.cacheDir, "receipts").apply { mkdirs() }
        val file = File(dir, "${filePrefix}_${System.currentTimeMillis()}.csv")
        file.writeText(buildCsv(records), Charsets.UTF_8)
        return file
    }

    fun writeCsvToUri(
        context: Context,
        uri: Uri,
        records: List<TransactionRecord>
    ): Result<Int> {
        return try {
            val csv = buildCsv(records)
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(csv.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: return Result.failure(IllegalStateException("Could not open CSV output stream"))
            Result.success(records.size)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun generateSummaryPdf(
        context: Context,
        businessName: String,
        report: ReportsRepository.BusinessReportSummary
    ): File {
        ReceiptGenerator.pruneReceiptCache(context)
        val dir = File(context.cacheDir, "receipts").apply { mkdirs() }
        val slug = report.period.name.lowercase(Locale.US)
        val outFile = File(dir, "wapp_report_${slug}_${System.currentTimeMillis()}.pdf")

        val renderedNative = try {
            val pdf = PdfDocument()
            try {
                val pageInfo = PdfDocument.PageInfo.Builder(595, 842, 1).create()
                val page = pdf.startPage(pageInfo)
                val canvas = page.canvas

                val headerBg = Paint().apply {
                    color = Color.parseColor("#FFB300")
                    style = Paint.Style.FILL
                }
                val titlePaint = Paint().apply {
                    color = Color.parseColor("#212121")
                    textSize = 18f
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    isAntiAlias = true
                }
                val sectionPaint = Paint().apply {
                    color = Color.parseColor("#212121")
                    textSize = 13f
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

                canvas.drawRect(0f, 0f, 595f, 14f, headerBg)

                var y = 50f
                val left = 40f
                val right = 555f
                canvas.drawText("Wapp Business Transaction Report", left, y, titlePaint)
                y += 18f
                canvas.drawText(
                    "${businessName.ifBlank { "Wapp Agent Workspace" }} · ${report.period.label}",
                    left,
                    y,
                    bodyPaint
                )
                y += 14f
                canvas.drawText(
                    "Generated: ${ReceiptGenerator.formatTimestamp(report.generatedAtMillis)}",
                    left,
                    y,
                    bodyPaint
                )
                y += 14f
                canvas.drawLine(left, y, right, y, dividerPaint)
                y += 22f

                canvas.drawText("Summary", left, y, sectionPaint)
                y += 18f
                canvas.drawText(
                    "Total Transactions: ${report.totalCount}  |  Successful: ${report.successCount}  |  Failed/Cancelled: ${report.failedCount}  |  Pending/Unknown: ${report.pendingOrUnknownCount}",
                    left,
                    y,
                    bodyPaint
                )
                y += 16f
                canvas.drawText(
                    "Successful Volume: GHS ${InputValidator.formatPesewas(report.totalSuccessPesewas)}",
                    left,
                    y,
                    sectionPaint
                )
                y += 18f
                canvas.drawLine(left, y, right, y, dividerPaint)
                y += 22f

                canvas.drawText("Breakdown by Transaction Type", left, y, sectionPaint)
                y += 18f
                if (report.byType.isEmpty()) {
                    canvas.drawText("No transactions in selected period.", left, y, bodyPaint)
                    y += 16f
                } else {
                    for (row in report.byType) {
                        val line = "${row.type}: ${row.totalCount} total (${row.successCount} success) · GHS ${InputValidator.formatPesewas(row.successPesewas)}"
                        canvas.drawText(line.take(78), left, y, bodyPaint)
                        y += 16f
                    }
                }

                y += 10f
                canvas.drawLine(left, y, right, y, dividerPaint)
                y += 22f
                canvas.drawText("Recent Transactions (Up to 18 rows)", left, y, sectionPaint)
                y += 18f

                for (tx in report.records.take(18)) {
                    if (y > 800f) break
                    val line = "${ReceiptGenerator.formatTimestamp(tx.timestampMillis)} | ${tx.type} | ${tx.phone.ifBlank { "-" }} | GHS ${InputValidator.formatPesewas(tx.amountPesewas)} | ${tx.status.name}"
                    canvas.drawText(line.take(80), left, y, bodyPaint)
                    y += 15f
                }

                pdf.finishPage(page)
                FileOutputStream(outFile).use { pdf.writeTo(it) }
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
            writeFallbackPdf(outFile, businessName, report)
        }
        return outFile
    }

    private fun writeFallbackPdf(
        outFile: File,
        businessName: String,
        report: ReportsRepository.BusinessReportSummary
    ) {
        val rawLines = buildList {
            add("WAPP BUSINESS TRANSACTION REPORT")
            add("Business: ${businessName.ifBlank { "Wapp Agent Workspace" }} (${report.period.label})")
            add("Generated: ${ReceiptGenerator.formatTimestamp(report.generatedAtMillis)}")
            add("Total: ${report.totalCount} | Success: ${report.successCount} | Failed: ${report.failedCount} | Pending/Unknown: ${report.pendingOrUnknownCount}")
            add("Successful Volume: GHS ${InputValidator.formatPesewas(report.totalSuccessPesewas)}")
            add("--- BY TYPE ---")
            report.byType.forEach {
                add("${it.type}: ${it.totalCount} total, ${it.successCount} ok, GHS ${InputValidator.formatPesewas(it.successPesewas)}")
            }
            add("--- TRANSACTIONS ---")
            report.records.take(20).forEach {
                add("${ReceiptGenerator.formatTimestamp(it.timestampMillis)} ${it.type} ${it.phone} GHS ${InputValidator.formatPesewas(it.amountPesewas)} ${it.status.name}")
            }
        }
        val escaped = rawLines.take(40).map {
            it.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
        }
        val content = StringBuilder("BT\n/F1 10 Tf\n40 790 Td\n14 TL\n")
        escaped.forEachIndexed { idx, line ->
            if (idx > 0) content.append("T*\n")
            content.append("(").append(line).append(") Tj\n")
        }
        content.append("ET\n")
        val contentBytes = content.toString().toByteArray(Charsets.US_ASCII)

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
        pdfText.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        for (i in 1..objects.size) {
            pdfText.append(String.format(Locale.US, "%010d 00000 n \n", offsets[i]))
        }
        pdfText.append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xrefStart\n%%EOF\n")
        outFile.writeBytes(pdfText.toString().toByteArray(Charsets.US_ASCII))
    }

    fun getShareableUri(context: Context, file: File): Uri {
        return FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
    }
}
