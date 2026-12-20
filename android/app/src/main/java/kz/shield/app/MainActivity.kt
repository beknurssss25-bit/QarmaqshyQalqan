package kz.shield.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import android.widget.EditText
import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : AppCompatActivity() {
    private var connBox: LinearLayout? = null

    // Проверка номера прямо на главном экране: ввод и последний результат переживают перерисовку (onResume, смена языка).
    private var ncInput: EditText? = null
    private var ncBtn: View? = null
    private var ncResult: LinearLayout? = null
    private var ncText = ""
    private var ncOutcome: ManualNumberCheck.Outcome? = null
    private var ncChecking = false
    private var ncSeq = 0

    // 2.5.11: вопрос про автопроверку на громкой связи показываем один раз, после системных диалогов первого запуска
    private var permPending = false
    private var roleOpen = false
    private var askShown = false

    private val roleLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        roleOpen = false
        render()
        maybeAskAutoSpeaker()
    }
    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        PostCallPrompt.register(this)
        requestRoleIfNeeded()
        permPending = false
    }
    private val micLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) {
            Prefs.setAutoSpeaker(this, false)
            Toast.makeText(this, S.t("perm_mic"), Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Prefs.firstRunDone(this)) {
            Prefs.setFirstRunDone(this)
            // READ_CONTACTS нужен, чтобы звонки от сохранённых людей вообще не трогать. Без него приложение тоже работает.
            val perms = mutableListOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS)
            if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
            permPending = true
            permLauncher.launch(perms.toTypedArray())
        }
    }

    override fun onResume() {
        super.onResume()
        PostCallPrompt.register(this)
        render()
        maybeAskAutoSpeaker()
        // Сверяем адрес с каналом; если появился новый — перерисовываем (пропадает плашка «адрес не настроен»).
        val before = Prefs.serverUrl(this)
        AutoServer.recheckAsync(this) { runOnUiThread { try { if (!isFinishing && Prefs.serverUrl(this) != before) render() } catch (_: Throwable) { } } }
    }

    private fun screeningEnabled(): Boolean? {
        if (Build.VERSION.SDK_INT < 29) return null
        return getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_CALL_SCREENING)
    }

    fun requestRoleIfNeeded() {
        if (Build.VERSION.SDK_INT >= 29) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) && !rm.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)) {
                roleOpen = true
                roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING))
            }
        }
    }

    /** Один раз после установки/обновления: крупный вопрос «Включить автопроверку на громкой связи?». До ответа настройка выключена. */
    private fun maybeAskAutoSpeaker() {
        if (askShown || permPending || roleOpen || isFinishing || isDestroyed) return
        if (Prefs.autoSpeakerAsked(this)) return
        askShown = true
        val body = android.widget.TextView(this).apply {
            text = S.t("auto_spk_consent"); textSize = 20f
            setPadding(Ui.dp(this@MainActivity, 24), Ui.dp(this@MainActivity, 12), Ui.dp(this@MainActivity, 24), Ui.dp(this@MainActivity, 8))
        }
        AlertDialog.Builder(this)
            .setTitle(S.t("auto_spk_setting"))
            .setView(body)
            .setCancelable(false)
            .setPositiveButton(S.t("auto_spk_on")) { _, _ ->
                Prefs.setAutoSpeakerAsked(this)
                Prefs.setAutoSpeaker(this, true)
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
            .setNegativeButton(S.t("auto_spk_later")) { _, _ -> Prefs.setAutoSpeakerAsked(this) }
            .show()
    }

    /** Android 14+: без этого разрешения вместо красного экрана придёт обычное уведомление. */
    private fun fullScreenOff(): Boolean =
        Build.VERSION.SDK_INT >= 34 && getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == false

    private fun openFullScreenSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
        }
    }

    private fun open(cls: Class<*>) = View.OnClickListener { startActivity(Intent(this, cls)) }

    /** Карточка «Проверка номера / Нөмірді тексеру»: поле ввода, кнопка «Проверить», результат прямо здесь. */
    private fun numberCheckCard(): LinearLayout {
        val card = Ui.card(this, Ui.SURFACE).apply {
            background = Ui.rounded(this@MainActivity, Ui.SURFACE, 20, Ui.GOLD)
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(Ui.badge(this, R.drawable.ic_call, Ui.HERO, Ui.GOLD, 42, 21).apply {
            (layoutParams as LinearLayout.LayoutParams).rightMargin = Ui.dp(this@MainActivity, 12)
        })
        val tx = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        tx.addView(Ui.h2(this, S.t("nc_title")))
        tx.addView(Ui.caption(this, S.t("nc_sub")))
        head.addView(tx)
        card.addView(head)

        ncInput?.let { ncText = it.text.toString() }
        val input = Ui.input(this, S.t("nc_hint")).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            setText(ncText)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setSingleLine(true)
            setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEARCH) { checkTypedNumber(); true } else false }
        }
        ncInput = input
        card.addView(input)
        val btn = Ui.button(this, S.t("check"), Ui.BLUE, R.drawable.ic_verified) { checkTypedNumber() }
        ncBtn = btn
        card.addView(btn)
        val res = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ncResult = res
        card.addView(res)
        paintNumberResult()
        return card
    }

    private fun checkTypedNumber() {
        val raw = ncInput?.text?.toString()?.trim().orEmpty()
        ncText = raw
        if (Blacklist.normalize(raw) == null) { ncOutcome = ManualNumberCheck.invalid(raw); paintNumberResult(); return }
        (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(ncInput?.windowToken, 0)
        val seq = ++ncSeq
        ncChecking = true
        ncOutcome = null
        paintNumberResult()
        Ui.bg({ ManualNumberCheck.run(this, raw) }) { r ->
            if (seq != ncSeq || isFinishing || isDestroyed) return@bg
            ncChecking = false
            ncOutcome = r.getOrElse { ManualNumberCheck.Outcome(raw, "unknown", emptyList(), emptyList(), source = "error") }
            ncBtn?.isEnabled = true
            paintNumberResult()
        }
    }

    private fun paintNumberResult() {
        val box = ncResult ?: return
        box.removeAllViews()
        ncBtn?.isEnabled = !ncChecking
        if (ncChecking) {
            val st = ProgressStatus(this)
            box.addView(st)
            st.start(ProgressLogic.NUMBER)
            return
        }
        val o = ncOutcome ?: return
        val lvl = if (o.level == "invalid") "unknown" else o.level
        val accent = Ui.levelColor(lvl)
        val rc = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(this@MainActivity, Ui.levelSoft(lvl), 18, accent)
            setPadding(Ui.dp(this@MainActivity, 16), Ui.dp(this@MainActivity, 14), Ui.dp(this@MainActivity, 16), Ui.dp(this@MainActivity, 14))
            layoutParams = Ui.lp(this@MainActivity, 6, 2)
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(Ui.badge(this, Ui.levelIcon(lvl), Color.WHITE, accent, 40, 20).apply {
            (layoutParams as LinearLayout.LayoutParams).rightMargin = Ui.dp(this@MainActivity, 12)
        })
        val tx = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        tx.addView(Ui.text(this, o.title(), 19f, true))
        if (o.level != "invalid" && o.number.isNotEmpty()) tx.addView(Ui.caption(this, o.number))
        head.addView(tx)
        rc.addView(head)
        o.risk?.takeIf { o.level != "green" }?.let { risk ->
            rc.addView(Ui.caption(this, S.f("risk", risk), Ui.MUTED).apply { setPadding(0, Ui.dp(this@MainActivity, 10), 0, 0) })
            rc.addView(Ui.riskBar(this, risk, accent, Ui.STROKE))
        }
        for (reason in o.reasons()) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, Ui.dp(this@MainActivity, 4), 0, 0) }
            row.addView(Ui.body(this, "•  " + reason).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
            rc.addView(row)
        }
        box.addView(rc)
    }

    private fun render() {
        val col: LinearLayout = Ui.page(this, S.t("app"))

        col.addView(Ui.topBar(this, S.t("app")) { code -> Prefs.setLang(this, code); render() })

        // Проверка номера — сразу на главном экране, в самом верху. Только вердикт, без кнопок жалобы.
        col.addView(numberCheckCard())

        val crash = CrashLog.load(this)
        if (!crash.isNullOrBlank()) {
            col.addView(Ui.callout(this, "red", R.drawable.ic_warning, S.t("crash_banner"), true))
            col.addView(Ui.button(this, S.t("crash_copy"), Ui.GREY, R.drawable.ic_check) {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("crash", crash))
                Toast.makeText(applicationContext, S.t("crash_copied"), Toast.LENGTH_SHORT).show()
                CrashLog.clear(this)
                render()
            })
        }

        val on = screeningEnabled()
        val statusText = when (on) { true -> S.t("protect_on"); false -> S.t("protect_off"); null -> S.t("protect_old") }
        col.addView(Ui.statusCard(this, on, statusText, S.t("home_sub"), if (on == false) S.t("enable") else null) { requestRoleIfNeeded() })

        // 2.5.2: индикатор сервера «Подключение к серверу…» → подключён / запасной / недоступен
        connBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(connBox)
        connBox?.let { box -> ConnStatus.refresh(this, box) { render() } }

        if (on == false && PhoneSetupActivity.vendor() != "other")
            col.addView(Ui.callout(this, "info", R.drawable.ic_settings, S.t("m_setup"), true) {
                startActivity(Intent(this, PhoneSetupActivity::class.java))
            })
        if (Prefs.serverIsPlaceholder(this))
            col.addView(Ui.callout(this, "yellow", R.drawable.ic_warning, S.t("server_not_set"), true) {
                startActivity(Intent(this, SettingsActivity::class.java))
            })
        if (fullScreenOff())
            col.addView(Ui.callout(this, "yellow", R.drawable.ic_warning, S.t("fsi_off"), true) { openFullScreenSettings() })

        col.addView(Ui.cta(this, S.t("m_calls"), S.t("call_cta_sub"), R.drawable.ic_mic) {
            startActivity(Intent(this, AlertActivity::class.java).putExtra("number", Prefs.lastNumber(this)).putExtra("level", "green").putExtra("manual", true))
        })

        col.addView(Ui.label(this, S.t("sec_check")))
        col.addView(Ui.menuGroup(this, listOf(
            Ui.item(R.drawable.ic_receipt, S.t("m_receipt")) { startActivity(Intent(this, ReceiptCheckActivity::class.java)) },
            Ui.item(R.drawable.ic_link, S.t("m_link")) { startActivity(Intent(this, LinkCheckActivity::class.java)) },
            // 2.5.1: новые проверки — в списке «Проверить», а не крупными карточками (просьба пользователя)
            Ui.item(R.drawable.ic_mic, S.t("m_voice")) { startActivity(Intent(this, VoiceNoteActivity::class.java)) },
            Ui.item(R.drawable.ic_mic, S.t("m_vg")) { startActivity(Intent(this, VoiceGuardActivity::class.java)) },
            Ui.item(R.drawable.ic_camera, S.t("m_media")) { startActivity(Intent(this, MediaCheckActivity::class.java)) },
            Ui.item(R.drawable.ic_sms, S.t("m_text")) { startActivity(Intent(this, TextCheckActivity::class.java)) },
            Ui.item(R.drawable.ic_history, S.t("hist_title")) { startActivity(Intent(this, CallHistoryActivity::class.java)) },
        )))

        col.addView(Ui.label(this, S.t("sec_protect")))
        col.addView(Ui.menuGroup(this, listOf(
            Ui.item(R.drawable.ic_group, S.t("m_family")) { startActivity(Intent(this, FamilyActivity::class.java)) },
            Ui.item(R.drawable.ic_school, S.t("m_drops")) { startActivity(Intent(this, DropsActivity::class.java)) },
            Ui.item(R.drawable.ic_book, S.t("m_advice")) { startActivity(Intent(this, AdviceActivity::class.java)) },
        )))

        col.addView(Ui.label(this, S.t("sec_more")))
        col.addView(Ui.menuGroup(this, listOf(
            Ui.item(R.drawable.ic_scam, S.t("bl_title")) { startActivity(Intent(this, BlacklistActivity::class.java)) },
            Ui.item(R.drawable.ic_play, S.t("m_demo")) { demoCall() },
            Ui.item(R.drawable.ic_verified, S.t("m_setup")) { startActivity(Intent(this, PhoneSetupActivity::class.java)) },
            Ui.item(R.drawable.ic_settings, S.t("m_settings")) { startActivity(Intent(this, SettingsActivity::class.java)) },
        )))
    }

    /** Для жюри: имитация входящего звонка с демо-номера из базы спама (без настоящего звонка). */
    private fun demoCall() {
        val number = "+70000000001"
        // 2.5.2: «Проверка запущена… → Проверка номера…» на главном экране, пока идёт запрос
        val box = connBox ?: LinearLayout(this)
        Run.withStatus(box, ProgressLogic.NUMBER, work = {
            // Те же правила, что у настоящего звонка: сначала метки (мошенник/проверенный), потом сервер.
            NumberCheck.evaluate(this, number) {
                try {
                    val j = Api.checkNumber(this, number, 5000)
                    DisposableNumbers.remember(this, number, j)
                    val msg = j.optString(if (S.lang == "kk") "message_kk" else "message_ru")
                    NumberCheck.Verdict(j.optString("level", "unknown").ifEmpty { "unknown" }, arrayListOf(msg), false, false, "server", "ok")
                } catch (e: Exception) {
                    // 2.5.7: без сервера — снимок базы жалоб из приложения
                    val off = OfflineSpam.lookup(this, number)
                    if (off != null) NumberCheck.Verdict(off.level(), arrayListOf(off.message()), false, false, "ai", "offline_db")
                    else NumberCheck.Verdict("unknown", arrayListOf(S.f("net_error", "offline")), false, false, "server", Api.statusCode(e))
                }
            }
        }) { r ->
            if (isFinishing || isDestroyed) return@withStatus
            box.removeAllViews()
            val v = r.getOrNull()
            // Для демонстрации без сервера показываем красный экран (как раньше), но в истории пишем правду: «не удалось проверить».
            val level = if (v == null || (v.level == "unknown" && v.source == "server")) "red" else v.level
            if (v != null) CallHistory.record(this, number, "demo", v)
            Prefs.saveLastCall(this, number, level)
            Notifier.vibrate(this, level == "red")
            startActivity(Notifier.alertIntent(this, number, level, v?.reasons ?: arrayListOf(S.f("net_error", "offline"))))
        }
    }

    companion object {
        fun qrOptions() = ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt(S.t("scan_prompt")).setBeepEnabled(false).setOrientationLocked(false)
    }
}
