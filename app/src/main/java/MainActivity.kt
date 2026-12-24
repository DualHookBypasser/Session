package com.example.vault

import android.Manifest
import android.app.AlertDialog
import android.content.ContentUris
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.ColorDrawable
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
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.media.PlaybackParams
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
import javax.crypto.*
import javax.crypto.spec.*

private val BG = Color.rgb(8, 10, 15)
private val SURFACE = Color.rgb(17, 20, 29)
private val CARD = Color.rgb(25, 29, 41)
private val CARD_ALT = Color.rgb(37, 42, 57)
private val ACCENT = Color.rgb(143, 115, 255)
private val MUTED = Color.rgb(151, 160, 179)
private val GREEN = Color.rgb(100, 211, 177)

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
    private var backgroundAt = 0L
    private val biometricExecutor by lazy { ContextCompat.getMainExecutor(this) }
    private var videoSpeed = 1.0f
    private var videoResizeMode = "fit"
    private var videoFullScreen = false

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
        setPadding(dp(20), dp(20), dp(20), dp(18))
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
        val shape = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                if (color == ACCENT) Color.rgb(153, 128, 255) else color,
                color
            )
        ).apply { cornerRadius = dp(17).toFloat() }
        background = RippleDrawable(
            ColorStateList.valueOf(Color.argb(48, 255, 255, 255)),
            shape,
            rounded(Color.WHITE, 17)
        )
        elevation = dp(2).toFloat()
        letterSpacing = 0.015f
        minHeight = dp(48)
        isClickable = true; isFocusable = true
        setOnClickListener { animate().scaleX(.97f).scaleY(.97f).setDuration(75).withEndAction {
            animate().scaleX(1f).scaleY(1f).setDuration(90).start(); action()
        }.start() }
    }

    private fun smallText(s: String, size: Float = 13f) = TextView(this).apply {
        text = s; textSize = size; setTextColor(MUTED); typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        setPadding(0, dp(3), 0, dp(3))
    }


    private fun eyebrow(s: String) = TextView(this).apply {
        text = s.uppercase(Locale.ROOT)
        textSize = 10f
        letterSpacing = .18f
        setTextColor(ACCENT)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding(0, dp(3), 0, dp(5))
    }

    private fun titleText(s: String, size: Float = 28f) = TextView(this).apply {
        text = s; textSize = size; setTextColor(Color.WHITE)
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        letterSpacing = -.025f
        gravity = Gravity.START
        setPadding(0, 0, 0, dp(3))
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(SURFACE, 22)
        setPadding(dp(16), dp(15), dp(16), dp(15))
        elevation = dp(2).toFloat()
    }

    private fun sectionLabel(s: String) = TextView(this).apply {
        text = s; textSize = 14f; setTextColor(Color.WHITE)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding(0, dp(12), 0, dp(8))
    }

    private fun screenHeader(kicker: String, title: String, subtitle: String = ""): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(5), 0, dp(14))
            addView(eyebrow(kicker))
            addView(titleText(title))
            if (subtitle.isNotBlank()) addView(smallText(subtitle, 13f))
        }
    }

    private fun bottomNav(active: String): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = rounded(SURFACE, 20)
            setPadding(dp(5), dp(6), dp(5), dp(6))
        }
        fun item(symbol: String, name: String, selected: Boolean, action: () -> Unit) {
            val v = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = if (selected) rounded(CARD_ALT, 15) else rounded(SURFACE, 15)
                setPadding(dp(5), dp(7), dp(5), dp(7))
                isClickable = true; isFocusable = true
                foreground = RippleDrawable(ColorStateList.valueOf(Color.argb(35,255,255,255)), null, null)
                addView(TextView(this@MainActivity).apply {
                    text = symbol; textSize = 19f; gravity = Gravity.CENTER
                    setTextColor(if (selected) ACCENT else MUTED)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                })
                addView(TextView(this@MainActivity).apply {
                    text = name; textSize = 9f; gravity = Gravity.CENTER
                    setTextColor(if (selected) Color.WHITE else MUTED)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
                setOnClickListener { action() }
            }
            bar.addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply {
                setMargins(dp(3), 0, dp(3), 0)
            })
        }
        item("▦", "Vault", active == "vault") { showLog = false; showGrid() }
        item("◷", "Activity", active == "activity") { showLog = true; showGrid() }
        item("⌑", "Trash", active == "trash") { showTrash() }
        item("⚙", "Settings", active == "settings") { showSettings() }
        return bar
    }

    private fun addScreenFade(root: View) {
        root.alpha = 0f
        root.translationY = dp(8).toFloat()
        setContentView(root)
        root.animate().alpha(1f).translationY(0f).setDuration(220).start()
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        views.forEach { addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }) }
    }

    private fun showLock() {
        pin = ""
        val setup = !prefs.contains("hash")
        val title = if (!setup) "Welcome back" else if (firstPin.isEmpty()) "Create your PIN" else "Confirm your PIN"
        val dots = TextView(this).apply {
            text = "○   ○   ○   ○   ○   ○"; textSize = 25f
            setTextColor(Color.WHITE); gravity = Gravity.CENTER
            letterSpacing = .08f; setPadding(0, dp(12), 0, dp(14))
        }
        fun refresh() {
            dots.text = (0 until 6).joinToString("   ") { if (it < pin.length) "●" else "○" }
            dots.animate().scaleX(1.045f).scaleY(1.045f).setDuration(65).withEndAction {
                dots.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
            }.start()
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(BG)
            setPadding(dp(28), dp(24), dp(28), dp(24))
        }
        val emblem = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(69, 55, 132), Color.rgb(28, 31, 49))).apply { cornerRadius = dp(28).toFloat() }
            elevation = dp(8).toFloat()
            addView(TextView(this@MainActivity).apply {
                text = "◆"; textSize = 34f; gravity = Gravity.CENTER
                setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            }, FrameLayout.LayoutParams(dp(82), dp(82)))
        }
        root.addView(emblem)
        root.addView(eyebrow("PRIVATE • ENCRYPTED • PERSONAL").apply { gravity = Gravity.CENTER; setPadding(0, dp(22), 0, dp(7)) })
        root.addView(titleText(title, 27f).apply { gravity = Gravity.CENTER })
        root.addView(smallText(if (setup) "Your PIN is the key to your private space." else "Unlock your private collection.", 13f).apply { gravity = Gravity.CENTER })
        root.addView(dots)
        val keypad = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listOf("123", "456", "789", "⌫0·").forEach { line ->
            val cells = line.map { c ->
                val shown = when (c) { '⌫' -> "⌫"; '·' -> ""; else -> c.toString() }
                val key = TextView(this).apply {
                    text = shown; textSize = if (c.isDigit()) 23f else 18f
                    gravity = Gravity.CENTER; setTextColor(Color.WHITE)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    background = RippleDrawable(ColorStateList.valueOf(Color.argb(48,255,255,255)),
                        rounded(if (c == '·') BG else CARD, 19), rounded(Color.WHITE, 19))
                    isClickable = c != '·'; isFocusable = c != '·'
                    setOnClickListener {
                        if (c == '⌫') pin = pin.dropLast(1)
                        else if (c.isDigit() && pin.length < 6) pin += c
                        refresh()
                        if (pin.length == 6) submit()
                    }
                }
                LinearLayout.LayoutParams(0, dp(58), 1f).apply {
                    setMargins(dp(5), dp(5), dp(5), dp(5))
                }.let { params -> key.layoutParams = params }
                key
            }
            keypad.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                cells.forEach { addView(it, it.layoutParams as LinearLayout.LayoutParams) }
            })
        }
        root.addView(keypad, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(8); bottomMargin = dp(10)
        })
        if (!setup && prefs.getBoolean("biometric_enabled", false)) {
            root.addView(pill("Fingerprint / face unlock", CARD_ALT) { authenticateBiometric() },
                LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(7) })
        }
        addScreenFade(root)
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
            prefs.edit().putInt("fails", 0).apply(); unlocked = true; showLog = false; showGrid()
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
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(18), dp(17), dp(18), dp(12))
        }
        val allMedia = dir.listFiles()?.filter { !it.name.endsWith(".trash") && !it.name.startsWith("LOG_") } ?: emptyList()
        val photoCount = allMedia.count { it.extension != "mp4" }
        val videoCount = allMedia.count { it.extension == "mp4" }
        if (selectionMode && selectedFiles.isNotEmpty()) {
            root.addView(screenHeader("SELECTION MODE", "${selectedFiles.size} selected", "Choose what to do with selected items."))
            root.addView(row(
                pill("Select all", CARD_ALT) { selectedFiles.clear(); selectedFiles.addAll(allMedia.map { it.name }); showGrid() },
                pill("Clear", CARD_ALT) { selectedFiles.clear(); selectionMode = false; showGrid() },
                pill("Move to Trash", Color.rgb(160, 54, 72)) { deleteSelected() }
            ))
        } else {
            val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
            brand.addView(eyebrow("YOUR PRIVATE SPACE"))
            brand.addView(titleText(if (showLog) "Activity" else "Vault", 30f))
            top.addView(brand)
            top.addView(TextView(this).apply {
                text = "◆"; textSize = 19f; gravity = Gravity.CENTER
                setTextColor(ACCENT); background = rounded(CARD, 16)
                setPadding(dp(15), dp(12), dp(15), dp(12))
                setOnClickListener { showSettings() }
            }, LinearLayout.LayoutParams(dp(50), dp(50)))
            root.addView(top)
            root.addView(smallText(if (showLog) "A private record of recent security events." else "Everything you keep here stays yours.", 13f))
            if (!showLog) {
                val hero = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                        intArrayOf(Color.rgb(49, 39, 91), Color.rgb(24, 29, 43))).apply { cornerRadius = dp(23).toFloat() }
                    setPadding(dp(18), dp(15), dp(18), dp(15)); elevation = dp(3).toFloat()
                }
                hero.addView(eyebrow("SECURE COLLECTION").apply { setTextColor(Color.rgb(201, 187, 255)) })
                hero.addView(titleText("${allMedia.size} items protected", 23f))
                hero.addView(smallText("$photoCount photos   •   $videoCount videos", 12f).apply { setTextColor(Color.rgb(211, 207, 230)) })
                root.addView(hero, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16); bottomMargin = dp(12) })
            } else root.addView(sectionLabel("RECENT SECURITY EVENTS"))

            val search = EditText(this).apply {
                hint = "Search by filename"; setHintTextColor(MUTED); setTextColor(Color.WHITE); textSize = 14f
                setSingleLine(true); imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
                setPadding(dp(16), dp(3), dp(16), dp(3)); background = rounded(CARD, 16)
                setText(searchQuery); compoundDrawablePadding = dp(8)
            }
            root.addView(search, LinearLayout.LayoutParams(-1, dp(49)).apply { topMargin = dp(4); bottomMargin = dp(8) })
            root.addView(row(
                pill("All", if (mediaFilter == "all") ACCENT else CARD) { mediaFilter = "all"; showGrid() },
                pill("Photos", if (mediaFilter == "photos") ACCENT else CARD) { mediaFilter = "photos"; showGrid() },
                pill("Videos", if (mediaFilter == "videos") ACCENT else CARD) { mediaFilter = "videos"; showGrid() }
            ))
            if (!showLog) root.addView(row(
                pill("Newest", if (sortMode == "newest") CARD_ALT else CARD) { sortMode = "newest"; showGrid() },
                pill("Oldest", if (sortMode == "oldest") CARD_ALT else CARD) { sortMode = "oldest"; showGrid() },
                pill("A–Z", if (sortMode == "az") CARD_ALT else CARD) { sortMode = "az"; showGrid() }
            ))
            search.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { searchQuery = s?.toString().orEmpty() }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
        }

        val files = (dir.listFiles()?.filter { file ->
            !file.name.endsWith(".trash") && (file.name.startsWith("LOG_") == showLog) &&
            (showLog || (mediaFilter == "all" || (mediaFilter == "videos" && file.extension == "mp4") ||
                (mediaFilter == "photos" && file.extension != "mp4")) && file.name.contains(searchQuery, ignoreCase = true))
        } ?: emptyList()).let { list -> when (sortMode) {
            "oldest" -> list.sortedBy { it.lastModified() }
            "az" -> list.sortedBy { it.name.lowercase(Locale.ROOT) }
            else -> list.sortedByDescending { it.lastModified() }
        } }

        if (files.isEmpty()) {
            val empty = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                background = rounded(SURFACE, 24); setPadding(dp(24), dp(30), dp(24), dp(30))
            }
            empty.addView(TextView(this).apply {
                text = "▧"; textSize = 43f; gravity = Gravity.CENTER; setTextColor(ACCENT)
            })
            empty.addView(titleText(if (showLog) "All quiet" else "Your vault is waiting", 21f).apply { gravity = Gravity.CENTER })
            empty.addView(smallText(if (showLog) "Security events will appear here." else "Import photos and videos to create your private collection.", 13f).apply { gravity = Gravity.CENTER })
            if (!showLog) empty.addView(pill("＋   Import photos & videos", ACCENT) {
                picking = true; picker.launch(arrayOf("image/*", "video/*"))
            }, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(17) })
            root.addView(empty, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(13); bottomMargin = dp(10) })
        } else {
            val grid = GridView(this).apply {
                numColumns = 3; horizontalSpacing = dp(9); verticalSpacing = dp(11)
                stretchMode = GridView.STRETCH_COLUMN_WIDTH; clipToPadding = false
                setPadding(0, dp(9), 0, dp(10))
                selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
                adapter = object : BaseAdapter() {
                    override fun getCount() = files.size
                    override fun getItem(i: Int) = files[i]
                    override fun getItemId(i: Int) = files[i].name.hashCode().toLong()
                    override fun getView(i: Int, old: View?, parent: android.view.ViewGroup): View {
                        val file = files[i]
                        val selected = selectedFiles.contains(file.name)
                        val image = (old as? FrameLayout) ?: FrameLayout(context).apply {
                            background = rounded(CARD, 18); clipToOutline = true
                            isClickable = true; isFocusable = true; elevation = dp(2).toFloat()
                        }
                        image.removeAllViews()
                        val photo = ImageView(context).apply {
                            scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(CARD)
                        }
                        image.addView(photo, FrameLayout.LayoutParams(-1, dp(124)))
                        val overlay = TextView(context).apply {
                            text = if (selected) "✓" else if (file.extension == "mp4") "▶ VIDEO" else if (showLog) "SECURITY" else ""
                            textSize = if (selected) 20f else 9f
                            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                            setTextColor(Color.WHITE)
                            gravity = if (selected) Gravity.CENTER else Gravity.BOTTOM or Gravity.START
                            setPadding(dp(8), dp(5), dp(8), dp(8))
                            background = if (selected) rounded(ACCENT, 0) else android.graphics.drawable.GradientDrawable(
                                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                                intArrayOf(Color.TRANSPARENT, Color.argb(185, 0, 0, 0)))
                        }
                        image.addView(overlay, FrameLayout.LayoutParams(-1, if (selected) -1 else dp(32),
                            if (selected) Gravity.CENTER else Gravity.BOTTOM))
                        image.foreground = RippleDrawable(ColorStateList.valueOf(Color.argb(42,255,255,255)), null, null)
                        image.tag = file.name
                        io.execute {
                            val bytes = ByteArrayOutputStream()
                            if (runCatching { decrypt(File(thumbs, file.name), bytes) }.isSuccess) {
                                val bitmap = BitmapFactory.decodeByteArray(bytes.toByteArray(), 0, bytes.size())
                                runOnUiThread { if (image.tag == file.name) photo.setImageBitmap(bitmap) }
                            }
                        }
                        image.setOnClickListener {
                            if (selectionMode) {
                                if (!selectedFiles.add(file.name)) selectedFiles.remove(file.name)
                                if (selectedFiles.isEmpty()) selectionMode = false
                                showGrid()
                            } else open(file)
                        }
                        image.setOnLongClickListener { selectionMode = true; selectedFiles.add(file.name); showGrid(); true }
                        return image
                    }
                }
            }
            root.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        if (!showLog && !selectionMode) {
            root.addView(pill("＋   Import photos & videos", ACCENT) {
                picking = true; picker.launch(arrayOf("image/*", "video/*"))
            }, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(8); bottomMargin = dp(8) })
            root.addView(bottomNav("vault"))
        } else if (!selectionMode) root.addView(bottomNav("activity"))
        else root.addView(row(pill("Cancel selection", CARD) {
            selectedFiles.clear(); selectionMode = false; showGrid()
        }))
        addScreenFade(root)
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


    private fun showSettings() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(BG)
            setPadding(dp(20), dp(18), dp(20), dp(12))
        }
        root.addView(screenHeader("PREFERENCES", "Settings", "Make your vault feel right for you."))
        val security = card()
        security.addView(eyebrow("AUTHENTICATION"))
        val bio = Switch(this).apply {
            text = "Biometric unlock"; textSize = 15f; setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean("biometric_enabled", false)
            setOnCheckedChangeListener { _, checked ->
                if (checked && androidx.biometric.BiometricManager.from(this@MainActivity).canAuthenticate(
                        androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG) !=
                    androidx.biometric.BiometricManager.BIOMETRIC_SUCCESS) {
                    isChecked = false; toast("No supported biometric or device credential is enrolled")
                } else prefs.edit().putBoolean("biometric_enabled", checked).apply()
            }
        }
        security.addView(bio)
        security.addView(smallText("Use your enrolled fingerprint to unlock. Your PIN always remains available as a fallback.", 12f))
        security.addView(View(this).apply { setBackgroundColor(CARD_ALT) }, LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(10); bottomMargin = dp(10) })
        security.addView(sectionLabel("Auto-lock timeout"))
        val values = listOf("Immediately", "30 seconds", "1 minute", "5 minutes", "10 minutes")
        val millis = listOf(0L, 30_000L, 60_000L, 300_000L, 600_000L)
        val spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, values).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinner.setSelection(millis.indexOf(prefs.getLong("auto_lock_ms", 0L)).coerceAtLeast(0))
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                prefs.edit().putLong("auto_lock_ms", millis[position]).apply()
            }
        }
        security.addView(spinner)
        root.addView(security)
        val privacy = card().apply {
            addView(eyebrow("PRIVACY"))
            addView(titleText("Your files stay encrypted", 17f))
            addView(smallText("PIN authentication and the existing Android Keystore-protected AES key remain in place."))
        }
        root.addView(privacy, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(13) })
        root.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, 0, 1f) })
        root.addView(bottomNav("settings"))
        addScreenFade(root)
    }

    private fun showTrash() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(BG)
            setPadding(dp(20), dp(18), dp(20), dp(12))
        }
        root.addView(screenHeader("RECENTLY DELETED", "Trash", "Restore items or permanently remove them."))
        val trashed = dir.listFiles()?.filter { it.name.endsWith(".trash") } ?: emptyList()
        if (trashed.isEmpty()) {
            val empty = card().apply {
                gravity = Gravity.CENTER
                addView(titleText("Trash is empty", 20f).apply { gravity = Gravity.CENTER })
                addView(smallText("Items you delete from your vault will appear here.", 13f).apply { gravity = Gravity.CENTER })
            }
            root.addView(empty, LinearLayout.LayoutParams(-1, 0, 1f))
        } else {
            root.addView(smallText("${trashed.size} items in Trash", 13f))
            trashed.forEach { item ->
                val entry = card().apply {
                    orientation = LinearLayout.VERTICAL
                    addView(titleText(item.name.removeSuffix(".trash"), 14f))
                    addView(smallText("Deleted item • ${item.length() / 1024} KB"))
                    addView(row(
                        pill("Restore", ACCENT) {
                            val restored = File(dir, item.name.removeSuffix(".trash"))
                            if (item.renameTo(restored)) {
                                File(thumbs, item.name).renameTo(File(thumbs, restored.name))
                                showTrash()
                            } else toast("Restore failed")
                        },
                        pill("Delete forever", Color.rgb(155, 52, 70)) {
                            AlertDialog.Builder(this@MainActivity).setMessage("Permanently delete this item?")
                                .setPositiveButton("Delete") { _, _ ->
                                    item.delete(); File(thumbs, item.name).delete(); showTrash()
                                }.setNegativeButton("Cancel", null).show()
                        }
                    ))
                }
                root.addView(entry, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(9) })
            }
            root.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, 0, 1f) })
            root.addView(pill("Empty trash permanently", Color.rgb(155, 52, 70)) {
                AlertDialog.Builder(this@MainActivity).setMessage("Permanently delete all items in Trash?")
                    .setPositiveButton("Delete all") { _, _ ->
                        trashed.forEach { it.delete(); File(thumbs, it.name).delete() }
                        showTrash()
                    }.setNegativeButton("Cancel", null).show()
            }, LinearLayout.LayoutParams(-1, dp(50)).apply { bottomMargin = dp(8) })
        }
        root.addView(bottomNav("trash"))
        addScreenFade(root)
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
        videoFullScreen = false
        val isVideo = file.extension.equals("mp4", true) || file.extension.equals("mkv", true) || file.extension.equals("webm", true) || file.extension.equals("3gp", true)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(pill("‹  Back", CARD) { exitViewer() }, LinearLayout.LayoutParams(-2, dp(44)))
            addView(TextView(this@MainActivity).apply {
                text = if (isVideo) "VIDEO PLAYER" else "PHOTO VIEWER"
                textSize = 10f; letterSpacing = .16f; gravity = Gravity.CENTER
                setTextColor(ACCENT)
            }, LinearLayout.LayoutParams(0, -1, 1f))
        }
        root.addView(header)
        val stage = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        var videoView: VideoView? = null
        var preparedPlayer: android.media.MediaPlayer? = null
        var photoView: ImageView? = null
        if (isVideo) {
            videoView = VideoView(this).apply {
                setVideoPath(temp.absolutePath)
                setOnPreparedListener { player ->
                    preparedPlayer = player
                    player.isLooping = false
                    // Explicitly request normal movie audio; do not inherit a muted/notification stream.
                    if (Build.VERSION.SDK_INT >= 21) {
                        player.setAudioAttributes(
                            android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
                                .build()
                        )
                    }
                    player.setVolume(1.0f, 1.0f)
                    if (Build.VERSION.SDK_INT >= 23) {
                        runCatching {
                            player.playbackParams = PlaybackParams().setSpeed(videoSpeed).setPitch(1.0f)
                        }.onFailure { runOnUiThread { toast("Playback speed unavailable for this video") } }
                    }
                    start()
                    applyVideoResize(this, stage, player.videoWidth, player.videoHeight)
                }
                setOnCompletionListener { toast("Playback finished") }
            }
            stage.addView(videoView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            val controller = MediaController(this)
            controller.setAnchorView(videoView)
            videoView.setMediaController(controller)
        } else {
            val image = object : ImageView(this) {
                private val matrixValues = FloatArray(9)
                private var lastX = 0f
                private var lastY = 0f
                private var dragging = false
                private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    override fun onScale(detector: ScaleGestureDetector): Boolean {
                        val values = FloatArray(9)
                        imageMatrix.getValues(values)
                        val current = values[Matrix.MSCALE_X]
                        val factor = detector.scaleFactor.coerceIn(0.75f, 1.25f)
                        val target = (current * factor).coerceIn(1f, 6f)
                        imageMatrix.postScale(target / current, target / current, detector.focusX, detector.focusY)
                        return true
                    }
                })
                init { scaleType = ImageView.ScaleType.MATRIX }
                override fun onTouchEvent(event: MotionEvent): Boolean {
                    scaleDetector.onTouchEvent(event)
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> { lastX = event.x; lastY = event.y; dragging = true }
                        MotionEvent.ACTION_MOVE -> if (dragging && !scaleDetector.isInProgress && event.pointerCount == 1) {
                            imageMatrix.postTranslate(event.x - lastX, event.y - lastY)
                            lastX = event.x; lastY = event.y
                            invalidate()
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
                    }
                    return true
                }
            }
            photoView = image
            runCatching {
                val bitmap = if (Build.VERSION.SDK_INT >= 28) {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(temp)) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        decoder.setTargetSampleSize(maxOf(1, maxOf(info.size.width, info.size.height) / 4096))
                    }
                } else BitmapFactory.decodeFile(temp.absolutePath)
                image.setImageBitmap(bitmap)
                image.post {
                    val drawable = image.drawable ?: return@post
                    val fit = Matrix()
                    val scale = minOf(image.width.toFloat() / drawable.intrinsicWidth, image.height.toFloat() / drawable.intrinsicHeight)
                    val dx = (image.width - drawable.intrinsicWidth * scale) / 2f
                    val dy = (image.height - drawable.intrinsicHeight * scale) / 2f
                    fit.setScale(scale, scale)
                    fit.postTranslate(dx, dy)
                    image.imageMatrix = fit
                }
            }.onFailure { toast("Could not decode image") }
            stage.addView(image, FrameLayout.LayoutParams(-1, -1))
        }
        root.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8); bottomMargin = dp(8) })

        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (isVideo) {
            controls.addView(smallText("PLAYBACK SPEED", 10f))
            controls.addView(row(
                pill("0.5×", if (videoSpeed == .5f) ACCENT else CARD) { setVideoSpeed(.5f, preparedPlayer) },
                pill("1×", if (videoSpeed == 1f) ACCENT else CARD) { setVideoSpeed(1f, preparedPlayer) },
                pill("1.25×", if (videoSpeed == 1.25f) ACCENT else CARD) { setVideoSpeed(1.25f, preparedPlayer) },
                pill("1.5×", if (videoSpeed == 1.5f) ACCENT else CARD) { setVideoSpeed(1.5f, preparedPlayer) },
                pill("2×", if (videoSpeed == 2f) ACCENT else CARD) { setVideoSpeed(2f, preparedPlayer) }
            ))
            controls.addView(smallText("SCREEN SIZE", 10f))
            controls.addView(row(
                pill("Fit", if (videoResizeMode == "fit") ACCENT else CARD) { videoResizeMode = "fit"; videoView?.let { v -> preparedPlayer?.let { applyVideoResize(v, stage, it.videoWidth, it.videoHeight) } } },
                pill("Fill", if (videoResizeMode == "fill") ACCENT else CARD) { videoResizeMode = "fill"; videoView?.let { v -> preparedPlayer?.let { applyVideoResize(v, stage, it.videoWidth, it.videoHeight) } } },
                pill("Stretch", if (videoResizeMode == "stretch") ACCENT else CARD) { videoResizeMode = "stretch"; videoView?.let { v -> preparedPlayer?.let { applyVideoResize(v, stage, it.videoWidth, it.videoHeight) } } },
                pill(if (videoFullScreen) "Exit full" else "Full screen", CARD_ALT) {
                    videoFullScreen = !videoFullScreen
                    header.visibility = if (videoFullScreen) View.GONE else View.VISIBLE
                    controls.visibility = if (videoFullScreen) View.GONE else View.VISIBLE
                    root.setPadding(if (videoFullScreen) 0 else dp(14), if (videoFullScreen) 0 else dp(10), if (videoFullScreen) 0 else dp(14), if (videoFullScreen) 0 else dp(10))
                    window.decorView.systemUiVisibility = if (videoFullScreen) (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY) else View.SYSTEM_UI_FLAG_VISIBLE
                    stage.post { preparedPlayer?.let { player -> videoView?.let { applyVideoResize(it, stage, player.videoWidth, player.videoHeight) } } }
                }
            ))
        } else {
            controls.addView(smallText("Pinch to zoom • Drag to move • Double-tap not required", 12f))
            controls.addView(pill("Reset zoom", CARD_ALT) {
                photoView?.let { image ->
                    val d = image.drawable
                    if (d != null) {
                        val m = Matrix()
                        val scale = minOf(image.width.toFloat() / d.intrinsicWidth, image.height.toFloat() / d.intrinsicHeight)
                        m.setScale(scale, scale)
                        m.postTranslate((image.width - d.intrinsicWidth * scale) / 2f, (image.height - d.intrinsicHeight * scale) / 2f)
                        image.imageMatrix = m
                    }
                }
            })
        }
        root.addView(controls)
        root.addView(titleText(file.name, 13f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
        root.addView(row(
            pill("Export", ACCENT) { exporting = file; picking = true; saver.launch(file.name) },
            pill("Move to Trash", Color.rgb(155, 52, 70)) {
                AlertDialog.Builder(this@MainActivity).setMessage("Move this item to Trash?")
                    .setPositiveButton("Move to Trash") { _, _ ->
                        val moved = file.renameTo(File(dir, file.name + ".trash"))
                        if (moved) File(thumbs, file.name).renameTo(File(thumbs, file.name + ".trash"))
                        else toast("Could not move item to Trash")
                        exitViewer()
                    }.setNegativeButton("Cancel", null).show()
            }
        ))
        addScreenFade(root)
    }

    private fun setVideoSpeed(speed: Float, player: android.media.MediaPlayer?) {
        if (Build.VERSION.SDK_INT < 23) {
            toast("Playback speed requires Android 6.0 or newer")
            return
        }
        if (player == null) {
            videoSpeed = speed
            toast("Speed selected — it will apply when playback is ready")
            return
        }
        runCatching {
            // Keep pitch natural while changing playback rate.
            player.playbackParams = player.playbackParams.setSpeed(speed).setPitch(1.0f)
            videoSpeed = speed
            toast("Playback speed: ${speed}×")
        }.onFailure {
            toast("This video or device does not support playback speed")
        }
    }

    private fun applyVideoResize(video: VideoView, stage: FrameLayout, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || stage.width <= 0 || stage.height <= 0) return
        val videoRatio = width.toFloat() / height
        val stageRatio = stage.width.toFloat() / stage.height
        video.scaleX = 1f
        video.scaleY = 1f
        when (videoResizeMode) {
            "stretch" -> {
                video.scaleX = stageRatio / videoRatio
                video.scaleY = 1f
            }
            "fill" -> {
                val scale = maxOf(stage.width.toFloat() / width, stage.height.toFloat() / height) /
                    minOf(stage.width.toFloat() / width, stage.height.toFloat() / height)
                video.scaleX = scale
                video.scaleY = scale
            }
            else -> Unit // VideoView's native aspect-ratio measurement provides Fit mode.
        }
    }

    private fun exitViewer() {
        videoFullScreen = false
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        viewing = false
        clearTemps()
        showGrid()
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


    private fun decryptTo(file: File, target: OutputStream) = file.inputStream().use { input ->
        val iv = ByteArray(16).also { DataInputStream(input).readFully(it) }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply { init(Cipher.DECRYPT_MODE, dataKey, IvParameterSpec(iv)) }
        CipherInputStream(input, cipher).use { decrypted -> decrypted.copyTo(target, 65536) }
    }
}
