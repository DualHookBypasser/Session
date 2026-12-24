package com.example.vault

import android.Manifest
import android.app.AlertDialog
import android.content.ContentUris
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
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
import androidx.activity.ComponentActivity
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

private val BG = Color.rgb(14, 17, 23)
private val CARD = Color.rgb(30, 36, 48)
private val ACCENT = Color.rgb(79, 140, 255)

class MainActivity : ComponentActivity() {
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
            override fun handleOnBackPressed() { if (viewing) showGrid() else finish() }
        })
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else permission.launch(Manifest.permission.CAMERA)
        showLock()
    }

    override fun onStop() {
        super.onStop()
        if (!picking) {
            unlocked = false
            viewing = false
            clearTemps()
            showLock()
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun clearTemps() { cacheDir.listFiles()?.filter { it.name.startsWith("view_") }?.forEach { it.delete() } }

    private fun page() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(BG)
        setPadding(dp(16), dp(20), dp(16), dp(16))
    }

    private fun label(s: String, size: Float) = TextView(this).apply {
        text = s; textSize = size; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        setPadding(0, dp(12), 0, dp(12))
    }

    private fun pill(s: String, color: Int, action: () -> Unit) = TextView(this).apply {
        text = s; textSize = 16f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = GradientDrawable().apply { setColor(color); cornerRadius = dp(28).toFloat() }
        setOnClickListener { action() }
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        views.forEach { addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }) }
    }

    private fun showLock() {
        pin = ""
        val setup = !prefs.contains("hash")
        val title = if (!setup) "Enter PIN" else if (firstPin.isEmpty()) "Create a 6-digit PIN" else "Repeat your PIN"
        val dots = label("○ ○ ○ ○ ○ ○", 28f)
        fun refresh() { dots.text = (0 until 6).joinToString(" ") { if (it < pin.length) "●" else "○" } }
        val root = page().apply { gravity = Gravity.CENTER }
        root.addView(label("🔒 Vault", 34f))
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
        setContentView(root)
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
        val files = dir.listFiles()?.filter { it.name.startsWith("LOG_") == showLog }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        val root = page()
        root.addView(label(if (showLog) "Access log" else "My Vault", 26f))
        root.addView(row(
            pill("Media", if (showLog) CARD else ACCENT) { showLog = false; showGrid() },
            pill("Access log", if (showLog) ACCENT else CARD) { showLog = true; showGrid() }))
        val grid = GridView(this).apply {
            numColumns = 3; horizontalSpacing = dp(6); verticalSpacing = dp(6)
            adapter = object : BaseAdapter() {
                override fun getCount() = files.size
                override fun getItem(i: Int) = files[i]
                override fun getItemId(i: Int) = i.toLong()
                override fun getView(i: Int, old: View?, parent: android.view.ViewGroup): View {
                    val file = files[i]
                    val image = ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        setBackgroundColor(CARD)
                    }
                    io.execute {
                        val bytes = ByteArrayOutputStream()
                        if (runCatching { decrypt(File(thumbs, file.name), bytes) }.isSuccess) {
                            val bitmap = BitmapFactory.decodeByteArray(bytes.toByteArray(), 0, bytes.size())
                            runOnUiThread { image.setImageBitmap(bitmap) }
                        }
                    }
                    val caption = if (showLog) file.nameWithoutExtension.substringAfterLast("_")
                        else if (file.extension == "mp4") "▶ Video" else ""
                    return FrameLayout(context).apply {
                        addView(image, FrameLayout.LayoutParams(-1, dp(110)))
                        addView(label(caption, 12f), FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
                    }
                }
            }
            setOnItemClickListener { _, _, i, _ -> open(files[i]) }
        }
        root.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(pill("＋ Move photos / videos in", ACCENT) {
            picking = true; picker.launch(arrayOf("image/*", "video/*"))
        })
        setContentView(root)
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
                AlertDialog.Builder(this).setMessage("Delete permanently?")
                    .setPositiveButton("Delete") { _, _ -> file.delete(); File(thumbs, file.name).delete(); showGrid() }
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
}
