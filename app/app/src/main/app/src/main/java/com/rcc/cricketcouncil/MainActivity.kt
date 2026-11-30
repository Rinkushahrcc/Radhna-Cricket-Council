package com.rcc.cricketcouncil

import android.app.Activity
import android.os.Bundle
import android.graphics.Color
import android.view.Gravity
import android.widget.*

class MainActivity : Activity() {
    private val navy = Color.rgb(13, 29, 51)
    private val green = Color.rgb(28, 112, 76)
    private var hindi = false
    private lateinit var root: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showLogin()
    }

    private fun setup(title: String) {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 28, 24, 24)
            setBackgroundColor(Color.rgb(245, 247, 249))
        }
        val header = TextView(this).apply {
            text = title
            textSize = 24f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(12, 22, 12, 22)
            setBackgroundColor(navy)
        }
        root.addView(header)
        setContentView(root)
    }

    private fun addText(value: String, size: Float = 16f) {
        root.addView(TextView(this).apply {
            text = value
            textSize = size
            setTextColor(navy)
            setPadding(4, 14, 4, 8)
        })
    }

    private fun addButton(value: String, action: () -> Unit) {
        root.addView(Button(this).apply {
            text = value
            setTextColor(Color.WHITE)
            setBackgroundColor(green)
            setOnClickListener { action() }
        })
    }

    private fun showLogin() {
        setup("RADHNA CRICKET COUNCIL")
        addText(if (hindi) "मोबाइल नंबर से लॉगिन" else "Login with mobile number", 20f)
        val phone = EditText(this).apply {
            hint = if (hindi) "मोबाइल नंबर" else "Mobile number"
            inputType = 3
        }
        root.addView(phone)
        addButton(if (hindi) "OTP भेजें (सेटअप बाकी है)" else "Send OTP (setup required)") {
            Toast.makeText(this, if (hindi) "SMS OTP सेवा अभी जोड़ी नहीं गई है।" else "SMS OTP service is not connected yet.", Toast.LENGTH_LONG).show()
        }
        addText(if (hindi) "यह शुरुआती प्रोटोटाइप है। असली OTP लॉगिन के लिए सुरक्षित सर्वर और SMS सत्यापन जोड़ना होगा।" else "Starter prototype. Secure backend and SMS verification must be connected for real OTP login.")
        addButton(if (hindi) "डेमो डैशबोर्ड देखें" else "Preview demo dashboard") { showDashboard() }
    }

    private fun showDashboard() {
        setup("RCC • ${if (hindi) "क्रिकेट परिषद" else "CRICKET COUNCIL"}")
        addText(if (hindi) "स्वागत है" else "Welcome to Radhna Cricket Council", 20f)
        addText(if (hindi) "मैच के प्रकार" else "MATCH TYPES", 14f)
        addButton(if (hindi) "स्कीम मैच" else "Scheme Match") { showInfo("Scheme Match") }
        addButton(if (hindi) "सीमित ओवर मैच" else "Limited Over Match") { showInfo("Limited Over Match") }
        addButton(if (hindi) "टेस्ट मैच" else "Test Match") { showInfo("Test Match") }
        addButton(if (hindi) "खिलाड़ी प्रोफाइल और आंकड़े" else "Player Profiles & Stats") { showInfo("Player Profiles & Stats") }
        addButton(if (hindi) "टूर्नामेंट और रैंकिंग" else "Tournaments & Rankings") { showInfo("Tournaments & Rankings") }
        addButton(if (hindi) "सेटिंग्स" else "Settings") { showSettings() }
    }

    private fun showInfo(section: String) {
        setup(section.uppercase())
        addText(if (hindi) "यह सेक्शन अगले विकास चरण में जोड़ा जाएगा।" else "This section will be implemented in the next development phase.")
        addButton(if (hindi) "वापस" else "Back") { showDashboard() }
    }

    private fun showSettings() {
        setup(if (hindi) "सेटिंग्स" else "SETTINGS")
        addText(if (hindi) "भाषा चुनें" else "Choose language")
        addButton("English") { hindi = false; showDashboard() }
        addButton("हिन्दी") { hindi = true; showDashboard() }
        addButton(if (hindi) "वापस" else "Back") { showDashboard() }
    }
}
