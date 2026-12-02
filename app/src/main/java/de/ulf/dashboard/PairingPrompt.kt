package de.ulf.dashboard

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Prompt on the board for a browser asking for portal access. It shows the code the browser shows too,
 * so one can tell the request apart from someone else's, and hides itself when the request expires.
 */
class PairingPrompt(
    context: Context,
    private val onApprove: (String) -> Unit,
    private val onReject: (String) -> Unit,
) : FrameLayout(context) {
    private val handler = Handler(Looper.getMainLooper())
    private val autoHide = Runnable { hide() }
    private val client = TextView(context).apply { textSize = 18f; setTextColor(MUTED); gravity = Gravity.CENTER }
    private val code = TextView(context).apply { textSize = 64f; setTextColor(WHITE); gravity = Gravity.CENTER; letterSpacing = 0.2f }
    private var requestId: String? = null

    init {
        visibility = View.GONE
        setBackgroundColor(SCRIM)
        isClickable = true // the rotation underneath must not react to taps while the prompt is open
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply { setColor(PANEL); cornerRadius = dp(16).toFloat() }
            setPadding(dp(40), dp(32), dp(40), dp(32))
            addView(TextView(context).apply { text = "Zugriff auf die Einstellungen"; textSize = 26f; setTextColor(WHITE); gravity = Gravity.CENTER })
            addView(client, column(12))
            addView(code, column(24))
            addView(TextView(context).apply {
                text = "Nur erlauben, wenn im Browser derselbe Code steht."
                textSize = 16f; setTextColor(MUTED); gravity = Gravity.CENTER
            }, column(8))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                addView(Button(context).apply { text = "Ablehnen"; textSize = 18f; setOnClickListener { decide(onReject) } })
                addView(Button(context).apply { text = "Erlauben"; textSize = 18f; setOnClickListener { decide(onApprove) } },
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(24) })
            }, column(32))
        }
        addView(card, LayoutParams(dp(CARD_WIDTH_DP), LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    /** Shows [request], replacing a prompt that is already open, or hides the prompt for null. */
    fun show(request: PairingRequest?) {
        handler.removeCallbacks(autoHide)
        if (request == null) {
            hide()
            return
        }
        requestId = request.id
        client.text = request.client
        code.text = request.code
        visibility = View.VISIBLE
        bringToFront()
        handler.postDelayed(autoHide, (request.expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
    }

    private fun decide(action: (String) -> Unit) {
        val id = requestId ?: return
        hide()
        action(id)
    }

    private fun hide() {
        handler.removeCallbacks(autoHide)
        requestId = null
        visibility = View.GONE
    }

    private fun column(topMarginDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(topMarginDp) }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val CARD_WIDTH_DP = 520
        const val WHITE = 0xFFFFFFFF.toInt()
        const val MUTED = 0xFFAAB2C0.toInt()
        const val PANEL = 0xFF1E222B.toInt()
        const val SCRIM = 0xB0000000.toInt()
    }
}
