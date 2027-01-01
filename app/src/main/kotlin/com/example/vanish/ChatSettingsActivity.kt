package com.example.vanish

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.vanish.ui.CircularSlider
import com.example.vanish.ui.VerticalVanishSwitch
import kotlinx.coroutines.launch
import kotlin.math.abs

class ChatSettingsActivity : AppCompatActivity() {

    private lateinit var friendId: String
    private var contact: Contact? = null
    
    private lateinit var circularSlider: CircularSlider
    private lateinit var btnMaxMessages: TextView
    private lateinit var btnVanishRate: TextView
    private lateinit var swForcePrivacy: VerticalVanishSwitch
    private lateinit var swHideInRecents: VerticalVanishSwitch
    private lateinit var swGhostMode: androidx.appcompat.widget.SwitchCompat
    private lateinit var ghostPage1: View
    private lateinit var ghostPage2: View
    private lateinit var dot1: View
    private lateinit var dot2: View
    private lateinit var etPasskey: EditText
    private lateinit var tvPasskeyMask: TextView
    
    private var currentTabIsMaxMessages = true
    private var tempMaxMessages = 0
    private var tempVanishRate = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        com.example.vanish.ui.VanishTheme.apply(this)
        
        if (CustomizationStorage.isStealthModeEnabled(this)) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }
        
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat_settings)

        friendId = intent.getStringExtra("friendId") ?: ""
        
        setupViews()
        loadData()
    }

    private fun setupViews() {
        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }
        
        circularSlider = findViewById(R.id.circular_slider)
        btnMaxMessages = findViewById(R.id.btn_max_messages)
        btnVanishRate = findViewById(R.id.btn_vanish_rate)
        swForcePrivacy = findViewById(R.id.sw_force_privacy)
        swHideInRecents = findViewById(R.id.sw_hide_in_recents)
        swGhostMode = findViewById(R.id.sw_hide_everywhere)
        ghostPage1 = findViewById(R.id.ghost_mode_page_1)
        ghostPage2 = findViewById(R.id.ghost_mode_page_2)
        dot1 = findViewById(R.id.dot_1)
        dot2 = findViewById(R.id.dot_2)
        etPasskey = findViewById(R.id.et_passkey)
        tvPasskeyMask = findViewById(R.id.tv_passkey_mask)

        circularSlider.onValueChanged = { newValue ->
            if (currentTabIsMaxMessages) tempMaxMessages = newValue
            else tempVanishRate = newValue
        }

        btnMaxMessages.setOnClickListener {
            currentTabIsMaxMessages = true
            btnMaxMessages.setBackgroundResource(R.drawable.bg_segmented_item_selected)
            btnVanishRate.setBackgroundResource(android.R.color.transparent)
            circularSlider.value = tempMaxMessages
        }

        btnVanishRate.setOnClickListener {
            currentTabIsMaxMessages = false
            btnVanishRate.setBackgroundResource(R.drawable.bg_segmented_item_selected)
            btnMaxMessages.setBackgroundResource(android.R.color.transparent)
            circularSlider.value = tempVanishRate
        }

        // Professional logic: Switch only toggles state, manual swipe for passkey
        tvPasskeyMask.setOnClickListener {
            tvPasskeyMask.visibility = View.GONE
            etPasskey.visibility = View.VISIBLE
            etPasskey.requestFocus()
        }

        setupSwipeDetector()

        findViewById<Button>(R.id.btn_sync).setOnClickListener { saveData() }
    }

    private fun setupSwipeDetector() {
        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (abs(velocityX) > abs(velocityY)) {
                    if (velocityX < 0) showPage(2) else showPage(1)
                    return true
                }
                return false
            }
        })

        findViewById<View>(R.id.ghost_card_container).setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
        }
    }

    private fun showPage(page: Int) {
        if (page == 1) {
            ghostPage1.visibility = View.VISIBLE
            ghostPage2.visibility = View.GONE
            dot1.setBackgroundResource(R.drawable.dot_white)
            dot2.setBackgroundResource(R.drawable.dot_grey)
        } else {
            ghostPage1.visibility = View.GONE
            ghostPage2.visibility = View.VISIBLE
            dot1.setBackgroundResource(R.drawable.dot_grey)
            dot2.setBackgroundResource(R.drawable.dot_white)
        }
    }

    private fun loadData() {
        lifecycleScope.launch {
            try {
                contact = ContactStorage.getContacts(this@ChatSettingsActivity).find { it.id == friendId }
                contact?.let { c ->
                    findViewById<TextView>(R.id.tv_title).text = c.name
                    tempMaxMessages = c.maxMessages
                    tempVanishRate = c.vanishRate
                    circularSlider.value = tempMaxMessages
                    
                    swForcePrivacy.isChecked = c.forcePrivacy
                    swHideInRecents.isChecked = c.hideInRecents
                    swGhostMode.isChecked = c.hideEverywhere
                    
                    if (c.passkey != null) {
                        tvPasskeyMask.text = "••••••••"
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun saveData() {
        val passkeyText = etPasskey.text.toString().trim()
        val isGhostActive = swGhostMode.isChecked
        
        // Validation: If Ghost Mode is active, must have a passkey (either new or existing)
        if (isGhostActive && passkeyText.isEmpty() && contact?.passkey == null) {
            Toast.makeText(this, "Set a Passkey for Ghost Mode", Toast.LENGTH_SHORT).show()
            showPage(2)
            return
        }

        val newPasskey = if (isGhostActive && passkeyText.isNotEmpty()) {
            SecurityUtils.hashId(passkeyText)
        } else if (isGhostActive) {
            contact?.passkey
        } else {
            null
        }

        contact?.let { old ->
            val updated = old.copy(
                maxMessages = tempMaxMessages,
                vanishRate = tempVanishRate,
                forcePrivacy = swForcePrivacy.isChecked,
                hideInRecents = swHideInRecents.isChecked,
                hideEverywhere = swGhostMode.isChecked,
                passkey = newPasskey
            )
            lifecycleScope.launch {
                ContactStorage.updateContact(this@ChatSettingsActivity, old, updated)
                Toast.makeText(this@ChatSettingsActivity, "Settings Synced", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }
}
