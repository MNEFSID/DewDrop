package com.dewdrop.app

import android.content.*
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.view.WindowManager
import android.webkit.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.documentfile.provider.DocumentFile
import androidx.webkit.WebViewAssetLoader
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MainActivity : ComponentActivity() {
    private lateinit var web: WebView
    private val worker = Executors.newSingleThreadExecutor()
    private var ready = false
    private var chooser: ValueCallback<Array<Uri>>? = null

    private val pickFile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val uri = it.data?.data
        chooser?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        chooser = null
    }
    private val pickTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) Thread { zipFolder(uri) }.start()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val share = File(cacheDir, "share").apply { mkdirs() }
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/cache/", WebViewAssetLoader.InternalStoragePathHandler(this, share))
            .build()
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.setSupportZoom(false)
        web.settings.textZoom = 100
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest) = loader.shouldInterceptRequest(r.url)
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = true
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                chooser?.onReceiveValue(null)
                chooser = cb
                pickFile.launch(Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"))
                return true
            }
        }
        web.addJavascriptInterface(Bridge(), "Android")
        setContentView(web)
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    private fun js(fn: String, arg: String) = runOnUiThread {
        web.evaluateJavascript("window.dd.$fn(${JSONObject.quote(arg)})", null)
    }

    private fun engine() {
        if (ready) return
        YoutubeDL.getInstance().init(application)
        FFmpeg.getInstance().init(application)
        try { YoutubeDL.getInstance().updateYoutubeDL(application, YoutubeDL.UpdateChannel.STABLE) } catch (_: Exception) {}
        ready = true
    }

    private fun task(block: () -> Unit) = worker.execute {
        try { engine(); block() } catch (e: Throwable) { js("fail", e.message?.takeLast(300) ?: "Terjadi kesalahan") }
    }

    private fun save(f: File) {
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "application/octet-stream"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, f.name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Gagal menyimpan file")
        contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
    }

    private fun zipFolder(uri: Uri) {
        try {
            val root = DocumentFile.fromTreeUri(this, uri) ?: error("Folder tidak terbaca")
            val out = File(cacheDir, "share/folder.zip")
            ZipOutputStream(out.outputStream()).use { zip ->
                fun walk(dir: DocumentFile, path: String) {
                    for (f in dir.listFiles()) {
                        val name = f.name ?: continue
                        if (name == ".git" || name == "node_modules") continue
                        if (f.isDirectory) walk(f, "$path$name/") else {
                            zip.putNextEntry(ZipEntry(path + name))
                            contentResolver.openInputStream(f.uri)!!.use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                }
                walk(root, "root/")
            }
            js("folder", "ok")
        } catch (e: Exception) { js("fail", "Folder: ${e.message}") }
    }

    inner class Bridge {
        @JavascriptInterface fun pickFolder() = runOnUiThread { pickTree.launch(null) }

        @JavascriptInterface fun paste(): String {
            val c = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            return c.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString() ?: ""
        }

        @JavascriptInterface fun preview(url: String) = task {
            val info = YoutubeDL.getInstance().getInfo(YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("-f", "b[ext=mp4]/b")
            })
            js("info", JSONObject().put("title", info.title ?: "Video").put("url", info.url ?: "")
                .put("thumb", info.thumbnail ?: "").put("duration", info.duration).toString())
        }

        @JavascriptInterface fun download(url: String, choice: String) {
            runOnUiThread { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            task {
                val dir = File(cacheDir, "dl").apply { deleteRecursively(); mkdirs() }
                val req = YoutubeDLRequest(url)
                req.addOption("--no-playlist")
                req.addOption("-o", "${dir.absolutePath}/%(title).80B.%(ext)s")
                if (choice in listOf("MP3", "M4A", "OGG", "WAV")) {
                    req.addOption("-x")
                    req.addOption("--audio-format", if (choice == "OGG") "vorbis" else choice.lowercase())
                } else {
                    val height = choice.removeSuffix("p").toIntOrNull()
                    req.addOption("-S", if (height != null) "res:$height,ext:mp4:m4a" else "res,ext:mp4:m4a")
                    req.addOption("-f", "bv*+ba/b")
                    req.addOption("--merge-output-format", "mp4")
                }
                val run = { r: YoutubeDLRequest ->
                    YoutubeDL.getInstance().execute(r, "dewdrop") { p, _, _ -> js("progress", p.toInt().coerceIn(0, 100).toString()) }
                }
                var note = ""
                val audio = choice in listOf("MP3", "M4A", "OGG", "WAV")
                if (audio && choice != "WAV") {
                    req.addOption("--embed-thumbnail")
                    req.addOption("--embed-metadata")
                    req.addOption("--convert-thumbnails", "jpg")
                    try { run(req) } catch (e: Exception) {
                        dir.deleteRecursively()
                        dir.mkdirs()
                        val retry = YoutubeDLRequest(url)
                        retry.addOption("--no-playlist")
                        retry.addOption("-o", "${dir.absolutePath}/%(title).80B.%(ext)s")
                        retry.addOption("-x")
                        retry.addOption("--audio-format", if (choice == "OGG") "vorbis" else choice.lowercase())
                        run(retry)
                        note = " (tanpa gambar sampul)"
                    }
                } else {
                    run(req)
                    if (choice == "WAV") note = " (WAV tidak bisa diberi gambar)"
                }
                val files = dir.listFiles()?.filter { it.isFile && it.extension.lowercase() !in listOf("jpg", "png", "webp", "part") } ?: emptyList()
                if (files.isEmpty()) error("File hasil tidak ditemukan")
                files.forEach { save(it) }
                dir.deleteRecursively()
                js("done", "Tersimpan di folder Download$note")
            }
        }
    }
}
