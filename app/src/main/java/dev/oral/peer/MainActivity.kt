package dev.oral.peer

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.BatteryManager
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.os.SystemClock
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.style.StyleSpan
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private enum class Page { SESSIONS, CHAT, REVIEW }
    private var page = Page.SESSIONS
    private var navigation = 0
    private lateinit var store: SessionStore
    private lateinit var reviews: ReviewStore
    private lateinit var session: ChatSession
    private lateinit var status: TextView
    private lateinit var sessionTitle: TextView
    private lateinit var scroll: ScrollView
    private lateinit var dialogue: LinearLayout
    private lateinit var draftUser: Pair<View, TextView>
    private lateinit var draftReply: Pair<View, TextView>
    private var dialogueDirty = true
    private lateinit var talk: Button
    private val history get() = session.turns
    private var previewUser = ""
    private var previewReply = ""
    private var active: Job? = null
    private var mic: Mic? = null
    // Non-null while a failed cloud recognition is parked waiting for the user to tap retry;
    // completing it replays the buffered utterance instead of starting a new recording.
    private var retrySignal: CompletableDeferred<Unit>? = null
    private var speaker: PcmSpeaker? = null
    private var replayId: String? = null
    private val audioStates = mutableMapOf<String, AudioActionState>()
    private val audioButtons = mutableMapOf<String, AudioActionButton>()
    private var cachedAudio = emptyMap<String, CachedAudio>()
    private var audioRefresh: Job? = null
    private val replyAudio by lazy { ReplyAudioStore(filesDir) }
    private val preheatQueue by lazy { PreheatQueue(filesDir) }
    private val glossary by lazy { GlossaryStore(filesDir) }
    private var preheatJob: Job? = null
    private var autoSpeech: Job? = null
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val battery by lazy { getSystemService(BatteryManager::class.java) }
    private val powerChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { kickPreheat() }
    }

    private fun mayPreheat(): Boolean = canPreheat(lifecycleVisible, power.isInteractive,
        power.isPowerSaveMode, battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)) &&
        active?.isActive != true && voiceJob?.isActive != true && voiceModels.ready(VoicePack.TTS)

    private fun kickPreheat() {
        if (!lifecycleVisible || preheatJob?.isActive == true) return
        preheatJob = scope.launch {
            try { drainPreheat() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Log.w("OralTts", "preheat paused: ${e.javaClass.simpleName}") }
        }
    }

    private suspend fun drainPreheat() {
        delay(250) // Let immediate user actions claim the foreground first.
        while (mayPreheat()) {
            val generationAtStart = generation
            val work = withContext(Dispatchers.IO) {
                val target = preheatQueue.first() ?: return@withContext null
                val turn = if (replyAudio.contains(target.turnId)) null else runCatching {
                    store.load(target.sessionId).turns.firstOrNull { it.role == "assistant" && it.id == target.turnId }
                }.getOrNull()
                target to turn
            } ?: break
            if (!mayPreheat()) break
            if (generation != generationAtStart) continue
            val (target, turn) = work
            if (turn != null && !turn.cloudTts) {
                val capture = ReplyAudioCapture()
                val sentences = sentencesFor(turn.text)
                try {
                    Log.i("OralTts", "preheat start")
                    offlineVoice.synthesize(sentences, { pcm, rate -> capture.append(pcm, rate) }) {
                        withContext(Dispatchers.Main.immediate) { mayPreheat() && generation == generationAtStart }
                    }
                    saveReplyAudio(turn.id, capture, original = false, local = true)
                    Log.i("OralTts", "preheat finished")
                } catch (_: PreheatYielded) {
                    Log.i("OralTts", "preheat yielded to foreground or power gate")
                    continue // Keep the task; the loop checks the gate before starting any more work.
                } catch (e: CancellationException) { throw e }
                catch (e: java.io.IOException) { if (e !is StageError) throw e else Log.w("OralTts", "preheat could not synthesize") }
                catch (e: Exception) { Log.w("OralTts", "preheat skipped: ${e.javaClass.simpleName}") }
                finally { sentences.cancel() }
            }
            withContext(Dispatchers.IO) { preheatQueue.complete(target) }
        }
    }

    private fun launchInteractive(block: suspend CoroutineScope.() -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try { block() } finally {
                if (active === coroutineContext[Job]) active = null
                kickPreheat()
            }
        }
        active = job
        job.start()
    }
    private var generation = 0
    private val cloud by lazy { Cloud() }
    private val apiStore by lazy { ApiSettingsStore(filesDir) }
    private var apiSettings: ApiSettings? = null
    private var keyCheckJob: Job? = null
    private var lifecycleVisible = false
    private val voicePrefs by lazy { getSharedPreferences("voice-engines", MODE_PRIVATE) }
    private val uiPrefs by lazy { getSharedPreferences("ui", MODE_PRIVATE) }
    private var textMode = false
    private val voiceModels by lazy { VoiceModels(filesDir) }
    private val offlineVoice by lazy { OfflineVoice(voiceModels) }
    private var voiceJob: Job? = null
    private fun localAsr() = voicePrefs.getBoolean(VoicePack.ASR.folder, false)
    private fun scene() = TtsScene.resolve(uiPrefs.getString("ttsScene", null), null)
    private fun isMuted() = uiPrefs.getBoolean("muted", false)
    private fun voiceMode() = "${scene().label}${if (isMuted()) " · 已静音" else ""}"
    private fun migrateSpeechPrefs() {
        val editor = uiPrefs.edit()
        if (!uiPrefs.contains("ttsScene")) {
            val key = VoicePack.TTS.folder
            val legacyLocal = (voicePrefs.all[key] as? Boolean)
            editor.putString("ttsScene", TtsScene.resolve(null, legacyLocal).key)
        }
        if (!uiPrefs.contains("muted")) editor.putBoolean("muted", !uiPrefs.getBoolean("speakReplies", true))
        editor.apply()
    }
    private fun readyStatus(): String {
        val settings = apiSettings ?: return "暂时读不到 API 配置，原配置未改动"
        val source = settings.source
        if (settings.key(source.credential).isBlank()) return "先配置${source.credential.label}，再按住说话"
        val cloudVoiceNeeded = (!textMode && !localAsr()) || scene().route(isMuted()) == SpeechRoute.CLOUD
        if (cloudVoiceNeeded && settings.key(ApiCredential.VOICE).isBlank()) return "使用云端语音时，请先配置语音 API Key"
        return "${source.label} · ${voiceMode()}"
    }
    private var stickToBottom = true
    private var followScheduled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        migrateSpeechPrefs()
        textMode = uiPrefs.getBoolean("textMode", false)
        apiSettings = runCatching { apiStore.load() }.getOrNull()
        store = SessionStore(filesDir).also { it.migrateLegacy() }
        reviews = ReviewStore(filesDir)
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { replyAudio.prune() } }
            refreshAudioBadges()
        }
        val id = savedInstanceState?.getString("session")
        val restored = id?.let { runCatching { store.load(it) }.getOrNull() }
        if (restored == null) showSessions() else {
            showChat(restored)
            if (savedInstanceState?.getBoolean("review") == true) openReview()
        }
    }

    private val ink = Color.rgb(21, 42, 40)
    private val muted = Color.rgb(83, 111, 108)
    private val accent = Color.rgb(17, 108, 103)
    private val chatBg = Color.rgb(241, 247, 246)
    private var listIndex = 0
    private var listTop = 0
    private var chatPosition: Int? = null // null means follow the latest message.

    private fun label(value: CharSequence, size: Float, color: Int = ink, bold: Boolean = false) = TextView(this).apply {
        text = value; textSize = size; setTextColor(color)
        if (bold) setTypeface(null, Typeface.BOLD)
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
    }

    private fun actionsButton(title: String, filled: Boolean = false, click: () -> Unit) = Button(this).apply {
        text = title; isAllCaps = false; textSize = 14f; minHeight = dp(48); minimumHeight = dp(48); minWidth = 0; minimumWidth = 0
        setPadding(dp(12), 0, dp(12), 0); stateListAnimator = null
        setTextColor(if (filled) Color.WHITE else accent)
        background = RippleDrawable(ColorStateList.valueOf(0x22266864), rounded(if (filled) accent else Color.TRANSPARENT, 14), rounded(Color.WHITE, 14))
        setOnClickListener { click() }
    }

    private fun column(color: Int = Color.WHITE) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setBackgroundColor(color)
    }

    private fun line(root: LinearLayout) {
        root.addView(View(this).apply { setBackgroundColor(Color.rgb(223, 234, 232)) }, LinearLayout.LayoutParams(-1, dp(1)))
    }

    private fun avatar(size: Int) = ImageView(this).apply {
        setImageResource(R.mipmap.ic_launcher)
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun header(root: LinearLayout, title: String, back: String?, actions: List<View>): TextView {
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), 0, dp(8), 0); minimumHeight = dp(60) }
        if (back != null) bar.addView(actionsButton("‹ $back") { goBack() })
        val heading = label(title, if (back == null) 23f else 18f, bold = true).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, dp(4), 0)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }
        bar.addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
        actions.forEach { bar.addView(it) }
        root.addView(bar, LinearLayout.LayoutParams(-1, -2)); line(root)
        return heading
    }

    private fun showSessions() {
        page = Page.SESSIONS
        chatPosition = null
        val root = column()
        header(root, "会话", null, listOf(actionsButton("配置") { configure() }, actionsButton("＋ 新会话", true) { newSession() }))
        val intro = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(chatBg); setPadding(dp(18), dp(15), dp(18), dp(15))
        }
        intro.addView(avatar(44))
        val brand = column(chatBg).apply {
            setPadding(dp(12), 0, 0, 0)
            addView(label("英语口语搭子", 16f, bold = true))
            addView(label("想聊什么，由你开头。", 13f, muted))
        }
        intro.addView(brand); root.addView(intro); line(root)

        val sessions = store.list()
        if (sessions.isEmpty()) {
            root.addView(label("还没有会话，点右上角开始聊。", 15f, muted).apply {
                gravity = Gravity.CENTER; setPadding(dp(24), dp(40), dp(24), dp(40))
            }, LinearLayout.LayoutParams(-1, -2))
        } else {
            val list = ListView(this).apply {
                divider = android.graphics.drawable.ColorDrawable(Color.rgb(228, 236, 235)); dividerHeight = dp(1)
                clipToPadding = false
            }
            list.adapter = object : BaseAdapter() {
                override fun getCount() = sessions.size
                override fun getItem(position: Int) = sessions[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, recycled: View?, parent: android.view.ViewGroup): View {
                    val row = recycled as? SessionRow ?: SessionRow()
                    row.bind(getItem(position))
                    return row
                }
            }
            list.setOnItemClickListener { _, _, position, _ ->
                listIndex = list.firstVisiblePosition
                listTop = list.getChildAt(0)?.top ?: 0
                runCatching { store.load(sessions[position].id) }
                    .onSuccess { showChat(it) }
                    .onFailure { Toast.makeText(this, "这条会话暂时打不开", Toast.LENGTH_SHORT).show() }
            }
            root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
            list.setSelectionFromTop(listIndex.coerceIn(0, sessions.lastIndex), listTop)
        }
        setContentView(root)
    }

    private inner class SessionRow : LinearLayout(this@MainActivity) {
        private val name = label("", 16f, bold = true)
        private val time = label("", 12f, muted)
        private val excerpt = label("", 14f, muted)
        init {
            gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(76)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            addView(avatar(44))
            val detail = LinearLayout(this@MainActivity).apply {
                orientation = VERTICAL; setPadding(dp(12), 0, 0, 0)
            }
            val top = LinearLayout(this@MainActivity).apply { gravity = Gravity.CENTER_VERTICAL }
            name.maxLines = 1; name.ellipsize = TextUtils.TruncateAt.END
            top.addView(name, LayoutParams(0, -2, 1f))
            time.setPadding(dp(8), 0, 0, 0); top.addView(time)
            detail.addView(top)
            excerpt.maxLines = 1; excerpt.ellipsize = TextUtils.TruncateAt.END
            excerpt.setPadding(0, dp(3), 0, 0); detail.addView(excerpt)
            addView(detail, LayoutParams(0, -2, 1f))
        }
        fun bind(item: SessionMeta) {
            name.text = item.title
            time.text = dateLabel(item.updatedAt)
            excerpt.text = item.preview
        }
    }

    private fun dateLabel(at: Long): String {
        val date = Date(at)
        val today = SimpleDateFormat("yyyyMMdd", Locale.ROOT)
        val isToday = today.format(date) == today.format(Date())
        return SimpleDateFormat(if (isToday) "HH:mm" else "MM-dd", Locale.ROOT).format(date)
    }

    private fun showChat(target: ChatSession, restore: Boolean = false) {
        if (!::session.isInitialized || session.id != target.id) cachedAudio = emptyMap()
        session = target
        page = Page.CHAT
        dialogueDirty = true
        followScheduled = false
        val y = if (restore) chatPosition else null
        stickToBottom = y == null
        val root = column(chatBg)
        val top = column()
        val muteButton = ImageButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            val padding = dp(12)
            setPadding(padding, padding, padding, padding)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = RippleDrawable(ColorStateList.valueOf(0x22266864), rounded(Color.TRANSPARENT, 24), rounded(Color.WHITE, 24))
        }
        fun refreshMuteButton() = muteButton.apply {
            val silent = isMuted()
            setImageResource(if (silent) R.drawable.ic_speaker_muted else R.drawable.ic_replay_speaker)
            imageTintList = ColorStateList.valueOf(if (silent) muted else accent)
            contentDescription = if (silent) "已静音，点按开启自动朗读" else "自动朗读已开启，点按静音"
            tooltipText = if (silent) "已静音" else "自动朗读已开启"
        }
        refreshMuteButton()
        muteButton.setOnClickListener {
            val next = !isMuted()
            uiPrefs.edit().putBoolean("muted", next).apply()
            if (next) autoSpeech?.cancel() // Keep the LLM reply and current input alive.
            refreshMuteButton()
            status.text = readyStatus()
        }
        sessionTitle = header(top, session.title, "会话", listOf(muteButton, actionsButton("复盘") { openReview() }))
        root.addView(top)
        val content = column(chatBg).apply { setPadding(dp(14), dp(14), dp(14), dp(12)) }
        dialogue = column(chatBg)
        draftUser = bubble(true, "", "识别中", true)
        draftReply = bubble(false, "", draft = true)
        content.addView(dialogue); content.addView(draftUser.first); content.addView(draftReply.first)
        scroll = ScrollView(this).apply {
            isFillViewport = true; addView(content)
            setOnScrollChangeListener { _, _, _, _, _ -> if (page == Page.CHAT && this === scroll) stickToBottom = !canScrollVertically(1) }
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        line(root)
        val composer = column().apply { setPadding(dp(14), dp(6), dp(14), dp(12)) }
        status = label(readyStatus(), 12f, muted).apply {
            setPadding(dp(2), dp(2), 0, dp(6)); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        composer.addView(status)
        val controls = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val toggle = modeToggleButton()
        controls.addView(toggle, LinearLayout.LayoutParams(dp(42), dp(42)))
        talk = actionsButton("按住说话", true) { if (mic == null) begin() else finishMic() }.apply {
            textSize = 18f; minHeight = dp(54); minimumHeight = dp(54)
            setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        // Parked recognition retry: do not start a new capture, ACTION_UP replays.
                        if (retrySignal == null) begin()
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        v.isPressed = false
                        val signal = retrySignal
                        if (signal != null) signal.complete(Unit) else finishMic()
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        reset("已取消这轮")
                        true
                    }
                    else -> true
                }
            }
        }
        controls.addView(talk, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        val textPanel = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val input = EditText(this).apply {
            hint = "打字发消息"
            textSize = 16f
            minHeight = dp(46); minimumHeight = dp(46)
            background = rounded(Color.WHITE, 12).apply { setStroke(dp(1), Color.rgb(202, 219, 216)) }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            imeOptions = EditorInfo.IME_ACTION_SEND
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) { sendText(v as EditText); true } else false
            }
        }
        val send = actionsButton("发送", true) { sendText(input) }.apply { minHeight = dp(46); minimumHeight = dp(46) }
        textPanel.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        textPanel.addView(send, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        controls.addView(textPanel, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        fun applyMode() {
            talk.visibility = if (textMode) View.GONE else View.VISIBLE
            textPanel.visibility = if (textMode) View.VISIBLE else View.GONE
            toggle.setImageResource(if (textMode) R.drawable.ic_mic else R.drawable.ic_keyboard)
            toggle.contentDescription = if (textMode) "切换回语音说话" else "切换到文字输入"
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            if (textMode) {
                input.requestFocus()
                imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            } else {
                imm.hideSoftInputFromWindow(input.windowToken, 0)
                input.clearFocus()
            }
        }
        toggle.setOnClickListener {
            if (mic != null || active?.isActive == true) reset(readyStatus())
            textMode = !textMode
            uiPrefs.edit().putBoolean("textMode", textMode).apply()
            applyMode()
        }
        textMode = uiPrefs.getBoolean("textMode", false)
        applyMode()
        composer.addView(controls); root.addView(composer)
        setContentView(root)
        render()
        refreshAudioBadges()
        if (y != null) afterLayout(scroll) { it.scrollTo(0, y); stickToBottom = !it.canScrollVertically(1) }
        if (textMode) input.post {
            input.requestFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun modeToggleButton() = ImageButton(this).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val p = dp(9); setPadding(p, p, p, p)
        stateListAnimator = null
        isClickable = true
        colorFilter = PorterDuffColorFilter(accent, PorterDuff.Mode.SRC_IN)
        val base = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.rgb(233, 244, 241))
        }
        val mask = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
        background = RippleDrawable(ColorStateList.valueOf(0x33266864), base, mask)
        layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
    }

    private fun dp(x: Int) = (x * resources.displayMetrics.density + .5f).toInt()
    private fun configure() {
        reset(readyStatus())
        val body = column().apply { setPadding(dp(20), dp(4), dp(20), dp(12)) }
        val dialog = AlertDialog.Builder(this).setTitle("配置")
            .setView(ScrollView(this).apply { addView(body) }).setNegativeButton("关闭", null).create()
        fun row(title: String, detail: String, action: () -> Unit) {
            val content = column().apply {
                background = RippleDrawable(ColorStateList.valueOf(0x22266864), rounded(Color.WHITE, 12), rounded(Color.WHITE, 12))
                setPadding(dp(6), dp(12), dp(6), dp(12))
                isFocusable = true
                setOnClickListener { dialog.dismiss(); action() }
                addView(label(title, 16f, bold = true))
                addView(label(detail, 13f, muted).apply { setPadding(0, dp(3), 0, 0) })
            }
            body.addView(content, LinearLayout.LayoutParams(-1, -2)); line(body)
        }
        row("语言模型来源", "当前：${apiSettings?.source?.label ?: "不可用"} · 用于接话和复盘") { configureSource() }
        row("练习场景", scene().label) { configureScene() }
        row("识别与离线模型", "识别：${if (localAsr()) "端侧" else "云端"} · 管理离线模型") { configureVoice() }
        body.addView(label("API KEY", 12f, accent, true).apply { setPadding(dp(6), dp(14), 0, 0) })
        ApiCredential.entries.forEach { credential ->
            val settings = apiSettings
            val detail = when {
                settings == null -> "无法读取 · 原配置未改动"
                settings.key(credential).isNotBlank() -> "已配置 · 可更换"
                else -> "未配置 · 可添加"
            }
            row(credential.label, detail) { configureKey(credential) { configure() } }
        }
        dialog.show()
    }

    private fun configureSource() {
        val settings = apiSettings ?: run { showConfigReadError(); return }
        val sources = LlmSource.entries
        val dialog = AlertDialog.Builder(this).setTitle("语言模型来源")
            .setSingleChoiceItems(sources.map {
                "${it.label} · ${if (settings.key(it.credential).isBlank()) "未配置 Key" else "已配置 Key"}"
            }.toTypedArray(), sources.indexOf(settings.source), null)
            .setNegativeButton("返回") { _, _ -> configure() }
            .setPositiveButton("应用", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val target = sources[dialog.listView.checkedItemPosition]
                if (target == settings.source) { dialog.dismiss(); configure(); return@setOnClickListener }
                if (settings.key(target.credential).isBlank()) {
                    dialog.dismiss()
                    configureKey(target.credential) { configureSource() }
                    return@setOnClickListener
                }
                if (saveApiSettings(settings.withSource(target))) {
                    dialog.dismiss(); configure()
                }
            }
        }
        dialog.show()
    }

    private fun showConfigReadError() {
        Toast.makeText(this, "暂时读不到 API 配置，未覆盖原配置。", Toast.LENGTH_LONG).show()
    }

    private fun saveApiSettings(settings: ApiSettings): Boolean = runCatching { apiStore.save(settings) }
        .onSuccess {
            apiSettings = settings
            if (page == Page.CHAT) status.text = readyStatus()
        }
        .onFailure { Toast.makeText(this, "未能确认配置已保存，请稍后重试。", Toast.LENGTH_LONG).show() }.isSuccess

    private fun configureScene() {
        val scenes = TtsScene.entries
        AlertDialog.Builder(this).setTitle("练习场景")
            .setSingleChoiceItems(arrayOf("日常练习 · 端侧朗读", "流畅交流 · 非静音时使用云端朗读"), scenes.indexOf(scene())) { dialog, position ->
                uiPrefs.edit().putString("ttsScene", scenes[position].key).apply()
                dialog.dismiss()
                configure()
            }
            .setNegativeButton("返回") { _, _ -> configure() }.show()
    }

    private fun configureVoice() {
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(8), dp(22), 0) }
        val note = TextView(this).apply { text = "识别可独立切换。离线朗读模型用于日常练习和预热；对话仍需联网。" }
        body.addView(note)
        val buttons = VoicePack.entries.associateWith { pack ->
            Button(this).apply { isAllCaps = false; body.addView(this) }
        }
        fun refresh() = buttons.forEach { (pack, button) ->
            val task = voiceJob?.isActive == true
            val ready = voiceModels.ready(pack)
            button.isEnabled = !task && (pack == VoicePack.ASR || !ready)
            button.text = when {
                !ready -> "下载${pack.label}模型（${pack.size}）"
                pack == VoicePack.TTS -> "${pack.label}模型已就绪"
                else -> "${pack.label} · 当前 ${if (localAsr()) "端侧" else "云端"}，点击切换"
            }
        }
        val stopDownload = Button(this).apply {
            text = "取消下载"; visibility = View.GONE
            setOnClickListener { voiceJob?.cancel() }
        }
        body.addView(stopDownload)
        val dialog = AlertDialog.Builder(this).setTitle("识别与离线模型").setView(body)
            .setNegativeButton("关闭", null).create()
        buttons.forEach { (pack, button) -> button.setOnClickListener {
            if (voiceModels.ready(pack)) {
                if (pack == VoicePack.ASR) voicePrefs.edit().putBoolean(pack.folder, !localAsr()).apply()
                if (page == Page.CHAT) status.text = readyStatus()
                refresh()
            } else if (voiceJob?.isActive != true) {
                note.text = "准备${pack.label}模型… 建议使用 Wi-Fi。下载完成后再手动切换。"
                stopDownload.visibility = View.VISIBLE
                voiceJob = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        voiceModels.install(pack) { message -> runOnUiThread { if (dialog.isShowing) note.text = message } }
                        note.text = "${pack.label}模型已就绪，点击对应按钮切换。"
                    } catch (e: CancellationException) {
                        note.text = "已取消下载，当前语音设置未改变。"
                        throw e
                    } catch (e: Exception) {
                        note.text = (e as? StageError)?.message ?: "下载或安装失败（${e.javaClass.simpleName}），可重试。"
                    } finally {
                        voiceJob = null; stopDownload.visibility = View.GONE; refresh()
                    }
                }
                voiceJob?.start(); refresh()
            }
        } }
        dialog.setOnDismissListener { voiceJob?.cancel() }
        refresh()
        dialog.show()
    }

    private fun configureKey(credential: ApiCredential, back: () -> Unit = {}) {
        val previous = apiSettings ?: run { showConfigReadError(); return }
        reset(readyStatus())
        val hasKey = previous.key(credential).isNotBlank()
        val fields = column().apply { setPadding(dp(22), dp(8), dp(22), dp(4)) }
        val input = EditText(this).apply {
            hint = "粘贴新的 API Key"; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            isSaveEnabled = false
            setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        }
        val feedback = label("", 14f, muted).apply {
            setPadding(0, dp(8), 0, dp(4))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        fields.addView(input)
        fields.addView(feedback)
        val verifyNote = if (credential == ApiCredential.VOICE) "只测试识别和朗读连接，不发送录音或聊天。"
            else "会发一条极短的测试请求，可能产生少量费用，不发送聊天内容。"
        val dialog = AlertDialog.Builder(this).setTitle(credential.label)
            .setMessage((if (hasKey) "已有 Key。只有新 Key 验证通过才会替换。" else "新 Key 验证通过才会保存。") + verifyNote)
            .setView(fields).setNegativeButton("取消", null)
            .setPositiveButton("验证并保存", null).create()
        var job: Job? = null
        dialog.setOnDismissListener {
            job?.cancel()
            input.text.clear()
            if (!isFinishing && !isDestroyed && !isChangingConfigurations && lifecycleVisible) back()
        }
        dialog.setOnShowListener {
            val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            save.setOnClickListener {
                val newKey = input.text.toString().trim()
                val updated = try { previous.withKey(credential, newKey) } catch (_: IllegalArgumentException) {
                    input.error = "请粘贴完整的 Key，不能留空或包含空格"
                    return@setOnClickListener
                }
                // Don't change the file or selected provider until the real service accepts this key.
                save.isEnabled = false; input.isEnabled = false
                feedback.text = "正在验证…"
                job = scope.launch {
                    try {
                        cloud.verifyKey(credential, newKey)
                        ensureActive()
                        if (!dialog.isShowing) return@launch
                        if (saveApiSettings(updated)) {
                            Toast.makeText(this@MainActivity, "${credential.label}已保存", Toast.LENGTH_SHORT).show()
                            dialog.dismiss()
                        } else feedback.text = "验证通过，但保存未确认。"
                    } catch (_: TimeoutCancellationException) {
                        feedback.text = "连接超时，未保存。可重试。"
                    } catch (e: CancellationException) {
                        feedback.text = "验证已取消，未保存。"
                        throw e
                    } catch (e: Exception) {
                        feedback.text = "${(e as? StageError)?.message ?: "验证没有通过"}，未保存。"
                    } finally {
                        if (dialog.isShowing) { save.isEnabled = true; input.isEnabled = true }
                    }
                }
                keyCheckJob = job
            }
        }
        dialog.show()
    }

    private fun persist() {
        // Sessions cap at SESSION_TURN_LIMIT turns. Save atomically before the list can read them.
        runCatching { store.save(session) }.onFailure { Toast.makeText(this, "会话暂时保存失败", Toast.LENGTH_SHORT).show() }
    }

    private fun addTurn(role: String, text: String, silent: Boolean = false, localTts: Boolean = false, cloudTts: Boolean = false): Turn {
        val hadUser = history.any { it.role == "user" }
        val turn = Turn(role, text, silent = silent, localTts = localTts, cloudTts = cloudTts)
        history.add(turn)
        if (history.size > SESSION_TURN_LIMIT) history.removeAt(0)
        if (role == "user" && !hadUser) {
            session.title = SessionStore.defaultTitle(history, session.createdAt)
            sessionTitle.text = session.title
        }
        dialogueDirty = true
        persist()
        return turn
    }

    private fun bubble(user: Boolean, text: String, caption: String? = null, draft: Boolean = false, turn: Turn? = null): Pair<View, TextView> {
        val row = LinearLayout(this).apply {
            gravity = (if (user) Gravity.END else Gravity.START) or Gravity.TOP
            setPadding(0, 0, 0, dp(10))
        }
        if (!user) row.addView(avatar(30).apply {
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(8); topMargin = dp(2) }
        })
        val card = column().apply {
            background = rounded(if (user) Color.rgb(210, 239, 231) else Color.WHITE, 16)
            setPadding(dp(13), dp(9), dp(13), dp(9))
        }
        if (caption != null) card.addView(label(caption, 12f, accent, true).apply { setPadding(0, 0, 0, dp(3)) })
        val message = label(text, 16f).apply {
            // Outer padding 28, avatar 30+8, outside button 34+8, and the card's own 26dp inner padding.
            val reserved = dp(28 + 38 + 42 + 26)
            maxWidth = minOf(dp(420), resources.displayMetrics.widthPixels - reserved)
            setLineSpacing(dp(2).toFloat(), 1f)
            if (!draft) {
                setTextIsSelectable(true)
                if (turn?.role == "assistant") enableGlossarySelection(this)
            }
        }
        card.addView(message, LinearLayout.LayoutParams(-2, -2))
        row.addView(card, LinearLayout.LayoutParams(-2, -2))
        if (!draft && turn?.role == "assistant") {
            val action = AudioActionButton(this)
            audioButtons[turn.id] = action
            bindAudioButton(turn.id)
            action.setOnClickListener { onAudioAction(turn) }
            row.addView(action, LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                marginStart = dp(8)
                gravity = Gravity.CENTER_VERTICAL
            })
        }
        return row to message
    }

    private fun onAudioAction(turn: Turn) {
        if (replayId == turn.id || audioStates[turn.id] != null) reset("已停止播放")
        else replay(turn)
    }

    private fun enableGlossarySelection(view: TextView) {
        val saveItem = android.view.Menu.FIRST + 50
        view.customSelectionActionModeCallback = object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(Menu.NONE, saveItem, Menu.NONE, "加入生词本")
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                return true
            }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
            override fun onDestroyActionMode(mode: ActionMode) = Unit
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                if (item.itemId != saveItem) return false
                val start = minOf(view.selectionStart, view.selectionEnd)
                val end = maxOf(view.selectionStart, view.selectionEnd)
                if (start >= 0 && end > start && end <= view.text.length) {
                    saveToGlossary(view.text.subSequence(start, end).toString())
                }
                mode.finish()
                return true
            }
        }
    }

    private fun saveToGlossary(text: String) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { glossary.add(text) }.getOrNull() }
            val message = when (result) {
                GlossaryResult.ADDED -> "已加入生词本"
                GlossaryResult.DUPLICATE -> "这条已经在生词本里"
                GlossaryResult.INVALID -> "请选择不超过 $GLOSSARY_EXPRESSION_LIMIT 字符的词、短语或句子"
                null -> "生词本暂时无法保存，请稍后重试"
            }
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun bindAudioButton(id: String) {
        val state = audioStates[id] ?: AudioActionState(AudioActionPhase.IDLE)
        audioButtons[id]?.bind(state.copy(cached = cachedAudio[id]))
    }

    private fun refreshAudioBadges() {
        if (page != Page.CHAT) return
        val target = session
        val ids = history.filter { it.role == "assistant" }.map { it.id }.toSet()
        audioRefresh?.cancel()
        audioRefresh = scope.launch {
            val snapshot = withContext(Dispatchers.IO) { replyAudio.cachedSources(ids) }
            if (page != Page.CHAT || session !== target) return@launch
            val previous = cachedAudio
            cachedAudio = snapshot
            (previous.keys + snapshot.keys).forEach { if (previous[it] != snapshot[it]) bindAudioButton(it) }
        }
    }

    private fun setAudioState(turnId: String, state: AudioActionState?) {
        if (state == null) audioStates.remove(turnId) else audioStates[turnId] = state
        bindAudioButton(turnId)
    }

    private fun syncTurnAudioSource(turn: Turn, local: Boolean) {
        val index = history.indexOfFirst { it.id == turn.id }
        if (index >= 0 && history[index].cloudTts == local) {
            history[index] = history[index].copy(cloudTts = !local)
            persist()
            dialogueDirty = true
            if (page == Page.CHAT) render()
        }
    }

    private fun render() {
        if (page != Page.CHAT) return
        if (dialogueDirty) {
            dialogueDirty = false
            audioButtons.clear()
            dialogue.removeAllViews()
            if (history.isEmpty()) {
                dialogue.addView(label("想不起来的词，可以夹中文。", 14f, muted).apply {
                    gravity = Gravity.CENTER; setPadding(0, dp(18), 0, dp(20))
                })
            } else history.forEach { dialogue.addView(bubble(it.role == "user", it.text, turn = it).first) }
        }
        fun update(draft: Pair<View, TextView>, text: String) {
            draft.first.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
            if (draft.second.text.toString() != text) draft.second.text = text
        }
        update(draftUser, previewUser); update(draftReply, previewReply)
        followBottom()
    }

    private fun afterLayout(view: ScrollView, block: (ScrollView) -> Unit) {
        view.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                view.viewTreeObserver.removeOnPreDrawListener(this)
                if (page == Page.CHAT && view === scroll) block(view)
                return true
            }
        })
        view.invalidate()
    }

    private fun followBottom() {
        if (!stickToBottom || followScheduled) return
        followScheduled = true
        afterLayout(scroll) { view ->
            followScheduled = false
            if (stickToBottom) view.scrollTo(0, (view.getChildAt(0).height - view.height).coerceAtLeast(0))
        }
    }

    private var createSessionJob: Job? = null

    private fun newSession() {
        if (createSessionJob?.isActive == true) return
        createSessionJob = scope.launch {
            val hints = withContext(Dispatchers.IO) {
                runCatching { glossary.sample() }.onFailure { Log.w("OralLLM", "glossary unavailable") }
            }
            if (page != Page.SESSIONS || isFinishing) return@launch
            if (hints.isFailure) Toast.makeText(this@MainActivity, "生词本暂时无法读取，本会话不带旧词", Toast.LENGTH_SHORT).show()
            runCatching { store.create(hints.getOrDefault(emptyList())) }
                .onSuccess { listIndex = 0; listTop = 0; showChat(it) }
                .onFailure { Toast.makeText(this@MainActivity, "暂时无法创建会话", Toast.LENGTH_SHORT).show() }
        }
    }

    private fun goBack() {
        when (page) {
            Page.REVIEW -> { navigation++; reviewJob?.cancel(); showChat(session, restore = true) }
            Page.CHAT -> { reset(readyStatus()); showSessions() }
            Page.SESSIONS -> finish()
        }
    }

    @Deprecated("Android Back compatibility")
    override fun onBackPressed() = goBack()

    override fun onSaveInstanceState(outState: Bundle) {
        if (page != Page.SESSIONS) {
            outState.putString("session", session.id)
            outState.putBoolean("review", page == Page.REVIEW)
        }
        super.onSaveInstanceState(outState)
    }

    private fun reset(message: String) {
        generation++
        active?.cancel(); active = null
        kickPreheat()
        replayId = null
        audioStates.clear()
        audioButtons.keys.forEach(::bindAudioButton)
        retrySignal = null
        mic = null; speaker?.close(); speaker = null
        previewUser = ""; previewReply = ""
        if (page == Page.CHAT) {
            talk.text = "按住说话"; status.text = message; render()
        }
    }
    private suspend fun speakReplay(localTts: Boolean, voiceKey: String, sentences: Channel<String>, play: suspend (ByteArray, Int) -> Unit) {
        if (localTts) offlineVoice.synthesize(sentences, play)
        else cloud.synthesize(voiceKey, sentences, onStart = {
            if (scene().route(isMuted(), manual = true) != SpeechRoute.CLOUD) {
                throw StageError("朗读设置已变更 · 请再点一次重听")
            }
        }) { play(it, 16_000) }
    }

    private fun sentencesFor(text: String): Channel<String> {
        val pieces = mutableListOf<String>()
        SentenceBuffer().apply { push(text, pieces::add); finish(pieces::add) }
        return Channel<String>(pieces.size).apply { pieces.forEach { trySend(it) }; close() }
    }

    private fun replay(turn: Turn) {
        if (page != Page.CHAT || turn.role != "assistant") return
        reset("正在准备重听…")
        val token = generation
        replayId = turn.id
        val manualLocal = scene().route(isMuted(), manual = true) == SpeechRoute.LOCAL
        val voiceKey = apiSettings?.key(ApiCredential.VOICE).orEmpty()
        val clicked = PreheatTarget(session.id, turn.id)
        val neighbors = nearbyReplies(history, turn.id).filterNot { it.cloudTts }.map { PreheatTarget(session.id, it.id) }
        setAudioState(turn.id, AudioActionState(AudioActionPhase.LOADING, cloud = !manualLocal))
        launchInteractive {
            var track: PcmSpeaker? = null
            var generatedBytes = 0
            var audioRate = 0
            try {
                val clip = withContext(Dispatchers.IO) { replyAudio.read(turn.id) }
                if (token != generation) throw CancellationException()
                val resynthLocal = manualLocal
                val capture = if (clip == null) ReplyAudioCapture() else null
                suspend fun play(pcm: ByteArray, rate: Int) = withContext(Dispatchers.Main.immediate) {
                    if (token != generation) throw CancellationException()
                    val s = track ?: PcmSpeaker(rate).also {
                        track = it; speaker = it
                        status.text = when {
                            clip == null -> "正在重听 · ${if (resynthLocal) "端侧" else "云端"}朗读"
                            clip.original -> "正在重听原音"
                            else -> "正在重听缓存音频"
                        }
                    }
                    capture?.let {
                        it.append(pcm, rate)
                        generatedBytes += pcm.size
                        audioRate = rate
                        setAudioState(
                            turn.id,
                            AudioActionState(
                                AudioActionPhase.SYNTHESIZING,
                                AudioProgress.fraction(turn.text, generatedBytes, audioRate),
                                cloud = !resynthLocal,
                            ),
                        )
                    }
                    s.write(pcm)
                }
                if (clip != null) {
                    cachedAudio = cachedAudio + (turn.id to CachedAudio.fromLocal(clip.local))
                    syncTurnAudioSource(turn, clip.local)
                    setAudioState(turn.id, AudioActionState(AudioActionPhase.PLAYING, cloud = !clip.local))
                    play(clip.pcm, clip.rate)
                } else {
                    cachedAudio = cachedAudio - turn.id
                    bindAudioButton(turn.id)
                    refreshAudioBadges()
                    withContext(Dispatchers.IO) {
                        runCatching { preheatQueue.promote(clicked, neighbors.filterNot { replyAudio.contains(it.turnId) }) }
                    }
                    if (!resynthLocal && voiceKey.isBlank()) throw StageError("没有音频缓存 · 请先配置云端语音 API Key")
                    status.text = if (resynthLocal) "正在端侧合成…" else "正在云端合成…"
                    setAudioState(turn.id, AudioActionState(AudioActionPhase.SYNTHESIZING, 0.03f, cloud = !resynthLocal))
                    val sentences = sentencesFor(turn.text)
                    try {
                        speakReplay(resynthLocal, voiceKey, sentences, ::play)
                        setAudioState(turn.id, AudioActionState(AudioActionPhase.SYNTHESIZING, 1f, cloud = !resynthLocal))
                    } finally { sentences.cancel() }
                }
                track?.drain()
                if (capture != null) {
                    saveReplyAudio(turn.id, capture, original = false, local = resynthLocal)
                    if (replyAudioSource(turn.id) == CachedAudio.fromLocal(resynthLocal) && token == generation) {
                        syncTurnAudioSource(turn, resynthLocal)
                    }
                }
                if (token == generation) status.text = "重听结束 · ${voiceMode()}"
            } catch (_: TimeoutCancellationException) {
                if (token == generation) status.text = "重听超时，可再试一次"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (token == generation) status.text = (e as? StageError)?.message ?: "暂时无法重听，可再试一次"
            } finally {
                track?.close()
                if (speaker === track) speaker = null
                if (token == generation) {
                    if (replayId == turn.id) replayId = null
                    setAudioState(turn.id, null)
                }
            }
        }
    }

    private suspend fun replyAudioSource(id: String): CachedAudio? = withContext(Dispatchers.IO) {
        replyAudio.cachedSources(setOf(id))[id]
    }

    private suspend fun saveReplyAudio(id: String, capture: ReplyAudioCapture, original: Boolean = true, local: Boolean = false) {
        val clip = capture.complete(original, local) ?: return
        withContext(Dispatchers.IO) {
            ensureActive()
            try { replyAudio.save(id, clip) }
            catch (e: java.io.IOException) { Log.w("OralTts", "audio cache write did not finish") }
            finally { withContext(NonCancellable + Dispatchers.Main.immediate) { refreshAudioBadges() } }
        }
    }

    private fun finishMic() {
        mic?.releaseSoon()
        if (mic != null) {
            mic = null
            talk.text = "按住说话（可打断）"
            status.text = "正在等识别定稿…"
        }
    }

    private fun sendText(input: EditText) {
        val content = input.text.toString().trim()
        // A new message interrupts any in-flight reply; the reset() below cancels the old job.
        if (content.isEmpty()) return
        val settings = apiSettings ?: run { showConfigReadError(); return }
        val source = settings.source
        val llmKey = settings.key(source.credential)
        if (llmKey.isBlank()) { configureKey(source.credential); return }
        stickToBottom = true
        reset(readyStatus())
        val token = generation
        addTurn("user", content); render()
        input.setText("")
        status.text = "搭子在想怎么接话…"
        launchInteractive {
            try {
                respond(source, llmKey, settings.key(ApiCredential.VOICE), token, SystemClock.elapsedRealtime())
                if (token == generation && status.text == "搭子在想怎么接话…") status.text = readyStatus()
            } catch (_: TimeoutCancellationException) {
                if (token == generation) status.text = "模型请求超时，可再试一次"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (token == generation) status.text = (e as? StageError)?.message ?: "本轮失败（${e.javaClass.simpleName}）"
            } finally {
                if (token == generation) { previewReply = ""; render() }
            }
        }
    }

    private fun begin() {
        if (replayId != null) reset(readyStatus())
        val settings = apiSettings ?: run { showConfigReadError(); return }
        val source = settings.source
        val llmKey = settings.key(source.credential)
        val voiceKey = settings.key(ApiCredential.VOICE)
        if (llmKey.isBlank()) { configureKey(source.credential); return }
        val localAsr = localAsr()
        if (!localAsr && voiceKey.isBlank()) { configureKey(ApiCredential.VOICE); return }
        if (localAsr && !voiceModels.ready(VoicePack.ASR)) { status.text = "识别模型未就绪 · 请到配置准备"; return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 20)
            return
        }
        stickToBottom = true // Pressing to speak begins a new turn, even if the chat was scrolled up.
        reset("正在听… 松手发送")
        val turnId = generation
        val capture = Mic().also { mic = it }
        val userStarted = SystemClock.elapsedRealtime()
        talk.text = "松手发送"
        launchInteractive {
            try {
                val transcript = coroutineScope {
                    val recording = launch { capture.capture() }
                    try {
                        recognize(capture, localAsr, voiceKey, turnId) { text ->
                            if (turnId == generation) { previewUser = text; render() }
                        }
                    } finally { recording.cancel() }
                }.trim()
                if (turnId != generation) return@launchInteractive
                mic = null
                previewUser = ""
                if (transcript.isBlank()) { status.text = "没听到可识别内容，再试一次"; render(); return@launchInteractive }
                addTurn("user", transcript); render()
                status.text = "搭子在想怎么接话…"; talk.text = "按住说话（可打断）"
                val elapsed = respond(source, llmKey, voiceKey, turnId, userStarted)
                if (turnId == generation && !isMuted() && elapsed != null) {
                    status.text = "${voiceMode()} · 首段音频 ${elapsed} ms（从开录算）"
                } else if (turnId == generation && status.text == "搭子在想怎么接话…") status.text = readyStatus()
            } catch (_: TimeoutCancellationException) { if (turnId == generation) status.text = "语音或模型请求超时，可再试一次" }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (turnId == generation) status.text = (e as? StageError)?.message ?: "本轮失败（${e.javaClass.simpleName}）" }
            finally {
                if (turnId == generation) {
                    retrySignal = null; mic = null; previewUser = ""; previewReply = ""
                    talk.text = "按住说话"; render()
                }
            }
        }
    }

    // Recognition with replay: the utterance is buffered by Mic, so network/ASR failures retry the
    // same audio. One automatic retry covers transient blips; afterwards the turn parks until the
    // user taps the talk button (manual retry) or stops the turn.
    private suspend fun recognize(
        capture: Mic, localAsr: Boolean, voiceKey: String, turnId: Int, onPartial: (String) -> Unit
    ): String {
        if (localAsr) {
            return offlineVoice.transcribe(capture.frames) { text ->
                withContext(Dispatchers.Main.immediate) { onPartial(text) }
            }.trim()
        }
        var attempt = 0
        while (true) {
            attempt++
            val source = if (attempt == 1) capture.frames else capture.replay()
            val outcome = runCatching {
                // The turn job runs on Dispatchers.Main.immediate, so this non-suspend callback
                // already arrives on the main thread.
                cloud.transcribe(voiceKey, source, onPartial)
            }
            outcome.getOrNull()?.let { return it.trim() }
            val cause = outcome.exceptionOrNull()!!
            // Outer-job cancellation must propagate; an inner withTimeout failure is retriable.
            if (cause is CancellationException && cause !is TimeoutCancellationException) throw cause
            if (turnId != generation) throw CancellationException("本轮已被新操作取代")
            // A genuinely too-short recording fails identically on every replay; don't park on it.
            if (capture.bufferedBytes() < 9600) throw StageError("录音不足 0.3 秒，按住再说一次")
            val detail = (cause as? StageError)?.message ?: "网络异常（${cause.javaClass.simpleName}）"
            if (attempt == 1) {
                withContext(Dispatchers.Main.immediate) {
                    if (turnId == generation) {
                        status.text = "识别连接异常，正在用原录音自动重试…"
                        talk.text = "重试中…"; render()
                    }
                }
                delay(800)
                continue
            }
            val signal = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main.immediate) {
                retrySignal = signal
                status.text = "识别失败：$detail · 点按右侧按钮用原录音重试，返回会话列表可放弃"
                talk.text = "点按重试识别"; render()
            }
            try {
                signal.await()
            } finally {
                withContext(Dispatchers.Main.immediate) { if (retrySignal === signal) retrySignal = null }
            }
            if (turnId != generation) throw CancellationException("本轮已被新操作取代")
            withContext(Dispatchers.Main.immediate) {
                if (turnId == generation) { status.text = "正在用原录音重试…"; talk.text = "重试中…"; render() }
            }
        }
    }

    private suspend fun respond(source: LlmSource, llmKey: String, voiceKey: String, turnId: Int, userStarted: Long): Long? = coroutineScope {
        val route = scene().route(isMuted())
        val localTts = route == SpeechRoute.LOCAL
        val unavailable = when {
            localTts && !voiceModels.ready(VoicePack.TTS) -> "朗读模型未就绪 · 可在配置里下载"
            route == SpeechRoute.CLOUD && voiceKey.isBlank() -> "云端朗读未配置语音 API Key"
            else -> null
        }
        val pipe = Channel<String>(Channel.UNLIMITED)
        val chunks = SentenceBuffer()
        val all = StringBuilder()
        val ui = this
        var firstAudio: Long? = null
        var cloudStarted = false
        var speechError = unavailable
        var savedReplyId: String? = null
        var generatedPcmBytes = 0
        var audioRate = 0
        var synthesisFinished = false
        val capture = ReplyAudioCapture()
        val playback = if (route == SpeechRoute.SILENT || unavailable != null) null else async {
            var track: PcmSpeaker? = null
            try {
                suspend fun play(pcm: ByteArray, rate: Int) = withContext(Dispatchers.Main.immediate) {
                    ensureActive()
                    if (turnId != generation || isMuted()) throw CancellationException()
                    val s = track ?: PcmSpeaker(rate).also { track = it; speaker = it }
                    if (firstAudio == null) {
                        firstAudio = SystemClock.elapsedRealtime() - userStarted
                        status.text = "搭子正在朗读…"
                    }
                    capture.append(pcm, rate)
                    generatedPcmBytes += pcm.size
                    audioRate = rate
                    savedReplyId?.let { id ->
                        setAudioState(
                            id,
                            AudioActionState(
                                AudioActionPhase.SYNTHESIZING,
                                AudioProgress.fraction(all.toString(), generatedPcmBytes, audioRate),
                                cloud = !localTts,
                            ),
                        )
                    }
                    s.write(pcm)
                }
                if (localTts) offlineVoice.synthesize(pipe, ::play)
                else cloud.synthesize(voiceKey, pipe, onStart = {
                    ensureActive()
                    if (isMuted() || turnId != generation) throw CancellationException()
                    cloudStarted = true
                }) { play(it, 16_000) }
                synthesisFinished = true
                savedReplyId?.let {
                    setAudioState(it, AudioActionState(AudioActionPhase.SYNTHESIZING, 1f, cloud = !localTts))
                }
                track?.drain()
                true
            } catch (e: TimeoutCancellationException) {
                speechError = "朗读超时 · 可点小喇叭重听"; false
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                speechError = (e as? StageError)?.message ?: "朗读暂时失败 · 可点小喇叭重听"; false
            } finally {
                track?.close()
                if (speaker === track) speaker = null
            }
        }
        autoSpeech = playback
        fun send(sentence: String) { if (playback?.isActive == true) pipe.trySend(sentence) }
        var committed = false
        try {
            val reply = cloud.reply(source, llmKey, history.toList(), session.glossaryHints) { delta ->
                val text = all.append(delta).toString()
                ui.launch { if (turnId == generation && !committed) { previewReply = text; render() } }
                chunks.push(delta, ::send)
            }
            if (turnId != generation) return@coroutineScope null
            committed = true; previewReply = ""
            // For a cloud pipeline still active, the final sentence may start the request after
            // committing this turn. Reserve that route now so it is never also queued locally.
            val cloudReserved = cloudStarted || (route == SpeechRoute.CLOUD && playback?.isActive == true)
            val saved = addTurn("assistant", reply, silent = route == SpeechRoute.SILENT || isMuted(),
                localTts = localTts, cloudTts = cloudReserved)
            savedReplyId = saved.id
            val target = PreheatTarget(session.id, saved.id)
            render()
            if (playback?.isActive == true) {
                val state = when {
                    synthesisFinished -> AudioActionState(AudioActionPhase.SYNTHESIZING, 1f, cloud = cloudReserved)
                    firstAudio != null -> AudioActionState(
                        AudioActionPhase.SYNTHESIZING,
                        AudioProgress.fraction(reply, generatedPcmBytes, audioRate),
                        cloud = cloudReserved,
                    )
                    else -> AudioActionState(AudioActionPhase.LOADING, cloud = cloudReserved)
                }
                setAudioState(saved.id, state)
            }
            status.text = when {
                isMuted() -> readyStatus()
                playback?.isActive != true -> speechError ?: readyStatus()
                firstAudio != null -> "搭子正在朗读…"
                localTts -> "正在端侧合成…"
                else -> "正在云端合成…"
            }
            chunks.finish(::send)
            pipe.close()
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { preheatQueue.advance(target.takeUnless { cloudReserved }) }
            }
            val played = try { playback?.await() == true } catch (e: CancellationException) {
                ensureActive() // The mute switch cancels only speech; a new turn cancels both.
                false
            }
            if (played) {
                saveReplyAudio(saved.id, capture, local = localTts)
                if (replyAudioSource(saved.id) != null) {
                    withContext(Dispatchers.IO) { runCatching { preheatQueue.complete(target) } }
                }
            }
            if (turnId == generation) status.text = speechError?.takeUnless { isMuted() } ?: readyStatus()
            if (played) firstAudio else null
        } finally {
            savedReplyId?.takeIf { turnId == generation }?.let { setAudioState(it, null) }
            pipe.cancel(); playback?.cancel()
            if (autoSpeech === playback) autoSpeech = null
        }
    }

    private var reviewJob: Job? = null

    private fun openReview() {
        if (page != Page.CHAT) return
        chatPosition = if (stickToBottom) null else scroll.scrollY
        reset(readyStatus())
        page = Page.REVIEW
        val token = ++navigation
        val target = session
        showReviewPage(target, message = "正在读取已保存的复盘…", busy = true)
        reviewJob = scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) { reviews.latest(target.id) }
                if (page == Page.REVIEW && token == navigation) showReviewPage(target, saved)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (page == Page.REVIEW && token == navigation) showReviewPage(target, message = "暂时读不到已保存的复盘。")
            }
        }
    }

    private fun generateReview(target: ChatSession, previous: SavedReview?) {
        val settings = apiSettings ?: run { showConfigReadError(); return }
        val source = settings.source
        val llmKey = settings.key(source.credential)
        if (llmKey.isBlank()) {
            showReviewPage(target, previous, "在会话列表的「配置」中填写${source.credential.label}后即可生成。")
            return
        }
        val input = target.turns.toList()
        if (input.none { it.role == "user" }) return
        val token = ++navigation
        showReviewPage(target, previous, "正在用${source.label}整理这一段对话…", busy = true)
        reviewJob = scope.launch {
            try {
                val text = cloud.review(source, llmKey, input)
                val saved = withContext(Dispatchers.IO) { reviews.save(target.id, target.title, text) }
                if (page == Page.REVIEW && token == navigation) showReviewPage(target, saved)
            } catch (_: TimeoutCancellationException) {
                if (page == Page.REVIEW && token == navigation) showReviewPage(target, previous, "复盘超时，可以重试。")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (page == Page.REVIEW && token == navigation) showReviewPage(target, previous, (e as? StageError)?.message ?: "生成复盘失败，可以重试。")
            }
        }
    }

    private fun showReviewPage(target: ChatSession, saved: SavedReview? = null, message: String? = null, busy: Boolean = false) {
        val root = column(chatBg)
        val bar = column()
        header(bar, "课后复盘", "聊天", emptyList())
        root.addView(bar)
        val content = column(chatBg).apply { setPadding(dp(18), dp(20), dp(18), dp(20)) }
        content.addView(label(target.title, 19f, bold = true))
        content.addView(label(saved?.let { "上次生成 · ${SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(Date(it.createdAt))}" }
            ?: "只回顾这一条会话", 13f, muted).apply { setPadding(0, dp(4), 0, dp(14)) })
        val hasSpeech = target.turns.any { it.role == "user" }
        val hint = message ?: if (saved == null) {
            if (hasSpeech) "还没有复盘。生成后，可以在这里回看值得练的词和句式。" else "先聊几句，再回来生成复盘。"
        } else null
        if (hint != null) content.addView(label(hint, 15f, muted).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0, 0, 0, dp(12))
        })
        if (saved != null) {
            content.addView(label("长按选中值得练的表达，在菜单里点「加入生词本」。", 13f, muted).apply {
                setPadding(0, 0, 0, dp(10))
            })
            content.addView(label(formatReview(saved.body), 16f).apply {
                background = rounded(Color.WHITE, 16); setPadding(dp(16), dp(14), dp(16), dp(14))
                setLineSpacing(dp(4).toFloat(), 1f); setTextIsSelectable(true)
                enableGlossarySelection(this)
            }, LinearLayout.LayoutParams(-1, -2))
        }
        val panel = ScrollView(this).apply { addView(content); isFillViewport = true }
        root.addView(panel, LinearLayout.LayoutParams(-1, 0, 1f))
        if (hasSpeech && !busy) {
            val footer = column().apply { setPadding(dp(18), dp(10), dp(18), dp(12)) }
            footer.addView(actionsButton(if (saved == null) "生成复盘" else "重新生成", true) { generateReview(target, saved) }, LinearLayout.LayoutParams(-1, -2))
            root.addView(footer)
        }
        setContentView(root)
    }

    private fun formatReview(body: String): CharSequence = SpannableStringBuilder().apply {
        val emphasis = Regex("\\*\\*(.+?)\\*\\*")
        body.lineSequence().forEachIndexed { index, raw ->
            if (index > 0) append('\n')
            val line = raw.trimEnd()
            val title = Regex("^#{1,6}\\s+").find(line)
            val text = if (title != null) line.substring(title.range.last + 1) else line.replace(Regex("^[-*]\\s+"), "• ")
            val start = length
            var pos = 0
            for (piece in emphasis.findAll(text)) {
                append(text.substring(pos, piece.range.first))
                val boldStart = length
                append(piece.groupValues[1]); setSpan(StyleSpan(Typeface.BOLD), boldStart, length, 0)
                pos = piece.range.last + 1
            }
            append(text.substring(pos))
            if (title != null && length > start) setSpan(StyleSpan(Typeface.BOLD), start, length, 0)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 20) status.text = if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
            "权限已允许 · 再按住说话" else "未获得麦克风权限，可在系统设置中开启"
    }
    override fun onStart() {
        super.onStart()
        lifecycleVisible = true
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(powerChanges, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(powerChanges, filter)
        refreshAudioBadges()
        kickPreheat()
    }
    override fun onStop() {
        lifecycleVisible = false
        unregisterReceiver(powerChanges)
        keyCheckJob?.cancel()
        voiceJob?.cancel()
        reset(readyStatus())
        super.onStop()
    }
    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
