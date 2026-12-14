package com.yazid882.netwatch

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Export (JSON/CSV) content and the PDF report renderer. Pure builders:
 *  MainActivity owns saving to Downloads and launching the share sheet. */
object Reports {

    fun isoUtc(ms: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return fmt.format(Date(ms))
    }

    fun localDateTime(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(ms))

    fun exportJson(
        outages: List<Outage>,
        speedTests: List<SpeedTestRecord>,
        provider: ProviderInfo?,
        settings: NetWatchSettings
    ): String {
        val root = JSONObject()
            .put("app", "NetWatch")
            .put("version", BuildConfig.VERSION_NAME)
            .put("exportedAt", isoUtc(System.currentTimeMillis()))
            .put(
                "note",
                "Monitoring is foreground-only (while the app is open); " +
                    "outages while the app was closed are not recorded."
            )
            .put("settings", settings.toJson())
            .put("provider", provider?.toJson() ?: JSONObject.NULL)
        val outageArray = JSONArray()
        outages.forEach { outageArray.put(it.toJson()) }
        root.put("outages", outageArray)
        val speedArray = JSONArray()
        speedTests.forEach { speedArray.put(it.toJson()) }
        root.put("speedTests", speedArray)
        return root.toString(2)
    }

    private fun csvCell(value: String): String =
        "\"" + value.replace("\"", "\"\"") + "\""

    fun exportCsv(outages: List<Outage>, speedTests: List<SpeedTestRecord>): String {
        val sb = StringBuilder()
        sb.append("section,id,start_iso,end_iso,ongoing,duration_sec,transport\n")
        val now = System.currentTimeMillis()
        for (o in outages) {
            val durationSec = ((o.endMs ?: now) - o.startMs) / 1000
            sb.append(
                listOf(
                    "outage", o.id.toString(), isoUtc(o.startMs),
                    o.endMs?.let { isoUtc(it) } ?: "",
                    o.ongoing.toString(), durationSec.toString(), o.transport
                ).joinToString(",") { csvCell(it) }
            ).append("\n")
        }
        sb.append("\nsection,id,at_iso,download_mbps,upload_mbps,ping_ms,jitter_ms\n")
        for (t in speedTests) {
            sb.append(
                listOf(
                    "speed_test", t.id.toString(), isoUtc(t.atMs),
                    Strings.fmtNum(t.downloadMbps, 2), Strings.fmtNum(t.uploadMbps, 2),
                    Strings.fmtNum(t.pingMs, 1), Strings.fmtNum(t.jitterMs, 1)
                ).joinToString(",") { csvCell(it) }
            ).append("\n")
        }
        return sb.toString()
    }

    // ---- PDF report -------------------------------------------------------
    // A4 (595x842 pt), flowing lines with automatic pagination. Arabic /
    // Darija labels are right-aligned; Android shapes the Arabic script.

    private class Line(val text: String, val size: Float, val bold: Boolean,
                       val color: Int, val spaceBefore: Float)

    fun buildPdf(
        lang: String,
        fromMs: Long,
        toMs: Long,
        outages: List<Outage>,
        speedTests: List<SpeedTestRecord>,
        provider: ProviderInfo?,
        monitoringSinceMs: Long?
    ): ByteArray {
        val s = Strings.pdf(lang)
        val now = System.currentTimeMillis()
        val rangeEnd = minOf(toMs, now)

        // Clipped downtime inside the requested range.
        var totalDowntime = 0L
        var longest = 0L
        for (o in outages) {
            val start = maxOf(o.startMs, fromMs)
            val end = minOf(o.endMs ?: now, rangeEnd)
            val clipped = maxOf(0L, end - start)
            totalDowntime += clipped
            if (clipped > longest) longest = clipped
        }
        val count = outages.size
        val avg = if (count > 0) totalDowntime / count else 0L
        val monitoredFrom = if (monitoringSinceMs != null) {
            maxOf(fromMs, monitoringSinceMs)
        } else null
        val uptimePct: Double? = if (monitoredFrom != null && rangeEnd > monitoredFrom) {
            val window = (rangeEnd - monitoredFrom).toDouble()
            val downInWindow = outages.sumOf { o ->
                val start = maxOf(o.startMs, monitoredFrom)
                val end = minOf(o.endMs ?: now, rangeEnd)
                maxOf(0L, end - start)
            }.toDouble()
            (100.0 * (1.0 - downInWindow / window)).coerceIn(0.0, 100.0)
        } else null

        val lines = mutableListOf<Line>()
        fun add(text: String, size: Float = 12f, bold: Boolean = false,
                color: Int = Color.rgb(33, 33, 33), spaceBefore: Float = 4f) {
            lines.add(Line(text, size, bold, color, spaceBefore))
        }
        val brand = Color.rgb(21, 101, 192)
        val grey = Color.rgb(97, 97, 97)

        add(s.title, 22f, bold = true, color = brand, spaceBefore = 0f)
        add("${s.period}: ${localDateTime(fromMs)} — ${localDateTime(toMs)}", 12f, color = grey)
        add("${s.generated}: ${localDateTime(now)}", 12f, color = grey)

        add(s.summary, 16f, bold = true, color = brand, spaceBefore = 18f)
        add("${s.outagesCount}: $count")
        add("${s.totalDowntime}: ${Strings.duration(lang, totalDowntime)}")
        add("${s.avgOutage}: ${if (count > 0) Strings.duration(lang, avg) else "—"}")
        add("${s.longestOutage}: ${if (count > 0) Strings.duration(lang, longest) else "—"}")
        add(
            "${s.uptime}: " +
                (uptimePct?.let { "${Strings.fmtNum(it, 1)}%" } ?: s.unknown)
        )
        if (provider != null) {
            val price = provider.priceMonthly?.let {
                " · ${Strings.fmtNum(it, 2)} ${provider.currency}"
            } ?: ""
            add(
                "${s.provider}: ${provider.name} · ${s.subscribed}: " +
                    "${Strings.fmtNum(provider.subscribedMbps, 1)} Mbps$price"
            )
        }

        add(s.outages, 16f, bold = true, color = brand, spaceBefore = 18f)
        if (outages.isEmpty()) {
            add(s.noOutages, color = grey)
        } else {
            for (o in outages) {
                val endText = o.endMs?.let { localDateTime(it) } ?: s.ongoing
                val dur = Strings.duration(lang, (o.endMs ?: now) - o.startMs)
                add(
                    "${localDateTime(o.startMs)} — $endText · $dur · " +
                        Strings.transportLabel(lang, o.transport),
                    11f
                )
            }
        }

        val testsInRange = speedTests.filter { it.atMs in fromMs..toMs }
        add(s.speedTests, 16f, bold = true, color = brand, spaceBefore = 18f)
        if (testsInRange.isEmpty()) {
            add(s.noSpeedTests, color = grey)
        } else {
            for (t in testsInRange.take(50)) {
                add(
                    "${localDateTime(t.atMs)} · ↓ ${Strings.fmtNum(t.downloadMbps)} Mbps · " +
                        "↑ ${Strings.fmtNum(t.uploadMbps)} Mbps · " +
                        "ping ${Strings.fmtNum(t.pingMs, 0)} ms · " +
                        "jitter ${Strings.fmtNum(t.jitterMs, 0)} ms",
                    11f
                )
            }
        }

        add(s.limitation, 10f, color = grey, spaceBefore = 20f)

        // Render with pagination.
        val pageWidth = 595
        val pageHeight = 842
        val margin = 48f
        val rtl = Strings.isRtl(lang)
        val doc = PdfDocument()
        var pageNumber = 1
        var page = doc.startPage(
            PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create()
        )
        var canvas = page.canvas
        var y = margin + 22f
        val paint = Paint().apply { isAntiAlias = true }

        fun newPage() {
            doc.finishPage(page)
            pageNumber++
            page = doc.startPage(
                PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create()
            )
            canvas = page.canvas
            y = margin + 12f
        }

        for (line in lines) {
            val lineHeight = line.size * 1.45f
            if (y + line.spaceBefore + lineHeight > pageHeight - margin) newPage()
            y += line.spaceBefore
            paint.textSize = line.size
            paint.color = line.color
            paint.typeface = if (line.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            // Wrap very long lines (mainly the limitation note) by words.
            val maxWidth = pageWidth - margin * 2
            val wrapped = wrapText(paint, line.text, maxWidth)
            for (part in wrapped) {
                if (y + lineHeight > pageHeight - margin) newPage()
                paint.textAlign = if (rtl) Paint.Align.RIGHT else Paint.Align.LEFT
                val x = if (rtl) pageWidth - margin else margin
                canvas.drawText(part, x, y + line.size, paint)
                y += lineHeight
            }
        }
        doc.finishPage(page)
        val out = ByteArrayOutputStream()
        doc.writeTo(out)
        doc.close()
        return out.toByteArray()
    }

    private fun wrapText(paint: Paint, text: String, maxWidth: Float): List<String> {
        if (paint.measureText(text) <= maxWidth) return listOf(text)
        val words = text.split(" ")
        val result = mutableListOf<String>()
        var current = StringBuilder()
        for (word in words) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (paint.measureText(candidate) <= maxWidth || current.isEmpty()) {
                current = StringBuilder(candidate)
            } else {
                result.add(current.toString())
                current = StringBuilder(word)
            }
        }
        if (current.isNotEmpty()) result.add(current.toString())
        return result
    }
}
