package com.opensolr.pdf

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.opensolr.pdf.doc.Ocr
import com.opensolr.pdf.doc.PdfDoc
import com.opensolr.pdf.ui.App
import com.opensolr.pdf.ui.PdfView
import com.opensolr.pdf.update.Updates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

class MainActivity : ComponentActivity() {

    private companion object {
        /** What the copy in the folder for sharing was made from: one folder for all the documents open. */
        var copied: String? = null
        val copying = Mutex()
    }

    /** The document on screen, or null for the start screen. */
    var doc by mutableStateOf<PdfDoc?>(null)
        private set
    var name by mutableStateOf("")
        private set
    var error by mutableStateOf<Int?>(null)
    /** The document waiting for its password, or null. */
    var locked by mutableStateOf<Uri?>(null)
        private set
    var wrongPassword by mutableStateOf(false)
    var unlocking by mutableStateOf(false)
        private set
    private var opening: Job? = null

    var update by mutableStateOf<Updates.Update?>(null)
    var updateProgress by mutableStateOf<Int?>(null)
    var updateMessage by mutableStateOf<Int?>(null)
    var checking by mutableStateOf(false)

    private var uri: Uri? = null

    /** The pages on screen, told when they go out of sight. */
    var pages: PdfView? = null

    /** The app that sent the PDF (its name for the back button), or null when it was picked here. */
    var caller by mutableStateOf<String?>(null)
        private set
    private var fromAnotherApp = false

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { picked -> if (picked != null) open(picked) }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // the system reads what is on screen for its own smart features: refused. It is nobody's business, and it takes
        // more than half of the work of every frame of a scroll
        androidx.compose.ui.contentcapture.ContentCaptureManager.isEnabled = false
        if (android.os.Build.VERSION.SDK_INT >= 29) getSystemService(android.view.contentcapture.ContentCaptureManager::class.java)?.isContentCaptureEnabled = false
        setContent { App(this) }
        handle(intent)
        checkForUpdate(false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        val data: Uri? = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            else -> null
        }
        if (data != null) {
            fromAnotherApp = true
            caller = callerName()
            open(data)
        }
    }

    private fun callerName(): String? = try {
        val pkg = referrer?.takeIf { it.scheme == "android-app" }?.host
        if (pkg == null || pkg == packageName) null
        else packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        null
    }

    /** Back from a PDF: to the app it came from, or to the start screen when it was picked here. */
    fun back() {
        if (fromAnotherApp) finish() else { opening?.cancel(); closeDoc() }
    }

    fun pickFile() {
        fromAnotherApp = false
        caller = null
        Outside.pick(this, pick, arrayOf("application/pdf"))
    }

    fun unlock(password: String) {
        val target = locked ?: return
        if (unlocking || password.isEmpty()) return
        open(target, password)
    }

    private fun open(target: Uri, password: String? = null) {
        error = null
        wrongPassword = false
        unlocking = password != null
        opening?.cancel()
        opening = lifecycleScope.launch {
            try {
                val opened = PdfDoc.open(this@MainActivity, target, password)
                doc?.close()
                uri = target
                name = displayName(target)
                doc = opened
                locked = null
                unlocking = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: PdfDoc.PasswordProtected) {
                closeDoc()
                name = displayName(target)
                locked = target
                wrongPassword = password != null
            } catch (e: Exception) {
                closeDoc()
                error = R.string.err_open
            }
        }
    }

    fun closeDoc() {
        doc?.close()
        doc = null
        uri = null
        locked = null
        wrongPassword = false
        unlocking = false
    }

    private fun displayName(target: Uri): String {
        val fromProvider = try {
            contentResolver.query(target, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }
        val raw = fromProvider ?: target.lastPathSegment ?: "document.pdf"
        val clean = raw.substringAfterLast('/').replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "document.pdf" }
        return if (clean.endsWith(".pdf", true)) clean else "$clean.pdf"
    }

    /** A copy of the PDF in the app's cache, under its own name, which any app it is shared to can read. */
    suspend fun shareUri(): Uri? = withContext(Dispatchers.IO) {
        val source = uri ?: return@withContext null
        val title = name.ifBlank { "document.pdf" }
        try {
            copying.withLock {
                val dir = File(cacheDir, "share")
                val out = File(dir, title)
                contentResolver.openFileDescriptor(source, "r")?.use { fd ->
                    val stat = Os.fstat(fd.fileDescriptor)
                    // the same file as last time, untouched since: its copy is still there. One that does not say when it changed is copied again
                    val regular = OsConstants.S_ISREG(stat.st_mode)
                    val now = if (regular && stat.st_mtime > 0) "$source $title ${stat.st_size} ${stat.st_mtime} ${stat.st_ctime}" else null
                    if (now == null || now != copied || out.length() != stat.st_size) {
                        copied = null
                        dir.deleteRecursively()
                        dir.mkdirs()
                        if (regular) copy(fd, stat.st_size, out) else FileInputStream(fd.fileDescriptor).use { input -> out.outputStream().use { input.copyTo(it) } }
                        if (out.length() == stat.st_size) copied = now
                    }
                } ?: return@withContext null
                FileProvider.getUriForFile(this@MainActivity, "$packageName.share", out)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun copy(from: ParcelFileDescriptor, size: Long, to: File) = FileInputStream(from.fileDescriptor).channel.use { input ->
        FileOutputStream(to).channel.use { output ->
            var at = 0L
            // never asked for more than the file has: some versions of the system fail at that
            while (at < size) {
                val n = input.transferTo(at, minOf(size - at, 64L * 1024 * 1024), output)
                if (n <= 0) break
                at += n
            }
        }
    }

    /** The system's print screen for the PDF as it is: the file itself goes to the printer, page for page. */
    fun print() {
        val source = uri ?: return
        val printed = doc ?: return
        val pages = printed.pageCount
        val title = name.ifBlank { "document.pdf" }
        val manager = getSystemService(PRINT_SERVICE) as? PrintManager ?: return
        manager.print(title, object : PrintDocumentAdapter() {
            private var laidOut = false

            override fun onLayout(old: PrintAttributes?, new: PrintAttributes?, signal: CancellationSignal?, callback: LayoutResultCallback, extras: Bundle?) {
                if (signal?.isCanceled == true) { callback.onLayoutCancelled(); return }
                val info = PrintDocumentInfo.Builder(title).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).setPageCount(pages).build()
                // the file is the same whatever the paper: said once, it is not sent again for each option changed
                callback.onLayoutFinished(info, !laidOut)
                laidOut = true
            }

            override fun onWrite(ranges: Array<out PageRange>?, destination: ParcelFileDescriptor, signal: CancellationSignal?, callback: WriteResultCallback) {
                lifecycleScope.launch {
                    val written = withContext(Dispatchers.IO) {
                        try {
                            if (printed.isProtected) FileOutputStream(destination.fileDescriptor).use { out -> printed.writeUnlocked(out) { signal?.isCanceled == true } }
                            else contentResolver.openInputStream(source)?.use { input ->
                                FileOutputStream(destination.fileDescriptor).use { out ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (signal?.isCanceled != true) {
                                        val n = input.read(buffer)
                                        if (n < 0) break
                                        out.write(buffer, 0, n)
                                    }
                                }
                                true
                            } ?: false
                        } catch (e: Exception) {
                            false
                        }
                    }
                    when {
                        signal?.isCanceled == true -> callback.onWriteCancelled()
                        written -> callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                        else -> callback.onWriteFailed(null)
                    }
                }
            }
        }, null)
    }

    // ---------------- updates ----------------

    /** Once a day on start, from the GitHub releases; a copy from a store is updated by that store. */
    fun checkForUpdate(now: Boolean) {
        if (!Updates.AVAILABLE || Updates.fromStore(this)) return
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        if (!now && System.currentTimeMillis() - prefs.getLong("last_update_check", 0L) < 24 * 3600_000L) return
        if (checking) return
        checking = true
        updateMessage = null
        lifecycleScope.launch {
            val r = Updates.check()
            checking = false
            if (r.isSuccess) prefs.edit().putLong("last_update_check", System.currentTimeMillis()).apply()
            val u = r.getOrNull()
            if (u != null) update = u
            else if (now) updateMessage = if (r.isFailure) R.string.update_failed else R.string.up_to_date
        }
    }

    fun installUpdate() {
        val u = update ?: return
        if (updateProgress != null) return
        if (!Updates.canInstall(this)) {
            updateMessage = R.string.update_allow
            Updates.openInstallPermission(this)
            return
        }
        updateProgress = 0
        updateMessage = null
        lifecycleScope.launch {
            val outcome = Updates.install(applicationContext, u) { pct -> updateProgress = pct }
            updateProgress = null
            updateMessage = when (outcome) {
                is Updates.Outcome.Started -> null
                is Updates.Outcome.NeedsPermission -> R.string.update_allow
                else -> R.string.update_failed
            }
        }
    }

    /** Out of sight, the app holds only what it takes to be back at once: the larger it is, the sooner the system ends it. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level < TRIM_MEMORY_UI_HIDDEN) return
        pages?.trim()
        lifecycleScope.launch { Ocr.release() }
    }

    override fun onDestroy() {
        super.onDestroy()
        // also when the system makes this screen anew: the new one opens the document for itself
        doc?.close()
    }
}
