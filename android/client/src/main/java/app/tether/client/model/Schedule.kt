package app.tether.client.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/** A text the Android phone keeps and sends at [at] (`sms.scheduled`); [err]: sending it failed there. */
data class ScheduledText(val id: String, val to: String, val body: String, val at: Long, val sub: Int?, val err: String? = null) {
    fun json(): JSONObject = JSONObject().put("id", id).put("to", to).put("body", body).put("at", at)
        .apply { sub?.let { put("sub", it) }; err?.let { put("err", it) } }

    companion object {
        fun of(o: JSONObject) = ScheduledText(o.optString("id"), o.optString("to"), o.optString("body"), o.optLong("at"),
            if (o.has("sub")) o.optInt("sub") else null, o.optString("err").takeIf { it.isNotEmpty() })

        fun list(a: JSONArray?): List<ScheduledText> =
            if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::of) }.sortedBy { it.at }
    }
}

/** The quick times of "Schedule this text", from [now] (pure, tested). */
object ScheduleTimes {
    enum class Kind { LATER_TODAY, TONIGHT, TOMORROW_MORNING }
    data class Choice(val kind: Kind, val at: Long)

    /**
     * Later today (18:00, while it is before 17:00), tonight (21:00, while before 20:00) and tomorrow morning (09:00):
     * a time less than an hour away is left out.
     */
    fun quick(now: Long): List<Choice> {
        fun at(dayOffset: Int, hour: Int) = Calendar.getInstance().apply {
            timeInMillis = now; add(Calendar.DAY_OF_YEAR, dayOffset)
            set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        return listOfNotNull(
            Choice(Kind.LATER_TODAY, at(0, 18)).takeIf { it.at - now >= 3600_000 },
            Choice(Kind.TONIGHT, at(0, 21)).takeIf { it.at - now >= 3600_000 },
            Choice(Kind.TOMORROW_MORNING, at(1, 9)),
        )
    }
}
