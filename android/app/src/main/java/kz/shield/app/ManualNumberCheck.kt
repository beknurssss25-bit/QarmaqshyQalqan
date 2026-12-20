package kz.shield.app

import android.content.Context
import org.json.JSONObject

/**
 * Проверка номера прямо на главном экране: пользователь вводит номер и нажимает «Проверить».
 * Порядок тот же, что у входящего звонка: сначала локальные метки («Мои метки»), затем сохранённые контакты,
 * затем сервер (/check-number). Без сервера — снимок базы спам-номеров в приложении + локальная оценка риска.
 * Только показ вердикта: никаких кнопок жалобы здесь нет и ничего на сервер не отправляется, кроме самого запроса проверки.
 */
object ManualNumberCheck {
    data class Outcome(
        val number: String,
        val level: String,            // green / yellow / red / unknown / invalid
        val reasonsRu: List<String>,
        val reasonsKk: List<String>,
        val risk: Int? = null,
        val offline: Boolean = false,
        val source: String = "server",
    ) {
        fun reasons(): List<String> = if (S.lang == "kk" && reasonsKk.isNotEmpty()) reasonsKk else reasonsRu

        fun title(): String = S.t(when (level) {
            "green" -> "nc_green"
            "yellow" -> "nc_yellow"
            "red" -> "nc_red"
            "invalid" -> "nc_invalid"
            else -> "nc_unknown"
        })

        /** Уровень для CallHistory / Prefs (как у звонка). */
        fun verdict(): NumberCheck.Verdict = NumberCheck.Verdict(
            level, ArrayList(reasons()), source == "blacklist", source == "whitelist", source, if (offline) "offline" else "ok",
        )
    }

    private fun pair(ru: String, kk: String) = listOf(ru) to listOf(kk)

    fun invalid(raw: String) = Outcome(raw.trim(), "invalid", emptyList(), emptyList(), source = "input")

    fun fromLocal(number: String, v: NumberCheck.Verdict): Outcome = when {
        v.blacklisted -> Outcome(number, "red", listOf(S.ru("bl_local_reason")), listOf(S.kk("bl_local_reason")), source = "blacklist")
        v.trusted -> Outcome(number, "green", listOf(S.ru("trusted_reason")), listOf(S.kk("trusted_reason")), source = "whitelist")
        else -> Outcome(number, "yellow", v.reasons, v.reasons, source = v.source)
    }

    fun fromContact(number: String, name: String?): Outcome {
        val ru = if (name.isNullOrBlank()) S.ru("num_saved") else S.ruOf("num_saved_name", name)
        val kk = if (name.isNullOrBlank()) S.kk("num_saved") else S.kkOf("num_saved_name", name)
        return Outcome(number, "green", listOf(ru), listOf(kk), source = "contact")
    }

    private fun strings(a: org.json.JSONArray?): List<String> {
        val out = ArrayList<String>()
        if (a != null) for (i in 0 until a.length()) a.optString(i).takeIf { it.isNotBlank() }?.let { out += it }
        return out
    }

    /** Разбор ответа /check-number. */
    fun fromServer(number: String, j: JSONObject): Outcome {
        val level = j.optString("level", "unknown").ifEmpty { "unknown" }
        val ru = ArrayList<String>(); val kk = ArrayList<String>()
        j.optString("message_ru").takeIf { it.isNotBlank() }?.let { ru += it }
        j.optString("message_kk").takeIf { it.isNotBlank() }?.let { kk += it }
        val risk = j.optJSONObject("risk")
        var score: Int? = null
        if (risk != null) {
            score = if (risk.has("score")) risk.optInt("score").coerceIn(0, 100) else null
            // Причины риска показываем, только если номер не «чистый» — иначе карточка остаётся короткой.
            if (level != "green") {
                for (r in strings(risk.optJSONArray("reasons_ru"))) if (r !in ru) ru += r
                for (r in strings(risk.optJSONArray("reasons_kk"))) if (r !in kk) kk += r
            }
        }
        val disp = DisposableNumbers.parse(j)
        if (disp != null) {
            ru += S.ru("lbl_disposable") + (disp.reasonsRu.firstOrNull()?.let { ": $it" } ?: "")
            kk += S.kk("lbl_disposable") + ((disp.reasonsKk.ifEmpty { disp.reasonsRu }).firstOrNull()?.let { ": $it" } ?: "")
        }
        val lvl = if (level == "green" && disp != null) "yellow" else level
        return Outcome(j.optString("phone").ifEmpty { number }, lvl, ru, kk, score, false, "server")
    }

    /** Сервер недоступен: снимок базы в приложении, иначе локальная оценка по плану нумерации. */
    fun offline(c: Context, number: String): Outcome {
        OfflineSpam.lookup(c, number)?.let { hit ->
            val (ru, kk) = pair(
                S.ruOf(if (hit.isSpam) "snap_spam" else "snap_reports", hit.reports, hit.generated),
                S.kkOf(if (hit.isSpam) "snap_spam" else "snap_reports", hit.reports, hit.generated),
            )
            return Outcome(number, hit.level(), ru, kk, null, true, "offline_db")
        }
        val r = try { NumberRisk.assess(NumberRisk.Input(raw = number, inContacts = false)) } catch (_: Throwable) { null }
            ?: return Outcome(number, "unknown", listOf(S.ru("nc_offline_unknown")), listOf(S.kk("nc_offline_unknown")), null, true, "offline")
        val level = when (r.band) { "high" -> "red"; "mid" -> "yellow"; else -> "green" }
        val ru = ArrayList<String>(); val kk = ArrayList<String>()
        if (level == "green") { ru += S.ru("nc_offline_clean"); kk += S.kk("nc_offline_clean") }
        ru += r.reasons; kk += r.reasonsKk
        ru += S.ru("nc_offline_note"); kk += S.kk("nc_offline_note")
        return Outcome(number, level, ru, kk, r.score.coerceIn(0, 100), true, "offline")
    }

    /** Полная проверка (вызывать в фоне). */
    fun run(c: Context, raw: String): Outcome {
        val norm = Blacklist.normalize(raw) ?: return invalid(raw)
        NumberCheck.localOnly(c, norm)?.let { return fromLocal(norm, it) }
        ContactsLookup.lookup(c, norm)?.let { return fromContact(norm, it.name) }
        return try {
            val j = Api.checkNumber(c, norm, 8000)
            DisposableNumbers.remember(c, norm, j)
            fromServer(norm, j)
        } catch (_: Exception) {
            offline(c, norm)
        }
    }
}
