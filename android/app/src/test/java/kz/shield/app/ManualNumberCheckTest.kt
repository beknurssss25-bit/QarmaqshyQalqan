package kz.shield.app

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Проверка номера прямо на главном экране: разбор ответов и наличие карточки без кнопок жалобы. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ManualNumberCheckTest {
    private lateinit var c: Context

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        Prefs.setLang(c, "ru")
        S.lang = "ru"
    }

    @Test fun serverGreenIsNormal() {
        val j = JSONObject("""{"phone":"+77011234567","level":"green","reports":0,"message_ru":"Жалоб на номер нет.","message_kk":"Нөмірге шағым жоқ.","risk":{"score":5,"reasons_ru":[],"reasons_kk":[]}}""")
        val o = ManualNumberCheck.fromServer("+77011234567", j)
        assertEquals("green", o.level)
        assertEquals("Нормальный номер", o.title())
        S.lang = "kk"
        assertEquals("Қалыпты нөмір", o.title())
        assertEquals(listOf("Нөмірге шағым жоқ."), o.reasons())
        S.lang = "ru"
    }

    @Test fun serverRedShowsReasons() {
        val j = JSONObject("""{"phone":"+70000000001","level":"red","reports":7,"message_ru":"Номер в базе спама: 7 жалоб(ы).","message_kk":"Спам.","risk":{"score":90,"reasons_ru":["В базе жалоб: 7"],"reasons_kk":["Шағым базасында: 7"]}}""")
        val o = ManualNumberCheck.fromServer("+70000000001", j)
        assertEquals("red", o.level)
        assertEquals("Мошеннический номер", o.title())
        assertEquals(90, o.risk)
        assertTrue(o.reasons().contains("В базе жалоб: 7"))
    }

    @Test fun invalidInput() {
        val o = ManualNumberCheck.run(c, "12")
        assertEquals("invalid", o.level)
    }

    @Test fun offlineFallsBackToPhone() {
        val o = ManualNumberCheck.offline(c, "+77011234567")
        assertTrue(o.offline)
        assertTrue(o.level in listOf("green", "yellow", "red"))
    }

    private fun allText(v: View, out: MutableList<String>) {
        if (v is android.widget.TextView) out += v.text.toString()
        if (v is ViewGroup) for (i in 0 until v.childCount) allText(v.getChildAt(i), out)
    }

    @Test fun mainScreenHasNumberCheckAndNoReportButton() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val texts = ArrayList<String>()
        allText(act.window.decorView, texts)
        assertTrue(texts.contains("Проверка номера"))
        assertTrue(texts.contains("Проверить"))
        assertFalse(texts.any { it.contains("Пожаловаться", true) || it.contains("Шағымдану", true) })
        val inputs = ArrayList<EditText>()
        fun findInputs(v: View) { if (v is EditText) inputs += v; if (v is ViewGroup) for (i in 0 until v.childCount) findInputs(v.getChildAt(i)) }
        findInputs(act.window.decorView)
        assertEquals(1, inputs.size)
        inputs[0].setText("12")
        var btn: MaterialButton? = null
        fun findBtn(v: View) {
            if (btn == null && v is MaterialButton && v.text.toString() == "Проверить") btn = v
            if (v is ViewGroup) for (i in 0 until v.childCount) findBtn(v.getChildAt(i))
        }
        findBtn(act.window.decorView)
        assertTrue(btn != null)
        btn!!.performClick()
        val after = ArrayList<String>()
        allText(act.window.decorView, after)
        assertTrue(after.any { it.startsWith("Введите номер полностью") })
    }
}
