package com.tgtv.videotv.td

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.drinkless.tdlib.TdApi
import org.json.JSONArray
import org.json.JSONObject

/**
 * Movie request wizard - requester side, beta.
 *
 * The user searches a movie through a Telegram movie bot using their own
 * account (TDLib in-process); the bot locks delivery behind channel joins and
 * this wizard walks the whole flow:
 *
 *   1. user types a movie name -> the app sends it to the bot in a DM
 *   2. the bot replies (unlock channels arrive as inline URL buttons)
 *   3. each gate button joins the chat IN-APP (no browser hop); every joined
 *      chat is tracked here as a temporary membership
 *   4. when the bot finally delivers the movie it is detected and offered for
 *      save: "Save to my library" forwards it to the user's own Saved
 *      Messages and verifies the copy exists
 *   5. then the wizard offers one-tap cleanup: leave every tracked temporary
 *      group. The saved movie is unaffected - Saved Messages is what the
 *      regular library already scans for user sessions.
 *
 * Every membership made inside this wizard is reversible with one tap; the
 * wizard explicitly tracks what was joined so nothing stays behind silently.
 *
 * One active request at a time; finished ones drop into a small history
 * (query, title, language, saved message id) shown at the bottom of the
 * wizard screen.
 */
object MovieRequests {

    private const val TAG = "MovieRequests"
    private const val PREFS = "requests"
    private const val KEY_ACTIVE = "active"
    private const val KEY_HISTORY = "history"
    private const val KEY_BOT = "bot_handle"

    /**
     * Built-in bots the wizard suggests in the picker. The first entry is
     * the primary default for movie searches; TVSeriesSearchBot is offered
     * for series. The user can always enter any other @handle instead -
     * this is only a convenience list, not an endorsement.
     */
    val DEFAULT_BOTS = listOf(
        "SearchMoviesBot",
        "TVSeriesSearchBot",
        "Spoty_xbot",
        "Angela2_moviebot",
    )

    /** A Telegram group/channel joined only to unlock a movie - temporary. */
    data class GateChat(
        val chatId: Long,
        val title: String,
        val inviteUrl: String,
        val joinedAt: Long,
    )

    /** A button from the bot's reply: a t.me link (join/file deep link) or
     *  an inline callback button (bots' "file" buttons are these). */
    data class GateButton(
        val label: String,
        val url: String,
        /** @Id of the bot message carrying the keyboard. */
        val msgId: Long = 0L,
        /** Inline-callback data (base64 in JSON); null = plain URL button. */
        val callback: ByteArray? = null,
    )

    enum class Status { SEARCHING, AWAITING_UNLOCK, MOVIE_RECEIVED, SAVED_CLEANUP, DONE }

    data class Request(
        val botHandle: String = "",
        val botChatId: Long = 0L,
        val query: String = "",
        val status: Status = Status.SEARCHING,
        /** Latest text from the bot (context; gates render as buttons). */
        val botText: String = "",
        val gateButtons: List<GateButton> = emptyList(),
        val tempChats: List<GateChat> = emptyList(),
        val movieMsgId: Long = 0L,
        val movieTitle: String = "",
        val movieSize: Long = 0L,
        val movieCaption: String = "",
        val savedMsgId: Long = 0L,
        val savedChatId: Long = 0L,
        val language: String = "",
        /** Transient info/error line for the UI. */
        val info: String = "",
        /** Last file payload asked to the bot (60 s anti-flood cooldown). */
        val lastPayload: String = "",
        val lastPayloadAt: Long = 0L,
        /** Last search text sent (25 s anti-flood cooldown). */
        val lastQuery: String = "",
        val lastQueryAt: Long = 0L,
        val updatedAt: Long = System.currentTimeMillis(),
    )

    data class HistoryEntry(
        val query: String,
        val botHandle: String,
        val title: String,
        val language: String,
        val savedMsgId: Long,
        val savedChatId: Long,
        val tempChats: Int,
        val at: Long,
    )

    private val _active = MutableStateFlow<Request?>(null)
    val active: StateFlow<Request?> = _active.asStateFlow()

    private val _history = MutableStateFlow<List<HistoryEntry>>(emptyList())
    val history: StateFlow<List<HistoryEntry>> = _history.asStateFlow()

    private var appContext: Context? = null
    private val mutex = Mutex()

    /** Fires the auto-leave cleanup when a movie arrives. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Process-wide TDLib listener owned by the engine itself: bot replies and
     * movie deliveries are processed (and temporary channels auto-left) while
     * the app runs with the wizard closed, not only while this screen is up.
     */
    private val tdListener: (TdApi.Object) -> Unit = { o ->
        if (o is TdApi.UpdateNewMessage) onBotMessage(o.message)
    }

    private var listenerAttached = false

    private fun prefs(): SharedPreferences =
        appContext!!.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Seeds persisted state; call from the wizard activity before use. */
    fun ensure(context: Context) {
        appContext = context.applicationContext
        if (!listenerAttached) {
            listenerAttached = true
            TdLib.addListener(tdListener)
        }
        if (_active.value != null) return
        val p = prefs()
        _history.value = decodeHistory(p.getString(KEY_HISTORY, null))
        // SearchMoviesBot is the primary movie bot: seed it for fresh
        // installs and move the two old default picks onto it, while
        // leaving any other explicitly chosen handle untouched.
        val oldDefaults = setOf("Spoty_xbot", "Angela2_moviebot")
        val saved = p.getString(KEY_BOT, "") ?: ""
        val bot = if (saved.isBlank() || saved in oldDefaults) DEFAULT_BOTS.first() else saved
        if (bot != saved) p.edit().putString(KEY_BOT, bot).apply()
        p.getString(KEY_ACTIVE, null)?.let { raw ->
            _active.value = runCatching { decodeRequest(JSONObject(raw)) }.getOrNull()
        }
        // Older builds tracked the movie bot itself as a temp chat when its
        // file buttons were mistaken for join gates - drop those.
        _active.value?.let { r ->
            if (r.botChatId != 0L && r.tempChats.any { it.chatId == r.botChatId }) {
                _active.value = r.copy(tempChats = r.tempChats.filterNot { c -> c.chatId == r.botChatId })
                persistActive()
            }
        }
        if (_active.value == null && bot.isNotBlank()) {
            _active.value = Request(botHandle = bot)
        }
    }

    /** The saved movie-bot handle (empty = never picked). */
    fun savedBot(): String = appContext?.let { prefs().getString(KEY_BOT, "") } ?: ""

    fun setBot(handle: String) {
        val clean = handle.trim().removePrefix("@")
        if (clean.isBlank()) return
        prefs().edit().putString(KEY_BOT, clean).apply()
        val r = _active.value
        _active.value = when {
            r == null -> Request(botHandle = clean)
            // In-flight delivered/saved state survives; SEARCHING/AWAITING
            // links re-resolve against the new bot on the next search.
            r.status in listOf(Status.SEARCHING, Status.AWAITING_UNLOCK) ->
                r.copy(botHandle = clean, botChatId = 0L)
            else -> r.copy(botHandle = clean)
        }
        persistActive()
    }

    private fun get(): Request? = _active.value

    private fun update(f: (Request) -> Request) {
        _active.value = _active.value?.let(f)?.copy(updatedAt = System.currentTimeMillis())
        persistActive()
    }

    private fun persistActive() {
        val r = _active.value ?: return
        runCatching { prefs().edit().putString(KEY_ACTIVE, encodeRequest(r).toString()).apply() }
            .onFailure { Log.w(TAG, "persist active failed", it) }
    }

    // ------------------------------------------------------------- actions

    /** Resolves the configured bot into a chat id; false = unknown handle. */
    private suspend fun requireBotChat(): Long? {
        val r = get() ?: return null
        val handle = r.botHandle.ifBlank { savedBot() }
        if (handle.isBlank()) {
            update { it.copy(info = "Pick the movie bot first (tap the bot row)") }
            return null
        }
        if (!TdLib.isStarted) return null
        val chat = runCatching { TdLib.send(TdApi.SearchPublicChat(handle)) }.getOrNull()
            as? TdApi.Chat
        return chat?.id?.takeIf { it != 0L }
    }

    /**
     * Sends [query] to the configured movie bot and starts a fresh request.
     * A still-unsaved previous request is replaced; a SAVED one drops into
     * history first. False = could not reach the bot (info explains why).
     */
    suspend fun search(query: String): Boolean {
        val q = query.trim()
        val r0 = get() ?: Request(botHandle = savedBot())
        if (q.isEmpty()) {
            update { it.copy(info = "Type a movie name first") }
            return false
        }
        // Movie bots return mixed formats (samples, GIFs, photos). Ask for
        // MKV explicitly unless the user already typed a video extension.
        val hasExtension = Regex("""\.(mkv|mp4|mov|avi|webm|m4v|ts|wmv|flv|m2ts)\b""")
            .containsMatchIn(q.lowercase())
        val botQuery = if (hasExtension) q else "$q mkv"
        // Anti-flood: the same query again right away must not re-send.
        val now = System.currentTimeMillis()
        if (q == r0.lastQuery && now - r0.lastQueryAt < 25_000L) {
            update { it.copy(info = "Already sent \"${q}\" - give the bot a few seconds") }
            return false
        }
        if (!TdLib.isStarted) {
            _active.value = r0.copy(query = q, info = "Not signed in to Telegram yet")
            return false
        }
        val botChatId = requireBotChat()
        if (botChatId == null || botChatId == 0L) {
            update { it.copy(info = "Could not find @${r0.botHandle} - check the handle") }
            return false
        }
        // A previous SAVED (or DONE) request completes here; unsaved work is
        // replaced by the new search.
        if (r0.savedMsgId != 0L) archive()
        _active.value = (get() ?: r0).copy(
            botChatId = botChatId,
            query = q,
            status = Status.SEARCHING,
            botText = "",
            gateButtons = emptyList(),
            movieMsgId = 0L,
            movieTitle = "",
            info = "Search sent to @${(get() ?: r0).botHandle} (MKV preferred)",
            lastQuery = q,
            lastQueryAt = now,
        )
        persistActive()
        return runCatching {
            TdLib.send(
                TdApi.SendMessage(
                    botChatId,
                    null,
                    null,
                    null,
                    null,
                    TdApi.InputMessageText(TdApi.FormattedText(botQuery, null), null, false),
                ),
            )
        }.fold(
            onSuccess = { true },
            onFailure = { e ->
                Log.e(TAG, "search send failed", e)
                update { it.copy(info = "Telegram refused the message: ${e.message}") }
                false
            },
        )
    }

    /**
     * Clicks a bot inline CALLBACK button ("file" buttons of catalog bots).
     * Fires [TdApi.GetCallbackQueryAnswer] exactly like the official client;
     * if the bot answers with a continue link (t.me deep link) it is
     * followed immediately, which normally makes the bot send the file.
     */
    suspend fun pressCallback(button: GateButton): String? {
        val r = get() ?: return "Start a request first"
        if (!TdLib.isStarted) return "Not signed in to Telegram yet"
        val data = button.callback ?: return "Not a file button"
        if (r.botChatId == 0L || button.msgId == 0L) return "Button out of date - search again"
        // Anti-flood re-tap shield, same as file requests.
        val now = System.currentTimeMillis()
        val key = button.label + "#" + button.msgId
        if (key == r.lastPayload && now - r.lastPayloadAt < 60_000L) {
            update { it.copy(info = "Already asked for this file - waiting for the bot") }
            return null
        }
        val answer = runCatching {
            TdLib.send(
                TdApi.GetCallbackQueryAnswer(
                    r.botChatId,
                    button.msgId,
                    TdApi.CallbackQueryPayloadData(data),
                ),
            )
        }.getOrNull() as? TdApi.CallbackQueryAnswer
        val line = when {
            answer == null -> "Button failed - may need a fresh search"
            !answer.text.isNullOrBlank() && answer.showAlert -> answer.text
            else -> "Asked @${r.botHandle} - waiting for the file"
        }
        update { it.copy(info = line, lastPayload = key, lastPayloadAt = now) }
        // Bots sometimes answer a callback with a deep link instead of the
        // file: follow it right away.
        answer?.url?.takeIf { !it.isNullOrBlank() }?.let { link ->
            return if (startPayloadOf(link) != null) requestFile(link) else {
                Log.d(TAG, "callback answered with unhandled url: $link")
                null
            }
        }
        return null
    }

    /**
     * Clicks a bot's FILE button: t.me/<bot>?start=<payload> deep links are
     * Telegram's way of wiring a deep link to the bot itself, and the click
     * simply makes the client send "/start <payload>" into the DM. Replays
     * exactly that so the bot releases the file - the movie then arrives as
     * a normal message and [onBotMessage] catches it.
     */
    suspend fun requestFile(url: String): String? {
        val r = get() ?: return "Start a request first"
        if (!TdLib.isStarted) return "Not signed in to Telegram yet"
        val (domain, payload) = startPayloadOf(url) ?: return "Not a bot file link"
        // Anti-flood re-tap shield: the same payload inside one minute does
        // not re-send the /start click (bots answer delivery with delay, and
        // hammering the same click triggers Telegram "too many attempts").
        val now = System.currentTimeMillis()
        if (payload == r.lastPayload && now - r.lastPayloadAt < 60_000L) {
            update { it.copy(info = "Already asked for this file - waiting for the bot") }
            return null
        }
        val chatId: Long = if (r.botChatId != 0L && domain.equals(r.botHandle, true)) {
            r.botChatId
        } else {
            (runCatching { TdLib.send(TdApi.SearchPublicChat(domain)) }.getOrNull()
                as? TdApi.Chat)?.id ?: return "Could not reach @$domain"
        }
        val sent = runCatching {
            TdLib.send(
                TdApi.SendMessage(
                    chatId,
                    null,
                    null,
                    null,
                    null,
                    TdApi.InputMessageText(
                        TdApi.FormattedText("/start $payload", null),
                        null,
                        false,
                    ),
                ),
            )
        }.onFailure { Log.e(TAG, "file request failed", it) }
        if (sent.isFailure) {
            val why = sent.exceptionOrNull()?.message ?: "unknown error"
            if (why.contains("flood", true) || why.contains("attempts", true) || "429" in why) {
                update { it.copy(info = "The bot is rate-limiting - wait a minute, then tap Get again") }
                return null
            }
            return "Could not ask the bot for the file"
        }
        update {
            it.copy(
                info = "Asked @${it.botHandle} for the file - waiting for delivery",
                lastPayload = payload,
                lastPayloadAt = now,
            )
        }
        return null
    }

    /**
     * Bot self deep-links: returns (botDomain, startPayload), or null when
     * [url] is not one. t.me/<bot>?start=xx, telegram.me equivalents, and
     * tg://resolve?domain=<bot>&start=xx all match.
     */
    private fun startPayloadOf(url: String): Pair<String, String>? {
        val payload = Regex("[?&]start=([^&\\s]+)").find(url)?.groupValues?.get(1)
            ?: return null
        val domain = Regex("[?&]domain=([A-Za-z0-9_]+)").find(url)?.groupValues?.get(1)
            ?: url.substringAfter("t.me/").substringAfter("telegram.me/")
                .substringBefore('?').substringBefore('#').substringBefore('/')
        if (domain.isBlank() || !domain.matches(Regex("[A-Za-z][A-Za-z0-9_]{3,63}"))) return null
        return domain to payload
    }

    /**
     * Joins a gate from the bot's reply, in-app. Handles chat invite links
     * (t.me/+..., t.me/joinchat/...) and public links (t.me/<username>).
     * Returns an error line for the UI, or null on success (including
     * "already a member" - the membership is then just tracked).
     */
    suspend fun join(url: String): String? {
        val link = url.trim()
        if (get() == null) return "Start a request first"
        if (!TdLib.isStarted) return "Not signed in to Telegram yet"

        // Bot self deep-links (t.me/<bot>?start=<payload>) are file-delivery
        // buttons, NOT join gates: clicking one must re-send the start
        // payload so the bot releases the file.
        if (startPayloadOf(link) != null) return requestFile(link)

        val isInvite = link.contains("/+") || link.contains("joinchat/")

        var chatId = 0L
        var title = ""
        var lookupErr = ""
        if (isInvite) {
            val infoTry = runCatching { TdLib.send(TdApi.CheckChatInviteLink(link)) }
            val info = infoTry.getOrNull() as? TdApi.ChatInviteLinkInfo
            if (info == null) {
                lookupErr = infoTry.exceptionOrNull()?.message ?: ""
            }
            title = info?.title ?: ""
            chatId = info?.chatId ?: 0L
            val joinTry = runCatching { TdLib.send(TdApi.JoinChatByInviteLink(link)) }
            when (val result = joinTry.getOrNull()) {
                is TdApi.ChatJoinResultSuccess -> {
                    if (chatId == 0L) chatId = result.chatId
                }
                is TdApi.ChatJoinResultRequestSent -> {
                    update { it.copy(info = "Join request sent to \"$title\" - waiting for owner approval") }
                }
                is TdApi.ChatJoinResultDeclined ->
                    return "That invite was declined"
                is TdApi.ChatJoinResultGuardBotApprovalRequired ->
                    return "Approval required by the guard bot"
                else -> {
                    // Either "already a member" (fine - just track it) or a
                    // real failure: surface the TDLib reason to the user.
                    val why = joinTry.exceptionOrNull()?.message ?: ""
                    val alreadyMember = "USER_ALREADY_PARTICIPANT" in why
                    if (!alreadyMember) {
                        val clean = why.substringAfter("message=", "").trimEnd('}', ')')
                            .ifBlank { "Unknown Telegram error" }
                        return if (chatId != 0L) "You may already be in this channel - $clean" else "Join failed: $clean"
                    }
                }
            }
        } else {
            val username = publicUsernameOf(link)
                ?: return "Not a Telegram link: $link"
            val chat = runCatching { TdLib.send(TdApi.SearchPublicChat(username)) }.getOrNull()
                as? TdApi.Chat ?: return "Could not resolve @$username - not joined, nothing tracked"
            title = chat.title ?: ""
            chatId = chat.id
            if (chatId == (get()?.botChatId ?: 0L)) {
                return "That is the movie bot itself - use one of the file buttons"
            }
            runCatching { TdLib.send(TdApi.JoinChat(chatId)) }
        }
        if (chatId == 0L) {
            val clean = lookupErr
                .substringAfter("message=", "")
                .trimEnd('}', ')')
                .ifBlank { "Telegram did not resolve that link" }
            return "Not joined - nothing was tracked. Telegram said: $clean"
        }
        if (title.isBlank()) {
            val chat = runCatching { TdLib.send(TdApi.GetChat(chatId)) }.getOrNull() as? TdApi.Chat
            title = chat?.title ?: "Joined chat"
        }
        mutex.withLock {
            val cur = _active.value ?: return@withLock
            if (cur.tempChats.any { it.chatId == chatId || (link.isNotBlank() && it.inviteUrl == link) }) {
                update { it.copy(info = "Already tracking \"${title}\"") }
            } else {
                update {
                    it.copy(
                        tempChats = it.tempChats + GateChat(chatId, title, link, System.currentTimeMillis()),
                        info = "Joined & tracking \"$title\"",
                    )
                }
            }
        }
        return null
    }

    /**
     * Forwards the received movie to the user's own Saved Messages and
     * verifies the copy actually exists with content. Returns an error line,
     * or null on success (language is detected meanwhile).
     */
    suspend fun saveToLibrary(): String? {
        val r = get() ?: return "Nothing to save"
        if (r.movieMsgId == 0L) return "No movie received yet"
        val ownChat = TdLib.ownChat()
        val ownId = ownChat?.id ?: TdLib.me?.id
            ?: return "Not signed in with your account"
        val forwarded = runCatching {
            TdLib.send(
                TdApi.ForwardMessages(
                    ownId,
                    null,
                    r.botChatId,
                    longArrayOf(r.movieMsgId),
                    null,
                    false, // asCopy=false: forward the attachment itself
                    true,  // removeCaption: drop the bot's caption (often junk);
                    //        the library then titles the copy by its file name
                ),
            )
        }.getOrNull() ?: return "Forward failed - check your connection"
        val newId = forwarded.messages.firstOrNull()?.id ?: 0L
        if (newId == 0L) return "Forward failed - try again"
        // Verify: the copy must exist in Saved Messages and still carry video
        val verified = runCatching {
            TdLib.send(TdApi.GetMessages(ownId, longArrayOf(newId)))
        }.getOrNull()
        val ok = verified?.messages?.firstOrNull()?.let { isMovieMessage(it.content) } == true
        if (!ok) return "Could not verify the saved copy"
        val lang = detectLanguage(r.movieTitle, r.movieCaption).ifBlank { "Unknown" }
        update {
            it.copy(
                status = Status.SAVED_CLEANUP,
                savedMsgId = newId,
                savedChatId = ownId,
                language = lang,
                info = "Saved to your library - $lang",
            )
        }
        return null
    }

    /**
     * Leaves every tracked temporary group. Returns how many succeeded.
     * The saved movie is independent of these chats; channels that were left
     * drop off the tracked list.
     */
    suspend fun leaveTempChats(): Int {
        val list = get()?.tempChats ?: return 0
        if (list.isEmpty()) return 0
        var left = 0
        val remaining = mutableListOf<GateChat>()
        for (g in list) {
            if (g.chatId != 0L &&
                runCatching { TdLib.send(TdApi.LeaveChat(g.chatId)) }.isSuccess
            ) {
                left++
            } else {
                remaining.add(g)
            }
        }
        update { it.copy(tempChats = remaining, info = "$left of ${list.size} temporary group(s) left") }
        return left
    }

    /** Completes the request; a solved one moves into history. */
    fun archive() {
        val r = _active.value ?: return
        if (r.savedMsgId != 0L) {
            _history.value = listOf(
                HistoryEntry(
                    query = r.query,
                    botHandle = r.botHandle,
                    title = r.movieTitle,
                    language = r.language,
                    savedMsgId = r.savedMsgId,
                    savedChatId = r.savedChatId,
                    tempChats = r.tempChats.size,
                    at = r.updatedAt,
                ),
            ) + _history.value.take(19)
            runCatching {
                prefs().edit()
                    .putString(KEY_HISTORY, encodeHistory(_history.value).toString())
                    .apply()
            }
        }
        _active.value = Request(botHandle = r.botHandle)
        persistActive()
    }

    // ------------------------------------------------------- bot messages

    /**
     * Wired by [RequestsActivity]'s TDLib listener: incoming bot-DM messages
     * are classified here (gate reply with unlock buttons, or the movie).
     */
    fun onBotMessage(msg: TdApi.Message) {
        val r = _active.value ?: return
        if (r.botChatId == 0L || msg.chatId != r.botChatId) return
        if (msg.isOutgoing) return // our own search echo
        Log.d(TAG, "bot msg ${msg.id}: ${msg.content?.javaClass?.simpleName} markup=${msg.replyMarkup != null}")
        when (val c = msg.content) {
            is TdApi.MessageText -> {
                val gates = gateButtonsOf(msg, preferVideo = true)
                update {
                    it.copy(
                        botText = c.text.text,
                        gateButtons = gates,
                        status = if (it.status == Status.SEARCHING) {
                            if (gates.isNotEmpty()) Status.AWAITING_UNLOCK else it.status
                        } else {
                            it.status
                        },
                        info = if (gates.isNotEmpty()) {
                            if (gates.any { g -> g.callback != null }) {
                                "Unlock: tap a Get button below"
                            } else {
                                "Unlock with the channels the bot asked for"
                            }
                        } else it.info,
                    )
                }
            }
            is TdApi.MessageVideo -> movieOrButtons(msg, c.video.fileName, c.video.video.size, c.video.duration, c.caption.text)
            is TdApi.MessageAnimation -> movieOrButtons(msg,
                c.animation.fileName, c.animation.animation.size, c.animation.duration, c.caption.text)
            is TdApi.MessageDocument ->
                if (documentIsVideo(c.document)) {
                    movieOrButtons(msg, c.document.fileName, c.document.document.size, 0, c.caption.text)
                } else if (msg.replyMarkup != null) {
                    captureButtons(msg)
                }
            is TdApi.MessagePhoto -> captureButtons(msg)
            else -> {
                // Some bots hang the keyboard on unusual content (sticker,
                // audio, media spoilers...): still capture its buttons.
                if (msg.replyMarkup != null) captureButtons(msg)
            }
        }
    }

    /** Attachments that fail the movie check (previews, GIFs) still carry the
     *  bot's file keyboard - capture it so nothing becomes untappable. */
    private fun movieOrButtons(
        msg: TdApi.Message,
        fileName: String,
        sizeBytes: Long,
        durationSec: Int,
        caption: String,
    ) {
        val isMovie = durationSec >= 60 || sizeBytes >= 20_000_000L
        if (isMovie) {
            handleMovie(msg, fileName, sizeBytes, durationSec, caption)
        } else if (msg.replyMarkup != null) {
            captureButtons(msg)
        }
    }

    /** Sets the current gate buttons from a message's inline keyboard. */
    private fun captureButtons(msg: TdApi.Message) {
        val gates = gateButtonsOf(msg, preferVideo = true)
        if (gates.isEmpty()) return
        update {
            it.copy(
                gateButtons = gates,
                status = if (it.status == Status.SEARCHING) Status.AWAITING_UNLOCK else it.status,
                info = if (gates.any { g -> g.callback != null }) "Unlock: tap a Get button below" else it.info,
            )
        }
    }

    private fun handleMovie(msg: TdApi.Message, fileName: String, sizeBytes: Long, durationSec: Int, caption: String) {
        val r = _active.value ?: return
        if (!(r.status == Status.SEARCHING || r.status == Status.AWAITING_UNLOCK)) return
        if (msg.id == r.movieMsgId) return
        if (durationSec < 60 && sizeBytes < 20_000_000L) return // shorts/GIFs
        // A ready but unsaved movie can be superseded by a newer delivery
        if (r.status == Status.MOVIE_RECEIVED && r.movieMsgId != 0L) {
            if (sizeBytes > r.movieSize) { /* newer take wins */ } else return
        }
        if (r.status == Status.SAVED_CLEANUP) return // already saving/saved
        Log.i(TAG, "movie detected: $fileName ($sizeBytes bytes, ${durationSec}s)")
        update {
            it.copy(
                status = Status.MOVIE_RECEIVED,
                movieMsgId = msg.id,
                movieTitle = fileName.ifBlank { caption.ifBlank { "Movie" } },
                movieSize = sizeBytes,
                movieCaption = caption,
                info = "Movie received - leaving the temporary channels",
            )
        }
        // Auto-leave: every tracked temporary channel is dropped the moment
        // the file appears (the forward later reads from the bot DM, so the
        // memberships are not needed anymore).
        scope.launch {
            val left = leaveTempChats()
            update { it.copy(info = "Movie received - $left temporary channel(s) left") }
        }
    }

    // ------------------------------------------------- catch-up on re-open

    /**
     * On wizard reopen the session might have moved on while the screen was
     * closed (bot answered, movie delivered): replay the latest history of
     * the DM through the same handlers, oldest first. Already-known ids are
     * skipped by the guards inside [onBotMessage]/[handleMovie].
     */
    suspend fun catchUp() {
        val r = get()
        if (r == null || r.botChatId == 0L || !TdLib.isStarted) return
        val history = runCatching {
            TdLib.send(TdApi.GetChatHistory(r.botChatId, 0L, 0, 60, false))
        }.getOrNull() ?: return
        history.messages.orEmpty()
            .filterNotNull()
            .filter { !it.isOutgoing }
            .sortedBy { it.id }
            .forEach { onBotMessage(it) }
        // If everything replayed already existed, this is a no-op.
    }

    // ------------------------------------------------------------- helpers

    /** URL and callback buttons of a bot's inline keyboard, in sent order.
     *  Search keyboards are filtered to video-like results with MKV first. */
    private fun gateButtonsOf(msg: TdApi.Message, preferVideo: Boolean = false): List<GateButton> {
        val markup = msg.replyMarkup as? TdApi.ReplyMarkupInlineKeyboard ?: return emptyList()
        val out = mutableListOf<GateButton>()
        for (row in markup.rows) {
            for (b in row) {
                when (val type = b.type) {
                    is TdApi.InlineKeyboardButtonTypeUrl -> {
                        val u = type.url
                        if (u.contains("t.me") || u.contains("telegram.me") || u.contains("tg://")) {
                            out.add(GateButton(b.text, u, msg.id, null))
                        }
                    }
                    is TdApi.InlineKeyboardButtonTypeCallback ->
                        out.add(GateButton(b.text, "", msg.id, type.data))
                    else -> Unit
                }
            }
        }
        if (!preferVideo) return out
        // Drop obvious non-video results (samples, images, archives, tiny
        // previews) while keeping join gates and navigation buttons.
        val videos = out.filterNot { isNonVideoResult(it.label) }
        // MKV first, then largest files, in stable original order.
        return videos.sortedWith(
            compareBy<GateButton> { if ("mkv" in it.label.lowercase()) 0 else 1 }
                .thenByDescending { sizeInMb(it.label) },
        )
    }

    /** Obvious junk in a search-result button (never used for join gates). */
    private fun isNonVideoResult(label: String): Boolean {
        val l = label.lowercase()
        if (Regex("""\.(jpg|jpeg|png|gif|webp|zip|rar|7z|srt|ass|sub|pdf|apk|html|txt|torrent|exe)\b""")
                .containsMatchIn(l)
        ) return true
        val kb = Regex("""(\d+(?:\.\d+)?)\s*kb\b""").find(l)?.groupValues?.get(1)?.toFloatOrNull()
        if (kb != null && "mkv" !in l) return true
        val mb = Regex("""(\d+(?:\.\d+)?)\s*mb\b""").find(l)?.groupValues?.get(1)?.toFloatOrNull()
        // Bot samples are a few MB; real episodes are hundreds of MB / GB.
        if (mb != null && mb < 100f && "mkv" !in l) return true
        return false
    }

    /** Approximate file size in MB from a button label (0 for join/nav). */
    private fun sizeInMb(label: String): Double {
        val l = label.lowercase()
        Regex("""(\d+(?:\.\d+)?)\s*(gb|mb|kb)\b""").find(l)?.let { m ->
            val n = m.groupValues[1].toDoubleOrNull() ?: 0.0
            return when (m.groupValues[2]) {
                "gb" -> n * 1024.0
                "kb" -> n / 1024.0
                else -> n
            }
        }
        return 0.0
    }

    /** Whether a bot message content is a deliverable movie-ish attachment. */
    private fun isMovieMessage(content: TdApi.MessageContent): Boolean = when (content) {
        is TdApi.MessageVideo -> true
        is TdApi.MessageAnimation -> true
        is TdApi.MessageDocument -> documentIsVideo(content.document)
        else -> false
    }

    private fun documentIsVideo(doc: TdApi.Document): Boolean {
        val extMatch = doc.fileName.lowercase().contains(Regex("\\.(mp4|mkv|mov|avi|webm|m4v|ts|wmv|flv|m2ts)$"))
        val mimeVideo = doc.mimeType.startsWith("video/")
        return extMatch || mimeVideo
    }

    /** Extracts the @username from public chat links (t.me/xxx, tg://resolve?domain=xxx). */
    private fun publicUsernameOf(url: String): String? {
        val domain = Regex("[?&]domain=([A-Za-z0-9_]+)").find(url)?.groupValues?.get(1)
        if (domain != null) return domain
        val path = url.substringAfter("t.me/").substringAfter("telegram.me/")
        val user = path.substringBefore('?').substringBefore('#').substringBefore('/')
        return user.takeIf { it.matches(Regex("[A-Za-z][A-Za-z0-9_]{3,63}")) }
    }

    /** Language hint from the file name / caption (joined-gate library speak). */
    fun detectLanguage(fileName: String, caption: String): String {
        val hay = "${fileName ?: ""} ${caption ?: ""}".lowercase()
        val langs = listOf(
            "hindi", "tamil", "telugu", "malayalam", "kannada", "bengali", "marathi",
            "punjabi", "tulu", "nepali", "english", "korean", "japanese", "chinese",
            "russian", "spanish", "french", "german", "italian",
        )
        if ("dual audio" in hay) return "Dual audio"
        if ("multi audio" in hay || "org audio" in hay || "original audio" in hay) return "Multi audio"
        if ("dubbed" in hay && "dual" in hay) return "Dual audio (dubbed)"
        langs.forEach { l ->
            if (hay.contains(l)) return l.replaceFirstChar { it.uppercase() }
        }
        return ""
    }

    // ------------------------------------------------------------ plumbing

    fun encodeRequest(r: Request): JSONObject = JSONObject()
        .put("botHandle", r.botHandle)
        .put("botChatId", r.botChatId)
        .put("query", r.query)
        .put("status", r.status.name)
        .put("botText", r.botText)
        .put("gateButtons", JSONArray().apply {
            r.gateButtons.forEach { g ->
                put(
                    JSONObject()
                        .put("label", g.label)
                        .put("url", g.url)
                        .put("msgId", g.msgId)
                        .put("callback", g.callback?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) } ?: ""),
                )
            }
        })
        .put("tempChats", JSONArray().apply {
            r.tempChats.forEach { g ->
                put(
                    JSONObject()
                        .put("chatId", g.chatId)
                        .put("title", g.title)
                        .put("inviteUrl", g.inviteUrl)
                        .put("joinedAt", g.joinedAt),
                )
            }
        })
        .put("movieMsgId", r.movieMsgId)
        .put("movieTitle", r.movieTitle)
        .put("movieSize", r.movieSize)
        .put("movieCaption", r.movieCaption)
        .put("savedMsgId", r.savedMsgId)
        .put("savedChatId", r.savedChatId)
        .put("language", r.language)
        .put("info", r.info)
        .put("lastPayload", r.lastPayload)
        .put("lastPayloadAt", r.lastPayloadAt)
        .put("lastQuery", r.lastQuery)
        .put("lastQueryAt", r.lastQueryAt)
        .put("updatedAt", r.updatedAt)

    fun decodeRequest(o: JSONObject): Request {
        val gates = buildList {
            o.optJSONArray("gateButtons")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val g = arr.optJSONObject(i) ?: continue
                    add(
                        GateButton(
                            g.optString("label"),
                            g.optString("url"),
                            g.optLong("msgId"),
                            g.optString("callback").takeIf { it.isNotBlank() }?.let {
                                android.util.Base64.decode(it, android.util.Base64.NO_WRAP)
                            },
                        ),
                    )
                }
            }
        }
        val chats = buildList {
            o.optJSONArray("tempChats")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val g = arr.optJSONObject(i) ?: continue
                    add(
                        GateChat(
                            g.optLong("chatId"),
                            g.optString("title"),
                            g.optString("inviteUrl"),
                            g.optLong("joinedAt"),
                        ),
                    )
                }
            }
        }
        return Request(
            botHandle = o.optString("botHandle"),
            botChatId = o.optLong("botChatId"),
            query = o.optString("query"),
            status = runCatching { Status.valueOf(o.optString("status", "SEARCHING")) }
                .getOrDefault(Status.SEARCHING),
            botText = o.optString("botText"),
            gateButtons = gates,
            tempChats = chats,
            movieMsgId = o.optLong("movieMsgId"),
            movieTitle = o.optString("movieTitle"),
            movieSize = o.optLong("movieSize"),
            movieCaption = o.optString("movieCaption"),
            savedMsgId = o.optLong("savedMsgId"),
            savedChatId = o.optLong("savedChatId"),
            language = o.optString("language"),
            info = o.optString("info"),
            lastPayload = o.optString("lastPayload"),
            lastPayloadAt = o.optLong("lastPayloadAt"),
            lastQuery = o.optString("lastQuery"),
            lastQueryAt = o.optLong("lastQueryAt"),
            updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
        )
    }

    fun encodeHistory(h: List<HistoryEntry>): JSONArray = JSONArray().apply {
        h.forEach {
            put(
                JSONObject()
                    .put("query", it.query)
                    .put("botHandle", it.botHandle)
                    .put("title", it.title)
                    .put("language", it.language)
                    .put("savedMsgId", it.savedMsgId)
                    .put("savedChatId", it.savedChatId)
                    .put("tempChats", it.tempChats)
                    .put("at", it.at),
            )
        }
    }

    fun decodeHistory(raw: String?): List<HistoryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        HistoryEntry(
                            query = o.optString("query"),
                            botHandle = o.optString("botHandle"),
                            title = o.optString("title"),
                            language = o.optString("language"),
                            savedMsgId = o.optLong("savedMsgId"),
                            savedChatId = o.optLong("savedChatId"),
                            tempChats = o.optInt("tempChats"),
                            at = o.optLong("at"),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    /** "TGTV ▶" style convenience: pretty MB/GB size for the wizard card. */
    fun prettyBytes(b: Long): String = when {
        b >= 1_000_000_000L -> "%.1f GB".format(b / 1_000_000_000.0)
        b >= 1_000_000L -> "%.0f MB".format(b / 1_000_000.0)
        else -> "$b B"
    }

}
