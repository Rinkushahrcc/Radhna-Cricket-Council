package com.rcc.cricketcouncil

import androidx.activity.ComponentActivity
import android.app.AlertDialog
import android.os.Bundle
import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.graphics.BitmapFactory
import android.util.Base64
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.*
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessaging
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : ComponentActivity() {
    private lateinit var qrScanLauncher: androidx.activity.result.ActivityResultLauncher<com.journeyapps.barcodescanner.ScanOptions>
    private lateinit var root: LinearLayout
    private lateinit var auth: FirebaseAuth
    private val cloudDb by lazy { FirebaseFirestore.getInstance() }
    private var verificationId: String? = null
    private val otpExecutor = Executors.newSingleThreadExecutor()
    private val otpApiBaseUrl: String get() = BuildConfig.RCC_OTP_API_URL.trimEnd('/')
    private var pendingPhoneNumber: String = ""
    private var linkPhoneToCurrentAccount: Boolean = false
    private var otpRequestInProgress: Boolean = false
    private var lastOtpRequestAt: Long = 0L
    private var profilePhotoView: ImageView? = null
    private val profilePhotoRequestCode = 7401
    private val chatPhotoRequestCode = 7402
    private var activeChatId: String = ""
    private var activeChatOtherUid: String = ""
    private var activeInviteListener: com.google.firebase.firestore.ListenerRegistration? = null
    private val playerPrefs by lazy { getSharedPreferences("rcc_players", MODE_PRIVATE) }
    private val settingsPrefs by lazy { getSharedPreferences("rcc_settings", MODE_PRIVATE) }
    private fun isHindi(): Boolean = settingsPrefs.getString("language", "en") == "hi"
    private fun label(english: String, hindi: String): String = if (isHindi()) hindi else english
    private val playerNames = mutableSetOf<String>()

    private fun loadPlayers() {
        playerNames.clear()
        playerNames.addAll(playerPrefs.getStringSet("names", emptySet()) ?: emptySet())
    }

    private fun savePlayers() {
        playerPrefs.edit().putStringSet("names", playerNames.toSet()).apply()
    }

    private data class BallEvent(
        val label: String, val runs: Int, val wickets: Int, val legalBalls: Int,
        val batterName: String = "", val bowlerName: String = "",
        val batterRuns: Int = 0, val facedBall: Boolean = false,
        val bowlerRuns: Int = 0, val bowlerWickets: Int = 0,
        val swappedStrike: Boolean = false
    )

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        qrScanLauncher = registerForActivityResult(com.journeyapps.barcodescanner.ScanContract()) { result ->
            val contents = result.contents
            if (contents.isNullOrBlank()) toast("QR scan cancelled") else confirmMatchInvite(contents)
        }
        auth = FirebaseAuth.getInstance()
        loadPlayers()
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7403)
        }
        if (auth.currentUser != null) {
            syncPublicProfile()
            registerPushToken()
            showDashboard()
        } else showLogin()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if ((requestCode == profilePhotoRequestCode || requestCode == chatPhotoRequestCode) && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            if (requestCode == profilePhotoRequestCode) uploadProfilePhoto(uri)
            else uploadChatPhoto(uri)
        }
    }

    private fun registerPushToken() {
        val user = auth.currentUser ?: return
        FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
            cloudDb.collection("users").document(user.uid)
                .collection("deviceTokens").document(token)
                .set(mapOf("token" to token,
                    "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()))
        }
    }

    private fun syncPublicProfile() {
        val user = auth.currentUser ?: return
        cloudDb.collection("users").document(user.uid).get().addOnSuccessListener { profile ->
            val name = user.displayName?.takeIf { it.isNotBlank() }
                ?: user.email?.substringBefore("@")
                ?: "RCC Player"
            cloudDb.collection("publicProfiles").document(user.uid).set(
                mapOf("uid" to user.uid, "displayName" to name,
                    "photoKey" to profile.getString("photoKey").orEmpty(),
                    "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()),
                SetOptions.merge()
            )
        }
    }

    private fun uploadMediaToWorker(uri: Uri, kind: String, chatId: String = "", onSuccess: (String) -> Unit) {
        val user = auth.currentUser ?: return showLogin()
        if (otpApiBaseUrl.isBlank()) { toast("Photo service is not configured yet. Please try after setup."); return }
        otpExecutor.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("Could not read selected image")
                if (bytes.size > 5 * 1024 * 1024) throw IllegalStateException("Image must be under 5 MB")
                val mime = contentResolver.getType(uri) ?: "image/jpeg"
                if (!mime.startsWith("image/")) throw IllegalStateException("Please choose an image")
                val token = com.google.android.gms.tasks.Tasks.await(user.getIdToken(false)).token
                    ?: throw IllegalStateException("Login session expired")
                val payload = JSONObject()
                    .put("kind", kind)
                    .put("mimeType", mime)
                    .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                if (chatId.isNotBlank()) payload.put("chatId", chatId)
                val conn = (URL("$otpApiBaseUrl/media/upload").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = 20000; readTimeout = 30000; doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer $token")
                }
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = stream.bufferedReader().use { it.readText() }
                conn.disconnect()
                if (status !in 200..299) throw IllegalStateException(runCatching {
                    JSONObject(body).optString("error", "Media upload failed")
                }.getOrDefault("Media upload failed"))
                val key = JSONObject(body).getString("key")
                runOnUiThread { onSuccess(key) }
            } catch (e: Exception) {
                runOnUiThread { toast("Photo upload failed: ${e.localizedMessage ?: "Please try again"}") }
            }
        }
    }

    private fun deleteMedia(key: String, onComplete: () -> Unit) {
        val user = auth.currentUser ?: return showLogin()
        otpExecutor.execute {
            try {
                val token = com.google.android.gms.tasks.Tasks.await(user.getIdToken(false)).token
                    ?: throw IllegalStateException("Login session expired")
                val conn = (URL("$otpApiBaseUrl/media/delete").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = 15000; readTimeout = 20000; doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer $token")
                }
                conn.outputStream.use {
                    it.write(JSONObject().put("key", key).toString().toByteArray(Charsets.UTF_8))
                }
                val status = conn.responseCode
                if (status !in 200..299) throw IllegalStateException("Could not delete stored image")
                conn.inputStream.close()
                conn.disconnect()
                runOnUiThread { onComplete() }
            } catch (e: Exception) {
                runOnUiThread { toast("Photo delete failed: ${e.localizedMessage ?: "Please try again"}") }
            }
        }
    }

    private fun downloadMedia(key: String, target: ImageView) {
        val user = auth.currentUser ?: return
        otpExecutor.execute {
            try {
                val token = com.google.android.gms.tasks.Tasks.await(user.getIdToken(false)).token
                    ?: throw IllegalStateException("Login session expired")
                val encodedKey = java.net.URLEncoder.encode(key, "UTF-8")
                val conn = (URL("$otpApiBaseUrl/media/get?key=$encodedKey").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"; connectTimeout = 15000; readTimeout = 20000
                    setRequestProperty("Authorization", "Bearer $token")
                }
                if (conn.responseCode !in 200..299) throw IllegalStateException("Could not load image")
                val bytes = conn.inputStream.use { it.readBytes() }
                conn.disconnect()
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                runOnUiThread { if (bitmap != null) target.setImageBitmap(bitmap) }
            } catch (e: Exception) {
                android.util.Log.w("RCC_MEDIA", "Image download failed", e)
            }
        }
    }

    private fun uploadProfilePhoto(uri: Uri) {
        val user = auth.currentUser ?: return showLogin()
        toast("Uploading profile photo...")
        cloudDb.collection("users").document(user.uid).get().addOnSuccessListener { profile ->
            val oldKey = profile.getString("photoKey").orEmpty()
            uploadMediaToWorker(uri, "profile") { key ->
                cloudDb.collection("users").document(user.uid)
                    .set(mapOf("photoKey" to key,
                        "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()), SetOptions.merge())
                    .addOnSuccessListener {
                        if (oldKey.isNotBlank() && oldKey != key) deleteMedia(oldKey) {}
                        syncPublicProfile()
                        toast("Profile photo updated")
                        showMyAccount()
                    }
                    .addOnFailureListener { e -> toast("Could not save profile photo: ${e.localizedMessage}") }
            }
        }.addOnFailureListener { e -> toast("Could not read current profile: ${e.localizedMessage}") }
    }

    private fun loadProfilePhoto(key: String, target: ImageView) {
        if (key.isNotBlank()) downloadMedia(key, target)
    }

    private fun newScreen(titleText: String): LinearLayout {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            setBackgroundColor(Color.rgb(242, 246, 248))
        }
        layout.addView(TextView(this).apply {
            text = titleText
            textSize = 23f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(230, 190, 87))
            setPadding(dp(10), dp(18), dp(10), dp(18))
            setBackgroundColor(Color.rgb(12, 31, 56))
        })
        return layout
    }

    private fun addButton(parent: LinearLayout, label: String, action: () -> Unit) {
        parent.addView(Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.rgb(255, 255, 255))
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(22, 112, 82))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { action() }
        })
    }

    private fun showExtraRunsDialog(title: String, onSelected: (Int) -> Unit) {
        val options = (0..6).map { "$it additional runs" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(options) { _, which -> onSelected(which) }
            .setNegativeButton("Cancel", null)
            .show()
    }
    private fun showLogin() {
        linkPhoneToCurrentAccount = false
        root = newScreen("RADHNA CRICKET COUNCIL")
        root.addView(TextView(this).apply { text = "LOGIN WITH MOBILE OTP"; textSize = 17f; setTextColor(Color.DKGRAY) })
        val phoneInput = EditText(this).apply { hint = "Mobile number with country code, e.g. +919876543210"; inputType = 3; isSingleLine = true }
        val otpInput = EditText(this).apply { hint = "6-digit OTP"; inputType = 2; isSingleLine = true }
        root.addView(phoneInput)
        addButton(root, "SEND OTP") {
            val phone = phoneInput.text.toString().trim().replace(" ", "")
            if (!phone.matches(Regex("\\+91[6-9][0-9]{9}"))) toast("Enter a valid 10-digit Indian mobile number with +91")
            else { pendingPhoneNumber = phone; requestPhoneOtp(phone) }
        }
        root.addView(otpInput)
        addButton(root, "VERIFY OTP & LOGIN") {
            val id = verificationId
            val code = otpInput.text.toString().trim()
            if (id == null) toast("First tap SEND OTP")
            else if (code.length != 6) toast("Enter the 6-digit OTP")
            else verifyMiniMothOtp(pendingPhoneNumber, code)
        }

        root.addView(TextView(this).apply {
            text = "OR LOGIN WITH EMAIL"
            textSize = 17f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(18), 0, dp(6))
        })
        val emailInput = EditText(this).apply { hint = "Email address"; inputType = android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS or android.text.InputType.TYPE_CLASS_TEXT; isSingleLine = true }
        val passwordInput = EditText(this).apply { hint = "Password (minimum 6 characters)"; inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD; isSingleLine = true }
        root.addView(emailInput)
        root.addView(passwordInput)
        addButton(root, "LOGIN WITH EMAIL") {
            val email = emailInput.text.toString().trim()
            val password = passwordInput.text.toString()
            if (!android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches() || password.isBlank()) {
                toast("Enter a valid email and password")
            } else {
                auth.signInWithEmailAndPassword(email, password).addOnCompleteListener(this) { task ->
                    if (!task.isSuccessful) {
                        toast("Email login failed: ${task.exception?.localizedMessage ?: "Please check details"}")
                    } else {
                        val user = auth.currentUser
                        if (user?.isEmailVerified == true) saveUserProfileAndOpenDashboard()
                        else {
                            user?.sendEmailVerification()
                            toast("Please verify your email. Verification link sent.")
                            showEmailVerificationScreen()
                        }
                    }
                }
            }
        }
        addButton(root, "CREATE EMAIL ACCOUNT") {
            val email = emailInput.text.toString().trim()
            val password = passwordInput.text.toString()
            if (!android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches()) toast("Enter a valid email")
            else if (password.length < 6) toast("Password must be at least 6 characters")
            else auth.createUserWithEmailAndPassword(email, password).addOnCompleteListener(this) { task ->
                if (!task.isSuccessful) toast("Registration failed: ${task.exception?.localizedMessage ?: "Please try again"}")
                else {
                    auth.currentUser?.sendEmailVerification()?.addOnCompleteListener {
                        toast("Account created. Verify your email using the link sent.")
                        showEmailVerificationScreen()
                    }
                }
            }
        }
        addButton(root, "FORGOT PASSWORD") {
            val email = emailInput.text.toString().trim()
            if (!android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches()) toast("Enter your email address first")
            else auth.sendPasswordResetEmail(email).addOnCompleteListener { task ->
                toast(if (task.isSuccessful) "Password reset link sent to your email" else "Reset failed: ${task.exception?.localizedMessage}")
            }
        }
        setContentView(root)
    }

    private fun showEmailVerificationScreen() {
        root = newScreen("VERIFY YOUR EMAIL")
        root.addView(TextView(this).apply {
            text = "Open the verification email, tap its link, then return here and continue."
            textSize = 16f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(16), 0, dp(16))
        })
        addButton(root, "I HAVE VERIFIED MY EMAIL - CONTINUE") {
            val user = auth.currentUser
            if (user == null) showLogin()
            else user.reload().addOnCompleteListener {
                if (auth.currentUser?.isEmailVerified == true) saveUserProfileAndOpenDashboard()
                else toast("Email is not verified yet. Open the email link first.")
            }
        }
        addButton(root, "BACK TO LOGIN") { auth.signOut(); showLogin() }
        setContentView(root)
    }

    private fun saveUserProfileAndOpenDashboard() {
        val user = auth.currentUser ?: return showLogin()
        val verifiedPhone = pendingPhoneNumber.ifBlank { user.phoneNumber ?: "" }
        val profile = hashMapOf<String, Any>(
            "uid" to user.uid,
            "email" to (user.email ?: ""),
            "emailVerified" to user.isEmailVerified,
            "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
        )
        // Do not overwrite an already-linked MiniMoth phone with an empty Firebase Auth phone field.
        if (verifiedPhone.isNotBlank()) profile["phoneNumber"] = verifiedPhone
        cloudDb.collection("users").document(user.uid).set(profile, SetOptions.merge())
            .addOnSuccessListener {
                pendingPhoneNumber = ""
                syncPublicProfile()
                registerPushToken()
                toast("RCC login successful")
                showDashboard()
            }
            .addOnFailureListener { e -> toast("Profile save failed: ${e.localizedMessage}") }
    }

    private fun requestPhoneOtp(phone: String) {
        if (otpApiBaseUrl.isBlank()) { toast("Mobile OTP service is not connected yet. Server setup is required."); return }
        synchronized(this) {
            val now = System.currentTimeMillis()
            if (otpRequestInProgress) { toast("OTP request is already in progress."); return }
            if (now - lastOtpRequestAt < 30_000L) { toast("Please wait 30 seconds before requesting another OTP."); return }
            otpRequestInProgress = true
            lastOtpRequestAt = now
        }
        otpExecutor.execute {
            try {
                val conn = (URL("$otpApiBaseUrl/auth/send").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = 15000; readTimeout = 15000; doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(JSONObject().put("phone", phone).toString().toByteArray(Charsets.UTF_8)) }
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = stream.bufferedReader().use { it.readText() }; conn.disconnect()
                runOnUiThread {
                    otpRequestInProgress = false
                    if (status in 200..299) { verificationId = "MINIMOTH"; toast("OTP sent by SMS. Check your messages.") }
                    else { verificationId = null; toast("OTP send failed: ${runCatching { JSONObject(body).optString("error") }.getOrDefault("Please try again")}") }
                }
            } catch (e: Exception) { runOnUiThread { otpRequestInProgress = false; verificationId = null; toast("OTP service unavailable. Check internet and try again after 30 seconds.") }; android.util.Log.e("RCC_OTP", "send failed", e) }
        }
    }

    private fun verifyMiniMothOtp(phone: String, code: String) {
        if (otpApiBaseUrl.isBlank()) { toast("OTP backend is not configured yet."); return }
        otpExecutor.execute {
            try {
                val payload = JSONObject().put("phone", phone).put("code", code)
                val current = auth.currentUser
                if (linkPhoneToCurrentAccount && current != null) {
                    val token = com.google.android.gms.tasks.Tasks.await(current.getIdToken(false)).token
                    if (token.isNullOrBlank()) throw IllegalStateException("Existing account session unavailable")
                    payload.put("firebaseIdToken", token)
                }
                val conn = (URL("$otpApiBaseUrl/auth/verify").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = 20000; readTimeout = 20000; doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = stream.bufferedReader().use { it.readText() }; conn.disconnect()
                val result = JSONObject(body)
                if (status !in 200..299) {
                    val error = result.optString("error", "OTP_VERIFY_FAILED")
                    runOnUiThread { toast("OTP verification failed: $error") }
                    return@execute
                }
                val customToken = result.getString("customToken")
                runOnUiThread {
                    auth.signInWithCustomToken(customToken).addOnCompleteListener(this) { task ->
                        linkPhoneToCurrentAccount = false; verificationId = null
                        if (!task.isSuccessful) { toast("Secure login failed. Please try again."); android.util.Log.e("RCC_OTP", "custom token login failed", task.exception) }
                        else saveUserProfileAndOpenDashboard()
                    }
                }
            } catch (e: Exception) { runOnUiThread { toast("OTP verification service error. Please try again.") }; android.util.Log.e("RCC_OTP", "verify failed", e) }
        }
    }
    private fun showChatContacts() {
        val user = auth.currentUser ?: return showLogin()
        root = newScreen("RCC PLAYER CHAT")
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(TextView(this).apply {
            text = "Chat with registered RCC players. Text and photos only."
            textSize = 14f
            setTextColor(Color.DKGRAY)
        })
        root.addView(list)
        addButton(root, "BACK TO DASHBOARD") { showDashboard() }
        setContentView(root)
        cloudDb.collection("publicProfiles").get()
            .addOnSuccessListener { snapshot ->
                list.removeAllViews()
                snapshot.documents.filter { it.id != user.uid }.forEach { profile ->
                    val otherUid = profile.id
                    val name = profile.getString("displayName") ?: "RCC Player"
                    addButton(list, name) { openChat(otherUid, name) }
                }
                if (list.childCount == 0) list.addView(TextView(this).apply {
                    text = "No other registered RCC players yet."
                    setTextColor(Color.DKGRAY)
                })
            }
            .addOnFailureListener { e -> toast("Could not load RCC players: ${e.localizedMessage}") }
    }

    private fun openChat(otherUid: String, otherName: String) {
        val user = auth.currentUser ?: return showLogin()
        val ids = listOf(user.uid, otherUid).sorted()
        val chatId = ids.joinToString("_")
        activeChatId = chatId
        activeChatOtherUid = otherUid
        val thread = cloudDb.collection("chats").document(chatId)
        thread.set(mapOf("participants" to ids, "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()), SetOptions.merge())
        root = newScreen("CHAT: $otherName")
        val messageList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val messageScroll = ScrollView(this).apply { addView(messageList) }
        messageList.addView(TextView(this).apply {
            text = "Loading messages..."
            textSize = 14f
            setTextColor(Color.DKGRAY)
        })
        root.addView(messageScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val input = EditText(this).apply { hint = "Write a message"; minLines = 1; maxLines = 4 }
        root.addView(input)
        addButton(root, "SEND TEXT") {
            val body = input.text.toString().trim()
            if (body.isBlank()) toast("Write a message first")
            else sendChatMessage(chatId, otherUid, body, "")
            input.setText("")
        }
        addButton(root, "SEND PHOTO") {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            startActivityForResult(intent, chatPhotoRequestCode)
        }
        addButton(root, "BLOCK PLAYER") {
            AlertDialog.Builder(this).setMessage("Block $otherName? They will not be able to start a chat with you.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Block") { _, _ ->
                    cloudDb.collection("users").document(user.uid).collection("blocked").document(otherUid)
                        .set(mapOf("blockedUid" to otherUid, "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()))
                        .addOnSuccessListener { toast("Player blocked"); showChatContacts() }
                        .addOnFailureListener { e -> toast("Block failed: ${e.localizedMessage}") }
                }.show()
        }
        addButton(root, "REPORT PLAYER") {
            val reason = EditText(this).apply { hint = "Reason for report" }
            AlertDialog.Builder(this).setTitle("Report $otherName").setView(reason)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Submit") { _, _ ->
                    val text = reason.text.toString().trim()
                    if (text.isBlank()) toast("Enter a reason")
                    else cloudDb.collection("reports").add(mapOf(
                        "reporterUid" to user.uid, "reportedUid" to otherUid,
                        "reason" to text, "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp(),
                        "status" to "OPEN"
                    )).addOnSuccessListener { toast("Report submitted") }
                        .addOnFailureListener { e -> toast("Report failed: ${e.localizedMessage}") }
                }.show()
        }
        addButton(root, "BACK TO PLAYERS") { showChatContacts() }
        setContentView(root)
        thread.collection("messages").orderBy("createdAt").limitToLast(100)
            .addSnapshotListener(this) { snapshot, error ->
                if (error != null) {
                    messageList.removeAllViews()
                    messageList.addView(TextView(this).apply { text = "Could not load messages"; setTextColor(Color.RED) })
                    return@addSnapshotListener
                }
                messageList.removeAllViews()
                val docs = snapshot?.documents.orEmpty()
                if (docs.isEmpty()) messageList.addView(TextView(this).apply {
                    text = "No messages yet. Say hello!"
                    setTextColor(Color.DKGRAY)
                })
                docs.forEach { doc ->
                    val sender = if (doc.getString("senderUid") == user.uid) "You" else otherName
                    val text = doc.getString("text").orEmpty()
                    val photo = doc.getString("photoKey").orEmpty()
                    messageList.addView(TextView(this).apply {
                        this.text = "$sender: $text"
                        textSize = 14f
                        setTextColor(Color.DKGRAY)
                        setPadding(dp(4), dp(8), dp(4), dp(4))
                    })
                    if (photo.isNotBlank()) {
                        val image = ImageView(this).apply {
                            layoutParams = LinearLayout.LayoutParams(dp(180), dp(180))
                            scaleType = ImageView.ScaleType.CENTER_CROP
                        }
                        messageList.addView(image)
                        downloadMedia(photo, image)
                    }
                }
                messageScroll.post { messageScroll.fullScroll(View.FOCUS_DOWN) }
            }
    }

    private fun verifyOfficialMatch(matchId: String, inviteId: String, callback: (Boolean, String) -> Unit) {
        val user = auth.currentUser ?: return callback(false, "Login expired")
        otpExecutor.execute {
            try {
                val token = com.google.android.gms.tasks.Tasks.await(user.getIdToken(true)).token
                    ?: throw IllegalStateException("Login session expired")
                val conn = (URL("$otpApiBaseUrl/match/verify").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = 15000; readTimeout = 25000; doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer $token")
                }
                conn.outputStream.use {
                    it.write(JSONObject().put("matchId", matchId).put("inviteId", inviteId)
                        .toString().toByteArray(Charsets.UTF_8))
                }
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = stream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val message = runCatching { JSONObject(body).optString("error", "Verification failed") }
                    .getOrDefault("Verification failed")
                runOnUiThread { callback(status in 200..299, message) }
            } catch (e: Exception) {
                runOnUiThread { callback(false, e.localizedMessage ?: "Verification service unavailable") }
            }
        }
    }

    private fun sendChatNotification(chatId: String, preview: String, messageId: String) {
        val user = auth.currentUser ?: return
        otpExecutor.execute {
            try {
                val token = com.google.android.gms.tasks.Tasks.await(user.getIdToken(true)).token ?: return@execute
                val conn = (URL("$otpApiBaseUrl/notify/chat").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = 15000; readTimeout = 20000; doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer $token")
                }
                conn.outputStream.use {
                    it.write(JSONObject().put("chatId", chatId).put("preview", preview).put("messageId", messageId)
                        .toString().toByteArray(Charsets.UTF_8))
                }
                conn.responseCode
                conn.inputStream?.close()
                conn.disconnect()
            } catch (e: Exception) {
                android.util.Log.w("RCC_FCM", "Chat notification send failed", e)
            }
        }
    }

    private fun sendChatMessage(chatId: String, otherUid: String, text: String, photoUrl: String) {
        val user = auth.currentUser ?: return showLogin()
        val blockedRef = cloudDb.collection("users").document(user.uid).collection("blocked").document(otherUid)
        blockedRef.get().addOnSuccessListener { blocked ->
            if (blocked.exists()) { toast("Unblock this player before sending messages"); return@addOnSuccessListener }
            val message = hashMapOf<String, Any>(
                "senderUid" to user.uid,
                "text" to text,
                "photoUrl" to photoUrl,
                "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
            )
            cloudDb.collection("chats").document(chatId).collection("messages").add(message)
                .addOnSuccessListener { messageDoc ->
                    cloudDb.collection("chats").document(chatId).update(
                        "updatedAt", com.google.firebase.firestore.FieldValue.serverTimestamp())
                    sendChatNotification(chatId, text, messageDoc.id)
                }
                .addOnFailureListener { e -> toast("Message failed: ${e.localizedMessage}") }
        }
    }

    private fun uploadChatPhoto(uri: Uri) {
        val user = auth.currentUser ?: return showLogin()
        val chatId = activeChatId
        val otherUid = activeChatOtherUid
        if (chatId.isBlank() || otherUid.isBlank()) return
        val ids = listOf(user.uid, otherUid).sorted()
        val threadRef = cloudDb.collection("chats").document(chatId)
        val messageRef = threadRef.collection("messages").document()
        toast("Uploading chat photo...")
        threadRef.set(mapOf("participants" to ids,
            "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()), SetOptions.merge())
            .addOnSuccessListener {
                uploadMediaToWorker(uri, "chat", chatId) { key ->
                    messageRef.set(mapOf("senderUid" to user.uid, "text" to "", "photoKey" to key,
                        "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()))
                        .addOnSuccessListener {
                            toast("Photo sent")
                            sendChatNotification(chatId, "Sent a photo", messageRef.id)
                        }
                        .addOnFailureListener { e -> toast("Photo message failed: ${e.localizedMessage}") }
                }
            }
            .addOnFailureListener { e -> toast("Could not open chat: ${e.localizedMessage}") }
    }

    private fun showMatchQrMenu() {
        root = newScreen("OFFICIAL MATCH QR VERIFICATION")
        addButton(root, "CREATE MATCH QR") { createMatchInvite() }
        addButton(root, "SCAN OPPONENT QR") {
            val options = com.journeyapps.barcodescanner.ScanOptions().apply {
                setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE)
                setPrompt("Scan the QR shown by the other captain")
                setBeepEnabled(false)
                setOrientationLocked(false)
            }
            qrScanLauncher.launch(options)
        }
        addButton(root, "BACK TO DASHBOARD") { showDashboard() }
        setContentView(root)
    }

    private fun createMatchInvite() {
        val user = auth.currentUser ?: return showLogin()
        cloudDb.collection("teams").whereEqualTo("ownerUid", user.uid).get()
            .addOnSuccessListener { snapshot ->
                val teams = snapshot.documents.filter {
                    (it.get("playingXI") as? List<*>)?.isNotEmpty() == true
                }
                if (teams.size < 2) {
                    toast("Create two teams and save their Playing XI first")
                    return@addOnSuccessListener
                }
                val names = teams.map { it.getString("teamName") ?: "Team" }
                val teamA = Spinner(this).apply {
                    adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, names)
                }
                val teamB = Spinner(this).apply {
                    adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, names)
                    setSelection(1)
                }
                val type = Spinner(this).apply {
                    adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                        listOf("LIMITED_OVER_MATCH", "TEST_MATCH"))
                }
                val oversInput = EditText(this).apply { hint = "Overs per innings (Limited Over)"; inputType = 2; setText("20") }
                val invitedCaptainInput = EditText(this).apply {
                    hint = "Opposing captain RCC Account ID (from My Account)"
                    inputType = android.text.InputType.TYPE_CLASS_TEXT
                }
                val layout = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(this@MainActivity).apply { text = "Team 1"; setTextColor(Color.DKGRAY) })
                    addView(teamA)
                    addView(TextView(this@MainActivity).apply { text = "Team 2"; setTextColor(Color.DKGRAY) })
                    addView(teamB)
                    addView(TextView(this@MainActivity).apply { text = "Match type"; setTextColor(Color.DKGRAY) })
                    addView(type)
                    addView(oversInput)
                    addView(TextView(this@MainActivity).apply { text = "Opposing captain RCC Account ID (from My Account)"; setTextColor(Color.DKGRAY) })
                    addView(invitedCaptainInput)
                }
                AlertDialog.Builder(this).setTitle("Create one-time match QR").setView(layout)
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("CREATE QR") { _, _ ->
                        val a = teamA.selectedItemPosition
                        val b = teamB.selectedItemPosition
                        if (a == b) { toast("Choose two different teams"); return@setPositiveButton }
                        val isTest = type.selectedItem.toString() == "TEST_MATCH"
                        val overs = if (isTest) 0 else oversInput.text.toString().toIntOrNull()
                        if (!isTest && (overs == null || overs !in 1..50)) {
                            toast("Overs must be between 1 and 50")
                            return@setPositiveButton
                        }
                        val invitedCaptainUid = invitedCaptainInput.text.toString().trim()
                        if (invitedCaptainUid.isBlank() || invitedCaptainUid == user.uid) {
                            toast("Enter the other captain's RCC Account ID")
                            return@setPositiveButton
                        }
                        val inviteId = java.util.UUID.randomUUID().toString()
                        val doc = hashMapOf<String, Any>(
                            "createdBy" to user.uid,
                            "invitedCaptainUid" to invitedCaptainUid,
                            "teamA" to names[a],
                            "teamAXI" to (teams[a].get("playingXI") as? List<*>)?.filterIsInstance<String>().orEmpty(),
                            "teamB" to names[b],
                            "teamBXI" to (teams[b].get("playingXI") as? List<*>)?.filterIsInstance<String>().orEmpty(),
                            "matchType" to type.selectedItem.toString(),
                            "overs" to (overs ?: 0),
                            "status" to "PENDING",
                            "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp(),
                            "expiresAt" to com.google.firebase.Timestamp(java.util.Date(System.currentTimeMillis() + 10 * 60 * 1000))
                        )
                        cloudDb.collection("matchInvites").document(inviteId).set(doc)
                            .addOnSuccessListener {
                                val xiA = (teams[a].get("playingXI") as? List<*>)?.filterIsInstance<String>().orEmpty()
                                val xiB = (teams[b].get("playingXI") as? List<*>)?.filterIsInstance<String>().orEmpty()
                                showInviteQr(inviteId, names[a], names[b], type.selectedItem.toString(), overs ?: 0, xiA, xiB)
                            }
                            .addOnFailureListener { e -> toast("Could not create QR: ${e.localizedMessage}") }
                    }.show()
            }
            .addOnFailureListener { e -> toast("Could not load teams: ${e.localizedMessage}") }
    }

    private fun showInviteQr(inviteId: String, teamA: String, teamB: String, type: String, overs: Int, teamAXI: List<String>, teamBXI: List<String>) {
        val payload = "RCCMATCH:$inviteId"
        try {
            val bitmap = BarcodeEncoder().createBitmap(
                MultiFormatWriter().encode(payload, BarcodeFormat.QR_CODE, 720, 720)
            )
            val image = ImageView(this).apply {
                setImageBitmap(bitmap)
                adjustViewBounds = true
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            val info = TextView(this).apply {
                text = "$teamA vs $teamB\n$type\nAsk the opposing captain to scan within 10 minutes."
                setTextColor(Color.DKGRAY)
                gravity = Gravity.CENTER
            }
            val startMatch = Button(this).apply {
                text = "START MATCH AFTER CONFIRMATION"
                isEnabled = false
                setOnClickListener {
                    activeInviteListener?.remove()
                    showTeamMatchScoring(teamA, teamB, type == "TEST_MATCH", overs,
                        "QR confirmed. $teamA XI: ${teamAXI.joinToString(", ")}. $teamB XI: ${teamBXI.joinToString(", ")}", matchInviteId = inviteId)
                }
            }
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(info)
                addView(image)
                addView(startMatch)
            }
            val dialog = AlertDialog.Builder(this).setTitle("One-time RCC Match QR")
                .setView(content).setNegativeButton("CLOSE", null).create()
            dialog.show()
            activeInviteListener?.remove()
            activeInviteListener = cloudDb.collection("matchInvites").document(inviteId)
                .addSnapshotListener(this) { snap, error ->
                    if (error == null && snap?.getString("status") == "CONFIRMED") {
                        info.text = "$teamA vs $teamB\n$type\nOpponent captain confirmed.\nThis match remains unverified until trusted server validation."
                        startMatch.isEnabled = true
                    }
                }
        } catch (e: Exception) {
            toast("Could not generate match QR: ${e.localizedMessage}")
        }
    }

    private fun confirmMatchInvite(contents: String) {
        val user = auth.currentUser ?: return showLogin()
        if (!contents.startsWith("RCCMATCH:")) { toast("This is not a valid RCC match QR"); return }
        val inviteId = contents.removePrefix("RCCMATCH:")
        if (inviteId.isBlank()) { toast("Invalid match QR"); return }
        val ref = cloudDb.collection("matchInvites").document(inviteId)
        ref.get().addOnSuccessListener { invite ->
            if (!invite.exists()) { toast("Match QR not found"); return@addOnSuccessListener }
            val creator = invite.getString("createdBy").orEmpty()
            val expiry = invite.getTimestamp("expiresAt")
            val status = invite.getString("status")
            if (creator == user.uid) { toast("A different captain must scan this QR"); return@addOnSuccessListener }
            if (invite.getString("invitedCaptainUid") != user.uid) { toast("This QR is assigned to another captain account"); return@addOnSuccessListener }
            if (expiry == null || expiry.toDate().time < System.currentTimeMillis()) {
                toast("This match QR has expired"); return@addOnSuccessListener
            }
            if (status != "PENDING") { toast("This match QR has already been used"); return@addOnSuccessListener }
            val summary = "Match: ${invite.getString("teamA")} vs ${invite.getString("teamB")}\n" +
                "Type: ${invite.getString("matchType")}\n" +
                "Overs: ${invite.getLong("overs") ?: 0}\n" +
                "Team 1 XI: ${(invite.get("teamAXI") as? List<*>)?.joinToString(", ")}\n" +
                "Team 2 XI: ${(invite.get("teamBXI") as? List<*>)?.joinToString(", ")}"
            AlertDialog.Builder(this).setTitle("Review match setup").setMessage(summary)
                .setNegativeButton("REJECT", null)
                .setPositiveButton("CONFIRM") { _, _ ->
                    ref.update(
                        mapOf("status" to "CONFIRMED", "confirmedBy" to user.uid,
                            "confirmedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp())
                    ).addOnSuccessListener {
                        toast("Match setup confirmed. It is not yet counted as official.")
                        showDashboard()
                    }.addOnFailureListener { e -> toast("Confirmation failed: ${e.localizedMessage}") }
                }.show()
        }.addOnFailureListener { e -> toast("Could not read match QR: ${e.localizedMessage}") }
    }

    private fun showDashboard() {
        root = newScreen("RCC CRICKET COUNCIL")
        addButton(root, "SCHEME MATCH") { showSchemeSetup() }
        addButton(root, "LIMITED OVER MATCH") { showTeamMatchSetup(false) }
        addButton(root, "TEST MATCH") { showTeamMatchSetup(true) }
        addButton(root, "PLAYERS / PLAYER PROFILES") { showPlayers() }
        addButton(root, "TEAMS & PLAYING XI") { showTeams() }
        addButton(root, "RCC PLAYER CHAT") { showChatContacts() }
        addButton(root, "MATCH QR: CREATE / SCAN") { showMatchQrMenu() }
        addButton(root, label("TOURNAMENTS & RANKINGS", "टूर्नामेंट और रैंकिंग")) { toast("Tournament module is planned") }
        addButton(root, label("MY ACCOUNT", "मेरा अकाउंट")) { showMyAccount() }
        addButton(root, label("SETTINGS", "सेटिंग्स")) { showSettings() }
        setContentView(root)
    }

    private fun showMyAccount() {
        val user = auth.currentUser
        if (user == null) { showLogin(); return }
        root = newScreen(label("MY ACCOUNT", "मेरा अकाउंट"))
        val accountScreen = root
        val accountInfo = TextView(this).apply {
            text = "Loading account details..."
            textSize = 16f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(16), 0, dp(16))
        }
        accountScreen.addView(accountInfo)
        val photoView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(112), dp(112)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, dp(10), 0, dp(10))
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.LTGRAY)
        }
        profilePhotoView = photoView
        accountScreen.addView(photoView)
        addButton(accountScreen, "CHANGE PROFILE PHOTO") {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            startActivityForResult(intent, profilePhotoRequestCode)
        }
        addButton(accountScreen, "REMOVE PROFILE PHOTO") {
            cloudDb.collection("users").document(user.uid).get().addOnSuccessListener { profile ->
                val oldKey = profile.getString("photoKey").orEmpty()
                val clearProfile: () -> Unit = {
                    cloudDb.collection("users").document(user.uid)
                        .set(mapOf("photoKey" to "", "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()), SetOptions.merge())
                        .addOnSuccessListener {
                            photoView.setImageDrawable(null)
                            syncPublicProfile()
                            toast("Profile photo removed")
                        }
                        .addOnFailureListener { e -> toast("Could not remove photo: ${e.localizedMessage}") }
                    Unit
                }
                if (oldKey.isBlank()) clearProfile()
                else deleteMedia(oldKey, clearProfile)
            }.addOnFailureListener { e -> toast("Could not read profile photo: ${e.localizedMessage}") }
        }
        val phoneSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        accountScreen.addView(phoneSection)

        cloudDb.collection("users").document(user.uid).get()
            .addOnSuccessListener { profile ->
                val savedPhone = profile.getString("phoneNumber").orEmpty()
                val savedPhoto = profile.getString("photoKey").orEmpty()
                if (savedPhoto.isNotBlank()) loadProfilePhoto(savedPhoto, photoView)
                val displayPhone = savedPhone.ifBlank { user.phoneNumber ?: "Not linked" }
                accountInfo.text = "Mobile: $displayPhone\nEmail: ${user.email ?: "Not linked"}\nEmail verified: ${if (user.isEmailVerified) "Yes" else "No"}\nAccount ID: ${user.uid}"
                // MiniMoth-backed phone numbers are stored in the RCC profile, not Firebase Auth's phoneNumber field.
                if (savedPhone.isBlank() && user.phoneNumber.isNullOrBlank()) {
                    val phoneInput = EditText(this).apply { hint = "Mobile number with country code, e.g. +919876543210"; inputType = 3; isSingleLine = true }
                    val otpInput = EditText(this).apply { hint = "6-digit OTP"; inputType = 2; isSingleLine = true }
                    phoneSection.addView(TextView(this).apply {
                        text = "LINK MOBILE NUMBER TO THIS ACCOUNT"
                        setTextColor(Color.DKGRAY)
                        textSize = 16f
                        setPadding(0, dp(12), 0, 0)
                    })
                    phoneSection.addView(phoneInput)
                    addButton(phoneSection, "SEND PHONE LINK OTP") {
                        val phone = phoneInput.text.toString().trim().replace(" ", "")
                        if (!phone.matches(Regex("\\+91[6-9][0-9]{9}"))) toast("Enter a valid 10-digit Indian mobile number with +91")
                        else {
                            pendingPhoneNumber = phone
                            linkPhoneToCurrentAccount = true
                            requestPhoneOtp(phone)
                        }
                    }
                    phoneSection.addView(otpInput)
                    addButton(phoneSection, "VERIFY OTP & LINK MOBILE") {
                        val code = otpInput.text.toString().trim()
                        if (verificationId == null) toast("First tap SEND PHONE LINK OTP")
                        else if (code.length != 6) toast("Enter the 6-digit OTP")
                        else verifyMiniMothOtp(pendingPhoneNumber, code)
                    }
                }
            }
            .addOnFailureListener { e ->
                accountInfo.text = "Could not load account details: ${e.localizedMessage}"
            }

        if (user.email.isNullOrBlank()) {
            val emailInput = EditText(this).apply { hint = "Email address"; inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS }
            val passwordInput = EditText(this).apply { hint = "Create password (minimum 6 characters)"; inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }
            accountScreen.addView(TextView(this).apply { text = "LINK EMAIL TO THIS ACCOUNT"; setTextColor(Color.DKGRAY); textSize = 16f })
            accountScreen.addView(emailInput)
            accountScreen.addView(passwordInput)
            addButton(accountScreen, "LINK EMAIL & SEND VERIFICATION") {
                val email = emailInput.text.toString().trim()
                val password = passwordInput.text.toString()
                if (!android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches()) toast("Enter a valid email")
                else if (password.length < 6) toast("Password must be at least 6 characters")
                else {
                    val credential = EmailAuthProvider.getCredential(email, password)
                    auth.currentUser?.linkWithCredential(credential)?.addOnCompleteListener(this) { task ->
                        if (!task.isSuccessful) toast("Email linking failed: ${task.exception?.localizedMessage ?: "Please try another email"}")
                        else auth.currentUser?.sendEmailVerification()?.addOnCompleteListener {
                            toast("Email linked. Verify it using the link sent.")
                            showMyAccount()
                        }
                    }
                }
            }
        }
        addButton(accountScreen, label("BACK", "वापस")) { showDashboard() }
        setContentView(accountScreen)
    }

    private fun showSettings() {
        root = newScreen(label("SETTINGS", "सेटिंग्स"))
        root.addView(TextView(this).apply {
            text = label("Choose app language", "ऐप की भाषा चुनें")
            textSize = 17f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(12), 0, dp(12))
        })
        addButton(root, label("English", "अंग्रेज़ी")) {
            settingsPrefs.edit().putString("language", "en").apply()
            toast("Language set to English")
            showDashboard()
        }
        addButton(root, label("हिन्दी", "हिन्दी")) {
            settingsPrefs.edit().putString("language", "hi").apply()
            toast("भाषा हिन्दी कर दी गई")
            showDashboard()
        }
        addButton(root, label("LOG OUT", "लॉग आउट")) { confirmLogout() }
        addButton(root, label("BACK", "वापस")) { showDashboard() }
        setContentView(root)
    }

    private fun confirmLogout() {
        AlertDialog.Builder(this)
            .setTitle(label("Log out?", "लॉग आउट करें?"))
            .setMessage(label("You will need to verify your mobile number again to log in.", "लॉगिन के लिए आपको मोबाइल नंबर फिर से सत्यापित करना होगा।"))
            .setNegativeButton(label("Cancel", "रद्द करें"), null)
            .setPositiveButton(label("Log out", "लॉग आउट")) { _, _ ->
                auth.signOut()
                showLogin()
                toast(label("Logged out successfully", "सफलतापूर्वक लॉग आउट हो गए"))
            }
            .show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun showPlayers() {
        val user = auth.currentUser
        if (user == null) {
            showLogin()
            return
        }
        val ownerUid = user.uid
        root = newScreen("CLOUD PLAYER REGISTER")
        root.addView(TextView(this).apply {
            text = "Players are saved to your RCC account and sync across devices."
            textSize = 14f
            setTextColor(Color.DKGRAY)
        })
        val nameInput = EditText(this).apply {
            hint = "Enter player full name"
            isSingleLine = true
        }
        var selectedDob = ""
        val dobButton = Button(this).apply {
            text = "SELECT DATE OF BIRTH (OPTIONAL)"
            isAllCaps = false
            setOnClickListener {
                val now = java.util.Calendar.getInstance()
                android.app.DatePickerDialog(
                    this@MainActivity,
                    { _, year, month, day ->
                        selectedDob = String.format(java.util.Locale.US, "%04d-%02d-%02d", year, month + 1, day)
                        text = "DOB: $selectedDob"
                    },
                    now.get(java.util.Calendar.YEAR),
                    now.get(java.util.Calendar.MONTH),
                    now.get(java.util.Calendar.DAY_OF_MONTH)
                ).show()
            }
        }
        val countLabel = TextView(this).apply {
            text = "Loading players..."
            textSize = 16f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(8), 0, dp(8))
        }
        val listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(nameInput)
        root.addView(dobButton)
        root.addView(countLabel)
        root.addView(listContainer)

        fun refreshPlayers() {
            cloudDb.collection("players")
                .whereEqualTo("ownerUid", ownerUid)
                .get()
                .addOnSuccessListener { snapshot ->
                    listContainer.removeAllViews()
                    val docs = snapshot.documents.sortedBy {
                        it.getString("playerName")?.lowercase() ?: ""
                    }
                    countLabel.text = "Saved players: ${docs.size}"
                    if (docs.isEmpty()) {
                        listContainer.addView(TextView(this).apply {
                            text = "No players added yet. Add your first player above."
                            setTextColor(Color.DKGRAY)
                        })
                    }
                    docs.forEach { doc ->
                        val playerName = doc.getString("playerName") ?: "Unnamed player"
                        val row = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        row.addView(TextView(this).apply {
                            text = playerName + (doc.getString("dob")?.let { "\\nDOB: $it" } ?: "")
                            textSize = 15f
                            setTextColor(Color.BLACK)
                        }, LinearLayout.LayoutParams(0, dp(56), 1f))
                        row.addView(Button(this).apply {
                            text = "STATS"
                            isAllCaps = false
                            setOnClickListener { showPlayerStats(playerName) }
                        })
                        row.addView(Button(this).apply {
                            text = "DELETE"
                            isAllCaps = false
                            setOnClickListener {
                                AlertDialog.Builder(this@MainActivity)
                                    .setMessage("Delete $playerName from your RCC player register?")
                                    .setNegativeButton("Cancel", null)
                                    .setPositiveButton("Delete") { _, _ ->
                                        doc.reference.delete()
                                            .addOnSuccessListener {
                                                toast("$playerName deleted")
                                                refreshPlayers()
                                            }
                                            .addOnFailureListener { e ->
                                                toast("Delete failed: ${e.localizedMessage}")
                                            }
                                    }.show()
                            }
                        })
                        listContainer.addView(row)
                    }
                }
                .addOnFailureListener { e ->
                    countLabel.text = "Could not load players"
                    toast("Cloud load failed: ${e.localizedMessage}")
                }
        }

        addButton(root, "ADD PLAYER TO CLOUD") {
            val name = nameInput.text.toString().trim()
            if (name.isBlank()) {
                toast("Enter player name")
            } else {
                cloudDb.collection("players")
                    .whereEqualTo("ownerUid", ownerUid)
                    .get()
                    .addOnSuccessListener { matches ->
                        if (matches.documents.any { it.getString("playerNameLower") == name.lowercase() }) {
                            toast("Player already exists")
                        } else {
                            val player = hashMapOf<String, Any>(
                                "ownerUid" to ownerUid,
                                "playerName" to name,
                                "playerNameLower" to name.lowercase(),
                                "dob" to selectedDob,
                                "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                            )
                            cloudDb.collection("players").add(player)
                                .addOnSuccessListener {
                                    nameInput.setText("")
                                    selectedDob = ""
                                    dobButton.text = "SELECT DATE OF BIRTH (OPTIONAL)"
                                    toast("$name saved to cloud")
                                    refreshPlayers()
                                }
                                .addOnFailureListener { e ->
                                    toast("Save failed: ${e.localizedMessage}")
                                }
                        }
                    }
                    .addOnFailureListener { e ->
                        toast("Could not check duplicate: ${e.localizedMessage}")
                    }
            }
        }
        addButton(root, "BACK TO DASHBOARD") { showDashboard() }
        setContentView(root)
        refreshPlayers()
    }

    private fun showPlayerStats(playerName: String) {
        val user = auth.currentUser ?: return showLogin()
        root = newScreen("PLAYER STATS - $playerName")
        val details = TextView(this).apply {
            text = "Loading records..."
            textSize = 15f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(14), 0, dp(14))
        }
        root.addView(details)
        addButton(root, "BACK TO PLAYERS") { showPlayers() }
        setContentView(root)
        cloudDb.collection("matches").whereEqualTo("ownerUid", user.uid).get()
            .addOnSuccessListener { snapshot ->
                val all = snapshot.documents
                // Scheme practice is kept separate; unverified Limited Over/Test cards never enter career totals.
                val scheme = all.filter {
                    it.getString("matchType") == "SCHEME_MATCH" &&
                        it.getBoolean("practiceOnly") == true &&
                        it.getString("batsman").equals(playerName, true)
                }
                val schemeRuns = scheme.sumOf { it.getLong("runs")?.toInt() ?: 0 }
                val schemeWickets = scheme.sumOf { it.getLong("wickets")?.toInt() ?: 0 }
                val schemeWins = scheme.count { (it.getString("result") ?: "").contains("WIN", true) }
                val schemeLosses = scheme.count {
                    val result = it.getString("result") ?: ""
                    result.contains("LOSE", true) || result.contains("LOSS", true)
                }
                val schemeHighest = scheme.maxOfOrNull { it.getLong("runs")?.toInt() ?: 0 } ?: 0
                val official = all.filter {
                    it.getString("status") == "FINALIZED" &&
                        it.getString("matchCategory") == "OFFICIAL" &&
                        it.getBoolean("countsTowardOfficialStats") == true
                }
                fun batting(type: String): String {
                    var innings = 0; var runs = 0; var balls = 0; var fours = 0; var sixes = 0
                    official.filter { it.getString("matchType") == type }.forEach { doc ->
                        val map = doc.get("battingFigures") as? Map<*, *> ?: return@forEach
                        val row = map[playerName] as? List<*> ?: return@forEach
                        innings++
                        runs += (row.getOrNull(0) as? Number)?.toInt() ?: 0
                        balls += (row.getOrNull(1) as? Number)?.toInt() ?: 0
                        fours += (row.getOrNull(2) as? Number)?.toInt() ?: 0
                        sixes += (row.getOrNull(3) as? Number)?.toInt() ?: 0
                    }
                    return "Innings: $innings | Runs: $runs | Balls: $balls | 4s: $fours | 6s: $sixes"
                }
                fun bowling(type: String): String {
                    var wickets = 0; var conceded = 0; var balls = 0
                    official.filter { it.getString("matchType") == type }.forEach { doc ->
                        val map = doc.get("bowlingFigures") as? Map<*, *> ?: return@forEach
                        val row = map[playerName] as? List<*> ?: return@forEach
                        conceded += (row.getOrNull(0) as? Number)?.toInt() ?: 0
                        balls += (row.getOrNull(1) as? Number)?.toInt() ?: 0
                        wickets += (row.getOrNull(2) as? Number)?.toInt() ?: 0
                    }
                    return "Wickets: $wickets | Runs conceded: $conceded | Overs: ${balls / 6}.${balls % 6}"
                }
                val limited = official.count { it.getString("matchType") == "LIMITED_OVER_MATCH" }
                val tests = official.count { it.getString("matchType") == "TEST_MATCH" }
                details.text = "SCHEME PRACTICE CAREER\\nMatches: ${scheme.size} | Wins: $schemeWins | Losses: $schemeLosses\\nRuns: $schemeRuns | Wickets: $schemeWickets | Highest: $schemeHighest\\n\\nLIMITED OVER CAREER\\nVerified matches: $limited\\nBatting: ${batting("LIMITED_OVER_MATCH")}\\nBowling: ${bowling("LIMITED_OVER_MATCH")}\\n\\nTEST MATCH CAREER\\nVerified matches: $tests\\nBatting: ${batting("TEST_MATCH")}\\nBowling: ${bowling("TEST_MATCH")}\\n\\nScheme Practice, Limited Over and Test careers are kept separate. Only QR-verified official matches count toward Limited Over/Test career stats."
            }
            .addOnFailureListener { e -> details.text = "Could not load stats: ${e.localizedMessage}" }
    }
    private fun showTeams() {
        val user = auth.currentUser
        if (user == null) { showLogin(); return }
        val ownerUid = user.uid
        root = newScreen("TEAMS & PLAYING XI")
        root.addView(TextView(this).apply {
            text = "Create teams and select up to 11 players from your Cloud Player Register."
            textSize = 14f
            setTextColor(Color.DKGRAY)
        })
        val teamInput = EditText(this).apply { hint = "Enter team name"; isSingleLine = true }
        root.addView(teamInput)
        val teamList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(teamList)

        fun refreshTeams() {
            cloudDb.collection("teams").whereEqualTo("ownerUid", ownerUid).get()
                .addOnSuccessListener { snapshot ->
                    teamList.removeAllViews()
                    val teams = snapshot.documents.sortedBy { it.getString("teamName")?.lowercase() ?: "" }
                    if (teams.isEmpty()) teamList.addView(TextView(this).apply {
                        text = "No teams created yet."
                        setTextColor(Color.DKGRAY)
                    })
                    teams.forEach { doc ->
                        val teamName = doc.getString("teamName") ?: "Unnamed team"
                        val xi = doc.get("playingXI") as? List<*> ?: emptyList<Any>()
                        val row = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(0, dp(8), 0, dp(8))
                        }
                        row.addView(TextView(this).apply {
                            text = "$teamName  |  Playing XI: ${xi.size}/11"
                            textSize = 17f
                            setTextColor(Color.BLACK)
                        })
                        row.addView(TextView(this).apply {
                            text = if (xi.isEmpty()) "Tap EDIT XI to select players" else xi.joinToString(", ")
                            textSize = 13f
                            setTextColor(Color.DKGRAY)
                        })
                        addButton(row, "EDIT PLAYING XI") { editPlayingXI(doc.id, teamName, xi.mapNotNull { it as? String }, ownerUid) }
                        addButton(row, "DELETE TEAM") {
                            AlertDialog.Builder(this@MainActivity)
                                .setMessage("Delete team $teamName?")
                                .setNegativeButton("Cancel", null)
                                .setPositiveButton("Delete") { _, _ ->
                                    doc.reference.delete().addOnSuccessListener { refreshTeams(); toast("Team deleted") }
                                        .addOnFailureListener { e -> toast("Delete failed: ${e.localizedMessage}") }
                                }.show()
                        }
                        teamList.addView(row)
                        teamList.addView(View(this).apply { setBackgroundColor(Color.LTGRAY) },
                            LinearLayout.LayoutParams(-1, dp(1)))
                    }
                }
                .addOnFailureListener { e -> toast("Could not load teams: ${e.localizedMessage}") }
        }

        addButton(root, "CREATE TEAM") {
            val name = teamInput.text.toString().trim()
            if (name.isBlank()) toast("Enter team name")
            else {
                cloudDb.collection("teams").whereEqualTo("ownerUid", ownerUid).get()
                    .addOnSuccessListener { snapshot ->
                        if (snapshot.documents.any { it.getString("teamName")?.equals(name, true) == true }) {
                            toast("Team already exists")
                        } else {
                            val data = hashMapOf<String, Any>(
                                "ownerUid" to ownerUid,
                                "teamName" to name,
                                "playingXI" to emptyList<String>(),
                                "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                            )
                            cloudDb.collection("teams").add(data)
                                .addOnSuccessListener { teamInput.setText(""); toast("Team created"); refreshTeams() }
                                .addOnFailureListener { e -> toast("Create failed: ${e.localizedMessage}") }
                        }
                    }
                    .addOnFailureListener { e -> toast("Could not check team: ${e.localizedMessage}") }
            }
        }
        addButton(root, "BACK TO DASHBOARD") { showDashboard() }
        setContentView(root)
        refreshTeams()
    }

    private fun editPlayingXI(teamId: String, teamName: String, currentXI: List<String>, ownerUid: String) {
        cloudDb.collection("players").whereEqualTo("ownerUid", ownerUid).get()
            .addOnSuccessListener { snapshot ->
                val available = snapshot.documents.mapNotNull { it.getString("playerName") }.distinct().sorted()
                if (available.isEmpty()) {
                    AlertDialog.Builder(this).setMessage("First add players in Players / Player Profiles.")
                        .setPositiveButton("OK", null).show()
                    return@addOnSuccessListener
                }
                val selected = available.map { currentXI.contains(it) }.toBooleanArray()
                AlertDialog.Builder(this)
                    .setTitle("$teamName - Select Playing XI (max 11)")
                    .setMultiChoiceItems(available.toTypedArray(), selected) { dialog, which, checked ->
                        if (checked && selected.count { it } > 11) {
                            selected[which] = false
                            (dialog as? AlertDialog)?.listView?.setItemChecked(which, false)
                            toast("Playing XI maximum is 11 players")
                        } else selected[which] = checked
                    }
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("SAVE XI") { _, _ ->
                        val chosen = available.filterIndexed { index, _ -> selected[index] }
                        cloudDb.collection("teams").document(teamId)
                            .update("playingXI", chosen,
                                "updatedAt", com.google.firebase.firestore.FieldValue.serverTimestamp())
                            .addOnSuccessListener { toast("Playing XI saved: ${chosen.size} players"); showTeams() }
                            .addOnFailureListener { e -> toast("Save XI failed: ${e.localizedMessage}") }
                    }.show()
            }
            .addOnFailureListener { e -> toast("Could not load players: ${e.localizedMessage}") }
    }

    private fun showSchemeSetup() {
        root = newScreen("SCHEME MATCH SETUP")
        val playerInput = EditText(this).apply {
            hint = "Player / Batsman name"
            isSingleLine = true
        }
        val bowlerInput = EditText(this).apply {
            hint = "Bowler name"
            isSingleLine = true
        }
        val targetInput = EditText(this).apply {
            hint = "Target runs (e.g. 50)"
            inputType = 2
        }
        val oversInput = EditText(this).apply {
            hint = "Overs allowed (e.g. 10)"
            inputType = 2
        }
        val wicketsInput = EditText(this).apply {
            hint = "Wicket limit (e.g. 6)"
            inputType = 2
        }

        root.addView(playerInput)
        root.addView(bowlerInput)
        root.addView(targetInput)
        root.addView(oversInput)
        root.addView(wicketsInput)

        addButton(root, "START SCHEME MATCH") {
            val player = playerInput.text.toString().trim()
            val bowler = bowlerInput.text.toString().trim()
            val target = targetInput.text.toString().toIntOrNull()
            val overs = oversInput.text.toString().toIntOrNull()
            val wicketLimit = wicketsInput.text.toString().toIntOrNull()

            when {
                player.isBlank() -> toast("Enter batsman name")
                bowler.isBlank() -> toast("Enter bowler name")
                target == null || target <= 0 -> toast("Enter a valid run target")
                overs == null || overs !in 1..50 -> toast("Overs must be between 1 and 50")
                wicketLimit == null || wicketLimit !in 1..10 ->
                    toast("Wicket limit must be between 1 and 10")
                else -> showScoring(player, bowler, target, overs, wicketLimit)
            }
        }
        addButton(root, "BACK TO DASHBOARD") { showDashboard() }
        setContentView(root)
    }

    private fun showScoring(player: String, bowler: String, target: Int, maxOvers: Int, wicketLimit: Int) {
        var runs = 0
        var wickets = 0
        var legalBalls = 0
        var finished = false
        val history = mutableListOf<BallEvent>()

        root = newScreen("SCHEME MATCH - PRACTICE")

        root.addView(TextView(this).apply {
            text = "PRACTICE MATCH - Stats will not count in Limited Over or Test profiles."
            textSize = 14f
            setTextColor(Color.rgb(150, 70, 20))
            setPadding(0, dp(6), 0, dp(8))
        })
        root.addView(TextView(this).apply {
            text = "Batsman: $player"
            textSize = 18f
            setTextColor(Color.BLACK)
        })
        root.addView(TextView(this).apply {
            text = "Bowler: $bowler"
            textSize = 18f
            setTextColor(Color.BLACK)
        })
        root.addView(TextView(this).apply {
            text = "Target: $target runs | Limit: $maxOvers overs / $wicketLimit wickets"
            textSize = 15f
            setTextColor(Color.DKGRAY)
        })

        val scoreLabel = TextView(this).apply {
            textSize = 30f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(13, 29, 51))
            setPadding(0, dp(16), 0, dp(8))
        }
        val overLabel = TextView(this).apply {
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(Color.DKGRAY)
        }
        val resultLabel = TextView(this).apply {
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(0, 110, 50))
        }
        val historyLabel = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.DKGRAY)
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun updateScore() {
            scoreLabel.text = "$runs / $wickets"
            overLabel.text =
                "Overs: ${legalBalls / 6}.${legalBalls % 6} | Balls left: ${maxOvers * 6 - legalBalls}"
            historyLabel.text = if (history.isEmpty()) {
                "Ball history will appear here"
            } else {
                "Ball history: " + history.joinToString("  ") { it.label }
            }
        }

        fun checkResult() {
            when {
                runs >= target -> {
                    finished = true
                    resultLabel.text = "YOU WIN! Target achieved."
                }
                wickets >= wicketLimit -> {
                    finished = true
                    resultLabel.text = "YOU LOSE! Wicket limit reached."
                }
                legalBalls >= maxOvers * 6 -> {
                    finished = true
                    resultLabel.text = "YOU LOSE! Overs completed."
                }
            }
            if (finished) {
                controls.visibility = View.GONE
                addButton(root, "BACK TO DASHBOARD") { showDashboard() }
            }
        }

        fun record(label: String, addRuns: Int, legal: Boolean, wicket: Boolean = false) {
            if (finished) return
            val event = BallEvent(
                label = label,
                runs = addRuns,
                wickets = if (wicket) 1 else 0,
                legalBalls = if (legal) 1 else 0
            )
            history.add(event)
            runs += event.runs
            wickets += event.wickets
            legalBalls += event.legalBalls
            updateScore()
            checkResult()
        }

        root.addView(scoreLabel)
        root.addView(overLabel)

        controls.addView(TextView(this).apply {
            text = "ADD RUNS"
            textSize = 17f
            setTextColor(Color.BLACK)
            setPadding(0, dp(12), 0, dp(4))
        })

        val runRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        listOf(0, 1, 2, 3, 4, 6).forEach { value ->
            runRow.addView(Button(this).apply {
                text = value.toString()
                setOnClickListener { record(value.toString(), value, true) }
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                }
            })
        }
        controls.addView(runRow)

        addButton(controls, "WICKET") { record("W", 0, true, wicket = true) }
        addButton(controls, "WIDE + additional runs") {
            showExtraRunsDialog("Wide: additional runs") { extra ->
                record(if (extra == 0) "Wd" else "Wd+$extra", 1 + extra, false)
            }
        }
        addButton(controls, "NO BALL + additional runs") {
            showExtraRunsDialog("No Ball: additional runs") { extra ->
                record(if (extra == 0) "Nb" else "Nb+$extra", 1 + extra, false)
            }
        }
        addButton(controls, "BYE") {
            showExtraRunsDialog("Bye runs") { extra ->
                record("B$extra", extra, true)
            }
        }
        addButton(controls, "LEG BYE") {
            showExtraRunsDialog("Leg-bye runs") { extra ->
                record("Lb$extra", extra, true)
            }
        }
        addButton(controls, "BYE") {
            showExtraRunsDialog("Bye runs") { extra ->
                record("B$extra", extra, true)
            }
        }
        addButton(controls, "LEG BYE") {
            showExtraRunsDialog("Leg-bye runs") { extra ->
                record("Lb$extra", extra, true)
            }
        }
        addButton(controls, "UNDO LAST BALL") {
            if (!finished && history.isNotEmpty()) {
                val last = history.removeAt(history.lastIndex)
                runs = (runs - last.runs).coerceAtLeast(0)
                wickets = (wickets - last.wickets).coerceAtLeast(0)
                legalBalls = (legalBalls - last.legalBalls).coerceAtLeast(0)
                resultLabel.text = ""
                updateScore()
            } else {
                toast("No ball to undo")
            }
        }

        root.addView(controls)
        root.addView(resultLabel)
        root.addView(historyLabel)
        var savingMatch = false
        var matchSaved = false
        val finalizeButton = Button(this).apply {
            text = "SAVE & FINALIZE MATCH"
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(22, 112, 82))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener {
                if (matchSaved || savingMatch) return@setOnClickListener
                val user = auth.currentUser
                if (user == null) {
                    toast("Please log in again before saving this scorecard")
                    showLogin()
                    return@setOnClickListener
                }

                finished = true
                controls.visibility = View.GONE
                if (resultLabel.text.isNullOrBlank()) {
                    resultLabel.text = if (runs >= target) "YOU WIN! Target achieved." else "MATCH ENDED"
                }

                savingMatch = true
                isEnabled = false
                text = "SAVING SCORECARD..."

                val resultText = resultLabel.text.toString()
                val matchRef = cloudDb.collection("matches").document()
                val auditRef = cloudDb.collection("matchAudit").document()
                val ballHistory = history.map { event ->
                    hashMapOf<String, Any>(
                        "label" to event.label,
                        "runs" to event.runs,
                        "wickets" to event.wickets,
                        "legalBalls" to event.legalBalls
                    )
                }
                val scorecard = hashMapOf<String, Any>(
                    "matchType" to "SCHEME_MATCH",
                    "matchCategory" to "PRACTICE",
                    "statsScope" to "SCHEME_PRACTICE",
                    "practiceOnly" to true,
                    "countsTowardOfficialStats" to false,
                    "batsman" to player,
                    "bowler" to bowler,
                    "targetRuns" to target,
                    "oversLimit" to maxOvers,
                    "wicketLimit" to wicketLimit,
                    "runs" to runs,
                    "wickets" to wickets,
                    "legalBalls" to legalBalls,
                    "overs" to "${legalBalls / 6}.${legalBalls % 6}",
                    "result" to resultText,
                    "ballHistory" to ballHistory,
                    "status" to "FINALIZED",
                    "ownerUid" to user.uid,
                    "createdBy" to user.uid,
                    "finalizedBy" to user.uid,
                    "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp(),
                    "finalizedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                )
                val auditEntry = hashMapOf<String, Any>(
                    "matchId" to matchRef.id,
                    "action" to "FINALIZE",
                    "matchType" to "SCHEME_MATCH",
                    "actorUid" to user.uid,
                    "reason" to "Scorecard finalized from RCC app",
                    "timestamp" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                )
                val batch = cloudDb.batch()
                batch.set(matchRef, scorecard)
                batch.set(auditRef, auditEntry)
                batch.commit()
                    .addOnSuccessListener {
                        savingMatch = false
                        matchSaved = true
                        text = "MATCH SAVED"
                        toast("Scheme Match scorecard finalized and saved")
                        addButton(root, "BACK TO DASHBOARD") { showDashboard() }
                    }
                    .addOnFailureListener { error ->
                        savingMatch = false
                        isEnabled = true
                        text = "SAVE & FINALIZE MATCH"
                        toast("Could not save scorecard: ${error.localizedMessage ?: "Check internet and Firestore rules"}")
                    }
            }
        }
        root.addView(finalizeButton)

        updateScore()
        setContentView(root)
    }

    private fun showTeamMatchSetup(isTest: Boolean) {
        val user = auth.currentUser
        if (user == null) { showLogin(); return }
        root = newScreen(if (isTest) "TEST MATCH SETUP" else "LIMITED OVER MATCH SETUP")
        val status = TextView(this).apply {
            text = "Loading your saved teams..."
            textSize = 15f
            setTextColor(Color.DKGRAY)
        }
        root.addView(status)
        val setupArea = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(setupArea)
        addButton(root, "BACK TO DASHBOARD") { showDashboard() }
        setContentView(root)

        cloudDb.collection("teams").whereEqualTo("ownerUid", user.uid).get()
            .addOnSuccessListener { snapshot ->
                val teams = snapshot.documents.map { doc ->
                    Triple(doc.id, doc.getString("teamName") ?: "Unnamed", doc.get("playingXI") as? List<*> ?: emptyList<Any>())
                }.filter { it.third.isNotEmpty() }.sortedBy { it.second.lowercase() }
                setupArea.removeAllViews()
                if (teams.size < 2) {
                    status.text = "At least 2 saved teams with Playing XI are required."
                    setupArea.addView(TextView(this).apply {
                        text = "Go to TEAMS & PLAYING XI, create two teams and select their players. Each team should have its Playing XI saved."
                        setTextColor(Color.DKGRAY)
                    })
                    return@addOnSuccessListener
                }
                status.text = "Select teams, toss and opening players."
                fun addLabel(textValue: String) {
                    setupArea.addView(TextView(this).apply {
                        text = textValue; textSize = 15f; setTextColor(Color.DKGRAY)
                        setPadding(0, dp(8), 0, dp(2))
                    })
                }
                fun spinner(items: List<String>): Spinner {
                    val view = Spinner(this)
                    view.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
                    setupArea.addView(view)
                    return view
                }
                val teamNames = teams.map { it.second }
                addLabel("Team 1")
                val teamOne = spinner(teamNames)
                addLabel("Team 2")
                val teamTwo = spinner(teamNames)
                addLabel("Overs per innings (Limited Over only)")
                val oversInput = EditText(this).apply { hint = "20"; inputType = 2; setText(if (isTest) "" else "20") }
                if (!isTest) setupArea.addView(oversInput)
                addLabel("Toss won by")
                val tossWinner = spinner(teamNames.take(2))
                addLabel("Toss decision")
                val tossDecision = spinner(listOf("Bat first", "Bowl first"))
                val playerSelectors = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                setupArea.addView(playerSelectors)
                val startButton = Button(this).apply {
                    text = if (isTest) "START TEST MATCH" else "START LIMITED OVER MATCH"
                    isAllCaps = false
                }
                setupArea.addView(startButton)

                fun selectedTeam(sp: Spinner) = teams.first { it.second == sp.selectedItem.toString() }
                fun refreshPlayerSelectors() {
                    playerSelectors.removeAllViews()
                    val first = selectedTeam(teamOne)
                    val second = selectedTeam(teamTwo)
                    val previousToss = tossWinner.selectedItem?.toString()
                    val tossChoices = listOf(first.second, second.second).distinct()
                    tossWinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, tossChoices)
                    val tossIndex = tossChoices.indexOf(previousToss).takeIf { it >= 0 } ?: 0
                    tossWinner.setSelection(tossIndex, false)
                    if (first.first == second.first) {
                        playerSelectors.addView(TextView(this).apply {
                            text = "Please select two different teams."; setTextColor(Color.RED)
                        })
                        return
                    }
                    val firstXI = first.third.mapNotNull { it as? String }
                    val secondXI = second.third.mapNotNull { it as? String }
                    val battingXI = if (tossWinner.selectedItem.toString() == first.second) {
                        if (tossDecision.selectedItemPosition == 0) firstXI else secondXI
                    } else {
                        if (tossDecision.selectedItemPosition == 0) secondXI else firstXI
                    }
                    val bowlingXI = if (battingXI == firstXI) secondXI else firstXI
                    fun addPlayerSpinner(label: String, choices: List<String>): Spinner {
                        playerSelectors.addView(TextView(this).apply {
                            text = label; setTextColor(Color.DKGRAY); setPadding(0, dp(6), 0, 0)
                        })
                        val sp = Spinner(this)
                        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, choices)
                        playerSelectors.addView(sp)
                        return sp
                    }
                    if (battingXI.isEmpty() || bowlingXI.isEmpty()) return
                    val striker = addPlayerSpinner("Opening striker", battingXI)
                    val nonStrikerChoices = battingXI.filter { it != striker.selectedItem?.toString() }
                    val nonStriker = addPlayerSpinner("Opening non-striker", nonStrikerChoices.ifEmpty { battingXI })
                    val bowler = addPlayerSpinner("Opening bowler", bowlingXI)
                    startButton.setOnClickListener {
                        val teamAName = first.second
                        val teamBName = second.second
                        val overs = if (isTest) 0 else oversInput.text.toString().toIntOrNull()
                        if (!isTest && (overs == null || overs !in 1..50)) {
                            toast("Overs must be between 1 and 50"); return@setOnClickListener
                        }
                        if (striker.selectedItem.toString() == nonStriker.selectedItem.toString()) {
                            toast("Select two different opening batters"); return@setOnClickListener
                        }
                        val tossTeam = tossWinner.selectedItem.toString()
                        val battingFirst = if (tossDecision.selectedItemPosition == 0) tossTeam else
                            if (tossTeam == teamAName) teamBName else teamAName
                        val orderedA = if (battingFirst == teamAName) teamAName else teamBName
                        val orderedB = if (orderedA == teamAName) teamBName else teamAName
                        val summary = "Toss: $tossTeam chose to ${if (tossDecision.selectedItemPosition == 0) "bat" else "bowl"} | " +
                            "Opening: ${striker.selectedItem} & ${nonStriker.selectedItem} | Bowler: ${bowler.selectedItem}"
                        showTeamMatchScoring(orderedA, orderedB, isTest, overs ?: 0, summary, striker.selectedItem.toString(), nonStriker.selectedItem.toString(), bowler.selectedItem.toString())
                    }
                }
                val teamChange = object : android.widget.AdapterView.OnItemSelectedListener {
                    override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
                    override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                        refreshPlayerSelectors()
                    }
                }
                teamOne.onItemSelectedListener = teamChange
                teamTwo.onItemSelectedListener = teamChange
                tossWinner.onItemSelectedListener = teamChange
                tossDecision.onItemSelectedListener = teamChange
                refreshPlayerSelectors()
            }
            .addOnFailureListener { e ->
                status.text = "Could not load saved teams."
                toast("Team load failed: ${e.localizedMessage}")
            }
    }

    private fun showTeamMatchScoring(teamA: String, teamB: String, isTest: Boolean, maxOvers: Int, setupSummary: String = "", openingStriker: String = "", openingNonStriker: String = "", openingBowler: String = "", matchInviteId: String = "") {
        val inningsCount = if (isTest) 4 else 2
        val scores = mutableListOf<Int>()
        val wicketsByInnings = mutableListOf<Int>()
        var innings = 1
        var runs = 0
        var wickets = 0
        var legalBalls = 0
        var finished = false
        val history = mutableListOf<BallEvent>()
        var striker = openingStriker.ifBlank { "Batter 1" }
        var nonStriker = openingNonStriker.ifBlank { "Batter 2" }
        var currentBowler = openingBowler.ifBlank { "Bowler 1" }
        val battingFigures = linkedMapOf<String, MutableList<Int>>()
        val bowlingFigures = linkedMapOf<String, MutableList<Int>>()
        fun batterFigure(name: String) = battingFigures.getOrPut(name) { mutableListOf(0, 0, 0, 0) }
        fun bowlerFigure(name: String) = bowlingFigures.getOrPut(name) { mutableListOf(0, 0, 0) }
        val battingTeam: (Int) -> String = { n -> if (n % 2 == 1) teamA else teamB }
        val bowlingTeam: (Int) -> String = { n -> if (n % 2 == 1) teamB else teamA }

        root = newScreen(if (isTest) "TEST MATCH LIVE SCORE" else "LIMITED OVER LIVE SCORE")
        val inningsLabel = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.BLACK)
        }
        val scoreLabel = TextView(this).apply {
            textSize = 30f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(13, 29, 51))
            setPadding(0, dp(12), 0, dp(8))
        }
        val oversLabel = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.DKGRAY)
        }
        val runRateLabel = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(0, 90, 130))
            setPadding(0, dp(6), 0, dp(6))
        }
        val totalsLabel = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.DKGRAY)
        }
        val playersStatsLabel = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.rgb(23, 37, 54))
            setPadding(0, dp(8), 0, dp(8))
        }
        val resultLabel = TextView(this).apply {
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(0, 110, 50))
        }
        val historyLabel = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.DKGRAY)
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun updateScore() {
            inningsLabel.text = "Innings $innings of $inningsCount: ${battingTeam(innings)} batting | ${bowlingTeam(innings)} bowling"
            scoreLabel.text = "$runs / $wickets"
            oversLabel.text = if (isTest) {
                "Overs: ${legalBalls / 6}.${legalBalls % 6} (no over limit)"
            } else {
                "Overs: ${legalBalls / 6}.${legalBalls % 6} / $maxOvers"
            }
            val currentRunRate = if (legalBalls > 0) runs * 6.0 / legalBalls else 0.0
            val currentRateText = String.format(java.util.Locale.US, "%.2f", currentRunRate)
            if (!isTest && innings == 2 && scores.isNotEmpty()) {
                val target = scores[0] + 1
                val runsNeeded = (target - runs).coerceAtLeast(0)
                val ballsRemaining = (maxOvers * 6 - legalBalls).coerceAtLeast(0)
                val requiredRunRate = if (ballsRemaining > 0) runsNeeded * 6.0 / ballsRemaining else 0.0
                val requiredRateText = String.format(java.util.Locale.US, "%.2f", requiredRunRate)
                runRateLabel.text = "CRR: $currentRateText   |   RRR: $requiredRateText\nTarget: $target  |  Need: $runsNeeded runs"
            } else {
                runRateLabel.text = "Current Run Rate (CRR): $currentRateText" +
                    if (!isTest) "   |   Required Run Rate (RRR): —" else ""
            }
            totalsLabel.text = scores.mapIndexed { index, score ->
                "Innings ${index + 1} (${battingTeam(index + 1)}): $score/${wicketsByInnings[index]}"
            }.joinToString("\n")
            historyLabel.text = if (history.isEmpty()) "Ball history will appear here"
                else "Ball history: " + history.joinToString("  ") { it.label }
            val a = batterFigure(striker)
            val b = batterFigure(nonStriker)
            val c = bowlerFigure(currentBowler)
            playersStatsLabel.text = "BATSMEN\n" + striker + "*  " + a[0] + " (" + a[1] + ")  |  4s " + a[2] + "  6s " + a[3] +
                "\n" + nonStriker + "  " + b[0] + " (" + b[1] + ")  |  4s " + b[2] + "  6s " + b[3] +
                "\nBOWLER\n" + currentBowler + "  " + (c[1] / 6) + "." + (c[1] % 6) + " overs  |  " + c[0] + " runs  |  " + c[2] + " wickets"
        }

        fun finishMatch() {
            finished = true
            controls.visibility = View.GONE
            val totalA = scores.filterIndexed { index, _ -> battingTeam(index + 1) == teamA }.sum()
            val totalB = scores.filterIndexed { index, _ -> battingTeam(index + 1) == teamB }.sum()
            resultLabel.text = when {
                totalA > totalB -> "$teamA win by ${totalA - totalB} runs (aggregate)"
                totalB > totalA -> "$teamB win by ${totalB - totalA} runs (aggregate)"
                else -> "Match tied"
            }
            val saveStatus = TextView(this).apply {
                text = "Saving finalized scorecard..."
                textSize = 14f
                setTextColor(Color.DKGRAY)
                setPadding(0, dp(8), 0, dp(8))
            }
            root.addView(saveStatus)
            val user = auth.currentUser
            if (user == null) {
                saveStatus.text = "Login expired. This match was not saved."
            } else {
                val matchRef = cloudDb.collection("matches").document()
                val auditRef = cloudDb.collection("matchAudit").document()
                val type = if (isTest) "TEST_MATCH" else "LIMITED_OVER_MATCH"
                val scorecard = hashMapOf<String, Any>(
                    "matchType" to type,
                    "matchCategory" to "UNVERIFIED",
                    "countsTowardOfficialStats" to false,
                    "teamA" to teamA,
                    "teamB" to teamB,
                    "maxOvers" to maxOvers,
                    "isTest" to isTest,
                    "setupSummary" to setupSummary,
                    "matchInviteId" to matchInviteId,
                    "inningsScores" to scores.toList(),
                    "inningsWickets" to wicketsByInnings.toList(),
                    "totalTeamARuns" to totalA,
                    "totalTeamBRuns" to totalB,
                    "result" to resultLabel.text.toString(),
                    "battingFigures" to battingFigures.mapValues { it.value.toList() },
                    "bowlingFigures" to bowlingFigures.mapValues { it.value.toList() },
                    "status" to "FINALIZED",
                    "ownerUid" to user.uid,
                    "createdBy" to user.uid,
                    "finalizedBy" to user.uid,
                    "createdAt" to com.google.firebase.firestore.FieldValue.serverTimestamp(),
                    "finalizedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                )
                val audit = hashMapOf<String, Any>(
                    "matchId" to matchRef.id,
                    "action" to "FINALIZE",
                    "matchType" to type,
                    "actorUid" to user.uid,
                    "reason" to "Scorecard finalized from RCC app",
                    "timestamp" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                )
                val batch = cloudDb.batch()
                batch.set(matchRef, scorecard)
                batch.set(auditRef, audit)
                batch.commit()
                    .addOnSuccessListener {
                        if (matchInviteId.isBlank()) {
                            saveStatus.text = "Scorecard saved as unverified. Official Stats pending QR verification."
                        } else {
                            saveStatus.text = "Scorecard saved. Verifying captain confirmation..."
                            verifyOfficialMatch(matchRef.id, matchInviteId) { success, message ->
                                saveStatus.text = if (success) "Scorecard verified. This match now counts in official stats."
                                    else "Scorecard saved but remains unverified: $message"
                            }
                        }
                    }
                    .addOnFailureListener { e -> saveStatus.text = "Save failed: ${e.localizedMessage}" }
            }
            addButton(root, "BACK TO DASHBOARD") { showDashboard() }
        }

        fun endInnings() {
            if (finished) return
            scores.add(runs)
            wicketsByInnings.add(wickets)
            if (innings >= inningsCount) {
                finishMatch()
            } else {
                innings++
                runs = 0
                wickets = 0
                legalBalls = 0
                history.clear()
                resultLabel.text = "Innings completed. Next: ${battingTeam(innings)}"
                updateScore()
            }
        }

        fun record(label: String, addRuns: Int, legal: Boolean, wicket: Boolean = false) {
            if (finished) return
            if (wickets >= 10 || (!isTest && legalBalls >= maxOvers * 6)) return
            val batRuns = if (label.startsWith("Wd") || label.startsWith("Nb") || label.startsWith("B") || label.startsWith("Lb") || wicket) 0 else addRuns
            val bowlRuns = if (label.startsWith("B") || label.startsWith("Lb")) 0 else addRuns
            val faced = !label.startsWith("Wd")
            val batter = batterFigure(striker)
            val bowler = bowlerFigure(currentBowler)
            val overEnds = legal && (legalBalls + 1) % 6 == 0
            val oddRuns = addRuns % 2 == 1
            history.add(BallEvent(label, addRuns, if (wicket) 1 else 0, if (legal) 1 else 0,
                striker, currentBowler, batRuns, faced, bowlRuns, if (wicket) 1 else 0, oddRuns xor overEnds))
            runs += addRuns
            batter[0] += batRuns
            if (faced) batter[1]++
            if (batRuns == 4) batter[2]++
            if (batRuns == 6) batter[3]++
            bowler[0] += bowlRuns
            if (legal) bowler[1]++
            if (wicket) { wickets++; bowler[2]++ }
            if (oddRuns) { val t = striker; striker = nonStriker; nonStriker = t }
            if (overEnds) { val t = striker; striker = nonStriker; nonStriker = t }
            if (wicket) toast("Wicket! Change striker to incoming batter.")
            updateScore()
            if (wickets >= 10 || (!isTest && legalBalls >= maxOvers * 6)) {
                endInnings()
            }
        }

        root.addView(inningsLabel)
        if (setupSummary.isNotBlank()) {
            root.addView(TextView(this).apply {
                text = setupSummary
                textSize = 13f
                setTextColor(Color.DKGRAY)
                setPadding(0, dp(4), 0, dp(8))
            })
        }
        val openingPlayersLabel = TextView(this).apply {
            text = if (openingStriker.isNotBlank()) "Opening batters: $openingStriker*  |  $openingNonStriker\nOpening bowler: $openingBowler" else ""
            textSize = 15f
            setTextColor(Color.rgb(0, 90, 130))
            setPadding(0, dp(4), 0, dp(8))
        }
        root.addView(openingPlayersLabel)
        root.addView(scoreLabel)
        root.addView(oversLabel)
        root.addView(runRateLabel)
        root.addView(totalsLabel)
        root.addView(playersStatsLabel)
        addButton(controls, "CHANGE STRIKER") {
            val input = EditText(this).apply { hint = "Incoming batter name"; setText(striker) }
            AlertDialog.Builder(this).setTitle("Set striker").setView(input)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save") { _, _ -> if (input.text.toString().trim().isNotEmpty()) { striker = input.text.toString().trim(); batterFigure(striker); updateScore() } }.show()
        }
        addButton(controls, "CHANGE BOWLER") {
            val input = EditText(this).apply { hint = "Bowler name"; setText(currentBowler) }
            AlertDialog.Builder(this).setTitle("Set bowler").setView(input)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save") { _, _ -> if (input.text.toString().trim().isNotEmpty()) { currentBowler = input.text.toString().trim(); bowlerFigure(currentBowler); updateScore() } }.show()
        }
        val runRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(0, 1, 2, 3, 4, 6).forEach { value ->
            runRow.addView(Button(this).apply {
                text = value.toString()
                setOnClickListener { record(value.toString(), value, true) }
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                }
            })
        }
        controls.addView(runRow)
        addButton(controls, "WICKET") { record("W", 0, true, wicket = true) }
        addButton(controls, "WIDE + additional runs") {
            showExtraRunsDialog("Wide: additional runs") { extra ->
                record(if (extra == 0) "Wd" else "Wd+$extra", 1 + extra, false)
            }
        }
        addButton(controls, "NO BALL + additional runs") {
            showExtraRunsDialog("No Ball: additional runs") { extra ->
                record(if (extra == 0) "Nb" else "Nb+$extra", 1 + extra, false)
            }
        }
        addButton(controls, "UNDO LAST BALL") {
            if (!finished && history.isNotEmpty()) {
                val last = history.removeAt(history.lastIndex)
                runs = (runs - last.runs).coerceAtLeast(0)
                wickets = (wickets - last.wickets).coerceAtLeast(0)
                legalBalls = (legalBalls - last.legalBalls).coerceAtLeast(0)
                if (last.batterName.isNotBlank()) {
                    val b = batterFigure(last.batterName)
                    b[0] = (b[0] - last.batterRuns).coerceAtLeast(0)
                    if (last.facedBall) b[1] = (b[1] - 1).coerceAtLeast(0)
                    if (last.batterRuns == 4) b[2] = (b[2] - 1).coerceAtLeast(0)
                    if (last.batterRuns == 6) b[3] = (b[3] - 1).coerceAtLeast(0)
                }
                if (last.bowlerName.isNotBlank()) {
                    val b = bowlerFigure(last.bowlerName)
                    b[0] = (b[0] - last.bowlerRuns).coerceAtLeast(0)
                    b[1] = (b[1] - last.legalBalls).coerceAtLeast(0)
                    b[2] = (b[2] - last.bowlerWickets).coerceAtLeast(0)
                }
                if (last.swappedStrike) { val t = striker; striker = nonStriker; nonStriker = t }
                updateScore()
            } else toast("No ball to undo")
        }
        addButton(controls, "END INNINGS") { endInnings() }
        root.addView(controls)
        root.addView(resultLabel)
        root.addView(historyLabel)
        updateScore()
        setContentView(root)
    }

}
