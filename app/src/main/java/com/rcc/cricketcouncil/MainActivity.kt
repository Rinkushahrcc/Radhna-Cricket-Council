package com.rcc.cricketcouncil

import android.app.Activity
import android.os.Bundle
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.*

class MainActivity : Activity() {
    private lateinit var root: LinearLayout

    private data class BallEvent(
        val label: String,
        val runs: Int,
        val wickets: Int,
        val legalBalls: Int
    )

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showLogin()
    }

    private fun newScreen(titleText: String): LinearLayout {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            setBackgroundColor(Color.rgb(245, 247, 249))
        }
        layout.addView(TextView(this).apply {
            text = titleText
            textSize = 23f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(18), dp(10), dp(18))
            setBackgroundColor(Color.rgb(13, 29, 51))
        })
        return layout
    }

    private fun addButton(parent: LinearLayout, label: String, action: () -> Unit) {
        parent.addView(Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { action() }
        })
    }

    private fun showLogin() {
        root = newScreen("RADHNA CRICKET COUNCIL")
        root.addView(EditText(this).apply {
            hint = "Mobile number"
            inputType = 3
        })
        addButton(root, "SEND OTP") {
            toast("OTP service setup is pending")
        }
        addButton(root, "PREVIEW RCC DASHBOARD") { showDashboard() }
        setContentView(root)
    }

    private fun showDashboard() {
        root = newScreen("RCC CRICKET COUNCIL")
        addButton(root, "SCHEME MATCH") { showSchemeSetup() }
        listOf(
            "LIMITED OVER MATCH",
            "TEST MATCH",
            "PLAYER PROFILES & STATS",
            "TOURNAMENTS & RANKINGS",
            "SETTINGS"
        ).forEach { item ->
            addButton(root, item) { toast("$item - Coming soon") }
        }
        setContentView(root)
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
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

        root = newScreen("SCHEME MATCH")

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
        addButton(controls, "WIDE (+1, ball not counted)") { record("Wd", 1, false) }
        addButton(controls, "NO BALL (+1, ball not counted)") { record("Nb", 1, false) }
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
        addButton(root, "END MATCH") {
            if (!finished) {
                finished = true
                controls.visibility = View.GONE
                resultLabel.text = if (runs >= target) "YOU WIN!" else "MATCH ENDED"
                addButton(root, "BACK TO DASHBOARD") { showDashboard() }
            }
        }

        updateScore()
        setContentView(root)
    }
}
