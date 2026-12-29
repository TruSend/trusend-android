package ai.trusend.sdk.chat

import ai.trusend.sdk.L10n
import android.icu.text.RelativeDateTimeFormatter
import android.icu.text.RelativeDateTimeFormatter.AbsoluteUnit
import android.icu.text.RelativeDateTimeFormatter.Direction
import android.icu.util.ULocale
import android.text.format.DateFormat
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Currency
import java.util.Date
import java.util.Locale

/**
 * Dates, times and money by the rules of the interface language.
 *
 * @param is24Hour the device setting: a person chooses it for all apps.
 */
internal class Formats(private val l10n: L10n, private val is24Hour: Boolean, private val now: () -> Long = System::currentTimeMillis) {
    private val locale: Locale get() = l10n.locale

    private fun format(date: Long, skeleton: String): String = SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, skeleton), locale).format(Date(date))

    fun time(date: Long): String = format(date, if (is24Hour) "Hm" else "hma")

    /** Days from today to [date], by the device calendar. */
    private fun daysAway(date: Long): Int {
        val (a, b) = Calendar.getInstance() to Calendar.getInstance()
        a.timeInMillis = now()
        b.timeInMillis = date
        // Noon to noon: a day with a clock change is not 24 hours long.
        for (day in listOf(a, b)) for ((field, value) in listOf(Calendar.HOUR_OF_DAY to 12, Calendar.MINUTE to 0, Calendar.SECOND to 0, Calendar.MILLISECOND to 0)) day.set(field, value)
        return Math.round((b.timeInMillis - a.timeInMillis) / 86_400_000.0).toInt()
    }

    /** The date row of the feed. */
    fun day(date: Long): String = when (daysAway(date)) {
        0 -> l10n.text("time.today")
        -1 -> l10n.text("time.yesterday")
        else -> format(date, if (isThisYear(date)) "dMMMM" else "dMMMMy")
    }

    private fun isThisYear(date: Long): Boolean {
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = now()
        val year = calendar.get(Calendar.YEAR)
        calendar.timeInMillis = date
        return calendar.get(Calendar.YEAR) == year
    }

    /** The time of a row in the list of conversations: the older, the coarser. */
    fun age(date: Long): String {
        val days = -daysAway(date)
        return when {
            now() - date < 60_000 -> l10n.text("time.justNow")
            days == 0 -> time(date)
            days == 1 -> l10n.text("time.yesterday")
            days < 7 -> format(date, "EEEE")
            else -> format(date, if (isThisYear(date)) "dMMM" else "dMMMy")
        }
    }

    fun date(date: Long): String = format(date, "dMMMMy")

    /** "Back tomorrow at 9:00". */
    fun backAt(date: Long): String {
        val away = daysAway(date)
        if (away !in 0..6) return l10n.text("presence.backAt.date", format(date, "dMMMM"))
        val day = if (away > 1) format(date, "EEEE") else RelativeDateTimeFormatter.getInstance(ULocale.forLocale(locale)).format(if (away == 0) Direction.THIS else Direction.NEXT, AbsoluteUnit.DAY)
        return l10n.text("presence.backAt.day", day, time(date))
    }

    /** Today shows the time only; a deadline on another day without a date would mislead. */
    fun until(date: Long): String = if (daysAway(date) == 0) time(date) else format(date, if (is24Hour) "dMMMHm" else "dMMMhma")

    fun arrival(date: Long): String = format(date, "dMMMM")

    /** The price comes as a string with a dot. */
    fun money(amount: String, currency: String?): String {
        val value = amount.toBigDecimalOrNull()
        val unit = try {
            currency?.let(Currency::getInstance)
        } catch (_: IllegalArgumentException) {
            null
        }
        if (value == null || unit == null || value.precision() > 30 || kotlin.math.abs(value.scale()) > 30) return listOfNotNull(amount, currency).joinToString(" ")
        val format = NumberFormat.getCurrencyInstance(locale)
        format.currency = unit
        format.minimumFractionDigits = maxOf(0, unit.defaultFractionDigits)
        format.maximumFractionDigits = maxOf(0, unit.defaultFractionDigits)
        return format.format(value)
    }

    fun size(bytes: Long): String {
        val units = listOf("B", "KB", "MB", "GB")
        var (value, unit) = bytes.toDouble() to 0
        while (value >= 1000 && unit < units.lastIndex) {
            value /= 1000
            unit += 1
        }
        return NumberFormat.getInstance(locale).apply { maximumFractionDigits = if (unit > 1) 1 else 0 }.format(value) + " " + units[unit]
    }

    /** `null` if the dashboard hides it. */
    fun replyTime(value: String?): String? = value?.let { l10n.text("home.replyTime.${it.lowercase(Locale.ROOT)}") }
}
