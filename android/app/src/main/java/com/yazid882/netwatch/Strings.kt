package com.yazid882.netwatch

import java.util.Locale

/**
 * Native-side localized strings (notifications + PDF report) for the four
 * app languages: en / fr / ar / ary (Moroccan Darija). The web UI has its
 * own i18n; these cover only what Kotlin renders. Selected from
 * settings.language at send/render time.
 */
object Strings {

    fun isRtl(lang: String): Boolean = lang == "ar" || lang == "ary"

    /** Compact localized duration, e.g. "2h 5m", "2 h 5 min", "2 س 5 د". */
    fun duration(lang: String, ms: Long): String {
        val totalSec = maxOf(0L, ms / 1000)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        val (hu, mu, su) = when (lang) {
            "fr" -> Triple("h", "min", "s")
            "ar", "ary" -> Triple("س", "د", "ث")
            else -> Triple("h", "m", "s")
        }
        return when {
            h > 0 -> if (m > 0) "$h$hu $m$mu" else "$h$hu"
            m > 0 -> if (s > 0 && m < 10) "$m$mu $s$su" else "$m$mu"
            else -> "$s$su"
        }
    }

    class Notif(
        val channelDisconnect: String,
        val channelRecovery: String,
        val channelLong: String,
        val channelSummary: String,
        val disconnectTitle: String,
        val disconnectBody: String,
        val recoveryTitle: String,
        val longTitle: String,
        val dailyTitle: String,
        val weeklyTitle: String
    ) {
        fun recoveryBody(lang: String, durationMs: Long): String = when (lang) {
            "fr" -> "Connexion rétablie après ${duration(lang, durationMs)} de coupure."
            "ar" -> "عادت الاتصال بعد انقطاع دام ${duration(lang, durationMs)}."
            "ary" -> "رجعات الكونيكسيون من بعد ما تقطعات ${duration(lang, durationMs)}."
            else -> "Connection restored after ${duration(lang, durationMs)} offline."
        }

        fun longBody(lang: String, durationMs: Long): String = when (lang) {
            "fr" -> "La coupure dure depuis ${duration(lang, durationMs)}."
            "ar" -> "الانقطاع مستمر منذ ${duration(lang, durationMs)}."
            "ary" -> "الانقطاع مازال مستمر من ${duration(lang, durationMs)}."
            else -> "The outage has been going on for ${duration(lang, durationMs)}."
        }

        fun summaryBody(lang: String, count: Int, downtimeMs: Long, weekly: Boolean): String {
            val down = duration(lang, downtimeMs)
            return when (lang) {
                "fr" -> if (weekly)
                    "$count coupure(s), $down d'indisponibilité sur 7 jours (app ouverte uniquement)."
                else
                    "$count coupure(s), $down d'indisponibilité sur 24 h (app ouverte uniquement)."
                "ar" -> if (weekly)
                    "$count انقطاع، مجموع التوقف $down خلال 7 أيام (أثناء فتح التطبيق فقط)."
                else
                    "$count انقطاع، مجموع التوقف $down خلال 24 ساعة (أثناء فتح التطبيق فقط)."
                "ary" -> if (weekly)
                    "$count انقطاعات، مجموع التوقف $down في 7 أيام (غير ملي كان التطبيق محلول)."
                else
                    "$count انقطاعات، مجموع التوقف $down في 24 ساعة (غير ملي كان التطبيق محلول)."
                else -> if (weekly)
                    "$count outage(s), $down downtime in 7 days (while the app was open)."
                else
                    "$count outage(s), $down downtime in 24h (while the app was open)."
            }
        }
    }

    fun notif(lang: String): Notif = when (lang) {
        "fr" -> Notif(
            channelDisconnect = "Coupures de connexion",
            channelRecovery = "Rétablissement",
            channelLong = "Coupures longues",
            channelSummary = "Résumés",
            disconnectTitle = "Internet coupé",
            disconnectBody = "La connexion Internet semble interrompue.",
            recoveryTitle = "Internet rétabli",
            longTitle = "Coupure longue",
            dailyTitle = "Résumé du jour — NetWatch",
            weeklyTitle = "Résumé de la semaine — NetWatch"
        )
        "ar" -> Notif(
            channelDisconnect = "انقطاع الاتصال",
            channelRecovery = "عودة الاتصال",
            channelLong = "الانقطاعات الطويلة",
            channelSummary = "الملخصات",
            disconnectTitle = "انقطع الإنترنت",
            disconnectBody = "يبدو أن اتصال الإنترنت متوقف.",
            recoveryTitle = "عاد الإنترنت",
            longTitle = "انقطاع طويل",
            dailyTitle = "ملخص اليوم — NetWatch",
            weeklyTitle = "ملخص الأسبوع — NetWatch"
        )
        "ary" -> Notif(
            channelDisconnect = "تقطعات الكونيكسيون",
            channelRecovery = "رجعات الكونيكسيون",
            channelLong = "الانقطاعات الطوال",
            channelSummary = "الملخصات",
            disconnectTitle = "تقطع الإنترنت",
            disconnectBody = "الكونيكسيون باينة مقطوعة.",
            recoveryTitle = "رجع الإنترنت",
            longTitle = "انقطاع طويل",
            dailyTitle = "ملخص اليوم — NetWatch",
            weeklyTitle = "ملخص السيمانة — NetWatch"
        )
        else -> Notif(
            channelDisconnect = "Connection lost",
            channelRecovery = "Connection restored",
            channelLong = "Long outages",
            channelSummary = "Summaries",
            disconnectTitle = "Internet disconnected",
            disconnectBody = "Your internet connection appears to be down.",
            recoveryTitle = "Internet restored",
            longTitle = "Long outage",
            dailyTitle = "Daily summary — NetWatch",
            weeklyTitle = "Weekly summary — NetWatch"
        )
    }

    class Pdf(
        val title: String,
        val period: String,
        val generated: String,
        val summary: String,
        val outagesCount: String,
        val totalDowntime: String,
        val avgOutage: String,
        val longestOutage: String,
        val uptime: String,
        val unknown: String,
        val outages: String,
        val noOutages: String,
        val ongoing: String,
        val speedTests: String,
        val noSpeedTests: String,
        val provider: String,
        val subscribed: String,
        val limitation: String
    )

    fun pdf(lang: String): Pdf = when (lang) {
        "fr" -> Pdf(
            title = "Rapport NetWatch",
            period = "Période",
            generated = "Généré le",
            summary = "Résumé",
            outagesCount = "Nombre de coupures",
            totalDowntime = "Indisponibilité totale",
            avgOutage = "Coupure moyenne",
            longestOutage = "Coupure la plus longue",
            uptime = "Disponibilité (période surveillée)",
            unknown = "inconnu",
            outages = "Coupures",
            noOutages = "Aucune coupure enregistrée sur cette période.",
            ongoing = "en cours",
            speedTests = "Tests de débit",
            noSpeedTests = "Aucun test de débit sur cette période.",
            provider = "Fournisseur",
            subscribed = "Débit souscrit",
            limitation = "NetWatch surveille uniquement lorsque l'application est ouverte " +
                "(aucun service en arrière-plan). Les coupures survenues app fermée " +
                "ne sont pas enregistrées."
        )
        "ar" -> Pdf(
            title = "تقرير NetWatch",
            period = "الفترة",
            generated = "أُنشئ في",
            summary = "الملخص",
            outagesCount = "عدد الانقطاعات",
            totalDowntime = "مجموع مدة التوقف",
            avgOutage = "متوسط الانقطاع",
            longestOutage = "أطول انقطاع",
            uptime = "نسبة التوفر (فترة المراقبة)",
            unknown = "غير معروف",
            outages = "الانقطاعات",
            noOutages = "لا توجد انقطاعات مسجلة في هذه الفترة.",
            ongoing = "مستمر",
            speedTests = "اختبارات السرعة",
            noSpeedTests = "لا توجد اختبارات سرعة في هذه الفترة.",
            provider = "المزود",
            subscribed = "السرعة المشترك فيها",
            limitation = "يراقب NetWatch الاتصال فقط أثناء فتح التطبيق (بدون خدمة في " +
                "الخلفية). الانقطاعات التي تحدث والتطبيق مغلق لا تُسجَّل."
        )
        "ary" -> Pdf(
            title = "تقرير NetWatch",
            period = "الفترة",
            generated = "تصاوب في",
            summary = "الملخص",
            outagesCount = "عدد الانقطاعات",
            totalDowntime = "مجموع وقت التوقف",
            avgOutage = "متوسط الانقطاع",
            longestOutage = "أطول انقطاع",
            uptime = "نسبة التوفر (فترة المراقبة)",
            unknown = "ما معروفش",
            outages = "الانقطاعات",
            noOutages = "ما كاين حتى انقطاع مسجل في هاد الفترة.",
            ongoing = "مازال مستمر",
            speedTests = "اختبارات السرعة",
            noSpeedTests = "ما كاين حتى اختبار سرعة في هاد الفترة.",
            provider = "المزود",
            subscribed = "السرعة المشترك فيها",
            limitation = "NetWatch كيراقب الكونيكسيون غير ملي التطبيق محلول (بلا خدمة " +
                "في الخلفية). الانقطاعات ملي التطبيق مسدود ما كيتسجلوش."
        )
        else -> Pdf(
            title = "NetWatch Report",
            period = "Period",
            generated = "Generated",
            summary = "Summary",
            outagesCount = "Outages",
            totalDowntime = "Total downtime",
            avgOutage = "Average outage",
            longestOutage = "Longest outage",
            uptime = "Uptime (monitored period)",
            unknown = "unknown",
            outages = "Outages",
            noOutages = "No outages recorded in this period.",
            ongoing = "ongoing",
            speedTests = "Speed tests",
            noSpeedTests = "No speed tests in this period.",
            provider = "Provider",
            subscribed = "Subscribed speed",
            limitation = "NetWatch monitors only while the app is open (no background " +
                "service). Outages that happen while the app is closed are not recorded."
        )
    }

    fun transportLabel(lang: String, transport: String): String = when (transport) {
        "wifi" -> "Wi-Fi"
        "cellular" -> when (lang) {
            "fr" -> "Mobile"
            "ar", "ary" -> "بيانات الهاتف"
            else -> "Mobile data"
        }
        "ethernet" -> "Ethernet"
        "none" -> when (lang) {
            "fr" -> "Aucun réseau"
            "ar", "ary" -> "بدون شبكة"
            else -> "No network"
        }
        else -> transport
    }

    fun fmtNum(value: Double, decimals: Int = 1): String =
        String.format(Locale.US, "%.${decimals}f", value)
}
