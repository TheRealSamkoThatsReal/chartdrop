package io.github.therealsamkothatsreal.chartdrop

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.LruCache
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** One chart from the Chorus Encore search API. */
data class Chart(
    val md5: String,
    val name: String,
    val artist: String,
    val charter: String,
    val lengthMs: Long,
    val artMd5: String?,
    val parts: String,
) {
    val fileName: String get() = "${safe(artist)} - ${safe(name)} (${safe(charter)}).sng"

    companion object {
        private val PARTS = listOf(
            "diff_guitar" to "Gtr", "diff_bass" to "Bass", "diff_drums" to "Drums",
            "diff_keys" to "Keys", "diff_vocals" to "Vox", "diff_guitarghl" to "GHL",
        )

        fun from(o: JSONObject): Chart {
            val parts = PARTS.mapNotNull { (k, label) ->
                val v = o.optInt(k, -1)
                if (v >= 0) "$label $v" else null
            }.joinToString("  ")
            return Chart(
                md5 = o.getString("md5"),
                name = o.optString("name", "Unknown"),
                artist = o.optString("artist", "Unknown"),
                charter = o.optString("charter", "Unknown"),
                lengthMs = o.optLong("song_length", 0),
                artMd5 = o.optString("albumArtMd5").takeIf { it.isNotEmpty() && it != "null" },
                parts = parts,
            )
        }

        fun safe(s: String): String {
            val t = s.replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), "").trim(' ', '.')
            return (if (t.length > 80) t.substring(0, 80) else t).ifEmpty { "Unknown" }
        }
    }
}

class MainActivity : Activity() {

    companion object {
        const val API = "https://api.enchor.us/search"
        const val FILES = "https://files.enchor.us/"
        const val CLONE_HERO = "com.srylain.CloneHero"
        const val UA = "ChartDrop/1.0 (Android)"

        val INSTRUMENTS = listOf(
            "Any part" to null, "Guitar" to "guitar", "Bass" to "bass", "Drums" to "drums",
            "Keys" to "keys", "Vocals" to "vocals", "Rhythm" to "rhythm",
            "Guitar co-op" to "guitarcoop", "GHL guitar" to "guitarghl", "GHL bass" to "bassghl",
        )
        val DIFFICULTIES = listOf(
            "Any diff" to null, "Expert" to "expert", "Hard" to "hard", "Medium" to "medium", "Easy" to "easy",
        )
    }

    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newFixedThreadPool(3)
    private val downloads = Executors.newFixedThreadPool(2)
    private val artCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private lateinit var search: EditText
    private lateinit var instrument: Spinner
    private lateinit var difficulty: Spinner
    private lateinit var status: TextView
    private lateinit var list: ListView
    private lateinit var grant: Button
    private lateinit var libraryBtn: Button

    private val songsDir: File by lazy {
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "Clone Hero/Songs")
    }

    // search state
    private val results = ArrayList<Chart>()
    private val seen = HashSet<String>()
    private var query = ""
    private var page = 0
    private var found = 0
    private var rawReceived = 0
    private var loading = false
    private var searchGen = 0

    // download state: md5 -> percent (0..100) or -1 for failed
    private val progress = HashMap<String, Int>()
    private var installed = HashSet<String>()

    private var libraryMode = false
    private var libraryFiles = listOf<File>()

    private val adapter = ChartAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        search = findViewById(R.id.search)
        instrument = findViewById(R.id.instrument)
        difficulty = findViewById(R.id.difficulty)
        status = findViewById(R.id.status)
        list = findViewById(R.id.list)
        grant = findViewById(R.id.grant)
        libraryBtn = findViewById(R.id.library)

        instrument.adapter = spinnerAdapter(INSTRUMENTS.map { it.first })
        difficulty.adapter = spinnerAdapter(DIFFICULTIES.map { it.first })

        search.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || enter) { startSearch(); true } else false
        }
        findViewById<Button>(R.id.go).setOnClickListener { startSearch() }
        libraryBtn.setOnClickListener { toggleLibrary() }
        findViewById<Button>(R.id.launch).setOnClickListener { launchCloneHero() }
        grant.setOnClickListener { requestStorage() }

        list.adapter = adapter
        list.itemsCanFocus = false
        list.onItemClickListener = AdapterView.OnItemClickListener { _, _, pos, _ -> onRowClicked(pos) }
        list.onItemLongClickListener = AdapterView.OnItemLongClickListener { _, _, pos, _ ->
            if (libraryMode) false else { onRowLongClicked(pos); true }
        }

        status.text = "Search the Chorus Encore chart library. Charts land in Documents/Clone Hero/Songs."
        // Show something useful right away: newest charts.
        query = ""
        loadPage(reset = true)
    }

    override fun onResume() {
        super.onResume()
        grant.visibility = if (hasStorage()) View.GONE else View.VISIBLE
        refreshInstalled()
    }

    override fun onDestroy() {
        super.onDestroy()
        net.shutdownNow()
        downloads.shutdownNow()
    }

    // ---- controller shortcuts -------------------------------------------------------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_Y -> {
                search.requestFocus()
                search.selectAll()
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .showSoftInput(search, InputMethodManager.SHOW_IMPLICIT)
                return true
            }
            KeyEvent.KEYCODE_BUTTON_X -> { toggleLibrary(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---- storage permission ---------------------------------------------------------------

    private fun hasStorage(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun requestStorage() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE), 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        grant.visibility = if (hasStorage()) View.GONE else View.VISIBLE
        refreshInstalled()
    }

    // ---- search ---------------------------------------------------------------------------

    private fun startSearch() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(search.windowToken, 0)
        query = search.text.toString().trim()
        if (libraryMode) setLibraryMode(false)
        refreshInstalled()
        loadPage(reset = true)
        list.requestFocus()
    }

    private fun loadPage(reset: Boolean) {
        if (reset) {
            searchGen++
            results.clear(); seen.clear()
            page = 0; found = 0; rawReceived = 0; loading = false
            adapter.notifyDataSetChanged()
        }
        if (loading) return
        loading = true
        val gen = searchGen
        val nextPage = page + 1
        val instr = INSTRUMENTS[instrument.selectedItemPosition].second
        val diff = DIFFICULTIES[difficulty.selectedItemPosition].second
        val q = query
        status.text = if (q.isEmpty()) "Loading newest charts…" else "Searching “$q”…"
        adapter.notifyDataSetChanged()

        net.execute {
            try {
                val body = JSONObject().apply {
                    put("search", q)
                    put("page", nextPage)
                    put("instrument", instr ?: JSONObject.NULL)
                    put("difficulty", diff ?: JSONObject.NULL)
                    put("drumType", JSONObject.NULL)
                    put("source", "website")
                }
                val json = postJson(API, body)
                val data = json.getJSONArray("data")
                val charts = (0 until data.length()).map { Chart.from(data.getJSONObject(it)) }
                main.post {
                    if (gen != searchGen) return@post
                    loading = false
                    page = nextPage
                    found = json.optInt("found", 0)
                    rawReceived += data.length()
                    if (data.length() == 0) rawReceived = found // nothing more to fetch
                    for (c in charts) if (seen.add(c.md5)) results.add(c)
                    status.text = when {
                        results.isEmpty() -> "No charts found."
                        q.isEmpty() -> "Newest charts · ${results.size} shown"
                        else -> "“$q” · ${results.size} of $found shown"
                    }
                    adapter.notifyDataSetChanged()
                }
            } catch (e: Exception) {
                main.post {
                    if (gen != searchGen) return@post
                    loading = false
                    status.text = "Search failed: ${e.message ?: e.javaClass.simpleName}"
                    adapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun hasMore() = !libraryMode && results.isNotEmpty() && rawReceived < found

    private fun postJson(url: String, body: JSONObject): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("User-Agent", UA)
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            if (c.responseCode !in 200..299) throw RuntimeException("HTTP ${c.responseCode}")
            return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally {
            c.disconnect()
        }
    }

    // ---- downloads ------------------------------------------------------------------------

    private fun refreshInstalled() {
        val names = songsDir.list()?.filter { it.endsWith(".sng") }?.toHashSet() ?: hashSetOf()
        installed = names
        if (libraryMode) loadLibrary()
        adapter.notifyDataSetChanged()
    }

    private fun onRowClicked(pos: Int) {
        if (libraryMode) {
            libraryFiles.getOrNull(pos)?.let { confirmDelete(it) }
            return
        }
        if (pos >= results.size) { if (hasMore()) loadPage(reset = false); return }
        val c = results[pos]
        when {
            c.fileName in installed -> toast("Already in your Songs folder")
            (progress[c.md5] ?: -1) in 0..100 -> toast("Already downloading")
            else -> download(c)
        }
    }

    private fun onRowLongClicked(pos: Int) {
        val c = results.getOrNull(pos) ?: return
        AlertDialog.Builder(this)
            .setTitle("${c.artist} - ${c.name}")
            .setMessage("Charter: ${c.charter}\nLength: ${fmtLen(c.lengthMs)}\nParts: ${c.parts.ifEmpty { "?" }}\n\nmd5: ${c.md5}")
            .setPositiveButton(if (c.fileName in installed) "Re-download" else "Download") { _, _ -> download(c) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun download(c: Chart) {
        if (!hasStorage()) { toast("Grant All files access first"); requestStorage(); return }
        progress[c.md5] = 0
        updateKeepAwake()
        adapter.notifyDataSetChanged()
        downloads.execute {
            val dest = File(songsDir, c.fileName)
            val tmp = File(songsDir, ".${c.md5}.part")
            try {
                songsDir.mkdirs()
                var attempt = 0
                while (true) {
                    try {
                        fetchResumable(c, tmp)
                        break
                    } catch (e: java.io.IOException) {
                        // flaky Wi-Fi / sleep: keep the partial file and resume from where we stopped
                        if (++attempt >= 5) throw e
                        Thread.sleep(3000L * attempt)
                    }
                }
                if (dest.exists()) dest.delete()
                if (!tmp.renameTo(dest)) throw RuntimeException("couldn't save file")
                main.post {
                    progress.remove(c.md5)
                    updateKeepAwake()
                    installed.add(c.fileName)
                    status.text = "Added ${c.artist} - ${c.name}. Scan Songs in Clone Hero to see it."
                    adapter.notifyDataSetChanged()
                }
            } catch (e: Exception) {
                // keep tmp so the next attempt resumes instead of starting over
                main.post {
                    progress[c.md5] = -1
                    updateKeepAwake()
                    status.text = "Download failed (${c.name}): ${e.message ?: e.javaClass.simpleName}"
                    adapter.notifyDataSetChanged()
                }
            }
        }
    }

    /** Download (or resume) [c] into [tmp] using an HTTP Range request when a partial file exists. */
    private fun fetchResumable(c: Chart, tmp: File) {
        val have = if (tmp.exists()) tmp.length() else 0L
        val conn = URL(FILES + c.md5 + ".sng").openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.setRequestProperty("User-Agent", UA)
        if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
        try {
            val code = conn.responseCode
            if (code == 416) return // already complete
            if (code !in 200..299) throw RuntimeException("HTTP $code")
            val resumed = code == 206
            var done = if (resumed) have else 0L
            val total = if (conn.contentLengthLong > 0) done + conn.contentLengthLong else -1L
            var lastPct = -1
            conn.inputStream.use { input ->
                java.io.FileOutputStream(tmp, resumed).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt().coerceIn(0, 99)
                            if (pct != lastPct) {
                                lastPct = pct
                                main.post { progress[c.md5] = pct; adapter.notifyDataSetChanged() }
                            }
                        }
                    }
                }
            }
            if (total > 0 && done < total) throw java.io.IOException("connection closed early")
        } finally {
            conn.disconnect()
        }
    }

    /** Keep the screen awake while anything is downloading so the device doesn't sleep mid-file. */
    private fun updateKeepAwake() {
        val busy = progress.values.any { it in 0..100 }
        if (busy) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ---- library --------------------------------------------------------------------------

    private fun toggleLibrary() = setLibraryMode(!libraryMode)

    private fun setLibraryMode(on: Boolean) {
        libraryMode = on
        libraryBtn.text = if (on) "Results" else "Library"
        refreshInstalled()
        if (on) loadLibrary() else {
            status.text = if (results.isEmpty()) "Search for charts." else "${results.size} results"
        }
        adapter.notifyDataSetChanged()
        list.setSelection(0)
    }

    private fun loadLibrary() {
        libraryFiles = songsDir.listFiles { f -> f.name.endsWith(".sng") }?.sortedBy { it.name.lowercase() } ?: emptyList()
        val mb = libraryFiles.sumOf { it.length() } / 1_000_000
        status.text = if (!hasStorage()) "Grant All files access to see your Songs folder."
        else "Library · ${libraryFiles.size} charts · $mb MB in Documents/Clone Hero/Songs · A to delete"
    }

    private fun confirmDelete(f: File) {
        AlertDialog.Builder(this)
            .setTitle("Delete chart?")
            .setMessage(f.nameWithoutExtension)
            .setPositiveButton("Delete") { _, _ ->
                f.delete()
                refreshInstalled()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchCloneHero() {
        val i = packageManager.getLaunchIntentForPackage(CLONE_HERO)
        if (i == null) toast("Clone Hero isn't installed") else startActivity(i)
    }

    // ---- helpers --------------------------------------------------------------------------

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun fmtLen(ms: Long): String {
        if (ms <= 0) return "--:--"
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun spinnerAdapter(items: List<String>) =
        ArrayAdapter(this, android.R.layout.simple_spinner_item, items).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private fun loadArt(md5: String, view: ImageView) {
        view.tag = md5
        artCache.get(md5)?.let { view.setImageBitmap(it); return }
        view.setImageDrawable(null)
        net.execute {
            val bmp = try {
                val c = URL("$FILES$md5.jpg").openConnection() as HttpURLConnection
                c.connectTimeout = 10000; c.readTimeout = 20000
                c.setRequestProperty("User-Agent", UA)
                val bytes = try { c.inputStream.use { it.readBytes() } } finally { c.disconnect() }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= 128) sample *= 2
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            } catch (e: Exception) { null }
            if (bmp != null) main.post {
                artCache.put(md5, bmp)
                if (view.tag == md5) view.setImageBitmap(bmp)
            }
        }
    }

    // ---- list adapter ---------------------------------------------------------------------

    private inner class ChartAdapter : BaseAdapter() {
        override fun getCount(): Int =
            if (libraryMode) libraryFiles.size
            else results.size + if (hasMore() || (loading && results.isNotEmpty())) 1 else 0

        override fun getItem(position: Int): Any? = null
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: LayoutInflater.from(parent.context).inflate(R.layout.item_chart, parent, false)
            val art = v.findViewById<ImageView>(R.id.art)
            val title = v.findViewById<TextView>(R.id.title)
            val sub = v.findViewById<TextView>(R.id.sub)
            val state = v.findViewById<TextView>(R.id.state)

            if (libraryMode) {
                val f = libraryFiles[position]
                art.visibility = View.GONE
                title.text = f.nameWithoutExtension
                sub.text = "%.1f MB".format(f.length() / 1e6)
                state.text = "DELETE"
                state.setTextColor(0xFFE06C75.toInt())
                return v
            }
            art.visibility = View.VISIBLE

            if (position >= results.size) {
                art.tag = null
                art.setImageDrawable(null)
                title.text = if (loading) "Loading…" else "Load more"
                sub.text = "${results.size} of $found"
                state.text = ""
                return v
            }

            val c = results[position]
            title.text = "${c.artist} - ${c.name}"
            sub.text = listOf(fmtLen(c.lengthMs), c.parts, "by ${c.charter}").filter { it.isNotEmpty() }.joinToString("  ·  ")
            val p = progress[c.md5]
            when {
                p != null && p >= 0 -> { state.text = "$p%"; state.setTextColor(getColor(R.color.accent)) }
                p == -1 -> { state.text = "RETRY"; state.setTextColor(0xFFE06C75.toInt()) }
                c.fileName in installed -> { state.text = "✓"; state.setTextColor(getColor(R.color.ok)) }
                else -> { state.text = "GET"; state.setTextColor(getColor(R.color.accent)) }
            }
            if (c.artMd5 != null) loadArt(c.artMd5, art) else { art.tag = null; art.setImageDrawable(null) }

            // auto-load the next page when the user scrolls near the end
            if (position >= results.size - 3 && hasMore() && !loading) main.post { loadPage(reset = false) }
            return v
        }
    }
}
