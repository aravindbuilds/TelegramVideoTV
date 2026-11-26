package com.tgtv.videotv.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.tgtv.videotv.R
import com.tgtv.videotv.model.VideoMapper
import com.tgtv.videotv.td.MovieRequests
import com.tgtv.videotv.td.TdLib
import kotlinx.coroutines.launch
import org.drinkless.tdlib.TdApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Movie request wizard (beta): search a movie via a Telegram movie bot with
 * the user's own account, join the unlock channels the bot asks for in-app
 * (each join is tracked as a temporary membership), save the delivered movie
 * to Saved Messages (verified, language-tagged), then leave the temporary
 * channels in one tap and stream from the normal library.
 */
class RequestsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_requests)

        findViewById<View>(R.id.btnBackIcon).setOnClickListener { goHome() }
        // The wizard is often opened directly (home button / Settings / a
        // shortcut). Never let Back kill the app: always land on the library.
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = goHome()
            },
        )
        findViewById<View>(R.id.btnBot).setOnClickListener { pickBot() }
        findViewById<View>(R.id.btnSearch).setOnClickListener { search() }
        findViewById<View>(R.id.btnSave).setOnClickListener { save() }
        findViewById<View>(R.id.btnWatch).setOnClickListener { watch() }
        findViewById<View>(R.id.btnLeave).setOnClickListener { leave() }
        findViewById<View>(R.id.btnNew).setOnClickListener { MovieRequests.archive() }
        findViewById<EditText>(R.id.edQuery).setOnEditorActionListener { _, _, _ ->
            search()
            true
        }

        // The wizard is a pure view of the engine's state.
        lifecycleScope.launch {
            MovieRequests.active.collect { r -> render(r) }
        }
        lifecycleScope.launch {
            MovieRequests.history.collect { renderHistory(it) }
        }
        // D-pad starts on the primary action instead of the page itself
        val searchButton = findViewById<View>(R.id.btnSearch)
        searchButton.post { searchButton.requestFocus() }
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch {
            // This flow runs on a user session; bot-mode sessions cannot
            // search public chats or read chat history.
            val isUser = TdLib.ensureMe()
            findViewById<View>(R.id.layNeedUser)
                .visibility = if (isUser) View.GONE else View.VISIBLE
            findViewById<View>(R.id.layMain)
                .visibility = if (isUser) View.VISIBLE else View.GONE
            if (isUser) {
                MovieRequests.ensure(this@RequestsActivity)
                // The session may have moved on while the screen was closed:
                // replay recent bot-DM history through the same handlers.
                MovieRequests.catchUp()
            }
        }
    }

    // ------------------------------------------------------------- actions

    private fun search() {
        val q = findViewById<EditText>(R.id.edQuery).text?.toString().orEmpty()
        if (q.isBlank()) {
            toast("Type a movie name first")
            return
        }
        lifecycleScope.launch {
            val ok = MovieRequests.search(q)
            if (!ok) render(MovieRequests.active.value)
        }
    }

    private fun save() {
        lifecycleScope.launch {
            val err = MovieRequests.saveToLibrary()
            if (err != null) {
                toast(err)
                render(MovieRequests.active.value)
            }
        }
    }

    /** Play the saved copy straight from the user-mode library. */
    private fun watch() {
        val r = MovieRequests.active.value ?: return
        if (r.savedMsgId == 0L) return
        lifecycleScope.launch {
            val chatId = r.savedChatId
            val fetched = runCatching {
                TdLib.send(TdApi.GetMessages(chatId, longArrayOf(r.savedMsgId)))
            }.getOrNull()
            val msg = fetched?.messages?.firstOrNull()
            val video = msg?.let { VideoMapper.mapMessage(it, "Saved Messages") }
            if (video == null) {
                toast("The saved copy is not playable right now")
                return@launch
            }
            startActivity(DetailsActivity.intent(this@RequestsActivity, video, listOf(video)))
        }
    }

    private fun leave() {
        lifecycleScope.launch {
            val left = MovieRequests.leaveTempChats()
            render(MovieRequests.active.value)
            toast(if (left > 0) "Left $left temporary channel(s)" else "Nothing to leave")
        }
    }

    /** Picker: the built-in bots (primary movie bot first) + custom handle. */
    private fun pickBot() {
        val options = MovieRequests.DEFAULT_BOTS + "Another bot (@handle…)"
        val labels = options.map { handle ->
            val tag = when (handle) {
                "SearchMoviesBot" -> "  (primary - movies)"
                "TVSeriesSearchBot" -> "  (series)"
                else -> ""
            }
            "@" + handle.trimStart('@') + tag
        }
        val current = MovieRequests.savedBot()
        AlertDialog.Builder(this)
            .setTitle("Search bot")
            .setSingleChoiceItems(
                labels.toTypedArray(),
                options.indexOfFirst { it == current }.coerceAtLeast(0),
            ) { dialog, which ->
                dialog.dismiss()
                if (which < options.size - 1) {
                    MovieRequests.setBot(options[which])
                    render(MovieRequests.active.value)
                } else {
                    customBotInput()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun customBotInput() {
        val input = EditText(this).apply {
            hint = "@SearchMoviesBot"
            setSingleLine()
            val cur = MovieRequests.savedBot()
            if (cur.isNotBlank() && !MovieRequests.DEFAULT_BOTS.contains(cur)) setText(cur)
        }
        AlertDialog.Builder(this)
            .setTitle("Telegram movie bot")
            .setMessage("Full @username, e.g. @Spoty_xbot.\n\nBots only see the name you type and the groups you join — TGTV joins every channel inside the app so you can leave them later.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                MovieRequests.setBot(input.text.toString())
                render(MovieRequests.active.value)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Back from the wizard always returns to the library home screen. */
    private fun goHome() {
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
        )
        finish()
    }

    // ------------------------------------------------------------ rendering

    private fun labelOf(status: MovieRequests.Status): String = when (status) {
        MovieRequests.Status.SEARCHING -> "WAITING FOR THE BOT"
        MovieRequests.Status.AWAITING_UNLOCK -> "UNLOCK REQUIRED"
        MovieRequests.Status.MOVIE_RECEIVED -> "MOVIE RECEIVED"
        MovieRequests.Status.SAVED_CLEANUP -> "SAVED"
        MovieRequests.Status.DONE -> "DONE"
    }

    private fun render(r: MovieRequests.Request?) {
        if (r == null) return

        findViewById<TextView>(R.id.txtBotSub).text =
            if (r.botHandle.isBlank()) "Not picked yet" else "@${r.botHandle}"

        info(r.info)

        val progress = findViewById<LinearLayout>(R.id.layProgress)
        val hasProgress = r.query.isNotBlank() && (r.botText.isNotBlank() ||
            r.gateButtons.isNotEmpty() || r.tempChats.isNotEmpty())
        progress.visibility = if (hasProgress) View.VISIBLE else View.GONE
        if (hasProgress) {
            findViewById<TextView>(R.id.txtStatusTitle).text = labelOf(r.status)
            val reply = findViewById<View>(R.id.layBotReply)
            reply.visibility = if (r.botText.isBlank()) View.GONE else View.VISIBLE
            if (r.botText.isNotBlank()) {
                findViewById<TextView>(R.id.txtBotText).text = r.botText
            }
            findViewById<LinearLayout>(R.id.layGates).visibility =
                if (r.gateButtons.isEmpty()) View.GONE else View.VISIBLE
            // The Join explanation only belongs on screens that actually
            // asked the user to join a channel.
            findViewById<View>(R.id.txtGateHint).visibility =
                if (r.gateButtons.any { !isFileButton(it) }) View.VISIBLE else View.GONE
            renderGates(r)
            renderTemp(r)
        }

        renderMovie(r)

        findViewById<View>(R.id.txtHistoryTitle).visibility =
            if (MovieRequests.history.value.isEmpty()) View.GONE else View.VISIBLE
        findViewById<LinearLayout>(R.id.layHistory).visibility =
            if (MovieRequests.history.value.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun info(text: String) {
        val v = findViewById<TextView>(R.id.txtInfo)
        if (text.isBlank()) {
            v.visibility = View.GONE
        } else {
            v.visibility = View.VISIBLE
            v.text = text
        }
    }

    /** File buttons: inline callbacks or a t.me/<bot>?start=... deep link.
     *  Everything else is a channel join gate. */
    private fun isFileButton(g: MovieRequests.GateButton): Boolean =
        g.callback != null ||
            g.url.contains("?start=") ||
            (g.url.contains("tg://") && g.url.contains("start="))

    /**
     * Bot-reply chips: file buttons (t.me/<bot>?start=payload) ask the bot
     * for the movie; join-gate buttons (invite/public links) join a channel
     * in-app (tracked + reversible).
     */
    private fun renderGates(r: MovieRequests.Request) {
        val lay = findViewById<LinearLayout>(R.id.layGates)
        lay.removeAllViews()
        for (g in r.gateButtons) {
            val isCallback = g.callback != null
            val isFile = isFileButton(g)
            val chip = TextView(this).apply {
                text = if (isFile) "Get  ${g.label}" else "Join  ${g.label}"
                isFocusable = true
                isFocusableInTouchMode = true
                setPadding(dp(16), dp(12), dp(16), dp(12))
                background = getDrawable(if (isFile) R.drawable.bg_pill_red else R.drawable.bg_pill_dark)
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 14f
                maxLines = 2
            }
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            params.topMargin = dp(6)
            chip.setOnClickListener {
                lifecycleScope.launch {
                    val err = when {
                        isCallback -> MovieRequests.pressCallback(g)
                        isFile -> MovieRequests.requestFile(g.url)
                        else -> MovieRequests.join(g.url)
                    }
                    if (!err.isNullOrBlank()) {
                        toast(err)
                        render(MovieRequests.active.value)
                    } else if (isFile) {
                        toast("Asked the bot - it delivers in a few seconds")
                    }
                }
            }
            lay.addView(chip, params)
        }
    }

    /** The tracked temporary memberships, oldest first (hidden when empty). */
    private fun renderTemp(r: MovieRequests.Request) {
        val lay = findViewById<LinearLayout>(R.id.layTemp)
        lay.removeAllViews()
        lay.visibility = if (r.tempChats.isEmpty()) View.GONE else View.VISIBLE
        for (t in r.tempChats) {
            val row = TextView(this).apply {
                text = "Tracked  ${t.title}"
                setPadding(dp(14), dp(9), dp(14), dp(9))
                background = getDrawable(R.drawable.bg_chip)
                setTextColor(0xFFAAAAAA.toInt())
                textSize = 12f
            }
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            params.topMargin = dp(4)
            lay.addView(row, params)
        }
    }

    private fun renderMovie(r: MovieRequests.Request) {
        val lay = findViewById<LinearLayout>(R.id.layMovie)
        val show = (r.status == MovieRequests.Status.MOVIE_RECEIVED && r.movieMsgId != 0L) ||
            r.savedMsgId != 0L
        lay.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return

        findViewById<TextView>(R.id.txtMovieTitle).text =
            r.movieTitle.ifBlank { r.query.ifBlank { "Movie" } }
        findViewById<TextView>(R.id.txtMovieMeta).text = buildString {
            if (r.movieSize > 0) append(MovieRequests.prettyBytes(r.movieSize))
            if (r.language.isNotBlank()) {
                if (isNotEmpty()) append("  ·  ")
                append(r.language)
            }
            append(if (isEmpty()) "Bot delivery" else "")
        }

        val saved = r.savedMsgId != 0L
        findViewById<View>(R.id.btnSave).visibility = if (saved) View.GONE else View.VISIBLE
        findViewById<View>(R.id.txtSavedLine).visibility =
            if (saved) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnWatch).visibility = if (saved) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnNew).visibility = if (saved) View.VISIBLE else View.GONE

        if (saved) {
            findViewById<TextView>(R.id.txtSavedLine).text =
                "Saved to your library (${r.language}) — it streams from Saved Messages."
        }

        val leave = findViewById<TextView>(R.id.btnLeave)
        val needs = r.tempChats.size
        leave.visibility = if (needs > 0) View.VISIBLE else View.GONE
        leave.text = "Leave $needs temporary channel${if (needs == 1) "" else "s"}"
    }

    private fun renderHistory(entries: List<MovieRequests.HistoryEntry>) {
        findViewById<View>(R.id.txtHistoryTitle).visibility =
            if (entries.isEmpty()) View.GONE else View.VISIBLE
        val lay = findViewById<LinearLayout>(R.id.layHistory)
        lay.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
        lay.removeAllViews()
        val fmt = SimpleDateFormat("d MMM · HH:mm", Locale.getDefault())
        for ((idx, e) in entries.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
            }
            row.addView(TextView(this).apply {
                text = "${e.title.ifBlank { e.query }}  ·  ${e.language.ifBlank { "Unknown" }}"
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 14f
            })
            row.addView(TextView(this).apply {
                text = buildString {
                    append(fmt.format(Date(e.at)))
                    append("  ·  @").append(e.botHandle)
                    if (e.tempChats > 0) append("  ·  $e.tempChats temp joined")
                }
                setTextColor(0xFF8A93A3.toInt())
                textSize = 12f
            })
            if (idx < entries.size - 1) {
                row.background = getDrawable(R.drawable.bg_action)
            }
            lay.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    private fun toast(t: String) {
        Toast.makeText(this, t, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
