package com.rcc.cricketcouncil

import android.app.Activity
import android.os.Bundle
import android.graphics.Color
import android.view.Gravity
import android.widget.*

class MainActivity : Activity() {
    private var hindi = false
    private lateinit var root: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showLogin()
    }

    private fun showLogin() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 30, 24, 24)
            setBackgroundColor(Color.rgb(245, 247, 249))
        }

        val title = TextView(this).apply {
            text = "RADHNA CRICKET COUNCIL"
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(12, 25, 12, 25)
            setBackgroundColor(Color.rgb(13, 29, 51))
        }
        root.addView(title)

        val phone = EditText(this).apply {
            hint = "Mobile number"
            inputType = 3
        }
        root.addView(phone)

        val login = Button(this).apply {
            text = "Send OTP"
            setOnClickListener {
                Toast.makeText(
                    this@MainActivity,
                    "OTP service setup is pending",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        root.addView(login)

        val demo = Button(this).apply {
            text = "Preview RCC Dashboard"
            setOnClickListener { showDashboard() }
        }
        root.addView(demo)

        setContentView(root)
    }

    private fun showDashboard() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }

        val heading = TextView(this).apply {
            text = "RCC CRICKET COUNCIL"
            textSize = 24f
            setTextColor(Color.rgb(13, 29, 51))
        }
        root.addView(heading)

        listOf(
            "Scheme Match",
            "Limited Over Match",
            "Test Match",
            "Player Profiles & Stats",
            "Tournaments & Rankings",
            "Settings"
        ).forEach { item ->
            root.addView(Button(this).apply {
                text = item
                setOnClickListener {
                    Toast.makeText(
                        this@MainActivity,
                        "$item - Coming soon",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            })
        }

        setContentView(root)
    }
}
