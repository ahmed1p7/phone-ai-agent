package com.eiko.app

import androidx.appcompat.app.AppCompatActivity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast

/**
 * الجزء 2 — شاشة الإقران:
 * الرمز يظهر مقنّعاً افتراضياً (لا يظهر في لقطات الشاشة ولا لعيون الآخرين)،
 * نقرة واحدة تكشفه ثم نقرة أخرى تخفيه، وزر النسخ يحمله إلى Termux مباشرة.
 */
class PairingActivity : AppCompatActivity() {

    private var revealed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pairing)

        val token = AuthToken.get(this)
        val tokenText = findViewById<TextView>(R.id.tokenText)
        val revealHint = findViewById<TextView>(R.id.tokenRevealHint)

        render(tokenText, revealHint, token)

        tokenText.setOnClickListener {
            revealed = !revealed
            render(tokenText, revealHint, token)
        }

        findViewById<Button>(R.id.btnCopyToken).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Eiko pairing token", token))
            Toast.makeText(this, R.string.token_copied, Toast.LENGTH_SHORT).show()
        }
    }

    /** عرض الرمز مقنّعاً أو مكشوفاً حسب الحالة */
    private fun render(tokenText: TextView, hint: TextView, token: String) {
        if (revealed) {
            tokenText.text = token
            hint.text = getString(R.string.token_tap_to_hide)
        } else {
            tokenText.text = TokenDisplay.masked(token)
            hint.text = getString(R.string.token_tap_to_reveal)
        }
    }
}
