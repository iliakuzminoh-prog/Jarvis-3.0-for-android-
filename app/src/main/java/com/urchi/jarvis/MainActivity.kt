package com.urchi.jarvis

import android.app.Activity
import android.provider.AlarmClock
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.content.Context
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.urchi.jarvis.v4.core.MemoryStore

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {
    private lateinit var root: LinearLayout
    private lateinit var input: EditText
    private lateinit var output: TextView
    private lateinit var localMemory: MemoryStore
    private lateinit var chats: ChatStore
    private lateinit var permissionCenter: JarvisPermissionCenter
    private lateinit var newsFeedStore: NewsFeedStore
    private lateinit var webInfoService: WebInfoService
    private lateinit var localMusic: LocalMusicController
    private val secretStore = JarvisSecretStore()
    private var activeChatId = 0L
    private lateinit var languageButton: Button
    private var speechLocale = "ru-RU"
    private var pendingTorchOff = false
    private lateinit var tts: TextToSpeech
    private var ttsReady = false
    private data class VoiceOption(val title: String, val voiceName: String?, val pitch: Float, val rate: Float)
    private var voiceOptions: List<VoiceOption> = emptyList()
    private var selectedVoiceIndex = 0
    private var accent = Color.rgb(83, 215, 194)
    private val panel = Color.rgb(18, 29, 40)
    private val installedApps = mutableListOf<AppEntry>()
    private var vpnCandidates: List<AppEntry> = emptyList()
    private var vpnIndex = -1
    private val commandStack = mutableSetOf<String>()
    private val prefs by lazy { getSharedPreferences("jarvis_local", Context.MODE_PRIVATE) }

    // Краткосрочный контекст диалога. Это не "обучение" модели: он нужен,
    // чтобы JARVIS понимал продолжения вроде «а кто он?» или «а теперь последний ролик».
    private var lastTopic = ""
    private var lastSearchQuery = ""
    private var lastYoutubeQuery = ""
    private var lastApp = ""
    private var lastIntent = ""

    data class AppEntry(val label: String, val packageName: String, val icon: android.graphics.drawable.Drawable)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        speechLocale = prefs.getString("speech_locale", "ru-RU") ?: "ru-RU"
        localMemory = MemoryStore(this)
        chats = ChatStore(this)
        permissionCenter = JarvisPermissionCenter(this)
        newsFeedStore = NewsFeedStore()
        webInfoService = WebInfoService()
        localMusic = LocalMusicController(this)
        activeChatId = chats.getOrCreate().id
        accent = prefs.getInt("ui_accent", Color.rgb(83, 215, 194))
        tts = TextToSpeech(this, this)
        buildUi()
        loadApps()
        renderApps("")
        showFirstRunSetupIfNeeded()
        say("Система запущена. Чем могу помочь?")
        handleOverlayIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOverlayIntent(intent)
    }

    private fun showFirstRunSetupIfNeeded() {
        if (prefs.getBoolean("first_run_setup_done", false)) return
        AlertDialog.Builder(this)
            .setTitle("Настройка JARVIS")
            .setMessage(
                "Разрешения запрашиваются только при первом использовании соответствующей функции. " +
                "Микрофон нужен для голосового ввода, камера — для камеры и фонарика, " +
                "а показ поверх окон и уведомления — только для плавающего режима. " +
                "VPN-клиенты сторонних разработчиков Android разрешает запускать только через собственное системное подтверждение."
            )
            .setPositiveButton("Продолжить") { _, _ ->
                prefs.edit().putBoolean("first_run_setup_done", true).apply()
            }
            .setNegativeButton("Позже") { _, _ ->
                prefs.edit().putBoolean("first_run_setup_done", true).apply()
            }
            .setCancelable(false)
            .show()
    }

    private fun handleOverlayIntent(intent: Intent?) {
        if (intent == null) return
        val suppliedToken = intent.getStringExtra(EXTRA_OVERLAY_TOKEN)
        val expectedToken = prefs.getString(PREF_OVERLAY_INTENT_TOKEN, null)
        val authorized = !expectedToken.isNullOrBlank() && suppliedToken == expectedToken
        val command = intent.getStringExtra(EXTRA_OVERLAY_COMMAND)?.take(1000)
        val voice = intent.getBooleanExtra(EXTRA_OVERLAY_VOICE, false)
        val openChats = intent.getBooleanExtra(EXTRA_OVERLAY_CHATS, false)
        val openMedia = intent.getBooleanExtra(EXTRA_OVERLAY_MEDIA, false)
        val openSettings = intent.getBooleanExtra(EXTRA_OVERLAY_SETTINGS, false)
        intent.removeExtra(EXTRA_OVERLAY_COMMAND)
        intent.removeExtra(EXTRA_OVERLAY_VOICE)
        intent.removeExtra(EXTRA_OVERLAY_CHATS)
        intent.removeExtra(EXTRA_OVERLAY_MEDIA)
        intent.removeExtra(EXTRA_OVERLAY_SETTINGS)
        intent.removeExtra(EXTRA_OVERLAY_TOKEN)
        if (!authorized) return

        // Rotate the one-time token to reject replayed or copied intents.
        prefs.edit().putString(PREF_OVERLAY_INTENT_TOKEN, java.util.UUID.randomUUID().toString()).apply()
        if (!command.isNullOrBlank()) root.post { runCommand(command) }
        else if (voice) root.post { startVoice() }
        else if (openChats) root.post { showChats() }
        else if (openMedia) root.post { showMediaStudio() }
        else if (openSettings) root.post { showJarvisSettings() }
    }

    private fun toggleOverlay() {
        if (OverlayService.isRunning) disableOverlay() else enableOverlay()
    }

    private fun enableOverlay() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 53)
            // Не блокируем сам overlay из-за разрешения уведомлений.
        }
        if (!android.provider.Settings.canDrawOverlays(this)) {
            respond("Для плавающего окна нужно разрешить JARVIS показываться поверх других приложений.")
            val permissionIntent = Intent(
                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            try { startActivityForResult(permissionIntent, 52) }
            catch (_: Exception) { respond("Открой настройки приложений и вручную разреши показ поверх других окон.") }
            return
        }
        try {
            prefs.edit().putString(
                PREF_OVERLAY_INTENT_TOKEN,
                java.util.UUID.randomUUID().toString()
            ).apply()
            val serviceIntent = Intent(this, OverlayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
            else startService(serviceIntent)
            respond("Плавающая кнопка JARVIS включена. Дважды нажми на неё, чтобы открыть окно запроса.")
        } catch (_: Exception) {
            prefs.edit().remove(PREF_OVERLAY_INTENT_TOKEN).apply()
            respond("Не удалось запустить плавающее окно. Проверь разрешения и уведомления JARVIS.")
        }
    }

    private fun disableOverlay() {
        stopService(Intent(this, OverlayService::class.java))
        prefs.edit().remove(PREF_OVERLAY_INTENT_TOKEN).apply()
        respond("Плавающая кнопка JARVIS выключена.")
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            ttsReady = false
            return
        }
        val russianStatus = tts.setLanguage(Locale("ru", "RU"))
        val russianVoices = tts.voices
            ?.filter { it.locale.language == "ru" }
            ?.sortedByDescending { it.quality }
            .orEmpty()
        val fallbackVoices = tts.voices
            ?.filter { !it.isNetworkConnectionRequired }
            ?.sortedByDescending { it.quality }
            .orEmpty()
        val savedVoiceName = prefs.getString("tts_voice_name", null)
        val savedVoice = russianVoices.firstOrNull { it.name == savedVoiceName }
        val baseVoice = savedVoice ?: russianVoices.firstOrNull { !it.isNetworkConnectionRequired }
            ?: russianVoices.firstOrNull()
        voiceOptions = if (russianVoices.size >= 5) {
            russianVoices.take(5).mapIndexed { index, voice ->
                VoiceOption("Голос ${index + 1} · ${voice.name}", voice.name, 1.0f, 1.0f)
            }
        } else {
            val baseName = (baseVoice ?: fallbackVoices.firstOrNull())?.name
            listOf(
                VoiceOption("Мягкий", baseName, 1.08f, 0.96f),
                VoiceOption("Спокойный", baseName, 0.96f, 0.94f),
                VoiceOption("Естественный", baseName, 1.00f, 1.00f),
                VoiceOption("Энергичный", baseName, 1.12f, 1.07f),
                VoiceOption("Низкий", baseName, 0.86f, 0.96f)
            )
        }
        selectedVoiceIndex = prefs.getInt("tts_voice_index", 0).coerceIn(0, (voiceOptions.size - 1).coerceAtLeast(0))
        applySelectedVoice()
        ttsReady = russianStatus != TextToSpeech.LANG_MISSING_DATA &&
            russianStatus != TextToSpeech.LANG_NOT_SUPPORTED
        if (!ttsReady) {
            val fallbackLocale = tts.voices
                ?.firstOrNull { !it.isNetworkConnectionRequired }
                ?.locale
            if (fallbackLocale != null) {
                val fallbackStatus = tts.setLanguage(fallbackLocale)
                ttsReady = fallbackStatus != TextToSpeech.LANG_MISSING_DATA &&
                    fallbackStatus != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(5, 10, 18), Color.rgb(9, 22, 34), Color.rgb(5, 10, 18))
            )
            isFillViewport = true
        }
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(28))
        }
        scroll.addView(root)
        setContentView(scroll)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brandBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        brandBox.addView(TextView(this).apply {
            text = "JARVIS"
            textSize = 27f
            letterSpacing = .14f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        }, matchWrap())
        brandBox.addView(TextView(this).apply {
            text = "PERSONAL AI SYSTEM"
            textSize = 10f
            letterSpacing = .18f
            setTextColor(Color.rgb(145, 165, 180))
        }, matchWrap())
        header.addView(brandBox, LinearLayout.LayoutParams(0, dp(58), 1f))

        val status = TextView(this).apply {
            text = if (hasInternetConnection()) "● ONLINE" else "● OFFLINE"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (hasInternetConnection()) accent else Color.LTGRAY)
            gravity = Gravity.CENTER
            background = roundedBackground(Color.rgb(18, 35, 48), 20)
            setPadding(dp(13), dp(8), dp(13), dp(8))
        }
        header.addView(status, LinearLayout.LayoutParams(-2, dp(38)))
        root.addView(header, matchWrap())
        addSpace(12)

        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = roundedBackground(Color.rgb(14, 27, 39), 22)
            elevation = dp(4).toFloat()
        }
        hero.addView(TextView(this).apply {
            text = "Чем займёмся?"
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }, matchWrap())
        hero.addView(TextView(this).apply {
            text = "Спроси, дай команду, прикрепи задачу — JARVIS сам выберет подходящий инструмент."
            textSize = 13f
            setTextColor(Color.rgb(165, 181, 193))
            setPadding(0, dp(6), 0, dp(14))
        }, matchWrap())

        val orbRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val orb = InternetOrbView(this).apply {
            contentDescription = "Состояние соединения"
        }
        orbRow.addView(orb, LinearLayout.LayoutParams(dp(78), dp(78)))
        val capability = TextView(this).apply {
            text = "AI CORE\nПамять • Web • Media • Files • Voice"
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(dp(14), 0, 0, 0)
        }
        orbRow.addView(capability, LinearLayout.LayoutParams(0, dp(78), 1f))
        hero.addView(orbRow, matchWrap())
        root.addView(hero, matchWrap())
        addSpace(12)

        output = TextView(this).apply {
            text = "Готов к работе. Здесь будут ответы JARVIS."
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = roundedBackground(Color.rgb(11, 20, 30), 20)
            elevation = dp(2).toFloat()
        }
        root.addView(output, matchWrap())
        addSpace(10)

        val composer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = roundedBackground(Color.rgb(18, 31, 43), 20)
            elevation = dp(3).toFloat()
        }
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        input = EditText(this).apply {
            hint = "Напиши JARVIS…"
            setHintTextColor(Color.rgb(120, 140, 155))
            setTextColor(Color.WHITE)
            textSize = 15f
            isSingleLine = true
            setPadding(dp(13), 0, dp(13), 0)
            background = roundedBackground(Color.rgb(8, 17, 26), 15)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                    runCommand(text.toString())
                    true
                } else false
            }
        }
        inputRow.addView(input, LinearLayout.LayoutParams(0, dp(54), 1f))

        val mic = button("●", false) { startVoice() }.apply {
            textSize = 18f
            contentDescription = "Голосовой ввод"
        }
        inputRow.addView(mic, LinearLayout.LayoutParams(dp(54), dp(54)).apply {
            leftMargin = dp(7)
        })
        val send = button("➤", true) { runCommand(input.text.toString()) }.apply {
            textSize = 18f
            contentDescription = "Отправить команду"
        }
        inputRow.addView(send, LinearLayout.LayoutParams(dp(54), dp(54)).apply {
            leftMargin = dp(7)
        })
        composer.addView(inputRow, matchWrap())

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val mode = TextView(this).apply {
            text = if (speechLocale == "ru-RU") "RU • голос" else "EN • voice"
            textSize = 11f
            setTextColor(Color.rgb(145, 165, 180))
            setPadding(dp(3), dp(8), 0, 0)
            setOnClickListener { toggleSpeechLanguage() }
        }
        modeRow.addView(mode, LinearLayout.LayoutParams(0, dp(34), 1f))
        modeRow.addView(button("Настроить", false) { showJarvisSettings() },
            LinearLayout.LayoutParams(-2, dp(34)))
        composer.addView(modeRow, matchWrap())
        root.addView(composer, matchWrap())
        addSpace(14)

        section("БЫСТРЫЙ ДОСТУП")
        val quick = listOf(
            "Чаты" to { showChats() },
            "Медиа" to { showMediaStudio() },
            "Голос" to { showVoicePicker() },
            "Новости" to { showNewsPicker() },
            "Музыка" to { chooseLocalMusic() },
            "Настройки" to { showJarvisSettings() }
        )
        quick.chunked(3).forEach { rowItems ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            rowItems.forEach { item ->
                row.addView(button(item.first, false, item.second),
                    LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                        setMargins(dp(3), dp(3), dp(3), dp(3))
                    })
            }
            root.addView(row, matchWrap())
        }

        addSpace(12)
        val actionsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedBackground(Color.rgb(12, 24, 35), 18)
        }
        actionsCard.addView(TextView(this).apply {
            text = "УПРАВЛЕНИЕ УСТРОЙСТВОМ"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = .12f
            setTextColor(accent)
        }, matchWrap())
        val actions = listOf(
            "Wi-Fi" to "открой настройки wi-fi",
            "Bluetooth" to "открой bluetooth",
            "Батарея" to "покажи заряд батареи",
            "Память" to "сколько свободной памяти",
            "VPN" to "включи vpn",
            "Помощь" to "помощь"
        )
        actions.chunked(3).forEach { pair ->
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEach { item ->
                line.addView(button(item.first, false) { runCommand(item.second) },
                    LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                        setMargins(dp(3), dp(8), dp(3), 0)
                    })
            }
            actionsCard.addView(line, matchWrap())
        }
        root.addView(actionsCard, matchWrap())

        addSpace(14)
        section("ПРИЛОЖЕНИЯ")
        val search = EditText(this).apply {
            hint = "Поиск установленного приложения…"
            setHintTextColor(Color.rgb(120, 140, 155))
            setTextColor(Color.WHITE)
            setSingleLine(true)
            setPadding(dp(13), 0, dp(13), 0)
            background = roundedBackground(Color.rgb(18, 31, 43), 15)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    renderApps(s?.toString() ?: "")
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
        }
        root.addView(search, LinearLayout.LayoutParams(-1, dp(50)))
        addSpace(7)
        val appList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = "app_list"
        }
        root.addView(appList, matchWrap())

        addSpace(16)
        root.addView(button("ПЛАВАЮЩИЙ JARVIS", false) { toggleOverlay() }, matchWrap())
        addSpace(14)
        root.addView(TextView(this).apply {
            text = "JARVIS V4 • локальное управление • подключаемые AI-провайдеры"
            textSize = 10f
            setTextColor(Color.rgb(95, 115, 130))
            gravity = Gravity.CENTER
        }, matchWrap())
    }

    private fun section(text: String) {
        val t = TextView(this).apply {
            this.text = text
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(accent)
            setPadding(0, dp(4), 0, dp(10))
        }
        root.addView(t, matchWrap())
    }

    private fun button(label: String, primary: Boolean, action: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setTextColor(if (primary) Color.rgb(5, 24, 27) else Color.WHITE)
            background = roundedBackground(if (primary) accent else Color.rgb(30, 47, 61), 14)
            minHeight = dp(44)
            elevation = dp(2).toFloat()
            setOnClickListener { action() }
        }
    }

    private fun loadApps() {
        installedApps.clear()
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val list = packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        list.mapNotNull { info ->
            try {
                AppEntry(info.loadLabel(packageManager).toString(), info.activityInfo.packageName, info.loadIcon(packageManager))
            } catch (_: Exception) { null }
        }.distinctBy { it.packageName }.sortedBy { it.label.lowercase(Locale.getDefault()) }.forEach { installedApps.add(it) }
    }

    private fun renderApps(filter: String) {
        val list = root.findViewWithTag<LinearLayout>("app_list") ?: return
        list.removeAllViews()
        val matches = installedApps.filter { it.label.contains(filter, true) || it.packageName.contains(filter, true) }
        list.addView(TextView(this).apply {
            text = "Найдено: ${matches.size} • отображается: ${minOf(matches.size, 100)}"
            textSize = 11f
            setTextColor(Color.GRAY)
            setPadding(dp(4), dp(4), dp(4), dp(8))
        })
        matches.take(100).forEach { app ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(7), dp(10), dp(7))
                background = roundedBackground(panel, 12)
                val icon = ImageView(this@MainActivity).apply { setImageDrawable(app.icon) }
                addView(icon, LinearLayout.LayoutParams(dp(36), dp(36)))
                val name = TextView(this@MainActivity).apply {
                    text = app.label
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    setPadding(dp(12), 0, 0, 0)
                }
                addView(name, LinearLayout.LayoutParams(0, dp(44), 1f))
                setOnClickListener { launchApp(app.packageName); respond("Открываю ${app.label}") }
            }
            val lp = LinearLayout.LayoutParams(-1, dp(54))
            lp.bottomMargin = dp(5)
            list.addView(row, lp)
        }
        if (matches.isEmpty()) list.addView(TextView(this).apply { text = "Ничего не найдено"; setTextColor(Color.GRAY) })
    }

    private fun runCommand(raw: String) {
        val rootCommand = commandStack.isEmpty()
        if (rootCommand && raw.trim().isNotBlank() && ::chats.isInitialized) {
            chats.add(activeChatId, "user", raw.trim())
        }
        // Bound user-controlled input before normalization, routing, or logging.
        if (raw.length > MAX_COMMAND_LENGTH) {
            respond("Команда слишком длинная. Ограничение — 2000 символов.")
            return
        }
        val original = raw.trim()
        val cmd = original.lowercase(Locale.getDefault())
        if (cmd.isBlank()) { respond("Напиши или произнеси команду."); return }
        input.setText("")

        val conversationAnswer = ConversationEngine.answer(original)
        if (conversationAnswer != null) {
            lastTopic = original
            lastIntent = "conversation"
            respond(conversationAnswer)
            return
        }

        // Масштабируемая грамматика команд покрывает тысячи естественных вариантов
        // без добавления тысяч копий одинакового кода.
        val generatedCapability = CapabilityCatalog.resolve(original)
        if (generatedCapability != null && generatedCapability != "открой музыку") {
            runCommand(generatedCapability)
            return
        }
        // Медиакоманды разбираются до разговорных и школьных ответов.
        // Это предотвращает ответ справочником на просьбу открыть видео/песню.
        when (val media = MediaIntentRouter.resolve(original)) {
            null -> Unit
            else -> {
                when (media.kind) {
                    MediaIntentRouter.Kind.YOUTUBE_RECOMMENDATIONS -> openYoutubeRecommendations()
                    MediaIntentRouter.Kind.VK_RECOMMENDATIONS -> openVkVideoRecommendations()
                    MediaIntentRouter.Kind.YOUTUBE_SEARCH -> openYoutubeSearch(media.query)
                    MediaIntentRouter.Kind.VK_VIDEO_SEARCH -> openVkVideoSearch(media.query)
                    MediaIntentRouter.Kind.VK_MUSIC_SEARCH -> {
                        if (hasInternetConnection()) openVkMusicSearch(media.query)
                        else respond("Для поиска песни нужен интернет. Ничего не запускал.")
                    }
                    MediaIntentRouter.Kind.MUSIC_NAME_REQUIRED ->
                        respond("Название песни не указано. Напиши исполнителя или название — я открою поиск именно по нему. Старое воспроизведение запускать не буду.")
                }
                return
            }
        }

        // Управление видимым интерфейсом через явно включённую пользователем Accessibility-службу.
        if (cmd.startsWith("нажми ") || cmd.startsWith("кликни ") || cmd.startsWith("тыкни ") || cmd.startsWith("выбери ")) {
            val target = original.substringAfter(" ").trim().take(240)
            val service = JarvisAccessibilityService.instance
            if (target.isBlank()) {
                respond("Укажи, что именно нажать.")
            } else if (service == null || !JarvisAccessibilityService.isServiceEnabled(this)) {
                respond("Служба управления экраном не активна. Включи JARVIS в специальных возможностях Android.")
            } else {
                val ok = service.clickByIntent(target)
                respond(if (ok) "Выполнил нажатие: «$target»." else "Не нашёл подходящий элемент на текущем экране. Я не буду говорить, что нажал, если Android не подтвердил действие.")
            }
            return
        }
        if (cmd in setOf("домой", "на главный экран", "главный экран")) {
            val ok = JarvisAccessibilityService.instance?.globalHome() == true
            respond(if (ok) "Открыл главный экран." else "Не удалось выполнить Home через Accessibility.")
            return
        }
        if (cmd in setOf("назад", "вернись назад")) {
            val ok = JarvisAccessibilityService.instance?.globalBack() == true
            respond(if (ok) "Вернулся назад." else "Не удалось выполнить Back через Accessibility.")
            return
        }
        if (cmd.contains("прокрути вниз") || cmd.contains("листай вниз") || cmd.contains("пролистай вниз")) {
            val ok = JarvisAccessibilityService.instance?.scrollForward() == true
            respond(if (ok) "Прокрутил вниз." else "На текущем экране не найден прокручиваемый список.")
            return
        }
        if (cmd.contains("прокрути вверх") || cmd.contains("листай вверх") || cmd.contains("пролистай вверх")) {
            val ok = JarvisAccessibilityService.instance?.scrollBackward() == true
            respond(if (ok) "Прокрутил вверх." else "На текущем экране не найден прокручиваемый список.")
            return
        }
        if (cmd in setOf("уведомления", "панель уведомлений", "шторка уведомлений")) {
            val ok = JarvisAccessibilityService.instance?.globalNotifications() == true
            respond(if (ok) "Открыл панель уведомлений." else "Не удалось открыть панель уведомлений.")
            return
        }
        if (cmd in setOf("быстрые настройки", "шторка быстрых настроек")) {
            val ok = JarvisAccessibilityService.instance?.globalQuickSettings() == true
            respond(if (ok) "Открыл быстрые настройки." else "Не удалось открыть быстрые настройки.")
            return
        }

        // Локальная музыка: выбранный через системный picker аудиофайл можно повторно включать.
        if (cmd.contains("включи скачанную музыку") || cmd.contains("включи скачаную музыку") ||
            cmd.contains("включи музыку с телефона") || cmd.contains("включи локальную музыку") ||
            cmd == "включи скачанную песню") {
            if (localMusic.hasSaved()) {
                localMusic.playSaved().onSuccess { name -> respond("Включил локальную музыку: $name.") }
                    .onFailure { chooseLocalMusic() }
            } else chooseLocalMusic()
            return
        }
        if (cmd == "выбери музыку" || cmd == "выбери аудиофайл" || cmd == "добавь музыку из файлов" ||
            cmd == "открой музыку из файлов") {
            chooseLocalMusic()
            return
        }
        if (cmd == "пауза локальной музыки") {
            respond(if (localMusic.pause()) "Поставил локальную музыку на паузу." else "Локальная музыка сейчас не воспроизводится.")
            return
        }
        if (cmd == "продолжи локальную музыку") {
            respond(if (localMusic.resume()) "Продолжил локальную музыку." else "Локальный трек не подготовлен.")
            return
        }

        // Веб-информация получается в фоне, без открытия браузера.
        if (shouldFetchWeb(cmd)) {
            fetchWebAnswer(original)
            return
        }
        // Актуальные новости: JARVIS получает RSS при запросе, а не притворяется обученным текущим событиям.
        when {
            cmd == "новости" || cmd == "новости россии" || cmd == "новости в россии" || cmd == "новости рф" -> {
                loadNews(NewsFeedStore.Region.RUSSIA)
                return
            }
            cmd == "мировые новости" || cmd == "новости мира" || cmd == "новости зарубежья" ||
                cmd == "зарубежные новости" || cmd == "новости за границей" -> {
                loadNews(NewsFeedStore.Region.WORLD)
                return
            }
        }

        // Долговременная локальная память: явное сохранение, поиск и удаление записей.
        when {
            cmd.startsWith("запомни ") || cmd.startsWith("remember ") -> {
                val fact = original.substringAfter(" ").trim()
                if (fact.isBlank()) respond("Укажи, что именно сохранить в памяти.")
                else if (fact.length > 1000) respond("Запись слишком длинная. Ограничение памяти JARVIS — 1000 символов на одну запись.")
                else {
                    localMemory.remember(fact)
                    respond("Сохранил в памяти телефона: $fact")
                }
                return
            }
            cmd.startsWith("забудь ") || cmd.startsWith("forget ") -> {
                val query = original.substringAfter(" ").trim()
                val removed = localMemory.forget(query)
                respond(if (removed > 0) "Удалил из памяти $removed записей."
                    else "Подходящих записей в памяти не найдено.")
                return
            }
            cmd.startsWith("что ты помнишь про ") || cmd.startsWith("what do you remember about ") -> {
                val query = if (cmd.startsWith("what do you remember about "))
                    cmd.removePrefix("what do you remember about ").trim()
                else cmd.removePrefix("что ты помнишь про ").trim()
                val items = localMemory.search(query, 8)
                val result = if (items.isEmpty()) "В памяти нет записей по запросу «$query»."
                    else "Нашёл в памяти:\n" + items.joinToString("\n") { "• " + it.text }
                respond(result)
                return
            }
            cmd in setOf("что ты помнишь", "покажи память", "what do you remember", "show memory") -> {
                val items = localMemory.recent(12)
                output.text = if (items.isEmpty()) "ЛОКАЛЬНАЯ ПАМЯТЬ\nПока нет сохранённых записей."
                    else "ЛОКАЛЬНАЯ ПАМЯТЬ\n" + items.joinToString("\n") { "• " + it.text }
                say(if (items.isEmpty()) "Память пока пуста." else "В памяти сохранено записей: ${items.size}. Список показан на экране.")
                return
            }
        }

        // Языковой слой сначала переводит естественную фразу в точную системную
        // команду. Поэтому «выруби музыку», «поставь будильник на семь тридцать»
        // и другие словоформы не должны уходить в браузер.
        val normalizedAction = RussianLanguageEngine.actionCommand(cmd)
        if (normalizedAction != null && normalizedAction != cmd) {
            runCommand(normalizedAction)
            return
        }

        // Сначала пытаемся понять намерение естественной фразой.
        // Важное правило: неизвестная фраза не должна превращаться в случайную
        // команду из-за одного совпавшего слова.
        val smartCommand = SmartCommandEngine.resolve(cmd)
        if (smartCommand != null && smartCommand != cmd && !cmd.startsWith("научи команду ")) {
            rememberIntent(smartCommand)
            runCommand(smartCommand)
            return
        }

        // Проверка орфографии запускается только при явном вопросе о написании.
        // Это должно предшествовать общим разговорным шаблонам.
        val spellingAnswer = SpellCheckEngine.answer(original)
        if (spellingAnswer != null) {
            lastTopic = original
            lastIntent = "spelling"
            respond(spellingAnswer)
            return
        }

        // Языковой слой: разговорные формулировки, русский/английский и простая арифметика.
        // Он работает до сети, поэтому базовые вопросы не уходят в браузер.
        val languageAnswer = RussianLanguageEngine.answer(cmd)
        if (languageAnswer != null) {
            lastTopic = cmd
            lastIntent = "language"
            respond(languageAnswer)
            return
        }

        // Отдельный математический решатель: арифметика и линейные уравнения.
        // Неподдерживаемую запись он не угадывает, а передаёт следующим слоям.
        val mathAnswer = MathSolver.solve(original)
        if (mathAnswer != null) {
            lastTopic = original
            lastIntent = "math"
            respond(mathAnswer)
            return
        }

        // Локальное ядро: химия, математика и базовые задачи — до поиска в сети.
        val coreAnswer = LanguageCore.answer(cmd)
        if (coreAnswer != null) { lastTopic = cmd; lastIntent = "local_core"; respond(coreAnswer); return }

        // Расширенное локальное мозговое ядро проверяем до школьного справочника и сети.
        val brainAnswer = BrainKnowledge.answer(cmd)
        if (brainAnswer != null) {
            lastTopic = cmd
            lastIntent = "local_brain"
            respond(brainAnswer)
            return
        }

        // Расширенная локальная учебная база: оригинальные краткие справки
        // по русскому, английскому, математике и естественным наукам.
        val curriculumAnswer = CurriculumKnowledge.answer(cmd)
        if (curriculumAnswer != null) {
            lastTopic = cmd
            lastIntent = "curriculum"
            respond(curriculumAnswer)
            return
        }

        // Знания проверяем до интернет-поиска.
        val schoolAnswer = SchoolKnowledge.answer(cmd)
        if (schoolAnswer != null) {
            lastTopic = cmd
            lastIntent = "knowledge"
            respond(schoolAnswer)
            return
        }

        // Инженерный режим кода: отдельный pipeline генерации -> adversarial review -> repair.
        if (isCodeEngineeringRequest(cmd)) {
            lastTopic = original
            lastIntent = "code_engineering"
            output.text = "CODE ENGINEERING\nАнализирую задачу и готовлю реализацию..."
            val language = detectCodeLanguage(cmd)
            CodeEngineeringEngine.generate(
                this,
                CodeEngineeringEngine.Request(
                    task = original,
                    language = language,
                    framework = if (cmd.contains("android") || cmd.contains("андроид")) "Android" else "",
                    target = if (cmd.contains("android") || cmd.contains("андроид")) "Android" else "",
                    requireTests = true,
                    auditAndRepair = true
                )
            ) { result ->
                runOnUiThread {
                    result.onSuccess { generated ->
                        val finalCode = generated.repairedImplementation.ifBlank { generated.implementation }
                        val review = generated.review.takeIf { it.isNotBlank() }
                        val answer = buildString {
                            append("CODE ENGINEERING\n")
                            append(finalCode)
                            if (review != null) {
                                append("\n\n--- ADVERSARIAL REVIEW ---\n")
                                append(review)
                            }
                        }
                        output.text = answer
                        chats.add(activeChatId, "assistant", answer.take(30000))
                        say("Код подготовлен. Я также выполнил отдельную проверку модели на дефекты.")
                    }.onFailure { error ->
                        output.text = "CODE ENGINEERING\nНе удалось получить результат: " + (error.message ?: "неизвестная ошибка")
                        say("Не удалось получить результат кодового режима.")
                    }
                }
            }
            return
        }

        // Сначала отдаём обычные вопросы специализированным локальным знаниям.
        // Это предотвращает ответы вида «такой команды нет» на учебные и языковые вопросы.
        if (!looksLikeExplicitDeviceAction(cmd)) {
            val localAnswer = CurriculumKnowledge.answer(original)
                ?: BrainKnowledge.answer(original)
                ?: LanguageCore.answer(original)
            if (!localAnswer.isNullOrBlank()) {
                lastTopic = original
                lastIntent = "knowledge"
                output.text = localAnswer
                chats.add(activeChatId, "assistant", localAnswer.take(30000))
                say(localAnswer)
                return
            }
        }

        // AI CORE не должен перехватывать явные действия устройства. Если пользователь
        // просит открыть/запустить/включить/выключить функцию, сначала должен сработать
        // реальный Android-исполнитель ниже. Иначе модель могла бы ответить текстом вместо действия.
        if (hasInternetConnection() &&
            !secretStore.get(this, "ai_api_key").isNullOrBlank() &&
            !looksLikeExplicitDeviceAction(cmd)) {
            output.text = "AI CORE\nДумаю..."
            val history = chats.list().firstOrNull { it.id == activeChatId }?.messages
                ?.takeLast(12)?.map { it.role to it.text }.orEmpty()
            AiOrchestrator.answer(this, original, history) { result ->
                runOnUiThread {
                    result.onSuccess { answer ->
                        val action = com.urchi.jarvis.actions.DeviceActionParser.parse(answer)
                        if (action != null) {
                            val visible = answer.lines().filterNot { it.trimStart().startsWith("ACTION:") }
                                .joinToString("\n").trim()
                            output.text = visible.ifBlank { "Выполняю…" }
                            com.urchi.jarvis.actions.DeviceActionRunner(this@MainActivity) {
                                localMusic.playSaved()
                            }.execute(action) { msg ->
                                output.text = msg
                                chats.add(activeChatId, "assistant", msg)
                                say(msg)
                            }
                            return@runOnUiThread
                        }
                        output.text = answer
                        chats.add(activeChatId, "assistant", answer)
                        say(answer)
                    }.onFailure {
                        output.text = "AI CORE временно недоступен. Использую резервный поиск."
                        if (handleConversation(original)) return@runOnUiThread
                        if (answerInformationFromWeb(original)) return@runOnUiThread
                        openWeb(original)
                    }
                }
            }
            return
        }

        // Если полноценная модель не настроена, обычный информационный вопрос
        // должен получить фактический ответ из веб-источников, а не превратиться
        // в «не знаю такую команду» и не открывать браузер без явной просьбы.
        if (!looksLikeExplicitDeviceAction(cmd) && isLikelyInformationRequest(original)) {
            if (answerInformationFromWeb(original)) return
        }

        // Общие реплики проверяем после математических и предметных знаний,
        // чтобы обычный разговор не перехватывал информационные запросы.
        if (handleConversation(cmd)) return

        // Продолжение предыдущего вопроса.
        val contextual = resolveContextualQuestion(cmd)
        if (contextual != null) {
            lastSearchQuery = contextual
            lastTopic = contextual
            lastIntent = "search"
            openWeb(contextual)
            return
        }
        if (commandStack.size >= 8 || !commandStack.add(cmd)) {
            respond("Обнаружен цикл или слишком глубокая цепочка команд. Остановил выполнение.")
            return
        }
        try {
            val learned = prefs.getString("alias_" + cmd, null)
            if (learned != null && learned != cmd) {
                respond("Выполняю сохранённую команду.")
                runCommand(learned)
                return
            }
            val catalogCommand = CommandCatalog.resolve(cmd)
            if (catalogCommand != null && catalogCommand != cmd) {
                runCommand(catalogCommand)
                return
            }
            if (cmd.contains(" потом ")) {
                val parts = cmd.split(" потом ").map { it.trim() }.filter { it.isNotBlank() }
                if (parts.size > 5) { respond("Одна цепочка может содержать не больше пяти шагов."); return }
                respond("Выполняю последовательность из ${parts.size} действий.")
                parts.forEach { runCommand(it) }
                return
            }
            when {
                cmd.contains("следующий впн") || cmd.contains("следующий vpn") || cmd.contains("другой впн") || cmd.contains("другой vpn") -> nextVpn()
                cmd.contains("проверь vpn") || cmd.contains("статус vpn") || cmd.contains("работает vpn") || cmd.contains("подключен vpn") || cmd.contains("подключён vpn") -> checkVpn()
                cmd == "адгуард" || cmd == "adguard" || cmd == "открой адгуард" || cmd == "запусти адгуард" -> openAdGuardVpn()
                cmd.contains("впн") || cmd.contains("vpn") -> openVpn()
                cmd == "внутренний браузер" || cmd == "открой свой браузер" || cmd == "открой браузер jarvis" || cmd == "браузер jarvis" -> openBuiltInBrowser("")
                cmd == "открой ии" || cmd == "запусти ии" || cmd == "включи ии" || cmd == "открой ai" || cmd == "запусти ai" -> openAiRandom()
                cmd == "открой чат джпт" || cmd == "открой чатжпт" || cmd == "открой chatgpt" || cmd == "запусти чат джпт" || cmd == "запусти chatgpt" || cmd == "открой джпт" -> openChatGpt()
                cmd == "открой клод" || cmd == "открой claude" || cmd == "запусти клод" || cmd == "запусти claude" -> openClaude()
                cmd.contains("выключи плавающее окно") || cmd.contains("убери кнопку jarvis") -> disableOverlay()
                cmd.contains("плавающее окно") || cmd.contains("включи плавающий jarvis") -> enableOverlay()
                cmd.startsWith("научи команду ") || cmd.startsWith("создай команду ") || cmd.startsWith("новая команда ") -> teachCommand(raw)
                cmd.startsWith("удали команду ") -> deleteAlias(raw)
                cmd.contains("мои команды") || cmd.contains("покажи команды") -> showAliases()
                cmd.contains("очисти заметки") || cmd.contains("удали все заметки") -> confirmClearNotes()
                cmd.startsWith("запомни ") || cmd.startsWith("сохрани заметку ") -> saveNote(raw)
                cmd.contains("мои заметки") || cmd.contains("покажи заметки") || cmd == "заметки" -> showNotes()
                cmd.contains("таймер") -> setTimer(raw)
                cmd.contains("будильник") -> openAlarm(raw)
                cmd.contains("календар") || cmd.contains("событие") -> openCalendar()
                cmd.contains("сгенерируй гифку") || cmd.contains("создай гифку") || cmd.contains("сгенерировать gif") || cmd.contains("сгенерировать гиф") -> {
                    val prompt = raw.replaceFirst(Regex("(?i)^(сгенерируй|создай)\\s+(гифку|gif|гиф)\\s*"), "").trim()
                    showGifGenerationDialog(prompt)
                }
                cmd.contains("сгенерируй видео") || cmd.contains("создай видео") || cmd.contains("сгенерировать видео") -> {
                    val prompt = raw.replaceFirst(Regex("(?i)^(сгенерируй|создай)\\s+видео\\s*"), "").trim()
                    showVideoGenerationDialog(prompt)
                }
                cmd.contains("сгенерируй картинку") || cmd.contains("сгенерируй изображение") ||
                    cmd.contains("создай картинку") || cmd.contains("создай изображение") -> {
                    val prompt = raw.replaceFirst(Regex("(?i)^(сгенерируй|создай)\\s+(картинку|изображение)\\s*"), "").trim()
                    showImageGenerationDialog(prompt)
                }
                cmd.contains("анализ фото") || cmd.contains("проанализируй фото") || cmd.contains("разбери фото") -> selectPhotoForAnalysis()
                cmd.contains("открой камеру") || cmd == "камера" || cmd.contains("запусти камеру") -> openCamera()
                cmd.contains("открой галерею") || cmd == "галерея" || cmd.contains("открой фото") -> openGallery()
                cmd.contains("скачанные файлы") || cmd.contains("открой загрузки") -> openDownloads()
                cmd.contains("уведомления приложения") || cmd.contains("настройки уведомлений") -> openNotificationSettings()
                cmd.contains("энергосбережение") || cmd.contains("экономия батареи") -> openBatterySettings()
                cmd.contains("яркость экрана") || cmd.contains("настройки яркости") -> openDisplaySettings()
                cmd.contains("дата и время") || cmd.contains("настройки времени") -> openDateTimeSettings()
                cmd.contains("язык телефона") || cmd.contains("язык системы") -> openLanguageSettings()
                cmd.contains("приложения по умолчанию") || cmd.contains("приложение по умолчанию") -> openDefaultAppsSettings()
                cmd.contains("не беспокоить") || cmd.contains("режим не беспокоить") -> openDoNotDisturbSettings()
                cmd.contains("фонарик") -> toggleTorch(cmd.contains("выключ"))
                cmd.contains("заряд") || cmd.contains("батаре") -> showBattery()
                cmd.contains("информация о телефоне") || cmd.contains("характеристики телефона") -> showDeviceInfo()
                cmd.contains("свободная память") || cmd.contains("сколько памяти") || cmd.contains("место на телефоне") -> showStorage()
                cmd.startsWith("скопируй ") || cmd.startsWith("скопировать ") -> copyToClipboard(raw.substringAfter(" "))
                cmd.startsWith("поделись ") || cmd.startsWith("поделиться ") -> shareText(raw.substringAfter(" "))
                cmd.startsWith("позвони ") || cmd.startsWith("набери номер ") -> openDialer(raw.substringAfter(" "))
                cmd.startsWith("напиши смс ") || cmd.startsWith("отправь смс ") -> composeSms(raw.substringAfter("смс").trim())
                cmd.startsWith("маршрут до ") || cmd.startsWith("построй маршрут до ") || cmd.startsWith("найди адрес ") -> openMap(raw.substringAfter("до ").takeIf { cmd.contains("до ") } ?: raw.substringAfter("адрес "))
                cmd.contains("максимальная громкость") || cmd.contains("громкость на максимум") -> setMediaVolume(100)
                cmd.contains("минимальная громкость") || cmd.contains("громкость на минимум") || cmd.contains("выключи звук мультимедиа") -> setMediaVolume(0)
                cmd.contains("громкость") && Regex("\\d{1,3}").containsMatchIn(cmd) -> setMediaVolume(Regex("\\d{1,3}").find(cmd)?.value?.toIntOrNull() ?: 50)
                cmd.contains("громче") || cmd.contains("увеличь громкость") -> changeVolume(true)
                cmd.contains("тише") || cmd.contains("уменьши громкость") -> changeVolume(false)
                cmd.contains("следующий трек") || cmd.contains("следующая песня") -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
                cmd.contains("предыдущий трек") || cmd.contains("предыдущая песня") -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                cmd.contains("спасибо") || cmd.contains("благодар") -> respond("Пожалуйста. Чем ещё помочь?")
                isSimpleMath(cmd) -> respond("Ответ: " + evaluateSimpleMath(cmd))
                cmd == "пауза" || cmd.contains("поставь музыку на паузу") || cmd.contains("выключи музыку") || cmd.contains("останови музыку") -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
                cmd.contains("музыка играет") || cmd.contains("играет музыка") || cmd.contains("сейчас играет") -> respond(if ((getSystemService(Context.AUDIO_SERVICE) as AudioManager).isMusicActive) "Сейчас Android сообщает, что медиапоток активен." else "Сейчас активный медиапоток не обнаружен.")
                cmd.contains("продолжи музыку") || cmd.contains("продолжить воспроизведение") -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
                ((cmd.contains("youtube") || cmd.contains("ютуб")) && cmd.contains("музык")) -> openRequestedMusicApp("youtube")
                cmd.contains("включи музыку в вк") || cmd.contains("включи в вк музыку") ||
                    cmd.contains("запусти музыку в вк") || cmd.contains("запусти вк музыку") ||
                    cmd.contains("вк музыка") || cmd.contains("vk музыка") || cmd.contains("вкмузыка") -> openVkMusicExplicit()
                cmd.contains("приложение музыка") || cmd.contains("музыка от android") || cmd.contains("музыка от андроид") ||
                    cmd.contains("android music") || cmd.contains("музыкальный плеер") || cmd.contains("музыкальный проигрыватель") ||
                    cmd.contains("плеер музыки") || cmd == "открой музыку" || cmd == "запусти музыку" || cmd == "музыка" ->
                    openRequestedMusicApp("local")
                cmd == "включи музыку" -> openMusicSmart()
                cmd.contains("музыку без интернета") || cmd.contains("локальную музыку") || cmd.contains("музыку на телефоне") -> openLocalMusicPlayer()
                cmd.contains("открой чат телеграм ") || cmd.contains("открой чат в телеграм ") || cmd.contains("открой telegram чат ") -> {
                    val target = raw.substringAfter("чат", "").trim().removePrefix("в ").removePrefix("телеграм ").removePrefix("telegram ").trim()
                    openTelegramChat(target)
                }
                cmd.contains("открой чат max ") || cmd.contains("открой чат макс ") || cmd.contains("открой в max ") || cmd.contains("открой в макс ") -> {
                    val target = raw.substringAfter("чат", "").trim().removePrefix("в ").removePrefix("max ").removePrefix("макс ").trim()
                    openMaxChatSearch(target)
                }
                cmd.contains("внутренний браузер") || cmd.contains("браузер jarvis") -> openBuiltInBrowser("")
                cmd.contains("проводник") || cmd.contains("файлы") || cmd.contains("найди файл") -> openFiles()
                cmd.contains("разрешения jarvis") || cmd.contains("разрешения приложения") -> openAppSettings()
                cmd.contains("звук") || cmd.contains("настройки звука") -> openSettings(android.provider.Settings.ACTION_SOUND_SETTINGS, "Открываю настройки звука.")
                cmd.contains("уведомлен") -> openSettings(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS, "Открываю настройки уведомлений.")
                cmd.contains("яркость") -> openSettings(android.provider.Settings.ACTION_DISPLAY_SETTINGS, "Открываю настройки экрана.")
                cmd.contains("местоположен") || cmd.contains("геолокац") -> openSettings(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS, "Открываю настройки местоположения.")
                cmd.contains("спец возможности") || cmd.contains("специальные возможности") -> openSettings(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS, "Открываю специальные возможности Android.")
                cmd.contains("память телефона") || cmd.contains("хранилище") -> openSettings(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS, "Открываю настройки хранилища.")
                cmd.contains("не беспокоить") -> openSettings(android.provider.Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS, "Открываю настройки режима Не беспокоить.")
                cmd.contains("есть ли интернет") || cmd.contains("статус сети") -> showNetwork()
                cmd in listOf("помощь", "что ты умеешь", "команды") -> respond(helpText())
                cmd.contains("следующий vpn") || cmd.contains("следующий впн") || cmd.contains("другой vpn") || cmd.contains("другой впн") -> nextVpn()
                cmd.contains("wi-fi") || cmd.contains("wifi") || cmd.contains("вайфай") || cmd.contains("вай фай") -> openSettings(android.provider.Settings.ACTION_WIFI_SETTINGS, "Открываю настройки Wi-Fi.")
                cmd.contains("включи bluetooth") || cmd.contains("включи блютуз") -> enableBluetooth()
                cmd.contains("bluetooth") || cmd.contains("блютуз") -> openSettings(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS, "Открываю настройки Bluetooth.")
                cmd.contains("настройк") -> openSettings(android.provider.Settings.ACTION_SETTINGS, "Открываю настройки.")
                cmd.contains("который час") || cmd == "время" || cmd.contains("сколько времени") -> respond("Сейчас ${SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())}.")
                cmd.contains("какое сегодня число") || cmd.contains("дата") -> respond("Сегодня ${SimpleDateFormat("d MMMM yyyy", Locale("ru")).format(Date())}.")
                (cmd.contains("вк видео") || cmd.contains("vk видео") || cmd.contains("видео вк")) -> {
                    val query = extractMediaQuery(cmd, listOf("вк видео", "vk видео", "видео вк"))
                    openVkVideoSearch(query)
                }
                (cmd.contains("ютуб") || cmd.contains("youtube")) && (cmd.contains("канал") || cmd.contains("видео") || cmd.contains("ролик")) -> {
                    val query = extractMediaQuery(cmd, listOf("ютуб", "youtube", "канал", "видео", "ролик"))
                    openYoutubeSearch(query)
                }
                cmd.contains("включи видео") || cmd.contains("запусти видео") || cmd.contains("подбери видео") -> {
                    val query = extractMediaQuery(cmd, listOf("включи видео", "запусти видео", "подбери видео"))
                    openYoutubeSearch(query)
                }
                cmd.startsWith("найди канал ") || cmd.startsWith("открой канал ") || cmd.startsWith("найди видео ") || cmd.startsWith("открой видео ") -> {
                    val query = if (cmd.contains("канал")) cmd.substringAfter("канал").trim() else cmd.substringAfter("видео").trim()
                    openYoutubeSearch(query)
                }
                cmd.startsWith("открой сайт ") || cmd.startsWith("открой страницу ") || cmd.startsWith("перейди на сайт ") || cmd.startsWith("зайди на сайт ") -> {
                    val target = when {
                        cmd.contains("сайт") -> cmd.substringAfter("сайт").trim()
                        cmd.contains("страницу") -> cmd.substringAfter("страницу").trim()
                        else -> ""
                    }
                    openWebsiteOrSearch(target)
                }
                cmd.contains("найди") || cmd.contains("поищи") || cmd.contains("загугли") || cmd.contains("найди в интернете") -> {
                    val query = cmd.replace(Regex("^(найди в интернете|найди|поищи|загугли)\\s*"), "")
                    openWeb(query.ifBlank { raw })
                }
                (cmd.startsWith("открой ") || cmd.startsWith("запусти ") || cmd.startsWith("включи ")) && !cmd.contains("музык") -> {
                    val target = cmd.substringAfter(" ").trim()
                    val pageMarker = Regex("\\s+(?:на странице|страницу|канал|видео|ролик)\\s+").find(target)
                    val appTarget = if (pageMarker != null) target.substring(0, pageMarker.range.first).trim() else target
                    val pageQuery = if (pageMarker != null) target.substring(pageMarker.range.last + 1).trim() else ""
                    val app = findApp(appTarget)
                    if (pageQuery.isNotBlank() && normalizeAppQuery(appTarget) == "youtube") {
                        openYoutubeSearch(pageQuery)
                    }
                    else if (app != null && pageQuery.isNotBlank() && isYouTubeApp(app)) {
                        openYoutubeSearch(pageQuery)
                    }
                    else if (app != null) { launchApp(app.packageName); respond("Запускаю ${app.label}.") }
                    else if (target.contains("браузер") || target.contains("интернет")) openWeb("")
                    else if (target.contains("wi-fi") || target.contains("wifi") || target.contains("вайфай")) openSettings(android.provider.Settings.ACTION_WIFI_SETTINGS, "Открываю настройки Wi-Fi. Android сам управляет переключателем.")
                    else if (target.contains("bluetooth") || target.contains("блютуз")) openSettings(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS, "Открываю настройки Bluetooth. Android сам управляет переключателем.")
                    else if (target.contains("калькулятор")) openCategoryApp(listOf("калькулятор", "calculator"))
                    else if (target.contains("камер")) openSettings("android.media.action.IMAGE_CAPTURE", "Открываю камеру.")
                    else if (target.contains("музык")) openRequestedMusicApp("local")
                    else if (target.contains("галере") || target.contains("фото")) openCategoryApp(listOf("галере", "фото", "photos", "gallery"))
                    else if (target.contains("карт") || target.contains("навиг")) openCategoryApp(listOf("карты", "maps", "навига"))
                    else if (pageQuery.isNotBlank()) openWeb("$appTarget $pageQuery")
                    else {
                        val close = findApp(appTarget)
                        if (close != null) { launchApp(close.packageName); respond("Нашёл похожее приложение: ${close.label}. Открываю.") }
                        else { respond("Не нашёл приложение «" + appTarget + "». Если это сайт, скажи «открой сайт " + appTarget + "», а для поиска — «найди " + appTarget + "».") }
                    }
                }
                cmd.contains("музык") || cmd.contains("music") -> openRequestedMusicCommand(raw)
                cmd.contains("галере") || cmd.contains("фото") || cmd.contains("photos") -> openCategoryApp(listOf("галере", "фото", "photos", "gallery"))
                cmd.contains("карты") || cmd.contains("навиг") || cmd.contains("maps") -> openCategoryApp(listOf("карты", "maps", "навига"))
                cmd.contains("интернет") -> openWeb("")
                else -> {
                    val candidate = findApp(cmd)
                    if (candidate != null) { launchApp(candidate.packageName); respond("Похоже, ты имел в виду ${candidate.label}. Открываю.") }
                    else {
                        respond("Не распознал команду. Могу искать в интернете, если ты явно скажешь «найди» или «поищи».")
                    }
                }
            }
        } catch (e: Exception) {
            respond("Не удалось выполнить действие: ${e.localizedMessage ?: "ошибка Android"}.")
        } finally {
            commandStack.remove(cmd)
        }
    }


    private fun looksLikeExplicitDeviceAction(cmd: String): Boolean {
        val actionPrefixes = listOf(
            "открой ", "запусти ", "включи ", "выключи ", "переключи ",
            "поставь ", "установи ", "удали ", "позвони ", "набери ",
            "отправь ", "напиши ", "скопируй ", "поделись ", "сделай снимок",
            "сгенерируй ", "создай видео", "создай картинку", "создай изображение"
        )
        return actionPrefixes.any { cmd.startsWith(it) } ||
            cmd.contains("настройки") ||
            cmd.contains("фонарик") ||
            cmd.contains("громкость") ||
            cmd.contains("таймер") ||
            cmd.contains("будильник") ||
            cmd.contains("плавающее окно") ||
            cmd.contains("плавающий jarvis")
    }

    private fun rememberIntent(intent: String) {
        lastIntent = intent
        when {
            intent.contains("youtube") || intent.contains("ютуб") -> lastApp = "youtube"
            intent.contains("вк") -> lastApp = "vk"
            intent.contains("telegram") || intent.contains("телеграм") -> lastApp = "telegram"
            intent.contains("max") || intent.contains("макс") -> lastApp = "max"
        }
    }

    /**
     * Простейший слой контекстного рассуждения без притворства, что это LLM.
     * Он связывает местоимения и продолжения с последней теме и не выполняет
     * опасные/неоднозначные действия автоматически.
     */
    private fun resolveContextualQuestion(cmd: String): String? {
        val followUp = listOf(
            "а кто он", "а кто она", "а что это", "что это", "кто это",
            "а где это", "где это", "а почему", "почему так", "а как",
            "как это работает", "что насчет этого", "что насчет него",
            "а это государство", "это государство", "это страна",
            "а теперь", "ещё", "еще", "подробнее", "расскажи подробнее"
        ).any { cmd == it || cmd.startsWith("$it ") }

        if (!followUp) return null
        if (lastSearchQuery.isBlank() && lastTopic.isBlank()) return null

        val base = when {
            lastSearchQuery.isNotBlank() -> lastSearchQuery
            else -> lastTopic
        }

        return when {
            cmd.contains("подробнее") || cmd == "ещё" || cmd == "еще" ->
                "$base подробнее"
            cmd.contains("последний ролик") || cmd.contains("последнее видео") ->
                "$base последний ролик YouTube"
            else -> "$base $cmd"
        }.trim()
    }

    private fun rememberSearch(query: String, source: String = "web") {
        val clean = query.trim()
        if (clean.isBlank()) return
        lastSearchQuery = clean
        lastTopic = clean
        lastIntent = source
    }

    private fun teachCommand(raw: String) {
        val body = raw.substringAfter("команду", raw).trim().removePrefix("=").trim()
        val parts = body.split("=", limit = 2)
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            respond("Формат: научи команду открыть видео = открой YouTube")
            return
        }
        val phrase = parts[0].trim().lowercase(Locale.getDefault())
        val action = parts[1].trim()
        if (phrase.length < 2 || action.length < 2 || phrase == action.lowercase()) {
            respond("Команда слишком короткая или ссылается сама на себя.")
            return
        }
        prefs.edit().putString("alias_" + phrase, action).apply()
        respond("Запомнил команду «$phrase». Доступны только встроенные действия Jarvis.")
    }

    private fun showAliases() {
        val aliases = prefs.all.filterKeys { it.startsWith("alias_") }.toSortedMap()
        if (aliases.isEmpty()) { respond("Сохранённых пользовательских команд пока нет."); return }
        val lines = aliases.map { (key, value) -> "• ${key.removePrefix("alias_")} = $value" }
        output.text = "МОИ КОМАНДЫ\n" + lines.joinToString("\n")
        say("Сохранено команд: ${aliases.size}. Список показан на экране.")
    }

    private fun deleteAlias(raw: String) {
        val phrase = raw.substringAfter("удали команду").trim().lowercase(Locale.getDefault())
        if (phrase.isBlank()) { respond("Укажи фразу команды, которую нужно удалить."); return }
        if (!prefs.contains("alias_" + phrase)) { respond("Такой сохранённой команды нет."); return }
        prefs.edit().remove("alias_" + phrase).apply()
        respond("Удалил сохранённую команду «$phrase».")
    }

    private fun confirmClearNotes() {
        AlertDialog.Builder(this)
            .setTitle("Удалить все заметки?")
            .setMessage("Это удалит только локальные заметки Jarvis. Отменить действие нельзя.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                val editor = prefs.edit()
                prefs.all.keys.filter { it.startsWith("note_") }.forEach { editor.remove(it) }
                editor.apply()
                respond("Все локальные заметки удалены.")
            }
            .show()
    }

    private fun saveNote(raw: String) {
        val note = raw.substringAfter("запомни", raw.substringAfter("сохрани заметку", "")).trim()
        if (note.isBlank()) { respond("Скажи: запомни купить тетрадь."); return }
        prefs.edit().putString("note_" + System.currentTimeMillis(), note).apply()
        respond("Сохранил заметку на этом телефоне.")
    }

    private fun showNotes() {
        val notes = prefs.all.filterKeys { it.startsWith("note_") }.toSortedMap()
        if (notes.isEmpty()) { respond("Сохранённых заметок пока нет."); return }
        val text = notes.values.joinToString("\n") { it.toString() }
        output.text = "ТВОИ ЗАМЕТКИ\n$text"
        say("У тебя ${notes.size} заметок. Они показаны на экране.")
    }

    private fun setTimer(raw: String) {
        val match = Regex("(\\d+)\\s*(секунд|сек|минут|мин|час|часа|часов)").find(raw.lowercase())
        if (match == null) { respond("Укажи длительность, например: поставь таймер на 5 минут."); return }
        val amount = match.groupValues[1].toIntOrNull() ?: 0
        val unit = match.groupValues[2]
        val secondsLong = when {
            unit.startsWith("сек") -> amount.toLong()
            unit.startsWith("мин") -> amount.toLong() * 60L
            else -> amount.toLong() * 3600L
        }
        if (secondsLong !in 1L..86400L) { respond("Таймер должен быть от одной секунды до 24 часов."); return }
        val seconds = secondsLong.toInt()
        try {
            startActivity(Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, seconds).putExtra(AlarmClock.EXTRA_SKIP_UI, false))
            respond("Передал таймер системным часам. Проверь и запусти его.")
        } catch (_: Exception) { respond("На телефоне не найдено приложение часов с поддержкой таймеров.") }
    }

    private fun openAlarm(raw: String = "") {
        try {
            val match = Regex("(?:на\\s*)?(\\d{1,2})[:.](\\d{2})").find(raw)
            val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            if (match != null) {
                val hour = match.groupValues[1].toInt()
                val minute = match.groupValues[2].toInt()
                if (hour !in 0..23 || minute !in 0..59) {
                    respond("Время будильника указано неверно. Используй формат 07:30.")
                    return
                }
                intent.putExtra(AlarmClock.EXTRA_HOUR, hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                    .putExtra(AlarmClock.EXTRA_MESSAGE, "JARVIS")
                startActivity(intent)
                respond("Передал будильник на $hour:${minute.toString().padStart(2, '0')} системным часам. Проверь и сохрани.")
            } else {
                startActivity(intent)
                respond("Открываю создание будильника. Назови время, например: будильник на 07:30.")
            }
        } catch (_: Exception) { respond("Не удалось открыть приложение часов.") }
    }

    private fun openCalendar() {
        try { startActivity(Intent(Intent.ACTION_INSERT).setData(android.provider.CalendarContract.Events.CONTENT_URI)); respond("Открываю создание события в календаре. Проверь дату и сохрани его.") }
        catch (_: Exception) { respond("Не найдено приложение календаря.") }
    }

    private fun chooseLocalMusic() {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "audio/*"
                addCategory(Intent.CATEGORY_OPENABLE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }, 44)
            respond("Выбери скачанный аудиофайл. JARVIS сохранит разрешение именно на выбранный файл.")
        } catch (_: Exception) {
            respond("Системный выбор аудиофайлов недоступен.")
        }
    }

    private fun shouldFetchWeb(cmd: String): Boolean {
        if (!hasInternetConnection()) return false
        val explicit = listOf("поищи в интернете", "найди в интернете", "поищи в сети", "найди в сети",
            "загугли", "что известно про", "что известно о", "найди информацию про",
            "найди информацию о", "последние сведения", "актуальная информация")
        if (explicit.any { cmd.contains(it) }) return true
        val question = listOf("кто такой", "что такое", "почему", "когда", "где", "сколько",
            "что произошло", "последние новости")
        return question.any { cmd.startsWith(it) } && cmd.length > 8
    }

    private fun fetchWebAnswer(query: String) {
        output.text = "ВЕБ-ПОИСК\nПолучаю информацию без открытия браузера..."
        webInfoService.lookup(query) { result ->
            runOnUiThread {
                result.onSuccess { items ->
                    val text = items.joinToString("\n\n") { item ->
                        item.title + "\n" + item.source + "\n" + item.text.take(900)
                    }.take(7000)
                    lastTopic = query
                    lastSearchQuery = query
                    lastIntent = "background_web"
                    respond("Нашёл информацию в сети:\n\n" + text)
                }.onFailure {
                    respond("Не удалось получить подтверждённые веб-данные сейчас. Браузер автоматически не открывал и ответ не выдумываю.")
                }
            }
        }
    }

    private fun showScreenControl() {
        val enabled = JarvisAccessibilityService.instance != null && JarvisAccessibilityService.isServiceEnabled(this)
        val items = arrayOf("Нажать элемент по названию", "Нажать видео/музыку из рекомендаций",
            "Прокрутить вниз", "Прокрутить вверх", "Домой", "Назад", "Уведомления",
            "Быстрые настройки", "Открыть специальные возможности")
        AlertDialog.Builder(this)
            .setTitle("Управление экраном • " + if (enabled) "АКТИВНО" else "НЕТ ДОСТУПА")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val edit = EditText(this).apply { hint = "например: Play / Видео / Подписаться" }
                        AlertDialog.Builder(this).setTitle("Что нажать?").setView(edit)
                            .setPositiveButton("Нажать") { _, _ ->
                                val target = edit.text.toString().trim()
                                if (target.isBlank()) respond("Название не указано.") else runCommand("нажми $target")
                            }.setNegativeButton("Отмена", null).show()
                    }
                    1 -> runCommand("нажми на видео из рекомендаций")
                    2 -> runCommand("прокрути вниз")
                    3 -> runCommand("прокрути вверх")
                    4 -> runCommand("домой")
                    5 -> runCommand("назад")
                    6 -> runCommand("уведомления")
                    7 -> runCommand("быстрые настройки")
                    8 -> openSettings(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS, "Открываю специальные возможности.")
                }
            }.setNegativeButton("Закрыть", null).show()
    }

    private fun openFiles() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivityForResult(intent, 42)
            respond("Открыл системный выбор файлов.")
        } catch (_: Exception) { respond("Системный выбор файлов недоступен.") }
    }

    private fun showDeviceInfo() {
        respond("Устройство: ${Build.MANUFACTURER} ${Build.MODEL}. Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}).")
    }

    private fun showStorage() {
        try {
            val stats = StatFs(filesDir.absolutePath)
            val freeMb = stats.availableBytes / (1024L * 1024L)
            val totalMb = stats.totalBytes / (1024L * 1024L)
            respond("Во внутреннем разделе данных доступно примерно $freeMb МБ из $totalMb МБ. Это не полный отчёт обо всех разделах телефона.")
        } catch (_: Exception) {
            respond("Не удалось прочитать сведения о свободном месте.")
        }
    }

    private fun showBattery() {
        val manager = getSystemService(BATTERY_SERVICE) as BatteryManager
        val rawLevel = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val level = if (rawLevel in 0..100) rawLevel.toString() else "неизвестно"
        val status = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = status?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        respond("Заряд батареи: $level" + (if (level == "неизвестно") "" else " процентов") + ". " + if (plugged != 0) "Телефон подключён к питанию." else "Телефон работает от аккумулятора.")
    }

    private fun changeVolume(up: Boolean) {
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
        respond(if (up) "Увеличиваю громкость мультимедиа." else "Уменьшаю громкость мультимедиа.")
    }

    private fun setMediaVolume(percent: Int) {
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val safePercent = percent.coerceIn(0, 100)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = (max * safePercent / 100f).toInt()
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
        respond("Громкость мультимедиа установлена примерно на $safePercent процентов.")
    }

    private fun sendMediaKey(keyCode: Int) {
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        respond("Передал команду управления воспроизведением активному медиаплееру.")
    }

    private fun toggleTorch(turnOff: Boolean) {
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingTorchOff = turnOff
            requestPermissions(arrayOf(android.Manifest.permission.CAMERA), 77)
            respond("Android запросил разрешение камеры для фонарика. После разрешения выполню именно запрошенное действие.")
            return
        }
        try {
            val camera = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = camera.cameraIdList.firstOrNull { camera.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
            if (id == null) { respond("На устройстве не обнаружена вспышка."); return }
            camera.setTorchMode(id, !turnOff)
            respond(if (turnOff) "Выключил фонарик." else "Включил фонарик.")
        } catch (_: SecurityException) {
            respond("Android не предоставил доступ к вспышке. Проверь разрешение камеры для Jarvis.")
        } catch (e: Exception) {
            respond("Не удалось переключить фонарик: ${e.localizedMessage ?: "ошибка устройства"}.")
        }
    }

    private fun checkVpn() {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = manager.activeNetwork
        val caps = network?.let { manager.getNetworkCapabilities(it) }
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
            respond("Android сообщает, что VPN-туннель активен. Доступность конкретных сайтов этим не гарантируется.")
        } else {
            respond("Android не показывает активный VPN-туннель. Проверка ничего сама не запускает; для выбора клиента скажи «следующий VPN» или «включи VPN».")
        }
    }

    private fun showNetwork() {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = manager.activeNetwork
        val caps = network?.let { manager.getNetworkCapabilities(it) }
        if (caps == null) { respond("Сейчас нет активного сетевого подключения."); return }
        val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val mobile = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        respond("Сеть подключена. Тип: " + when { vpn -> "VPN-туннель"; wifi -> "Wi-Fi"; mobile -> "мобильная сеть"; else -> "другая сеть" } + ".")
    }

    private fun findVpnCandidates(): List<AppEntry> {
        val vpnWords = listOf(
            "vpn", "впн", "wireguard", "openvpn", "tunnel", "прокси", "proton",
            "warp", "cloudflare", "psiphon", "amnezia", "outline", "adguard",
            "windscribe", "hide.me", "surfshark", "nordvpn", "expressvpn",
            "riseup", "v2ray", "sing-box", "nekobox", "hiddify", "shadowsocks",
            "karing", "v2box", "clash"
        )
        return installedApps.filter { app ->
            val value = (app.label + " " + app.packageName).lowercase(Locale.ROOT)
            vpnWords.any { value.contains(it) }
        }.distinctBy { it.packageName }.sortedBy { app ->
            val value = (app.label + " " + app.packageName).lowercase(Locale.ROOT)
            when {
                value.contains("wireguard") -> 0
                value.contains("proton") -> 1
                value.contains("amnezia") -> 2
                value.contains("openvpn") -> 3
                value.contains("warp") || value.contains("1.1.1.1") -> 4
                value.contains("windscribe") -> 5
                else -> 6
            }
        }
    }

    private fun openAiRandom() {
        val apps = installedApps.filter {
            val v = (it.label + " " + it.packageName).lowercase(Locale.ROOT)
            v.contains("chatgpt") || v.contains("openai") || v.contains("claude") || v.contains("anthropic")
        }.distinctBy { it.packageName }
        if (apps.isEmpty()) { respond("Не нашёл ChatGPT или Claude. Google вместо ИИ открывать не буду."); return }
        val app = apps.random()
        try { launchApp(app.packageName); respond("Открываю ИИ: " + app.label + ".") }
        catch (_: Exception) { respond("Не удалось открыть " + app.label + ".") }
    }

    private fun openChatGpt() {
        val app = installedApps.firstOrNull {
            val v = (it.label + " " + it.packageName).lowercase(Locale.ROOT)
            v.contains("chatgpt") || v.contains("openai") || v.contains("чатджпт")
        }
        if (app == null) respond("ChatGPT не найден среди установленных приложений.")
        else { launchApp(app.packageName); respond("Открываю ChatGPT.") }
    }

    private fun openClaude() {
        val app = installedApps.firstOrNull {
            val v = (it.label + " " + it.packageName).lowercase(Locale.ROOT)
            v.contains("claude") || v.contains("anthropic") || v.contains("клод")
        }
        if (app == null) respond("Claude не найден среди установленных приложений.")
        else { launchApp(app.packageName); respond("Открываю Claude.") }
    }

    private fun handleConversation(cmd: String): Boolean {
        return when {
            cmd in listOf("привет", "здравствуй", "здравствуй jarvis", "добрый день", "добрый вечер", "доброе утро", "ку") -> {
                respond("Привет. Я на связи. Можем поговорить или заняться делом."); true
            }
            cmd.contains("как дела") || cmd.contains("как ты") || cmd.contains("как настроение") -> {
                respond("Работаю штатно. У меня нет человеческого настроения, но я готов поддержать разговор или помочь с задачей."); true
            }
            cmd.contains("давай поговорим") || cmd.contains("поговори со мной") || cmd.contains("есть тема для разговора") -> {
                respond("Давай. Можем обсудить технологии, игры, фильмы, приложения или любую твою идею. О чём хочешь поговорить?"); true
            }
            cmd.contains("мне скучно") || cmd.contains("скучно") -> {
                respond("Могу предложить короткую загадку, необычный факт или придумать небольшую игру словами. Что выбираешь?"); true
            }
            cmd.contains("расскажи историю") || cmd.contains("придумай историю") -> {
                respond("Однажды маленький робот нашёл старый радиоприёмник. В нём не было батареек, но каждую ночь он ловил один и тот же сигнал: кто-то на далёкой станции просил не выключать свет. Робот решил, что это не помеха, а начало приключения."); true
            }
            cmd.contains("расскажи анекдот") || cmd.contains("шутку") -> {
                respond("Почему программист не любит природу? Там слишком много багов."); true
            }
            cmd.contains("загадай загадку") || cmd.contains("загадка") -> {
                respond("Загадка: чем больше из неё берёшь, тем больше она становится. Что это?"); true
            }
            cmd.contains("интересный факт") || cmd.contains("расскажи факт") -> {
                respond("У осьминога три сердца. Это проверяемый биологический факт, а не выдумка."); true
            }
            cmd.contains("кто ты") || cmd.contains("что ты умеешь") -> {
                respond("Я JARVIS — локальный помощник на Android. Могу запускать приложения, управлять воспроизведением и настройками, работать с заметками и командами. Для свободных ответов на любые вопросы полноценной языковой модели в этой сборке пока нет."); true
            }
            cmd.contains("что ты умеешь без интернета") -> {
                respond("Без интернета работают локальные команды, запуск приложений, музыка, громкость, фонарик, заметки и настройки. Для актуальных сведений из сети нужен интернет и отдельный поиск."); true
            }
            cmd.contains("ты человек") || cmd.contains("ты настоящий") -> {
                respond("Нет. Я программа на телефоне, а не человек. Могу вести простой диалог, но не обладаю сознанием или собственными чувствами."); true
            }
            cmd.contains("спасибо") || cmd.contains("благодар") -> { respond("Пожалуйста. Если понадобится продолжить — скажи."); true }
            cmd.contains("молодец") || cmd.contains("круто") -> { respond("Принято. Продолжаем."); true }
            cmd.contains("пока") || cmd.contains("до свидания") || cmd.contains("доброй ночи") -> {
                respond("До связи. JARVIS завершает диалог, но приложение остаётся доступным."); true
            }
            cmd.contains("повтори ответ") || cmd == "повтори" -> { respond(output.text.toString()); true }
            cmd.contains("не понял") || cmd.contains("ты не понял") -> {
                respond("Понял, попробую иначе. Скажи, что именно нужно сделать или объяснить."); true
            }
            else -> false
        }
    }

    private fun isCodeEngineeringRequest(cmd: String): Boolean {
        val direct = listOf(
            "напиши код", "создай код", "сгенерируй код", "исправь код",
            "напиши программу", "создай программу", "сделай программу",
            "write code", "generate code", "create code", "fix the code",
            "write a program", "create a program", "programming task"
        )
        return direct.any { cmd.contains(it) }
    }

    private fun detectCodeLanguage(cmd: String): String {
        return when {
            cmd.contains("python") || cmd.contains("питон") -> "Python"
            cmd.contains("javascript") || cmd.contains("js") -> "JavaScript"
            cmd.contains("typescript") || cmd.contains("ts") -> "TypeScript"
            cmd.contains("java") -> "Java"
            cmd.contains("c++") -> "C++"
            cmd.contains("c#") -> "C#"
            cmd.contains("rust") -> "Rust"
            cmd.contains("go ", ignoreCase = true) || cmd == "go" -> "Go"
            cmd.contains("kotlin") || cmd.contains("котлин") || cmd.contains("android") || cmd.contains("андроид") -> "Kotlin"
            else -> "Kotlin"
        }
    }

    private fun openVpn() {
        val fresh = findVpnCandidates()
        if (fresh.isEmpty()) {
            vpnCandidates = emptyList()
            vpnIndex = -1
            nextVpn()
            return
        }
        vpnCandidates = fresh.shuffled()
        vpnIndex = -1
        nextVpn()
    }

    private fun openAdGuardVpn() {
        val installed = packageManager.getLaunchIntentForPackage("com.adguard.vpn") != null
        if (!installed) {
            val candidate = installedApps.firstOrNull {
                val value = (it.label + " " + it.packageName).lowercase(Locale.ROOT)
                value.contains("adguard") && value.contains("vpn")
            }
            if (candidate != null) {
                launchApp(candidate.packageName)
                respond("Открыл AdGuard VPN. Если Android попросит разрешение на VPN-подключение, подтверди его в системном окне.")
            } else {
                respond("AdGuard VPN не найден среди установленных приложений. Я не буду подменять его другим VPN.")
            }
            return
        }
        try {
            launchApp("com.adguard.vpn")
            respond("Открыл AdGuard VPN. Если Android попросит разрешение на VPN-подключение, подтверди его в системном окне, а затем подключись в самом AdGuard VPN.")
        } catch (_: Exception) {
            respond("Не удалось открыть AdGuard VPN. Я не буду подменять его другим VPN.")
        }
    }

    private fun nextVpn() {
        if (vpnCandidates.isEmpty()) {
            vpnCandidates = findVpnCandidates().shuffled()
            vpnIndex = -1
        }
        if (vpnCandidates.isEmpty()) {
            respond("Не нашёл известный VPN-клиент среди запускаемых приложений. Открываю системные настройки VPN.")
            openSettings("android.settings.VPN_SETTINGS", "Выбери VPN-клиент в настройках Android.")
            return
        }
        // «Следующий VPN» — циклический перебор уже найденного и перемешанного списка.
        // После последнего клиента начинаем с первого, а не оставляем команду без действия.
        val nextIndex = (vpnIndex + 1) % vpnCandidates.size
        vpnIndex = nextIndex
        val candidate = vpnCandidates[vpnIndex]
        try {
            launchApp(candidate.packageName)
            respond("Открыл " + candidate.label + ". Ищу кнопку подключения...")
            root.postDelayed({
                val service = JarvisAccessibilityService.instance
                if (service != null && JarvisAccessibilityService.isServiceEnabled(this)) {
                    val clicked = service.clickByIntent("подключить connect включить vpn")
                    if (clicked) respond("Нажал кнопку подключения в " + candidate.label + ". Если Android покажет системное подтверждение VPN, его нужно подтвердить вручную.")
                    else respond("Открыл " + candidate.label + ", но кнопка подключения не найдена. Системное подтверждение VPN я не подменяю.")
                } else {
                    respond("Открыл " + candidate.label + ". Включи Accessibility, чтобы JARVIS мог нажать доступную кнопку подключения.")
                }
            }, 1200)
        } catch (_: Exception) {
            respond(candidate.label + " не удалось открыть. Перехожу к следующему варианту.")
            nextVpn()
        }
    }


    private fun hasInternetConnection(): Boolean {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = manager.activeNetwork ?: return false
        val caps = manager.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun findVkMusicApp(): AppEntry? {
        return installedApps.firstOrNull {
            val value = (it.label + " " + it.packageName).lowercase(Locale.ROOT)
            value.contains("vk") && (value.contains("music") || value.contains("музык"))
        }
    }

    private fun isYouTubeMusicApp(app: AppEntry): Boolean {
        val value = (app.label + " " + app.packageName).lowercase(Locale.ROOT)
        return value.contains("youtube music") || value.contains("ютуб музыка") ||
            app.packageName == "com.google.android.apps.youtube.music"
    }

    private fun isLocalMusicApp(app: AppEntry): Boolean {
        val value = (app.label + " " + app.packageName).lowercase(Locale.ROOT)
        val excluded = listOf("vk", "vkontakte", "youtube", "spotify", "deezer", "soundcloud",
            "yandexmusic", "яндексмузык", "telegram")
        if (excluded.any { value.contains(it) }) return false
        return value.contains("музык") || value.contains("music") || value.contains("плеер") ||
            value.contains("player") || app.packageName == "com.miui.player" ||
            app.packageName == "com.android.music"
    }

    private fun openRequestedMusicApp(kind: String) {
        val candidates = when (kind) {
            "youtube" -> installedApps.filter { isYouTubeMusicApp(it) }
            else -> installedApps.filter { isLocalMusicApp(it) }
                .sortedByDescending { app ->
                    when (app.packageName) {
                        "com.miui.player" -> 100
                        "com.android.music" -> 95
                        else -> if (app.label.equals("Музыка", true) || app.label.equals("Music", true)) 90 else 50
                    }
                }
        }
        if (candidates.isEmpty()) {
            respond(if (kind == "youtube") {
                "YouTube Music не найден среди установленных приложений. VK Музыку вместо него открывать не буду."
            } else {
                "Не нашёл отдельное приложение «Музыка» или локальный музыкальный плеер. VK Музыку вместо него открывать не буду."
            })
            return
        }
        if (candidates.size == 1) {
            val app = candidates.first()
            try {
                launchApp(app.packageName)
                respond("Открываю ${app.label}.")
            } catch (_: Exception) { respond("Не удалось открыть ${app.label}.") }
            return
        }
        val choices = candidates.take(8)
        AlertDialog.Builder(this)
            .setTitle(if (kind == "youtube") "Выбери YouTube Music" else "Какой музыкальный плеер открыть?")
            .setItems(choices.map { it.label }.toTypedArray()) { _, which ->
                val app = choices[which]
                try {
                    launchApp(app.packageName)
                    respond("Открываю ${app.label}.")
                } catch (_: Exception) { respond("Не удалось открыть ${app.label}.") }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun openVkMusicExplicit() {
        val app = findVkMusicApp()
        if (app != null) {
            try {
                launchApp(app.packageName)
                respond("Открыл VK Музыку. Самостоятельно выбирать и запускать случайный старый трек не буду — назови песню.")
            } catch (_: Exception) { respond("Не удалось открыть VK Музыку.") }
        } else {
            respond("Приложение VK Музыка не найдено.")
        }
    }

    private fun openRequestedMusicCommand(raw: String) {
        val q = raw.lowercase(Locale.ROOT)
            .replace("включи музыку", "")
            .replace("включи песню", "")
            .replace("включи трек", "")
            .replace("найди песню", "")
            .replace("найди трек", "")
            .trim()
        if (q.isBlank()) openMusicSmart()
        else if (hasInternetConnection()) openVkMusicSearch(q)
        else respond("Без интернета не могу найти новый трек по названию. Могу открыть локальную музыку.")
    }

    private fun openVkMusicSearch(query: String) {
        val app = findVkMusicApp()
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://vk.com/audio?q=" + Uri.encode(query)))
            startActivity(intent)
            respond("Открываю поиск VK Музыки: " + query + ".")
        } catch (_: Exception) {
            if (app != null) {
                try { launchApp(app.packageName); respond("Открыл VK Музыку. Найди трек: " + query + ".") }
                catch (_: Exception) { respond("Не удалось открыть VK Музыку.") }
            } else respond("Не удалось открыть поиск музыки.")
        }
    }

    private fun openMusicSmart() {
        respond("Какую именно песню включить? Назови исполнителя или название. Я не буду выдавать старое приостановленное воспроизведение за новый трек.")
    }

    private fun openYoutubeRecommendations() {
        try {
            val launch = packageManager.getLaunchIntentForPackage("com.google.android.youtube")
            if (launch != null) {
                startActivity(launch)
                respond("Открыл YouTube. Ищу доступное видео в текущих рекомендациях...")
                root.postDelayed({
                    val service = JarvisAccessibilityService.instance
                    if (service != null && JarvisAccessibilityService.isServiceEnabled(this)) {
                        val ok = service.clickByIntent("видео из рекомендаций")
                        if (ok) respond("Нашёл видео в рекомендациях и нажал его.")
                        else respond("YouTube открылся, но подходящий элемент видео не найден. Я не буду притворяться, что запустил ролик.")
                    } else {
                        respond("YouTube открыт. Для автоматического нажатия включи JARVIS в специальных возможностях.")
                    }
                }, 1400)
            } else {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/")))
                respond("Открыл YouTube в браузере. Автоматически выбрать видео из персональных рекомендаций здесь нельзя.")
            }
        } catch (_: Exception) { respond("Не удалось открыть YouTube. Видео не запускалось.") }
    }

    private fun openVkVideoRecommendations() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://vk.com/video")))
            respond("Открыл раздел VK Видео. Персональные рекомендации и автозапуск конкретного ролика недоступны без авторизованной интеграции VK.")
        } catch (_: Exception) { respond("Не удалось открыть VK Видео. Ролик не запускался.") }
    }

    private fun openLocalMusicPlayer() {
        openRequestedMusicApp("local")
    }

    private fun openCategoryApp(keywords: List<String>) {
        val app = installedApps.firstOrNull { entry ->
            val label = entry.label.lowercase(Locale.getDefault())
            keywords.any { label.contains(it) }
        }
        if (app == null) respond("Не нашёл подходящее приложение в установленном списке.")
        else {
            launchApp(app.packageName)
            respond("Открываю ${app.label}.")
        }
    }

    private fun normalizeAppQuery(value: String): String {
        var cleaned = value.lowercase(Locale.ROOT)
            .replace(Regex("^(приложение|программу|программа|app)\\s+"), "")
            .replace(Regex("[^\\p{L}\\p{N}]"), "")
        val aliases = mapOf(
            "ютуб" to "youtube", "ютуп" to "youtube", "ютюб" to "youtube", "ютубе" to "youtube",
            "yutub" to "youtube", "yutube" to "youtube", "youtub" to "youtube",
            "телега" to "telegram", "телеграм" to "telegram", "телеграмм" to "telegram",
            "ватсап" to "whatsapp", "вотсап" to "whatsapp", "вацап" to "whatsapp",
            "вконтакте" to "vk", "вк" to "vk", "тикток" to "tiktok",
            "инста" to "instagram", "инстаграм" to "instagram",
            "фкей" to "fkey", "эфкей" to "fkey", "фкейприложение" to "fkey",
            "дискорд" to "discord", "стим" to "steam", "эпик" to "epicgames",
            "яндекс" to "yandex", "хром" to "chrome",
            "чатджпт" to "chatgpt", "чатжпт" to "chatgpt", "джпт" to "chatgpt", "жпт" to "chatgpt",
            "клод" to "claude", "антропик" to "claude",
            "ии" to "ai", "айи" to "ai", "ай" to "ai"
        )
        cleaned = aliases[cleaned] ?: cleaned
        return cleaned
    }

    private fun editDistance(a: String, b: String): Int {
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var previous = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            val current = IntArray(b.length + 1)
            current[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                current[j + 1] = minOf(current[j] + 1, previous[j + 1] + 1, previous[j] + cost)
            }
            previous = current
        }
        return previous[b.length]
    }

    private fun findApp(query: String): AppEntry? {
        val q = normalizeAppQuery(query)
        if (q.length < 2) return null

        val aliases = mapOf(
            "ютуб" to listOf("youtube", "ютуб"),
            "youtube" to listOf("youtube", "ютуб"),
            "вк" to listOf("vk", "вконтакте", "вк"),
            "вконтакте" to listOf("vk", "вконтакте", "вк"),
            "браузер" to listOf("browser", "браузер", "chrome", "firefox", "яндекс"),
            "интернет" to listOf("browser", "chrome", "firefox", "яндекс"),
            "видео" to listOf("video", "видео", "player", "плеер"),
            "галерея" to listOf("gallery", "галере", "фото", "photos"),
            "фото" to listOf("gallery", "галере", "фото", "photos"),
            "карты" to listOf("maps", "карты", "навига"),
            "навигатор" to listOf("maps", "карты", "навига"),
            "калькулятор" to listOf("calculator", "калькулятор"),
            "файлы" to listOf("files", "файлы", "проводник", "filemanager"),
            "chatgpt" to listOf("chatgpt", "openai", "чат", "джпт"),
            "claude" to listOf("claude", "anthropic", "клод"),
            "ai" to listOf("chatgpt", "claude", "openai", "anthropic", "ии")
        )
        val expanded = (listOf(q) + (aliases[q] ?: emptyList())).distinct()

        val ranked = installedApps.map { app ->
            val label = normalizeAppQuery(app.label)
            val pkg = normalizeAppQuery(app.packageName)
            val pkgShort = normalizeAppQuery(app.packageName.substringAfterLast('.'))
            val candidates = listOf(label, pkgShort, pkg).filter { it.isNotBlank() }

            val score = expanded.maxOfOrNull { term ->
                candidates.maxOfOrNull { candidate ->
                    when {
                        candidate == term -> 140
                        candidate.startsWith(term) -> 115
                        candidate.contains(term) -> 95
                        term.length >= 4 && term.contains(candidate) -> 80
                        else -> {
                            val distance = editDistance(term, candidate)
                            val allowed = when {
                                term.length >= 9 -> 2
                                term.length >= 6 -> 1
                                else -> 0
                            }
                            if (distance <= allowed) 65 - distance * 10 else 0
                        }
                    }
                } ?: 0
            } ?: 0
            app to score
        }.filter { it.second > 0 }.sortedByDescending { it.second }

        if (ranked.isEmpty()) return null
        if (ranked.size > 1 && ranked[0].second == ranked[1].second) return null
        return ranked.first().first
    }

    private fun launchApp(packageName: String) {
        lastApp = packageName
        val launch = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setPackage(packageName)
            }
        if (launch.resolveActivity(packageManager) == null) {
            throw ActivityNotFoundException("У приложения нет доступной запускаемой Activity")
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        startActivity(launch)
    }

    private fun openAppSettings() {
        try {
            val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", packageName, null))
            startActivity(intent)
            respond("Открыл настройки Jarvis. Здесь можно посмотреть и изменить выданные разрешения.")
        } catch (_: Exception) {
            respond("Не удалось открыть настройки разрешений Jarvis.")
        }
    }

    private fun enableBluetooth() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.BLUETOOTH_CONNECT), 88)
            respond("Android попросил разрешение Bluetooth. Выдай его, затем JARVIS повторит включение.")
            return
        }
        try {
            val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
            if (adapter == null) { respond("На телефоне нет Bluetooth.") ; return }
            if (adapter.isEnabled) { respond("Bluetooth уже включён.") ; return }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE))
                respond("Android показал запрос на включение Bluetooth. Подтверди его.")
            } else {
                @Suppress("DEPRECATION")
                startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE))
                respond("Запросил включение Bluetooth.")
            }
        } catch (_: SecurityException) {
            respond("Android не дал JARVIS доступ к Bluetooth. Разрешение можно выдать в настройках приложения.")
        } catch (_: Exception) {
            respond("Не удалось запросить включение Bluetooth.")
        }
    }

    private fun openSettings(action: String, message: String) {
        try { startActivity(Intent(action)); respond(message) }
        catch (_: Exception) { respond("Эти настройки недоступны на данной версии Android.") }
    }

    private fun copyToClipboard(value: String) {
        if (value.isBlank()) { respond("Укажи текст после команды «скопируй»."); return }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("JARVIS", value))
        respond("Текст скопирован в буфер обмена.")
    }

    private fun shareText(value: String) {
        if (value.isBlank()) { respond("Укажи текст, которым нужно поделиться."); return }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, value)
        }
        startActivity(Intent.createChooser(send, "Поделиться через"))
        respond("Открыл системное меню отправки. Выбери приложение и получателя.")
    }

    private fun openDialer(value: String) {
        val number = value.trim()
        if (number.isBlank()) { respond("Укажи номер телефона."); return }
        startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number.replace(" ", ""), null)))
        respond("Открыл номеронабиратель. Вызов не выполняется автоматически.")
    }

    private fun composeSms(value: String) {
        val parts = Regex("\\s+").split(value.trim(), limit = 2)
        if (parts.size < 2 || parts[0].isBlank() || parts[1].isBlank()) {
            respond("Формат: напиши смс +79990000000 текст сообщения.")
            return
        }
        val intent = Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", parts[0], null)).apply {
            putExtra("sms_body", parts[1])
        }
        startActivity(intent)
        respond("Открыл приложение сообщений с подготовленным текстом. Само сообщение не отправлено.")
    }

    private fun openMap(destination: String) {
        val place = destination.trim()
        if (place.isBlank()) { respond("Укажи место назначения."); return }
        val uri = Uri.parse("geo:0,0?q=" + Uri.encode(place))
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
            respond("Открываю карту для поиска: $place")
        } catch (_: Exception) {
            openWeb("карта маршрут $place")
        }
    }

    private fun isSimpleMath(cmd: String): Boolean {
        val value = cmd.replace("сколько будет", "").replace("посчитай", "").replace("вычисли", "").replace("реши", "").replace("=", "").replace(",", ".").trim()
        return Regex("""^[-+]?\d+(?:\.\d+)?(?:\s*[+\-*/xх]\s*[-+]?\d+(?:\.\d+)?)+$""").matches(value)
    }

    private fun evaluateSimpleMath(cmd: String): String {
        val value = cmd.replace("сколько будет", "").replace("посчитай", "").replace("вычисли", "").replace("реши", "").replace("=", "").replace(",", ".").replace("x", "*", true).replace("х", "*").trim()
        val tokens = Regex("""[-+*/]|\d+(?:\.\d+)?""").findAll(value).map { it.value }.toList()
        if (tokens.isEmpty()) return "не удалось посчитать"
        var result = tokens[0].toDouble()
        var j = 1
        while (j + 1 < tokens.size) {
            val number = tokens[j + 1].toDouble()
            result = when (tokens[j]) { "+" -> result + number; "-" -> result - number; "*" -> result * number; "/" -> if (number != 0.0) result / number else return "деление на ноль невозможно"; else -> return "не удалось посчитать" }
            j += 2
        }
        return if (result % 1.0 == 0.0) result.toLong().toString() else String.format(Locale.US, "%.6f", result).trimEnd('0').trimEnd('.')
    }

    private fun openBuiltInBrowser(query: String) {
        try {
            startActivity(Intent(this, BrowserActivity::class.java).apply {
                putExtra(BrowserActivity.EXTRA_QUERY, query)
            })
            respond(if (query.isBlank()) "Открываю встроенный браузер JARVIS." else "Ищу во встроенном браузере: $query")
        } catch (_: Exception) {
            val target = if (query.isBlank()) "https://duckduckgo.com/" else
                "https://duckduckgo.com/?q=" + Uri.encode(query)
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
                respond("Встроенный браузер недоступен. Открыл системный браузер.")
            } catch (_: Exception) {
                respond("На телефоне не найдено приложение для открытия веб-страниц.")
            }
        }
    }

    private fun openTelegramChat(target: String) {
        val clean = target.trim().removePrefix("@")
        if (clean.isBlank()) {
            respond("Скажи имя пользователя Telegram после команды, например «открой чат телеграм @имя».")
            return
        }
        val uri = Uri.parse("tg://resolve?domain=" + Uri.encode(clean))
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
            respond("Открываю чат Telegram: @" + clean + ".")
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/" + Uri.encode(clean))))
                respond("Открываю Telegram через ссылку на @" + clean + ".")
            } catch (_: Exception) {
                respond("Не удалось открыть чат Telegram.")
            }
        }
    }

    private fun openMaxChatSearch(target: String) {
        val app = installedApps.firstOrNull {
            val v = (it.label + " " + it.packageName).lowercase(Locale.ROOT)
            v.contains("max") || v.contains("макс")
        }
        if (app == null) {
            respond("MAX не найден среди установленных приложений.")
            return
        }
        launchApp(app.packageName)
        if (target.isBlank()) respond("Открыл MAX. Для конкретного чата приложение не предоставляет мне проверенный системный deep-link.")
        else respond("Открыл MAX. Поиск чата «" + target + "» нужно завершить внутри MAX: у меня нет проверенного официального deep-link для произвольного чата.")
    }

    private fun openWeb(query: String) {
        rememberSearch(query, "web")
        openBuiltInBrowser(query)
    }

    private fun isLikelyInformationRequest(raw: String): Boolean {
        val q = raw.trim().lowercase(Locale.ROOT).replace('ё', 'е')
        if (q.isBlank()) return false
        if (q.endsWith("?") || q.endsWith("？")) return true
        val prefixes = listOf(
            "кто ", "кто такой ", "кто такая ", "что ", "что такое ", "что значит ",
            "какой ", "какая ", "какое ", "какие ", "почему ", "зачем ", "как ",
            "когда ", "где ", "сколько ", "чем ", "для чего ",
            "who ", "what ", "why ", "how ", "when ", "where ", "which ", "how much ", "how many "
        )
        return prefixes.any { q.startsWith(it) }
    }

    private fun answerInformationFromWeb(raw: String): Boolean {
        val query = raw.trim()
        if (!isLikelyInformationRequest(query) || !hasInternetConnection()) return false
        output.text = "WEB CORE\nИщу проверяемую информацию..."
        webInfoService.lookup(query) { result ->
            runOnUiThread {
                result.onSuccess { items ->
                    val best = items.firstOrNull()
                    if (best == null) {
                        output.text = "WEB CORE\nНе найдено подходящих источников."
                        say("Подходящих источников не найдено.")
                        return@onSuccess
                    }
                    val answer = buildString {
                        append(best.text.trim())
                        val extra = items.drop(1).take(2)
                        if (extra.isNotEmpty()) {
                            append("\n\nДополнительные источники:\n")
                            extra.forEach { append("• ").append(it.title).append(" — ").append(it.source).append("\n") }
                        }
                    }.trim()
                    lastTopic = query
                    lastSearchQuery = query
                    lastIntent = "web_answer"
                    output.text = answer
                    chats.add(activeChatId, "assistant", answer.take(30000))
                    say(best.text.take(500))
                }.onFailure { error ->
                    output.text = "WEB CORE\nНе удалось получить ответ из веб-источников: " +
                        (error.message ?: "неизвестная ошибка")
                    say("Не удалось получить ответ из веб-источников.")
                }
            }
        }
        return true
    }

    private fun openWebsiteOrSearch(rawTarget: String) {
        val target = rawTarget.trim().trimEnd('.', ',', '!', '?')
        if (target.isBlank()) { respond("Укажи название или адрес сайта."); return }
        val siteAliases = mapOf(
            "ютуб" to "https://www.youtube.com/",
            "youtube" to "https://www.youtube.com/",
            "гугл" to "https://www.google.com/",
            "google" to "https://www.google.com/",
            "вк" to "https://vk.com/",
            "вконтакте" to "https://vk.com/",
            "яндекс" to "https://ya.ru/",
            "yandex" to "https://ya.ru/",
            "википедия" to "https://ru.wikipedia.org/",
            "wikipedia" to "https://www.wikipedia.org/",
            "гитхаб" to "https://github.com/",
            "github" to "https://github.com/",
            "почта гугл" to "https://mail.google.com/",
            "gmail" to "https://mail.google.com/"
        )
        val aliasUrl = siteAliases[target.lowercase(Locale.ROOT)]
        val hasDomain = Regex("(?i)^(https?://)?([a-z0-9-]+\\.)+[a-z]{2,}(/.*)?$").matches(target)
        if (aliasUrl == null && !hasDomain) {
            val directUrl = "https://" + target.removePrefix("https://").removePrefix("http://")
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(directUrl)))
                respond("Пробую открыть сайт напрямую: $target.")
            } catch (_: Exception) {
                respond("Не смог определить адрес сайта «$target». Если хочешь поиск, скажи «найди $target».")
            }
            return
        }
        val url = aliasUrl ?: if (target.startsWith("http://", true) || target.startsWith("https://", true)) target else "https://$target"
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            respond("Открываю сайт: $target.")
        } catch (_: Exception) {
            respond("Не удалось открыть сайт напрямую. Если хочешь поиск, скажи «найди $target».")
        }
    }

    private fun extractMediaQuery(cmd: String, markers: List<String>): String {
        var value = cmd
        markers.forEach { marker -> value = value.replace(marker, " ") }
        value = value.replace(Regex("\\b(в|на)\\s+(ютубе|youtube|вк|vk)\\b"), " ")
        value = value.replace(Regex("\\s+"), " ").trim()
        return value
    }

    private fun openVkVideoSearch(query: String) {
        val safeQuery = query.trim()
        val url = if (safeQuery.isBlank()) "https://vk.com/video" else "https://vk.com/video?q=" + Uri.encode(safeQuery)
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            respond(if (safeQuery.isBlank()) "Открываю VK Видео." else "Открываю VK Видео по запросу: $safeQuery.")
        } catch (_: Exception) {
            respond("Не удалось открыть VK Видео.")
        }
    }

    private fun openYoutubeSearch(query: String) {
        val safeQuery = query.trim()
        if (safeQuery.isNotBlank()) {
            lastYoutubeQuery = safeQuery
            lastSearchQuery = safeQuery
            lastTopic = safeQuery
            lastIntent = "youtube_search"
        }
        if (safeQuery.isBlank()) {
            try {
                startActivity(packageManager.getLaunchIntentForPackage("com.google.android.youtube") ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/")))
                respond("Открываю YouTube.")
            } catch (_: Exception) { openWeb("YouTube") }
            return
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(safeQuery)))
        intent.setPackage("com.google.android.youtube")
        try {
            startActivity(intent)
            respond("Открыл поиск YouTube по запросу «$safeQuery». Ищу первый доступный результат...")
            root.postDelayed({
                val service = JarvisAccessibilityService.instance
                if (service != null && JarvisAccessibilityService.isServiceEnabled(this)) {
                    val ok = service.clickByIntent("видео результат поиска")
                    if (ok) respond("Нашёл результат и нажал его.")
                    else respond("Результат открыт, но подходящее видео не найдено. Ничего не выдумываю.")
                } else {
                    respond("Поиск открыт. Для автоматического запуска результата включи JARVIS в специальных возможностях.")
                }
            }, 1800)
        } catch (_: Exception) {
            intent.setPackage(null)
            try {
                startActivity(intent)
                respond("Открываю результаты YouTube для запроса: $safeQuery.")
            } catch (_: Exception) { openWeb("YouTube $safeQuery") }
        }
    }

    private fun isYouTubeApp(app: AppEntry): Boolean {
        val value = (app.label + " " + app.packageName).lowercase(Locale.ROOT)
        return value.contains("youtube") || value.contains("ютуб") || app.packageName == "com.google.android.youtube"
    }

    private fun toggleSpeechLanguage() {
        speechLocale = if (speechLocale == "ru-RU") "en-US" else "ru-RU"
        prefs.edit().putString("speech_locale", speechLocale).apply()
        languageButton.text = if (speechLocale == "ru-RU") "RU" else "EN"
        respond(if (speechLocale == "ru-RU") "Распознавание речи переключено на русский."
            else "Speech recognition switched to English.")
    }

    private fun startVoice() {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 89)
            respond("Для голосовой команды нужен доступ к микрофону. Android покажет системный запрос; без разрешения я не начинаю запись.")
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, speechLocale)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Скажите команду")
        }
        try { startActivityForResult(intent, 41) }
        catch (_: ActivityNotFoundException) { respond("На телефоне нет доступного сервиса распознавания речи.") }
    }

    @Deprecated("Deprecated by Android; retained for broad device compatibility")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 77 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            val turnOff = pendingTorchOff
            pendingTorchOff = false
            toggleTorch(turnOff)
        }
        else if (requestCode == 77) respond("Разрешение не выдано. Состояние фонарика не изменено.")
        else if (requestCode == 53 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) enableOverlay()
        else if (requestCode == 88 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) enableBluetooth()
        else if (requestCode == 53) respond("Без уведомления плавающий режим не запущен. Разрешение можно выдать в настройках JARVIS.")
        else if (requestCode == 88) respond("Разрешение Bluetooth не выдано. Я не включал Bluetooth без разрешения.")
        else if (requestCode == 89 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startVoice()
        else if (requestCode == 89) respond("Доступ к микрофону не выдан. Голосовая команда не запущена.")
    }

    @Deprecated("Deprecated by Android; retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 41 && resultCode == Activity.RESULT_OK) {
            val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!spoken.isNullOrBlank()) { input.setText(spoken); runCommand(spoken) }
        } else if (requestCode == 52) {
            if (Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(this)) enableOverlay()
            else respond("Разрешение на показ поверх окон не выдано. Плавающая кнопка не включена.")
        } else if (requestCode == 43 && resultCode == Activity.RESULT_OK) {
            val uri = data?.data
            if (uri != null) analyzePhoto(uri) else respond("Фотография не выбрана.")
        } else if (requestCode == 44 && resultCode == Activity.RESULT_OK) {
            val uri = data?.data
            if (uri != null) {
                val name = uri.lastPathSegment?.substringAfterLast('/') ?: "аудиофайл"
                localMusic.play(uri, name).onSuccess { respond("Включил скачанную музыку: $it.") }
                    .onFailure { e -> respond("Файл выбран, но воспроизведение не удалось: " + (e.localizedMessage ?: "неподдерживаемый аудиоформат")) }
            } else respond("Аудиофайл не выбран.")
        } else if (requestCode == 42 && resultCode == Activity.RESULT_OK) {
            val uri = data?.data
            if (uri != null) {
                val name = uri.lastPathSegment ?: "выбранный файл"
                respond("Файл выбран: $name. Открываю системным приложением.")
                try { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, contentResolver.getType(uri) ?: "*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                catch (_: Exception) { respond("Файл выбран, но приложения для его открытия нет.") }
            }
        }
    }

    private fun selectPhotoForAnalysis() {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, 43)
            respond("Выбери фотографию. Я локально распознаю основные объекты на ней.")
        } catch (_: Exception) {
            respond("Не удалось открыть выбор фотографии.")
        }
    }

    private fun analyzePhoto(uri: Uri) {
        try {
            val image = InputImage.fromFilePath(this, uri)
            val labeler = ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS)
            respond("Анализирую фотографию на устройстве...")
            labeler.process(image)
                .addOnSuccessListener { labels ->
                    labeler.close()
                    if (labels.isEmpty()) {
                        respond("Не удалось уверенно распознать объекты на фотографии.")
                    } else {
                        val top = labels.sortedByDescending { it.confidence }.take(8)
                        val result = top.joinToString(", ") { it.text + " (" + (it.confidence * 100).toInt() + "%)" }
                        output.text = "АНАЛИЗ ФОТО\n$result"
                        say("На фотографии распознано: " + top.take(4).joinToString(", ") { it.text })
                    }
                }
                .addOnFailureListener {
                    labeler.close()
                    respond("Анализ фотографии не удался: " + (it.localizedMessage ?: "ошибка модели"))
                }
        } catch (e: Exception) {
            respond("Не удалось прочитать фотографию: " + (e.localizedMessage ?: "ошибка файла"))
        }
    }

    private fun openCamera() {
        try {
            startActivity(Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
            respond("Открываю камеру.")
        } catch (_: Exception) {
            respond("Не удалось открыть камеру.")
        }
    }

    private fun openGallery() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                type = "image/*"
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            })
            respond("Открываю галерею.")
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_PICK).apply { type = "image/*" })
                respond("Открываю выбор фотографий.")
            } catch (_: Exception) { respond("Не удалось открыть галерею.") }
        }
    }

    private fun openDownloads() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse("content://downloads/public_downloads"), "*/*")
            })
            respond("Открываю загрузки.")
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "*/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                })
                respond("Открываю выбор файлов.")
            } catch (_: Exception) { respond("Не удалось открыть загрузки.") }
        }
    }

    private fun openNotificationSettings() {
        openSettings(
            android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS,
            "Открываю настройки уведомлений JARVIS."
        )
    }

    private fun openBatterySettings() {
        openSettings(
            android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS,
            "Открываю настройки энергосбережения."
        )
    }

    private fun openDisplaySettings() {
        openSettings(
            android.provider.Settings.ACTION_DISPLAY_SETTINGS,
            "Открываю настройки экрана и яркости."
        )
    }

    private fun openDateTimeSettings() {
        openSettings(
            android.provider.Settings.ACTION_DATE_SETTINGS,
            "Открываю настройки даты и времени."
        )
    }

    private fun openLanguageSettings() {
        val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1)
            android.provider.Settings.ACTION_LOCALE_SETTINGS
        else
            android.provider.Settings.ACTION_SETTINGS
        openSettings(action, "Открываю настройки языка системы.")
    }

    private fun openDefaultAppsSettings() {
        val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N)
            android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS
        else
            android.provider.Settings.ACTION_SETTINGS
        openSettings(action, "Открываю приложения по умолчанию.")
    }

    private fun openDoNotDisturbSettings() {
        openSettings(
            android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS,
            "Открываю настройки режима «Не беспокоить»."
        )
    }

    private fun helpText() = "Я умею: анализировать выбранные фотографии локальной моделью; показывать таблицу Менделеева и сведения об элементах; считать выражения со скобками, степенями и процентами и решать простые линейные уравнения; запускать установленные приложения; показывать иконки; управлять громкостью и воспроизведением; включать фонарик; проверять заряд, сведения об устройстве, свободное место и тип сети; копировать и отправлять текст через системное меню; открывать номеронабиратель и создавать черновик SMS без автоматической отправки; искать места на карте; открывать Wi-Fi, Bluetooth, VPN, экранные настройки, местоположение, специальные возможности, хранилище, режим Не беспокоить, файлы и календарь; создавать таймеры и будильники через системные часы; сохранять и удалять заметки с подтверждением; просматривать и удалять пользовательские команды; запоминать псевдонимы команд; выполнять простые цепочки действий через слово «потом»; искать в интернете; принимать голосовые команды. Работаю локально без API-ключей. Можно включить плавающую кнопку JARVIS и открыть компактное окно двойным нажатием по ней; для этого нужно разрешение «Поверх других окон». Скажи «выключи плавающее окно», чтобы убрать кнопку. Также умею быстро открывать камеру, галерею и загрузки, настройки уведомлений, энергосбережения, экрана, даты и времени, языка, приложений по умолчанию и режима «Не беспокоить». Есть краткосрочный контекст диалога и разбор естественных команд. Полноценного свободного рассуждения уровня большой языковой модели пока нет: я не буду выдавать набор правил за настоящую нейросеть."

    private fun respond(message: String) {
        if (::chats.isInitialized && message.isNotBlank()) chats.add(activeChatId, "assistant", message)
        output.text = message
        say(message)
    }

    private fun say(message: String) {
        if (!::tts.isInitialized || message.isBlank()) return
        val latin = message.count { it in 'a'..'z' || it in 'A'..'Z' }
        val cyrillic = message.count { it in 'а'..'я' || it in 'А'..'Я' || it == 'ё' || it == 'Ё' }
        val preferred = if (latin > cyrillic) Locale.ENGLISH else Locale("ru", "RU")
        val candidates = listOf(preferred, Locale("ru", "RU"), Locale.getDefault(), Locale.ENGLISH).distinct()
        for (locale in candidates) {
            val status = tts.setLanguage(locale)
            if (status != TextToSpeech.LANG_MISSING_DATA && status != TextToSpeech.LANG_NOT_SUPPORTED) {
                applySelectedVoice()
                tts.speak(message, TextToSpeech.QUEUE_FLUSH, null, "jarvis_reply")
                ttsReady = true
                return
            }
        }
        ttsReady = false
    }

    private fun applySelectedVoice() {
        if (!::tts.isInitialized || voiceOptions.isEmpty()) return
        val option = voiceOptions[selectedVoiceIndex.coerceIn(0, voiceOptions.lastIndex)]
        val selected = option.voiceName?.let { name -> tts.voices?.firstOrNull { it.name == name } }
        if (selected != null) tts.voice = selected
        tts.setPitch(option.pitch)
        tts.setSpeechRate(option.rate)
    }

    private fun showMusicCustomization() {
        val colors = listOf(
            "Бирюзовый" to Color.rgb(67, 229, 208),
            "Синий" to Color.rgb(75, 160, 255),
            "Фиолетовый" to Color.rgb(174, 112, 255),
            "Янтарный" to Color.rgb(255, 183, 77),
            "Белый" to Color.WHITE
        )
        val speedLabels = arrayOf("Медленно", "Обычно", "Быстро")
        val currentColor = prefs.getInt("music_effect_color", colors[0].second)
        val currentColorIndex = colors.indexOfFirst { it.second == currentColor }.coerceAtLeast(0)
        val currentSpeed = prefs.getInt("music_effect_speed", 1).coerceIn(0, 2)
        val enabled = prefs.getBoolean("music_effect_enabled", true)

        val options = arrayOf(
            if (enabled) "✓ Музыкальная рамка включена" else "Музыкальная рамка выключена",
            "Цвет: ${colors[currentColorIndex].first}",
            "Скорость: ${speedLabels[currentSpeed]}"
        )
        AlertDialog.Builder(this)
            .setTitle("Оформление музыкального режима")
            .setItems(options) { dialog, which ->
                when (which) {
                    0 -> {
                        prefs.edit().putBoolean("music_effect_enabled", !enabled).apply()
                        refreshMusicEffect()
                        respond(if (enabled) "Музыкальная рамка выключена." else "Музыкальная рамка включена.")
                    }
                    1 -> AlertDialog.Builder(this)
                        .setTitle("Цвет музыкальной рамки")
                        .setSingleChoiceItems(colors.map { it.first }.toTypedArray(), currentColorIndex) { colorDialog, index ->
                            prefs.edit().putInt("music_effect_color", colors[index].second).apply()
                            refreshMusicEffect()
                            colorDialog.dismiss()
                            respond("Цвет музыкального эффекта изменён.")
                        }
                        .setNegativeButton("Отмена", null)
                        .show()
                    2 -> AlertDialog.Builder(this)
                        .setTitle("Скорость анимации")
                        .setSingleChoiceItems(speedLabels, currentSpeed) { speedDialog, index ->
                            prefs.edit().putInt("music_effect_speed", index).apply()
                            refreshMusicEffect()
                            speedDialog.dismiss()
                            respond("Скорость музыкальной анимации изменена.")
                        }
                        .setNegativeButton("Отмена", null)
                        .show()
                }
                dialog.dismiss()
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun refreshMusicEffect() {
        if (OverlayService.isRunning) {
            try { startService(Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_REFRESH_MUSIC_STYLE)) }
            catch (_: Exception) { }
        }
    }

    private fun showVoicePicker() {
        if (voiceOptions.isEmpty()) {
            respond("Движок синтеза речи пока не предоставил список русских голосов. Проверь настройки преобразования текста в речь Android.")
            return
        }
        val labels = voiceOptions.mapIndexed { index, option ->
            (if (index == selectedVoiceIndex) "✓ " else "") + option.title
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Голос JARVIS")
            .setSingleChoiceItems(labels, selectedVoiceIndex) { dialog, which ->
                selectedVoiceIndex = which
                prefs.edit().putInt("tts_voice_index", which)
                    .putString("tts_voice_name", voiceOptions[which].voiceName).apply()
                applySelectedVoice()
                dialog.dismiss()
                respond("Выбран голос: ${voiceOptions[which].title}.")
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private class InternetOrbView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) * .34f
            paint.style = Paint.Style.FILL
            paint.shader = RadialGradient(cx, cy, r * 1.55f,
                intArrayOf(0x553DDCC8, 0x223DDCC8, Color.TRANSPARENT),
                floatArrayOf(0f, .58f, 1f), Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, r * 1.55f, paint)
            paint.shader = RadialGradient(cx - r * .32f, cy - r * .38f, r * 1.55f,
                intArrayOf(Color.WHITE, Color.rgb(141, 245, 228), Color.rgb(35, 125, 145), Color.rgb(7, 24, 39)),
                floatArrayOf(0f, .16f, .58f, 1f), Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, r, paint)
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = r * .035f
            paint.color = 0xAA9AF7EA.toInt()
            canvas.drawOval(cx-r*.82f, cy-r*.29f, cx+r*.82f, cy+r*.29f, paint)
            canvas.drawOval(cx-r*.46f, cy-r, cx+r*.46f, cy+r, paint)
            paint.color = 0x6674DCCF
            canvas.drawOval(cx-r*.94f, cy-r*.56f, cx+r*.94f, cy+r*.56f, paint)
            paint.strokeWidth = r * .055f
            paint.color = Color.rgb(83, 215, 194)
            canvas.drawOval(cx-r*1.20f, cy-r*.42f, cx+r*1.20f, cy+r*.42f, paint)
            paint.color = 0xAA4AB8C5.toInt()
            canvas.drawOval(cx-r*1.10f, cy-r*.34f, cx+r*1.10f, cy+r*.34f, paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            canvas.drawCircle(cx+r*1.18f, cy-r*.10f, r*.085f, paint)
            paint.color = Color.rgb(139, 255, 240)
            canvas.drawCircle(cx-r*.92f, cy+r*.20f, r*.065f, paint)
        }

    }

    private fun showChats() {
        val list = chats.list()
        val labels = list.map { c -> "${c.title}  •  ${c.messages.size} сообщений" }.toTypedArray()
        val builder = AlertDialog.Builder(this).setTitle("Чаты JARVIS")
        builder.setItems(labels) { dialog, which ->
            val chat = list[which]
            activeChatId = chat.id
            showChatActions(chat)
            dialog.dismiss()
        }
        builder.setPositiveButton("Новый чат") { _, _ ->
            val chat = chats.create()
            activeChatId = chat.id
            output.text = "НОВЫЙ ЧАТ\nГотов к работе."
        }
        builder.setNegativeButton("Закрыть", null)
        if (list.isEmpty()) builder.setMessage("История пока пуста. Первый запрос создаст историю автоматически.")
        builder.show()
    }

    private fun showChatActions(chat: ChatStore.Chat) {
        val actions = arrayOf("Открыть историю", "Переименовать", "Удалить")
        AlertDialog.Builder(this).setTitle(chat.title).setItems(actions) { _, which ->
            when (which) {
                0 -> {
                    val text = chat.messages.takeLast(40).joinToString("\n\n") {
                        if (it.role == "user") "ВЫ: ${it.text}" else "JARVIS: ${it.text}"
                    }
                    output.text = if (text.isBlank()) "Чат пуст." else text
                    say(if (chat.messages.isEmpty()) "Чат пуст." else "История открыта.")
                }
                1 -> {
                    val edit = EditText(this).apply { setText(chat.title); setSelection(length()) }
                    AlertDialog.Builder(this).setTitle("Название чата").setView(edit)
                        .setPositiveButton("Сохранить") { _, _ ->
                            chats.rename(chat.id, edit.text.toString())
                            if (activeChatId == chat.id) output.text = "Чат переименован."
                        }.setNegativeButton("Отмена", null).show()
                }
                2 -> {
                    chats.delete(chat.id)
                    val replacement = chats.getOrCreate()
                    activeChatId = replacement.id
                    output.text = "Чат удалён."
                }
            }
        }.show()
    }

    private fun showMediaStudio() {
        val items = arrayOf(
            "Сгенерировать изображение",
            "Сгенерировать видео",
            "Сгенерировать GIF",
            "Посмотреть изображение / анализировать фото",
            "Открыть галерею"
        )
        AlertDialog.Builder(this).setTitle("Медиа JARVIS").setItems(items) { _, which ->
            when (which) {
                0 -> showImageGenerationDialog()
                1 -> showVideoGenerationDialog()
                2 -> showGifGenerationDialog()
                3 -> selectPhotoForAnalysis()
                4 -> openGallery()
            }
        }.setNegativeButton("Закрыть", null).show()
    }

    private fun showImageGenerationDialog(initialPrompt: String = "") {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), 0)
        }
        val prompt = EditText(this).apply {
            hint = "Например: футуристический город ночью, 3D, бирюзовый свет"
            setText(initialPrompt)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            minLines = 3
            gravity = Gravity.TOP
        }
        box.addView(prompt, matchWrap())
        val keyStatus = if (secretStore.get(this, "image_api_key").isNullOrBlank())
            "Ключ генератора не настроен." else "Ключ генератора сохранён защищённо."
        box.addView(TextView(this).apply {
            text = keyStatus
            setTextColor(Color.LTGRAY)
            textSize = 11f
            setPadding(0, dp(8), 0, 0)
        }, matchWrap())
        AlertDialog.Builder(this).setTitle("Генерация изображения").setView(box)
            .setPositiveButton("Сгенерировать") { _, _ ->
                val key = secretStore.get(this, "image_api_key")
                if (key.isNullOrBlank()) {
                    showImageKeyDialog()
                } else {
                    output.text = "ГЕНЕРАЦИЯ\nОтправляю запрос модели..."
                    JarvisImageGenerator.generate(this, prompt.text.toString(), key) { result ->
                        runOnUiThread {
                            result.onSuccess { file -> showGeneratedImage(file) }
                                .onFailure { e -> respond("Генерация изображения не удалась: ${e.localizedMessage ?: "ошибка провайдера"}") }
                        }
                    }
                }
            }
            .setNeutralButton("Ключ API") { _, _ -> showImageKeyDialog() }
            .setNegativeButton("Отмена", null).show()
    }

    private fun showGifGenerationDialog(initialPrompt: String = "") {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), 0)
        }
        fun field(value: String, hint: String): EditText = EditText(this).apply {
            setText(value); this.hint = hint; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
        }
        val prompt = field(initialPrompt, "Например: неоновый город, дождь, плавное движение камеры").apply {
            minLines = 3; gravity = Gravity.TOP
        }
        val base = field(prefs.getString("gif_base_url", "") ?: "", "URL GIF API")
        val path = field(prefs.getString("gif_path", "/gifs") ?: "/gifs", "Endpoint, например /gifs")
        val model = field(prefs.getString("gif_model", "gif-model") ?: "gif-model", "Модель GIF")
        box.addView(prompt, matchWrap()); box.addView(base, matchWrap()); box.addView(path, matchWrap()); box.addView(model, matchWrap())
        box.addView(TextView(this).apply {
            text = if (secretStore.get(this@MainActivity, "gif_api_key").isNullOrBlank())
                "API-ключ GIF: не задан"
            else "API-ключ GIF: сохранён в Android Keystore"
            setTextColor(Color.LTGRAY); textSize = 11f
        }, matchWrap())
        AlertDialog.Builder(this).setTitle("Генерация GIF").setView(box)
            .setPositiveButton("Сгенерировать") { _, _ ->
                val b = base.text.toString().trim()
                val p = path.text.toString().trim()
                val m = model.text.toString().trim()
                val q = prompt.text.toString().trim()
                prefs.edit().putString("gif_base_url", b).putString("gif_path", p).putString("gif_model", m).apply()
                if (secretStore.get(this, "gif_api_key").isNullOrBlank()) showGifKeyDialog()
                else if (b.isBlank() || p.isBlank() || m.isBlank() || q.isBlank()) {
                    respond("Для GIF нужны prompt, API URL, endpoint и модель.")
                } else {
                    output.text = "GIF\nОтправляю запрос генератору..."
                    GifGenerationService.generate(this, q, b, p, m) { result ->
                        runOnUiThread {
                            result.onSuccess { file -> showGeneratedGif(file) }
                                .onFailure { e ->
                                    val message = e.localizedMessage ?: "ошибка провайдера"
                                    respond(if (message.startsWith("GIF_JOB_CREATED:"))
                                        "Провайдер создал GIF-задачу " + message.removePrefix("GIF_JOB_CREATED:") + ", но endpoint статуса не настроен."
                                    else "Генерация GIF не удалась: " + message)
                                }
                        }
                    }
                }
            }
            .setNeutralButton("API-ключ") { _, _ -> showGifKeyDialog() }
            .setNegativeButton("Отмена", null).show()
    }

    private fun showGifKeyDialog() {
        val edit = EditText(this).apply {
            hint = "API key"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(secretStore.get(this@MainActivity, "gif_api_key").orEmpty())
        }
        AlertDialog.Builder(this).setTitle("Ключ GIF-генератора").setView(edit)
            .setPositiveButton("Сохранить") { _, _ ->
                val value = edit.text.toString().trim()
                if (value.isBlank()) secretStore.clear(this, "gif_api_key") else secretStore.put(this, "gif_api_key", value)
                respond(if (value.isBlank()) "Ключ GIF удалён." else "Ключ GIF сохранён.")
            }.setNegativeButton("Отмена", null).show()
    }

    private fun showGeneratedGif(file: java.io.File) {
        val view = AnimatedGifView(this, file)
        AlertDialog.Builder(this).setTitle("JARVIS • GIF").setView(view)
            .setPositiveButton("Готово") { _, _ -> view.stop(); file.delete() }
            .setOnCancelListener { view.stop(); file.delete() }.show()
    }

    private class AnimatedGifView(context: Context, file: java.io.File) : View(context) {
        private val movie = android.graphics.Movie.decodeFile(file.absolutePath)
        private var startedAt = 0L
        private var running = true

        init {
            if (movie == null) running = false
            isFocusable = true
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val m = movie ?: return
            if (startedAt == 0L) startedAt = android.os.SystemClock.uptimeMillis()
            val duration = if (m.duration() > 0) m.duration() else 1000
            val elapsed = ((android.os.SystemClock.uptimeMillis() - startedAt) % duration).toInt()
            m.setTime(elapsed)
            val scale = minOf(width.toFloat() / m.width().coerceAtLeast(1), height.toFloat() / m.height().coerceAtLeast(1))
            val dx = (width - m.width() * scale) / 2f
            val dy = (height - m.height() * scale) / 2f
            canvas.save()
            canvas.translate(dx, dy)
            canvas.scale(scale, scale)
            m.draw(canvas, 0f, 0f)
            canvas.restore()
            if (running) postInvalidateOnAnimation()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            startedAt = android.os.SystemClock.uptimeMillis()
            running = movie != null
        }

        fun stop() {
            running = false
            invalidate()
        }
    }

    private fun showVideoGenerationDialog(initialPrompt: String = "") {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(4), dp(8), 0) }
        val prompt = EditText(this).apply { hint = "Например: кинематографический полёт над городом, 8 секунд"; setText(initialPrompt); setTextColor(Color.WHITE); setHintTextColor(Color.GRAY); minLines = 3; gravity = Gravity.TOP }
        val base = EditText(this).apply { hint = "URL API"; setText(prefs.getString("video_base_url", "")); setTextColor(Color.WHITE); setHintTextColor(Color.GRAY) }
        val path = EditText(this).apply { hint = "Endpoint, например /videos"; setText(prefs.getString("video_path", "/videos")); setTextColor(Color.WHITE); setHintTextColor(Color.GRAY) }
        val model = EditText(this).apply { hint = "Модель видео"; setText(prefs.getString("video_model", "video-model")); setTextColor(Color.WHITE); setHintTextColor(Color.GRAY) }
        box.addView(prompt, matchWrap()); box.addView(base, matchWrap()); box.addView(path, matchWrap()); box.addView(model, matchWrap())
        box.addView(TextView(this).apply { text = "Универсальный HTTP-адаптер: провайдер должен принять model + prompt и вернуть video_url/url."; setTextColor(Color.LTGRAY); textSize = 11f }, matchWrap())
        AlertDialog.Builder(this).setTitle("Генерация видео").setView(box)
            .setPositiveButton("Сгенерировать") { _, _ ->
                val b = base.text.toString().trim(); val p = path.text.toString().trim(); val m = model.text.toString().trim()
                prefs.edit().putString("video_base_url", b).putString("video_path", p).putString("video_model", m).apply()
                if (secretStore.get(this, "video_api_key").isNullOrBlank()) showVideoKeyDialog()
                else if (b.isBlank() || p.isBlank() || m.isBlank() || prompt.text.toString().trim().isBlank()) respond("Для видео нужны prompt, API URL, endpoint и модель.")
                else {
                    output.text = "ВИДЕО\nОтправляю запрос генератору..."
                    VideoGenerationService.generate(this, prompt.text.toString().trim(), b, p, m) { result ->
                        runOnUiThread {
                            result.onSuccess { file -> showGeneratedVideo(file) }
                                .onFailure { e ->
                                    val message = e.localizedMessage ?: "ошибка провайдера"
                                    respond(if (message.startsWith("VIDEO_JOB_CREATED:"))
                                        "Провайдер создал задачу " + message.removePrefix("VIDEO_JOB_CREATED:") + ", но адаптер не знает endpoint статуса."
                                    else "Генерация видео не удалась: " + message)
                                }
                        }
                    }
                }
            }
            .setNeutralButton("API-ключ") { _, _ -> showVideoKeyDialog() }
            .setNegativeButton("Отмена", null).show()
    }

    private fun showVideoKeyDialog() {
        val edit = EditText(this).apply { hint = "API key"; inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD; setText(secretStore.get(this@MainActivity, "video_api_key").orEmpty()) }
        AlertDialog.Builder(this).setTitle("Ключ видеогенератора").setView(edit)
            .setPositiveButton("Сохранить") { _, _ ->
                val value = edit.text.toString().trim()
                if (value.isBlank()) secretStore.clear(this, "video_api_key") else secretStore.put(this, "video_api_key", value)
                respond(if (value.isBlank()) "Ключ видео удалён." else "Ключ видео сохранён.")
            }.setNegativeButton("Отмена", null).show()
    }

    private fun showGeneratedVideo(file: java.io.File) {
        val video = VideoView(this).apply {
            setVideoPath(file.absolutePath)
            setMediaController(android.widget.MediaController(this@MainActivity))
            setOnPreparedListener { it.isLooping = false; start() }
        }
        AlertDialog.Builder(this).setTitle("JARVIS • видео").setView(video)
            .setPositiveButton("Готово") { _, _ -> video.stopPlayback(); file.delete() }
            .setOnCancelListener { video.stopPlayback(); file.delete() }.show()
    }

    private fun showAiSettings() {
        val c = AiProviderStore.load(this)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(4), dp(8), 0) }
        fun field(value: String, hintText: String): EditText = EditText(this).apply { setText(value); hint = hintText; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY) }
        val name = field(c.name, "Название провайдера"); val base = field(c.baseUrl, "Base URL"); val path = field(c.chatPath, "/chat/completions")
        val model = field(c.model, "Основная модель (сложные задачи)")
        val fastModel = field(c.fastModel, "Быстрая модель (простые вопросы)")
        val system = field(c.systemPrompt, "Системная инструкция").apply { minLines = 4; gravity = Gravity.TOP }
        val groqButton = Button(this)
        groqButton.text = "Заполнить пресет Groq"
        groqButton.setOnClickListener {
            val g = AiProviderStore.GROQ_PRESET
            name.setText(g.name); base.setText(g.baseUrl); path.setText(g.chatPath)
            model.setText(g.model); fastModel.setText(g.fastModel)
        }
        box.addView(groqButton, matchWrap())
        box.addView(name, matchWrap()); box.addView(base, matchWrap()); box.addView(path, matchWrap())
        box.addView(model, matchWrap()); box.addView(fastModel, matchWrap()); box.addView(system, matchWrap())
        box.addView(TextView(this).apply {
            text = "Быстрый режим включается локально для коротких простых запросов. Для кода, анализа и длинных задач используется основная модель."
            setTextColor(Color.LTGRAY); textSize = 11f; setPadding(0, dp(6), 0, 0)
        }, matchWrap())
        box.addView(TextView(this).apply {
            text = if (secretStore.get(this@MainActivity, "ai_api_key").isNullOrBlank()) "API-ключ: не задан" else "API-ключ: сохранён в Android Keystore"
            setTextColor(Color.LTGRAY); textSize = 11f
        }, matchWrap())
        AlertDialog.Builder(this).setTitle("AI CORE • провайдер и мозг").setView(box)
            .setPositiveButton("Сохранить") { _, _ ->
                AiProviderStore.save(this, AiProviderConfig(
                    name.text.toString(), base.text.toString(), path.text.toString(),
                    model.text.toString(), system.text.toString(), fastModel.text.toString()
                ))
                respond("Настройки AI CORE сохранены.")
            }.setNeutralButton("API-ключ") { _, _ -> showAiKeyDialog() }.setNegativeButton("Закрыть", null).show()
    }

    private fun showAiKeyDialog() {
        val edit = EditText(this).apply { hint = "API key"; inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD; setText(secretStore.get(this@MainActivity, "ai_api_key").orEmpty()) }
        AlertDialog.Builder(this).setTitle("Ключ AI-провайдера").setView(edit)
            .setPositiveButton("Сохранить") { _, _ ->
                val value = edit.text.toString().trim()
                if (value.isBlank()) secretStore.clear(this, "ai_api_key") else secretStore.put(this, "ai_api_key", value)
                respond(if (value.isBlank()) "AI-ключ удалён." else "AI-ключ сохранён в защищённом хранилище.")
            }.setNegativeButton("Отмена", null).show()
    }

    private fun showImageKeyDialog() {
        val edit = EditText(this).apply {
            hint = "sk_..."
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(secretStore.get(this@MainActivity, "image_api_key").orEmpty())
        }
        AlertDialog.Builder(this).setTitle("Ключ генератора изображений")
            .setMessage("Ключ хранится в Android Keystore. JARVIS не отправляет его в обычные логи.")
            .setView(edit)
            .setPositiveButton("Сохранить") { _, _ ->
                val value = edit.text.toString().trim()
                if (value.isBlank()) secretStore.clear(this, "image_api_key") else secretStore.put(this, "image_api_key", value)
                respond(if (value.isBlank()) "Ключ удалён." else "Ключ сохранён в защищённом хранилище.")
            }.setNegativeButton("Отмена", null).show()
    }

    private fun showGeneratedImage(file: java.io.File) {
        val bitmap = android.graphics.BitmapFactory.decodeFile(file.absolutePath)
        if (bitmap == null) {
            respond("Файл изображения получен, но Android не смог его декодировать.")
            file.delete()
            return
        }
        val image = ImageView(this).apply {
            setImageBitmap(bitmap)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        AlertDialog.Builder(this).setTitle("JARVIS • изображение").setView(image)
            .setPositiveButton("Готово") { _, _ ->
                file.delete()
                respond("Изображение показано. Временный файл удалён.")
            }.show()
    }

    private fun showJarvisSettings() {
        val themeNames = arrayOf("Бирюзовый", "Синий", "Фиолетовый", "Янтарный")
        val themeColors = intArrayOf(
            Color.rgb(83,215,194), Color.rgb(85,160,255),
            Color.rgb(180,120,255), Color.rgb(255,184,77)
        )
        val items = arrayOf(
            "AI CORE • модель и провайдер",
            "Видео • API генератора",
            "GIF • API генератора",
            "Голос и скорость речи",
            "Цвет интерфейса",
            "Центр разрешений",
            "Очистить историю чатов",
            "Очистить неприкреплённую память",
            "Сводка системы"
        )
        AlertDialog.Builder(this).setTitle("Настройки JARVIS").setItems(items) { _, which ->
            when (which) {
                0 -> showAiSettings()
                1 -> showVideoGenerationDialog()
                2 -> showGifGenerationDialog()
                3 -> showVoicePicker()
                4 -> AlertDialog.Builder(this).setTitle("Цвет интерфейса")
                    .setSingleChoiceItems(themeNames, themeColors.indexOfFirst { it == accent }.coerceAtLeast(0)) { d, i ->
                        prefs.edit().putInt("ui_accent", themeColors[i]).apply()
                        d.dismiss()
                        recreate()
                    }.setNegativeButton("Отмена", null).show()
                5 -> startActivity(Intent(this, PermissionCenterActivity::class.java))
                6 -> {
                    AlertDialog.Builder(this).setTitle("Удалить все чаты?")
                        .setMessage("Это удалит локальную историю диалогов.")
                        .setPositiveButton("Удалить") { _, _ ->
                            chats.list().forEach { chats.delete(it.id) }
                            activeChatId = chats.getOrCreate().id
                            respond("История чатов очищена.")
                        }.setNegativeButton("Отмена", null).show()
                }
                7 -> {
                    localMemory.clearUnpinned()
                    respond("Неприкреплённые записи памяти удалены.")
                }
                8 -> {
                    val msg = "Чатов: ${chats.list().size}\nСообщений: ${chats.messageCount()}\n" +
                        "Тем локальной базы: ${CurriculumKnowledge.topicCount()} + существующая школьная база\n" +
                        "Плавающее окно: ${if (OverlayService.isRunning) "включено" else "выключено"}\n" +
                        "Управление кликами: ${if (JarvisAccessibilityService.isEnabled(this)) "разрешено" else "не разрешено"}"
                    output.text = "СИСТЕМА\n${msg}"
                }
            }
        }.setNegativeButton("Закрыть", null).show()
    }

    private fun showNewsPicker() {
        AlertDialog.Builder(this)
            .setTitle("Новости JARVIS")
            .setItems(arrayOf("Новости России", "Новости мира")) { _, which ->
                loadNews(if (which == 0) NewsFeedStore.Region.RUSSIA else NewsFeedStore.Region.WORLD)
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun loadNews(region: NewsFeedStore.Region) {
        if (!hasInternetConnection()) {
            respond("Сейчас нет интернета. Новости не выдумываю и не выдаю старые данные за свежие.")
            return
        }
        output.text = "НОВОСТИ • " + region.title + "\nПолучаю свежие заголовки..."
        newsFeedStore.load(region, 12) { result ->
            result.onSuccess { articles ->
                val text = articles.mapIndexed { i, a ->
                    val date = if (a.published.isBlank()) "" else " • " + a.published
                    (i + 1).toString() + ". " + a.title + "\n" + a.source + date
                }.joinToString("\n\n")
                output.text = "НОВОСТИ • " + region.title + "\n\n" + text
                chats.add(activeChatId, "assistant", ("Свежие новости: " + region.title + "\n" + text).take(6000))
                say("Получил " + articles.size + " свежих новостей. Список показан на экране.")
            }.onFailure { error ->
                respond("Не удалось получить новости: " + (error.localizedMessage ?: "источники недоступны") + ". Я не буду придумывать содержание.")
            }
        }
    }

    private fun showPermissionCenter() {
        val items = permissionCenter.items(this)
        val labels = items.map { "${if (it.granted) "✓" else "○"} ${it.title}\n${it.description}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Центр разрешений")
            .setItems(labels) { _, which -> items[which].action() }
            .setMessage("JARVIS не включает специальные доступы скрытно. Android требует явного согласия пользователя.")
            .setNegativeButton("Закрыть", null).show()
    }

    private fun roundedBackground(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun addSpace(size: Int) { root.addView(View(this), LinearLayout.LayoutParams(1, dp(size))) }
    private fun matchWrap() = LinearLayout.LayoutParams(-1, -2)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        if (::newsFeedStore.isInitialized) newsFeedStore.close()
        if (::webInfoService.isInitialized) webInfoService.close()
        if (::localMusic.isInitialized) localMusic.release()
        if (::tts.isInitialized) { tts.stop(); tts.shutdown() }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_OVERLAY_COMMAND = "com.urchi.jarvis.OVERLAY_COMMAND"
        const val EXTRA_OVERLAY_VOICE = "com.urchi.jarvis.OVERLAY_VOICE"
        const val EXTRA_OVERLAY_CHATS = "com.urchi.jarvis.OVERLAY_CHATS"
        const val EXTRA_OVERLAY_MEDIA = "com.urchi.jarvis.OVERLAY_MEDIA"
        const val EXTRA_OVERLAY_SETTINGS = "com.urchi.jarvis.OVERLAY_SETTINGS"
        const val EXTRA_OVERLAY_TOKEN = "com.urchi.jarvis.OVERLAY_TOKEN"
        private const val PREF_OVERLAY_INTENT_TOKEN = "overlay_intent_token"
        private const val MAX_COMMAND_LENGTH = 2000
    }
}
