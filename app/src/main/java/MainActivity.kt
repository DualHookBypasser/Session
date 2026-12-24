package com.example.vault

import android.Manifest
import android.app.AlertDialog
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.text.InputType
import android.util.Base64
import android.view.WindowManager
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import java.io.*
import java.security.KeyStore
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.*
import javax.crypto.*
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec

class MainActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("v", MODE_PRIVATE) }
    private val dir by lazy { File(filesDir, "vault").apply { mkdirs() } }
    private val camera = ImageCapture.Builder().build()
    private var cameraReady = false
    private var picking = false
    private var unlocked = false
    private var dialog: AlertDialog? = null
    private var exporting: File? = null

    private val permission = registerForActivityResult(RequestPermission()) { if (it) startCamera() }

    private val picker = registerForActivityResult(OpenMultipleDocuments()) { uris ->
        picking = false
        Thread {
            uris.forEach { uri ->
                val ext = if (contentResolver.getType(uri)?.startsWith("video") == true) "mp4" else "jpg"
                try { contentResolver.openInputStream(uri)!!.use { encrypt(it, "${UUID.randomUUID()}.$ext") } }
                catch (e: Exception) { runOnUiThread { toast("Import failed") } }
            }
            runOnUiThread { if (unlocked) showVault() }
        }.start()
    }

    private val saver = registerForActivityResult(CreateDocument("*/*")) { uri: Uri? ->
        picking = false
        val file = exporting
        if (uri != null && file != null) Thread {
            contentResolver.openOutputStream(uri)!!.use { out -> decrypt(file, out) }
            runOnUiThread { toast("Exported") }
        }.start()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        permission.launch(Manifest.permission.CAMERA)
        showLock()
    }

    override fun onStop() {
        super.onStop()
        if (!picking) { dialog?.dismiss(); unlocked = false; showLock() }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(48, 120, 48, 48)
    }

    private fun LinearLayout.button(label: String, action: () -> Unit) =
        addView(Button(context).apply { text = label; setOnClickListener { action() } })

    private fun hash(pin: String, salt: ByteArray) = Base64.encodeToString(
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(pin.toCharArray(), salt, 120_000, 256)).encoded, Base64.NO_WRAP)

    private fun showLock() {
        val saved = prefs.getString("hash", null)
        val input = EditText(this).apply {
            hint = if (saved == null) "Create a 6-digit PIN" else "Enter PIN"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        setContentView(column().apply {
            addView(input)
            button(if (saved == null) "Save PIN" else "Unlock") {
                val pin = input.text.toString()
                input.text.clear()
                val wait = (prefs.getLong("until", 0) - System.currentTimeMillis()) / 1000
                if (saved == null) {
                    if (pin.length != 6) return@button toast("Use 6 digits")
                    val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
                    prefs.edit().putString("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
                        .putString("hash", hash(pin, salt)).apply()
                    showLock()
                } else if (wait > 0) {
                    snap("LOCKED"); toast("Wait ${wait}s")
                } else if (hash(pin, Base64.decode(prefs.getString("salt", ""), Base64.NO_WRAP)) == saved) {
                    snap("OK"); prefs.edit().putInt("fails", 0).apply(); unlocked = true; showVault()
                } else {
                    snap("FAILED")
                    val fails = prefs.getInt("fails", 0) + 1
                    prefs.edit().putInt("fails", fails)
                        .putLong("until", if (fails % 5 == 0) System.currentTimeMillis() + 30_000 else 0).apply()
                    toast("Wrong PIN")
                }
            }
        })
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
        val time = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS", Locale.US).format(Date())
        camera.takePicture(ImageCapture.OutputFileOptions.Builder(temp).build(), mainExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(r: ImageCapture.OutputFileResults) {
                    temp.inputStream().use { encrypt(it, "LOG_${time}_$result.jpg") }
                    temp.delete()
                    if (unlocked) showVault()
                }
                override fun onError(e: ImageCaptureException) { temp.delete() }
            })
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("vault", null) as SecretKey?)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("vault", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("CBC").setEncryptionPaddings("PKCS7Padding").build())
            generateKey()
        }
    }

    private fun encrypt(source: InputStream, name: String) {
        val cipher = Cipher.getInstance("AES/CBC/PKCS7Padding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        File(dir, name).outputStream().use { out ->
            out.write(cipher.iv)
            CipherOutputStream(out, cipher).use { source.copyTo(it) }
        }
    }

    private fun decrypt(file: File, out: OutputStream) = file.inputStream().use { input ->
        val iv = ByteArray(16).also { DataInputStream(input).readFully(it) }
        val cipher = Cipher.getInstance("AES/CBC/PKCS7Padding").apply { init(Cipher.DECRYPT_MODE, key(), IvParameterSpec(iv)) }
        CipherInputStream(input, cipher).copyTo(out)
    }

    private fun showVault() {
        val list = column()
        list.button("Add photos / videos") { picking = true; picker.launch(arrayOf("image/*", "video/*")) }
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { file ->
            list.button(file.name) { open(file) }
        }
        setContentView(ScrollView(this).apply { addView(list) })
    }

    private fun open(file: File) {
        val temp = File(cacheDir, "view_${file.name}")
        temp.outputStream().use { decrypt(file, it) }
        val view = if (file.extension == "mp4") VideoView(this).apply {
            setVideoPath(temp.path); setOnPreparedListener { start() }
        } else ImageView(this).apply {
            adjustViewBounds = true
            setImageBitmap(BitmapFactory.decodeFile(temp.path, BitmapFactory.Options().apply { inSampleSize = 2 }))
        }
        dialog = AlertDialog.Builder(this).setView(view)
            .setPositiveButton("Close", null)
            .setNeutralButton("Export") { _, _ -> exporting = file; picking = true; saver.launch(file.name) }
            .setNegativeButton("Delete") { _, _ -> file.delete(); showVault() }
            .setOnDismissListener { temp.delete() }.show()
    }
}
