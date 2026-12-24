package com.example.vault

import android.Manifest
import android.app.AlertDialog
import android.content.ContentUris
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.fragment.app.FragmentActivity
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import java.io.*
import java.security.KeyStore
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.*
import javax.crypto.spec.*

private val BG = Color.rgb(10, 13, 19)
private val SURFACE = Color.rgb(19, 24, 34)
private val CARD = Color.rgb(27, 34, 47)
private val CARD_ALT = Color.rgb(35, 43, 58)
private val ACCENT = Color.rgb(91, 156, 255)
private val MUTED = Color.rgb(151, 163, 182)
private val GREEN = Color.rgb(83, 205, 157)

class MainActivity : FragmentActivity() {
    private val prefs by lazy { getSharedPreferences("v2", MODE_PRIVATE) }
    private val dir by lazy { File(filesDir, "media").apply { mkdirs() } }
    private val thumbs by lazy { File(filesDir, "thumbs").apply { mkdirs() } }
    private val io = Executors.newSingleThreadExecutor()
    private val camera = ImageCapture.Builder().build()
    private var cameraReady = false
    private var picking = false
    private var unlocked = false
    private var viewing = false
    private var showLog = false
    private var exporting: File? = null
    private var pin = ""
    private var firstPin = ""
    private var searchQuery = ""
    private var mediaFilter = "all"
    private var sortMode = "newest"
    private val selectedFiles = linkedSetOf<String>()
    private var selectionMode = false
    private var pendingExportNames = emptyList<String>()
    private var backgroundAt = 0L
    private val biometricExecutor by lazy { ContextCompat.getMainExecutor(this) }

    private val permission = registerForActivityResult(RequestPermission()) { if (it) startCamera() }
    private val remover = registerForActivityResult(StartIntentSenderForResult()) { picking = false }

    private val picker = registerForActivityResult(OpenMultipleDocuments()) { uris ->
        picking = false
        if (uris.isNotEmpty()) {
            toast("Importing…")
            io.execute { importAll(uris) }
        }
    }

    private val saver = registerForActivityResult(CreateDocument("*/*")) { uri: Uri? ->
        picking = false
        val file = exporting
        if (uri != null && file != null) io.execute {
            val ok = runCatching { decrypt(file, contentResolver.openOutputStream(uri)!!) }.isSuccess
            runOnUiThread { toast(if (ok) "Exported" else "Export failed") }
        }
    }

    private val zipSaver = registerForActivityResult(CreateDocument("application/zip")) { uri: Uri? ->
        picking = false
        val names = pendingExportNames.toList()
        if (uri != null && names.isNotEmpty()) io.execute {
            val ok = runCatching {
                ZipOutputStream(contentResolver.openOutputStream(uri)!!).use { zip ->
                    names.forEach { name ->
                        val file = File(dir, name)
                        if (file.isFile && !name.endsWith(".trash")) {
                            zip.putNextEntry(ZipEntry(name))
                            decryptTo(file, zip)
                            zip.closeEntry()
                        }
                    }
                }
            }.isSuccess
            runOnUiThread { toast(if (ok) "Exported ${names.size} files" else "Export failed") }
        }
        pendingExportNames = emptyList()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (selectionMode) { selectedFiles.clear(); selectionMode = false; showGrid() } else if (viewing) showGrid() else finish() }
        })
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else permission.launch(Manifest.permission.CAMERA)
        showLock()
    }

    override fun onResume() {
        super.onResume()
        val timeout = prefs.getLong("auto_lock_ms", 0L)
        if (unlocked && backgroundAt > 0L && System.currentTimeMillis() - backgroundAt >= timeout) {
            lockNow()
        }
        backgroundAt = 0L
    }

    override fun onStop() {
        super.onStop()
        if (!picking) {
            backgroundAt = System.currentTimeMillis()
            if (prefs.getLong("auto_lock_ms", 0L) == 0L) lockNow()
        }
    }

    private fun lockNow() {
        unlocked = false
        viewing = false
        clearTemps()
        showLock()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun clearTemps() { cacheDir.listFiles()?.filter { it.name.startsWith("view_") }?.forEach { it.delete() } }

    private fun page() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(BG)
        setPadding(dp(18), dp(18), dp(18), dp(16))
    }

    private fun label(s: String, size: Float) = TextView(this).apply {
        text = s; textSize = size; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        typeface = if (size >= 20f) Typeface.create("sans-serif", Typeface.BOLD) else Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(0, dp(9), 0, dp(9))
    }

    private fun rounded(color: Int, radius: Int = 18) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
    }

    private fun pill(s: String, color: Int, action: () -> Unit) = TextView(this).apply {
        text = s; textSize = 14f; typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(Color.WHITE); gravity = Gravity.CENTER
        setPadding(dp(15), dp(13), dp(15), dp(13))
        val shape = rounded(color, 16)
        background = RippleDrawable(ColorStateList.valueOf(Color.argb(45, 255, 255, 255)), shape, rounded(Color.WHITE, 16))
        isClickable = true; isFocusable = true
        setOnClickListener { animate().scaleX(.97f).scaleY(.97f).setDuration(75).withEndAction {
            animate().scaleX(1f).scaleY(1f).setDuration(90).start(); action()
        }.start() }
    }

    private fun smallText(s: String, size: Float = 13f) = TextView(this).apply {
        text = s; textSize = size; setTextColor(MUTED); typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        setPadding(0, dp(3), 0, dp(3))
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        views.forEach { addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }) }
    }

    private fun showLock() {
        pin = ""
        val setup = !prefs.contains("hash")
        val title = if (!setup) "Enter PIN" else if (firstPin.isEmpty()) "Create a 6-digit PIN" else "Repeat your PIN"
        val dots = label("○  ○  ○  ○  ○  ○", 28f).apply { letterSpacing = .08f }
        fun refresh() { dots.text = (0 until 6).joinToString("  ") { if (it < pin.length) "●" else "○" }; dots.animate().scaleX(1.06f).scaleY(1.06f).setDuration(70).withEndAction { dots.animate().scaleX(1f).scaleY(1f).setDuration(90).start() }.start() }
        val root = page().apply { gravity = Gravity.CENTER }
        root.addView(label("VAULT", 32f))
        root.addView(smallText("PRIVATE • ENCRYPTED • SECURE"))
        root.addView(label(title, 16f))
        root.addView(dots)
        listOf("123", "456", "789", " 0⌫").forEach { line ->
            val keys = line.map { c ->
                pill(c.toString(), if (c == ' ') BG else CARD) {
                    if (c == '⌫') pin = pin.dropLast(1) else if (c != ' ' && pin.length < 6) pin += c
                    refresh()
                    if (pin.length == 6) submit()
                }
            }
            root.addView(row(*keys.toTypedArray()))
        }
        if (!setup && prefs.getBoolean("biometric_enabled", false)) {
            root.addView(pill("Unlock with fingerprint", ACCENT) { authenticateBiometric() })
        }
        root.alpha = 0f
        setContentView(root)
        root.animate().alpha(1f).setDuration(220).start()
    }

    private fun authenticateBiometric() {
        val manager = androidx.biometric.BiometricManager.from(this)
        if (manager.canAuthenticate(androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG) !=
            androidx.biometric.BiometricManager.BIOMETRIC_SUCCESS) {
            toast("Biometric authentication is unavailable. Use your PIN.")
            return
        }
        val prompt = BiometricPrompt(this, biometricExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    unlocked = true
                    showLog = false
                    prefs.edit().putInt("fails", 0).apply()
                    showGrid()
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    if (errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                        errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON) toast(errString.toString())
                }
            })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Vault")
            .setSubtitle("Authenticate to access your encrypted media")
            .setAllowedAuthenticators(androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButtonText("Use PIN")
            .build()
        prompt.authenticate(info)
    }

    private fun hash(value: String, salt: ByteArray) = Base64.encodeToString(
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(value.toCharArray(), salt, 120_000, 256)).encoded, Base64.NO_WRAP)

    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun unb64(name: String) = Base64.decode(prefs.getString(name, ""), Base64.NO_WRAP)

    private fun submit() {
        val entered = pin
        if (!prefs.contains("hash")) {
            if (firstPin.isEmpty()) firstPin = entered
            else {
                if (firstPin == entered) {
                    val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
                    prefs.edit().putString("salt", b64(salt)).putString("hash", hash(entered, salt)).apply()
                } else toast("PINs did not match")
                firstPin = ""
            }
            showLock()
            return
        }
        val wait = (prefs.getLong("until", 0) - System.currentTimeMillis()) / 1000
        if (wait > 0) {
            snap("LOCKED"); toast("Wait ${wait}s"); showLock()
        } else if (hash(entered, unb64("salt")) == prefs.getString("hash", "")) {
            snap("OK"); prefs.edit().putInt("fails", 0).apply(); unlocked = true; showLog = false; showGrid()
        } else {
            snap("FAILED")
            val fails = prefs.getInt("fails", 0) + 1
            prefs.edit().putInt("fails", fails)
                .putLong("until", if (fails % 5 == 0) System.currentTimeMillis() + 30_000 else 0).apply()
            toast("Wrong PIN"); showLock()
        }
    }

    private fun showGrid() {
        viewing = false
        clearTemps()
        val root = page()
        val allMedia = dir.listFiles()?.filter { !it.name.endsWith(".trash") && !it.name.startsWith("LOG_") } ?: emptyList()
        val photoCount = allMedia.count { it.extension != "mp4" }
        val videoCount = allMedia.count { it.extension == "mp4" }
        if (selectionMode && selectedFiles.isNotEmpty()) {
            root.addView(label("${selectedFiles.size} selected", 23f))
            root.addView(row(
                pill("Select all", CARD_ALT) { selectedFiles.clear(); selectedFiles.addAll(allMedia.map { it.name }); showGrid() },
                pill("Clear", CARD_ALT) { selectedFiles.clear(); selectionMode = false; showGrid() },
                pill("Delete", Color.rgb(170, 55, 67)) { deleteSelected() }
            ))
        } else {
            val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
            brand.addView(smallText("YOUR PRIVATE SPACE", 10f))
            brand.addView(label(if (showLog) "Security activity" else "My Vault", 27f).apply { gravity = Gravity.START; setPadding(0, dp(2), 0, dp(2)) })
            top.addView(brand)
            top.addView(pill("Settings", CARD) { showSettings() }, LinearLayout.LayoutParams(-2, dp(48)))
            root.addView(top)
            root.addView(smallText(if (showLog) "Recent authentication events" else "Your memories, protected and encrypted."))
            root.addView(row(
                pill("Media", if (!showLog) ACCENT else CARD) { showLog = false; showGrid() },
                pill("Activity", if (showLog) ACCENT else CARD) { showLog = true; showGrid() },
                pill("Trash", CARD) { showTrash() }
            ))
            if (!showLog) {
                val stats = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; background = rounded(SURFACE, 20); setPadding(dp(12), dp(10), dp(12), dp(10)) }
                fun stat(value: String, caption: String) = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    addView(label(value, 21f)); addView(smallText(caption, 11f))
                }
                stats.addView(stat(allMedia.size.toString(), "ITEMS")); stats.addView(stat(photoCount.toString(), "PHOTOS")); stats.addView(stat(videoCount.toString(), "VIDEOS"))
                root.addView(stats)
                val search = EditText(this).apply {
                    hint = "Search your vault"; setHintTextColor(MUTED); setTextColor(Color.WHITE); textSize = 14f
                    setSingleLine(true); imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH; setPadding(dp(16), dp(12), dp(16), dp(12)); background = rounded(CARD, 15); setText(searchQuery)
                }
                root.addView(search, LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(12) })
                root.addView(row(
                    pill("All", if (mediaFilter == "all") ACCENT else CARD) { mediaFilter = "all"; showGrid() },
                    pill("Photos", if (mediaFilter == "photos") ACCENT else CARD) { mediaFilter = "photos"; showGrid() },
                    pill("Videos", if (mediaFilter == "videos") ACCENT else CARD) { mediaFilter = "videos"; showGrid() }
                ))
                root.addView(row(
                    pill("Newest", if (sortMode == "newest") ACCENT else CARD) { sortMode = "newest"; showGrid() },
                    pill("Oldest", if (sortMode == "oldest") ACCENT else CARD) { sortMode = "oldest"; showGrid() },
                    pill("A–Z", if (sortMode == "az") ACCENT else CARD) { sortMode = "az"; showGrid() }
                ))
                search.setOnEditorActionListener { _, _, _ -> searchQuery = search.text?.toString().orEmpty(); showGrid(); true }
                search.addTextChangedListener(object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { searchQuery = s?.toString().orEmpty() }
                    override fun afterTextChanged(s: android.text.Editable?) {}
                })
            }
        }
        val files = (dir.listFiles()?.filter { file ->
            !file.name.endsWith(".trash") && (file.name.startsWith("LOG_") == showLog) &&
            (showLog || (mediaFilter == "all" || (mediaFilter == "videos" && file.extension == "mp4") ||
                (mediaFilter == "photos" && file.extension != "mp4")) && file.name.contains(searchQuery, ignoreCase = true))
        } ?: emptyList()).let { list -> when (sortMode) {
            "oldest" -> list.sortedBy { it.lastModified() }; "az" -> list.sortedBy { it.name.lowercase(Locale.ROOT) }
            else -> list.sortedByDescending { it.lastModified() }
        } }
        if (files.isEmpty()) {
            val empty = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; background = rounded(SURFACE, 24); setPadding(dp(22), dp(30), dp(22), dp(30)) }
            empty.addView(label("◇", 42f))
            empty.addView(label(if (showLog) "No activity yet" else "Your vault is empty", 21f))
            empty.addView(smallText(if (showLog) "Security events will appear here." else "Import photos and videos to get started."))
            if (!showLog) empty.addView(pill("＋  Import photos & videos", ACCENT) { picking = true; picker.launch(arrayOf("image/*", "video/*")) })
            root.addView(empty, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(18); bottomMargin = dp(12) })
        } else {
            val grid = GridView(this).apply {
                numColumns = 3; horizontalSpacing = dp(9); verticalSpacing = dp(9); stretchMode = GridView.STRETCH_COLUMN_WIDTH
                clipToPadding = false; setPadding(0, dp(8), 0, dp(8))
                adapter = object : BaseAdapter() {
                    override fun getCount() = files.size
                    override fun getItem(i: Int) = files[i]
                    override fun getItemId(i: Int) = files[i].name.hashCode().toLong()
                    override fun getView(i: Int, old: View?, parent: android.view.ViewGroup): View {
                        val file = files[i]
                        val selected = selectedFiles.contains(file.name)
                        val image = (old as? FrameLayout) ?: FrameLayout(context).apply {
                            background = rounded(CARD, 16); clipToOutline = true; isClickable = true; isFocusable = true
                        }
                        image.removeAllViews()
                        val photo = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(CARD) }
                        image.addView(photo, FrameLayout.LayoutParams(-1, dp(116)))
                        val overlay = TextView(context).apply {
                            text = if (selected) "✓" else if (file.extension == "mp4") "▶  VIDEO" else if (showLog) "LOG" else ""
                            textSize = if (selected) 20f else 10f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
                            gravity = if (selected) Gravity.CENTER else Gravity.BOTTOM or Gravity.START
                            setPadding(dp(8), dp(5), dp(8), dp(7)); background = if (selected) rounded(ACCENT, 0) else android.graphics.drawable.ColorDrawable(Color.argb(125, 0, 0, 0))
                        }
                        image.addView(overlay, FrameLayout.LayoutParams(-1, if (selected) -1 else dp(29), if (selected) Gravity.CENTER else Gravity.BOTTOM))
                        image.foreground = RippleDrawable(ColorStateList.valueOf(Color.argb(45,255,255,255)), null, null)
                        io.execute {
                            val bytes = ByteArrayOutputStream()
                            if (runCatching { decrypt(File(thumbs, file.name), bytes) }.isSuccess) {
                                val bitmap = BitmapFactory.decodeByteArray(bytes.toByteArray(), 0, bytes.size())
                                runOnUiThread { if (image.tag == file.name) photo.setImageBitmap(bitmap) }
                            }
                        }
                        image.tag = file.name
                        image.setOnClickListener { if (selectionMode) { if (!selectedFiles.add(file.name)) selectedFiles.remove(file.name); if (selectedFiles.isEmpty()) selectionMode = false; showGrid() } else open(file) }
                        image.setOnLongClickListener { selectionMode = true; selectedFiles.add(file.name); showGrid(); true }
                        return image
                    }
                }
            }
            root.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        if (!showLog && !selectionMode) root.addView(pill("＋  Import photos & videos", ACCENT) { picking = true; picker.launch(arrayOf("image/*", "video/*")) })
        if (selectionMode && selectedFiles.isNotEmpty()) root.addView(row(
            pill("Export selected", ACCENT) { exportSelected() },
            pill("Cancel", CARD) { selectedFiles.clear(); selectionMode = false; showGrid() }
        ))
        root.alpha = 0f
        setContentView(root)
        root.animate().alpha(1f).setDuration(180).start()
    }

    private fun deleteSelected() {
        AlertDialog.Builder(this).setMessage("Move ${selectedFiles.size} selected items to Trash?")
            .setPositiveButton("Move to Trash") { _, _ ->
                selectedFiles.toList().forEach { name ->
                    val file = File(dir, name); val trashed = File(dir, "$name.trash")
                    if (file.exists()) file.renameTo(trashed)
                    File(thumbs, name).renameTo(File(thumbs, "$name.trash"))
                }
                selectedFiles.clear(); selectionMode = false; showGrid()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun exportSelected() {
        val names = selectedFiles.filter { File(dir, it).isFile }
        if (names.isEmpty()) return
        AlertDialog.Builder(this).setMessage("Create a ZIP containing ${names.size} selected files? Exported media will be unencrypted outside the vault.")
            .setPositiveButton("Export ZIP") { _, _ ->
                pendingExportNames = names.toList()
                picking = true
                zipSaver.launch("vault-export-${System.currentTimeMillis()}.zip")
                selectedFiles.clear(); selectionMode = false; showGrid()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun showSettings() {
        val root = page()
        root.addView(label("Settings", 26f))
        val bio = Switch(this).apply {
            text = "Enable biometric unlock"
            setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean("biometric_enabled", false)
            setOnCheckedChangeListener { _, checked ->
                if (checked && androidx.biometric.BiometricManager.from(this@MainActivity).canAuthenticate(
                        androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG) !=
                    androidx.biometric.BiometricManager.BIOMETRIC_SUCCESS) {
                    isChecked = false
                    toast("No supported biometric or device credential is enrolled")
                } else prefs.edit().putBoolean("biometric_enabled", checked).apply()
            }
        }
        root.addView(bio)
        root.addView(label("Auto-lock", 18f))
        val values = listOf("Immediately", "30 seconds", "1 minute", "5 minutes", "10 minutes")
        val millis = listOf(0L, 30_000L, 60_000L, 300_000L, 600_000L)
        val spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, values)
        spinner.setSelection(millis.indexOf(prefs.getLong("auto_lock_ms", 0L)).coerceAtLeast(0))
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                prefs.edit().putLong("auto_lock_ms", millis[position]).apply()
            }
        }
        root.addView(spinner)
        root.addView(label("Security", 18f))
        root.addView(label("PIN fallback remains enabled. Existing AES-CBC files and the Keystore-wrapped data key are unchanged.", 13f))
        root.addView(pill("Back to vault", ACCENT) { showGrid() })
        root.alpha = 0f
        setContentView(root)
        root.animate().alpha(1f).setDuration(180).start()
    }

    private fun showTrash() {
        val root = page()
        root.addView(label("Trash", 26f))
        val trashed = dir.listFiles()?.filter { it.name.endsWith(".trash") } ?: emptyList()
        if (trashed.isEmpty()) root.addView(label("Trash is empty", 16f))
        trashed.forEach { item ->
            root.addView(row(
                label(item.nameWithoutExtension, 12f),
                pill("Restore", ACCENT) {
                    val restored = File(dir, item.name.removeSuffix(".trash"))
                    if (item.renameTo(restored)) {
                        File(thumbs, item.name).renameTo(File(thumbs, restored.name))
                        showTrash()
                    } else toast("Restore failed")
                },
                pill("Delete", Color.rgb(180, 55, 55)) {
                    AlertDialog.Builder(this).setMessage("Permanently delete this item?")
                        .setPositiveButton("Delete") { _, _ ->
                            item.delete(); File(thumbs, item.name).delete(); showTrash()
                        }.setNegativeButton("Cancel", null).show()
                }))
        }
        root.addView(pill("Clear trash", Color.rgb(180, 55, 55)) {
            AlertDialog.Builder(this).setMessage("Permanently delete all trashed items?")
                .setPositiveButton("Delete all") { _, _ ->
                    trashed.forEach { it.delete(); File(thumbs, it.name).delete() }
                    showTrash()
                }.setNegativeButton("Cancel", null).show()
        })
        root.addView(pill("Back", CARD) { showGrid() })
        root.alpha = 0f
        setContentView(root)
        root.animate().alpha(1f).setDuration(180).start()
    }

    private fun open(file: File) {
        toast("Opening…")
        val temp = File(cacheDir, "view_${file.name}")
        io.execute {
            val ok = runCatching { decrypt(file, temp.outputStream()) }.isSuccess
            runOnUiThread {
                if (!unlocked) temp.delete()
                else if (ok) show(file, temp)
                else toast("Could not open file")
            }
        }
    }

    private fun show(file: File, temp: File) {
        viewing = true
        val media: View = if (file.extension == "mp4") VideoView(this).apply {
            val controls = MediaController(context)
            controls.setAnchorView(this)
            setMediaController(controls)
            setVideoPath(temp.path)
            setOnPreparedListener { start() }
        } else ImageView(this).apply {
            runCatching {
                setImageBitmap(ImageDecoder.decodeBitmap(ImageDecoder.createSource(temp)) { d, info, _ ->
                    d.setTargetSampleSize(maxOf(1, maxOf(info.size.width, info.size.height) / 2048))
                })
            }
        }
        val frame = FrameLayout(this).apply { addView(media, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER)) }
        val root = page()
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(row(
            pill("Back", CARD) { showGrid() },
            pill("Export", ACCENT) { exporting = file; picking = true; saver.launch(file.name) },
            pill("Delete", Color.rgb(200, 60, 60)) {
                AlertDialog.Builder(this).setMessage("Move this item to Trash?")
                    .setPositiveButton("Move to Trash") { _, _ ->
                        val moved = file.renameTo(File(dir, file.name + ".trash"))
                        if (moved) File(thumbs, file.name).renameTo(File(thumbs, file.name + ".trash"))
                        else toast("Could not move item to Trash")
                        showGrid()
                    }
                    .setNegativeButton("Cancel", null).show()
            }))
        setContentView(root)
    }

    private fun thumbnail(uri: Uri, video: Boolean, name: String) {
        runCatching {
            val bitmap = if (video) {
                val reader = MediaMetadataRetriever()
                reader.setDataSource(this, uri)
                val frame = reader.getFrameAtTime(0)!!
                reader.release()
                frame
            } else ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                d.setTargetSampleSize(maxOf(1, minOf(info.size.width, info.size.height) / 300))
            }
            val height = maxOf(1, 360 * bitmap.height / bitmap.width)
            val bytes = ByteArrayOutputStream()
            Bitmap.createScaledBitmap(bitmap, 360, height, true).compress(Bitmap.CompressFormat.JPEG, 80, bytes)
            encrypt(ByteArrayInputStream(bytes.toByteArray()), File(thumbs, name))
        }
    }

    private fun importAll(uris: List<Uri>) {
        val originals = mutableListOf<Uri>()
        var failed = 0
        uris.forEach { uri ->
            val video = contentResolver.getType(uri)?.startsWith("video") == true
            val name = "${UUID.randomUUID()}.${if (video) "mp4" else "jpg"}"
            try {
                contentResolver.openInputStream(uri)!!.use { encrypt(it, File(dir, name)) }
                thumbnail(uri, video, name)
                mediaUri(uri)?.let { originals.add(it) }
            } catch (e: Exception) { File(dir, name).delete(); failed++ }
        }
        runOnUiThread {
            if (failed > 0) toast("$failed not imported")
            if (unlocked) {
                showGrid()
                if (originals.size < uris.size - failed) toast("Some originals must be deleted by hand")
                if (originals.isNotEmpty() && Build.VERSION.SDK_INT >= 30) {
                    picking = true
                    val request = MediaStore.createDeleteRequest(contentResolver, originals)
                    remover.launch(IntentSenderRequest.Builder(request.intentSender).build())
                }
            }
        }
    }

    private fun mediaUri(uri: Uri): Uri? {
        if (uri.authority != "com.android.providers.media.documents") return null
        val parts = DocumentsContract.getDocumentId(uri).split(":")
        if (parts.size != 2) return null
        val base = when (parts[0]) {
            "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else -> return null
        }
        return ContentUris.withAppendedId(base, parts[1].toLong())
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                future.get().bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, camera)
                cameraReady = true
            } catch (e: Exception) { toast("No front camera") }
        }, mainExecutor)
    }

    private fun snap(result: String) {
        if (!cameraReady) return
        val temp = File.createTempFile("cap", ".jpg", cacheDir)
        val name = "LOG_${SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS", Locale.US).format(Date())}_$result.jpg"
        camera.takePicture(ImageCapture.OutputFileOptions.Builder(temp).build(), io,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(r: ImageCapture.OutputFileResults) {
                    temp.inputStream().use { encrypt(it, File(dir, name)) }
                    thumbnail(Uri.fromFile(temp), false, name)
                    temp.delete()
                    runOnUiThread { if (unlocked && showLog && !viewing) showGrid() }
                }
                override fun onError(e: ImageCaptureException) { temp.delete() }
            })
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) io.shutdown()
    }

    private fun master(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("master", null) as SecretKey?)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("master", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
            generateKey()
        }
    }

    // Fast in-app key for file data, itself locked by the Android Keystore.
    private val dataKey: SecretKey by lazy {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        if (!prefs.contains("key")) {
            val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
            cipher.init(Cipher.ENCRYPT_MODE, master())
            prefs.edit().putString("iv", b64(cipher.iv)).putString("key", b64(cipher.doFinal(raw))).commit()
        }
        cipher.init(Cipher.DECRYPT_MODE, master(), GCMParameterSpec(128, unb64("iv")))
        SecretKeySpec(cipher.doFinal(unb64("key")), "AES")
    }

    private fun encrypt(source: InputStream, target: File) {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply { init(Cipher.ENCRYPT_MODE, dataKey) }
        target.outputStream().use { out ->
            out.write(cipher.iv)
            CipherOutputStream(out, cipher).use { source.copyTo(it, 65536) }
        }
    }

    private fun decrypt(file: File, target: OutputStream) = file.inputStream().use { input ->
        val iv = ByteArray(16).also { DataInputStream(input).readFully(it) }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply { init(Cipher.DECRYPT_MODE, dataKey, IvParameterSpec(iv)) }
        CipherOutputStream(target, cipher).use { input.copyTo(it, 65536) }
    }

    // Writes one decrypted stream without closing the caller-owned output (used by ZIP entries).
    private fun decryptTo(file: File, target: OutputStream) = file.inputStream().use { input ->
        val iv = ByteArray(16).also { DataInputStream(input).readFully(it) }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply { init(Cipher.DECRYPT_MODE, dataKey, IvParameterSpec(iv)) }
        CipherInputStream(input, cipher).use { decrypted -> decrypted.copyTo(target, 65536) }
    }
}
