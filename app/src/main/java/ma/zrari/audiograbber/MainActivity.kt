package ma.zrari.audiograbber

import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    private lateinit var urlField: EditText
    private lateinit var playlistBox: CheckBox
    private lateinit var downloadBtn: Button
    private lateinit var cancelBtn: Button
    private lateinit var updateBtn: Button
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var versionView: TextView

    private var ready = false
    private var running = false
    private var updating = false
    private var cancelled = false
    private var itemText: String? = null
    private var titleText: String? = null
    private val processId = "audiograbber"
    private val log = ArrayDeque<String>()
    private val linkRegex = Regex("https?://\\S+")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        urlField = findViewById(R.id.url)
        playlistBox = findViewById(R.id.playlist)
        downloadBtn = findViewById(R.id.download)
        cancelBtn = findViewById(R.id.cancel)
        updateBtn = findViewById(R.id.update)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)
        logView = findViewById(R.id.log)
        versionView = findViewById(R.id.version)

        findViewById<Button>(R.id.paste).setOnClickListener { pasteLink() }
        findViewById<Button>(R.id.clear).setOnClickListener { urlField.setText("") }
        downloadBtn.setOnClickListener { startDownload() }
        cancelBtn.setOnClickListener { cancelDownload() }
        updateBtn.setOnClickListener { updateEngine(manual = true) }

        handleShare(intent)
        initEngine()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    // A link shared from the YouTube app (Share > Audio Grabber)
    private fun handleShare(i: Intent?) {
        if (i?.action != Intent.ACTION_SEND) return
        val text = i.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val link = linkRegex.find(text)?.value ?: return
        urlField.setText(link)
        if (!running) status.text = "Link received. Tap Download audio."
    }

    private fun pasteLink() {
        val cm = getSystemService(ClipboardManager::class.java)
        val clip = cm?.primaryClip
        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(this).toString() else null
        val link = text?.let { linkRegex.find(it)?.value }
        if (link != null) urlField.setText(link) else toast("No link in the clipboard")
    }

    private fun initEngine() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                withContext(Dispatchers.Main) {
                    ready = true
                    if (!running) status.text = "Ready. Paste or share a link."
                    showVersion()
                    // YouTube changes often; keep yt-dlp fresh automatically every few days.
                    val last = getSharedPreferences("app", Context.MODE_PRIVATE).getLong("lastUpdate", 0)
                    if (System.currentTimeMillis() - last > 3L * 24 * 3600 * 1000) updateEngine(manual = false)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    status.text = "Could not start the downloader: ${e.message}"
                }
            }
        }
    }

    private fun showVersion() {
        lifecycleScope.launch(Dispatchers.IO) {
            val v = try {
                YoutubeDL.getInstance().version(applicationContext)
            } catch (e: Exception) {
                null
            }
            withContext(Dispatchers.Main) { versionView.text = "yt-dlp version: ${v ?: "unknown"}" }
        }
    }

    private fun updateEngine(manual: Boolean) {
        if (running || updating || !ready) return
        updating = true
        updateBtn.isEnabled = false
        downloadBtn.isEnabled = false
        status.text = "Updating yt-dlp…"
        lifecycleScope.launch(Dispatchers.IO) {
            val msg = try {
                val result = YoutubeDL.getInstance().updateYoutubeDL(applicationContext)
                getSharedPreferences("app", Context.MODE_PRIVATE).edit()
                    .putLong("lastUpdate", System.currentTimeMillis()).apply()
                if (result.toString().contains("ALREADY")) "yt-dlp is already up to date." else "yt-dlp updated."
            } catch (e: Exception) {
                "Update failed: ${e.message?.takeLast(200)}"
            }
            withContext(Dispatchers.Main) {
                updating = false
                updateBtn.isEnabled = true
                downloadBtn.isEnabled = true
                status.text = if (manual || !msg.startsWith("yt-dlp is already")) msg else "Ready. Paste or share a link."
                showVersion()
            }
        }
    }

    private fun startDownload() {
        if (!ready) { toast("Still starting up, one moment…"); return }
        if (running || updating) return
        val link = urlField.text.toString().trim()
        if (!link.startsWith("http")) { toast("Paste a link first"); return }

        val wholePlaylist = playlistBox.isChecked
        // yt-dlp works in tmpDir and only moves a file to outDir once it is completely finished.
        val outDir = File(cacheDir, "done")
        val tmpDir = File(cacheDir, "tmp")
        outDir.deleteRecursively(); outDir.mkdirs()
        tmpDir.deleteRecursively(); tmpDir.mkdirs()

        running = true
        cancelled = false
        itemText = null
        titleText = null
        log.clear()
        logView.text = ""
        setBusy(true)
        status.text = "Starting…"
        progress.isIndeterminate = true

        val saved = AtomicInteger(0)
        lifecycleScope.launch(Dispatchers.IO) {
            // Moves each finished file into Music/ while the rest of a playlist downloads.
            val mover = launch {
                while (isActive) {
                    saved.addAndGet(sweep(outDir))
                    delay(3000)
                }
            }
            var error: String? = null
            try {
                val req = YoutubeDLRequest(link)
                // Best audio stream, converted once to MP3 at 320 kbps.
                req.addOption("-f", "bestaudio")
                req.addOption("-x")
                req.addOption("--audio-format", "mp3")
                req.addOption("--audio-quality", "320K")
                req.addOption("--embed-metadata")
                req.addOption(if (wholePlaylist) "--yes-playlist" else "--no-playlist")
                req.addOption("-P", "home:" + outDir.absolutePath)
                req.addOption("-P", "temp:" + tmpDir.absolutePath)
                req.addOption("-o", "%(playlist_title|)s/%(title).150B.%(ext)s")
                req.addOption("--ignore-errors")
                req.addOption("--no-mtime")
                YoutubeDL.getInstance().execute(req, processId) { pct, _, line ->
                    runOnUiThread { onProgress(pct, line) }
                }
            } catch (e: Exception) {
                error = if (cancelled) "Cancelled." else (e.message ?: e.toString())
            }
            mover.cancelAndJoin()
            saved.addAndGet(sweep(outDir))
            withContext(Dispatchers.Main) { finishDownload(saved.get(), error) }
        }
    }

    private fun onProgress(pct: Float, line: String) {
        if (line.isNotBlank()) {
            log.addLast(line)
            while (log.size > 6) log.removeFirst()
            logView.text = log.joinToString("\n")
        }
        Regex("Downloading item (\\d+) of (\\d+)").find(line)?.let {
            itemText = "Item ${it.groupValues[1]} of ${it.groupValues[2]}"
        }
        Regex("Destination: (.+)").find(line)?.let {
            titleText = File(it.groupValues[1]).nameWithoutExtension
        }
        if (pct >= 0f) {
            progress.isIndeterminate = false
            progress.progress = pct.toInt()
        }
        val parts = listOfNotNull(itemText, titleText, if (pct >= 0f) "${pct.toInt()}%" else null)
        if (parts.isNotEmpty()) status.text = parts.joinToString(" · ")
    }

    private fun cancelDownload() {
        cancelled = true
        try {
            YoutubeDL.getInstance().destroyProcessById(processId)
        } catch (_: Exception) {
        }
        status.text = "Cancelling…"
    }

    private fun finishDownload(n: Int, error: String?) {
        running = false
        setBusy(false)
        progress.isIndeterminate = false
        progress.progress = if (n > 0) 100 else 0
        val files = if (n == 1) "1 file" else "$n files"
        status.text = when {
            n > 0 && error == null -> "Done. Saved $files to Music/Audio Grabber."
            n > 0 -> "Saved $files to Music/Audio Grabber. Some items failed or were skipped (private, removed or blocked videos)."
            error != null -> "Failed: ${error.takeLast(300)}\n\nIf this keeps happening, tap Update yt-dlp and try again."
            else -> "Nothing was downloaded."
        }
        if (n > 0) toast("Saved $files")
    }

    private fun setBusy(busy: Boolean) {
        downloadBtn.isEnabled = !busy
        updateBtn.isEnabled = !busy
        cancelBtn.visibility = if (busy) View.VISIBLE else View.GONE
        if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // Publishes every finished file (not .part / temp) and returns how many were saved.
    private fun sweep(root: File): Int {
        var n = 0
        val files = root.walkTopDown().filter { it.isFile }.toList()
        for (f in files) {
            val name = f.name
            if (name.contains(".part") || name.endsWith(".ytdl") || name.contains(".temp")) continue
            val sub = f.parentFile?.relativeTo(root)?.path ?: ""
            if (publish(f, sub)) n++
        }
        return n
    }

    private fun publish(f: File, sub: String): Boolean {
        val mime = when (f.extension.lowercase()) {
            "m4a", "mp4", "aac" -> "audio/mp4"
            "webm" -> "audio/webm"
            "opus", "ogg" -> "audio/ogg"
            "mp3" -> "audio/mpeg"
            else -> "audio/*"
        }
        val cleanSub = sub.replace(Regex("[\\\\:*?\"<>|]"), "_").trim().trim('/')
        val folder = "Audio Grabber" + if (cleanSub.isNotEmpty()) "/$cleanSub" else ""
        return insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), "Music/$folder", f, mime) ||
            insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), "Download/$folder", f, mime)
    }

    private fun insert(collection: Uri, relativePath: String, f: File, mime: String): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = runCatching { contentResolver.insert(collection, values) }.getOrNull() ?: return false
        return try {
            val out = contentResolver.openOutputStream(uri) ?: throw IllegalStateException("No output stream")
            out.use { o -> f.inputStream().use { it.copyTo(o) } }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            contentResolver.update(uri, done, null, null)
            f.delete()
            true
        } catch (e: Exception) {
            runCatching { contentResolver.delete(uri, null, null) }
            false
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
