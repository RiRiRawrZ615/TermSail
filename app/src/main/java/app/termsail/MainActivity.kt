package app.termsail

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import app.termsail.databinding.ActivityMainBinding
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MainActivity : AppCompatActivity(), Prompter {

    private lateinit var binding: ActivityMainBinding
    private lateinit var hostsFragment: HostsFragment
    private lateinit var connectionsFragment: ConnectionsFragment
    private lateinit var settingsFragment: SettingsFragment
    private var sessionFragment: SessionFragment? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (Build.VERSION.SDK_INT >= 35) {
            // Android 15 enforces edge-to-edge and ignores adjustResize. Pad each screen
            // by hand: status bar on top, nav bar (or the keyboard) at the bottom, so the
            // terminal and bars sit above the IME instead of being covered or shoved.
            WindowCompat.setDecorFitsSystemWindows(window, false)
            ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
                val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                Log.i(TAG, "insets: session=${sessionVisible()} sys=$sys ime=${ime.bottom}")
                if (sessionVisible()) {
                    binding.bottomNav.visibility = View.GONE
                    binding.sessionHost.updatePadding(
                        top = sys.top,
                        bottom = maxOf(sys.bottom, ime.bottom)
                    )
                } else {
                    binding.sessionHost.visibility = View.GONE
                    binding.body.updatePadding(top = sys.top, bottom = ime.bottom)
                    binding.bottomNav.updatePadding(bottom = if (ime.bottom > 0) 0 else sys.bottom)
                }
                insets
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (sessionVisible()) leaveSessionToLanding()
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
            }
        })

        SessionManager.init(this)
        SessionManager.prompter = this

        hostsFragment = HostsFragment()
        connectionsFragment = ConnectionsFragment()
        settingsFragment = SettingsFragment()
        supportFragmentManager.beginTransaction()
            .add(R.id.container, settingsFragment, "settings").hide(settingsFragment)
            .add(R.id.container, connectionsFragment, "connections").hide(connectionsFragment)
            .add(R.id.container, hostsFragment, "hosts")
            .commit()

        binding.bottomNav.setOnItemSelectedListener { item ->
            Prefs.lastTab = when (item.itemId) {
                R.id.nav_connections -> 1
                R.id.nav_settings -> 2
                else -> 0
            }
            when (item.itemId) {
                R.id.nav_vaults -> show(hostsFragment)
                R.id.nav_connections -> show(connectionsFragment)
                R.id.nav_settings -> show(settingsFragment)
            }
            true
        }
        // Open on the tab the user last left; hosts (vaults) is the cold-start default.
        when (Prefs.lastTab) {
            1 -> selectConnectionsTab()
            2 -> binding.bottomNav.selectedItemId = R.id.nav_settings
        }
    }

    private fun show(f: Fragment) {
        supportFragmentManager.beginTransaction()
            .hide(hostsFragment).hide(connectionsFragment).hide(settingsFragment)
            .show(f)
            .commit()
    }

    private fun sessionVisible() = binding.sessionHost.visibility == View.VISIBLE

    private fun selectConnectionsTab() {
        binding.bottomNav.selectedItemId = R.id.nav_connections
    }

    /** Open (or reuse) the on-device local shell session view. */
    fun openLocal() {
        Log.i(TAG, "openLocal")
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val frag = sessionFragment ?: SessionFragment().also {
            sessionFragment = it
            supportFragmentManager.beginTransaction()
                .add(R.id.sessionHost, it, "session")
                .commit()
        }
        binding.sessionHost.visibility = View.VISIBLE
        ViewCompat.requestApplyInsets(binding.root)
        // Same synchronous-transaction reasoning as openHost above.
        supportFragmentManager.executePendingTransactions()
        frag.openLocal()
    }

    /** Open a terminal and switch to the full-screen session view. forceNew skips
     *  the reuse-existing-session path (long-press Connect now). */
    fun openHost(h: HostConfig, forceNew: Boolean = false) {
        Log.i(TAG, "openHost ${h.user}@${h.host}:${h.port}")
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val frag = sessionFragment ?: SessionFragment().also {
            sessionFragment = it
            supportFragmentManager.beginTransaction()
                .add(R.id.sessionHost, it, "session")
                .commit()
        }
        binding.sessionHost.visibility = View.VISIBLE
        ViewCompat.requestApplyInsets(binding.root)
        // Apply the add-transaction synchronously: posting openHost let the fragment's
        // onStart observe zero sessions and auto-leave back to the landing before the
        // session existed (verified on-device 2026-12-09 via logcat + screenshot).
        supportFragmentManager.executePendingTransactions()
        frag.openHost(h, forceNew)
    }

    /** Leave the session view back to the landing; vaults is RiRi's default tab. */
    fun leaveSessionToLanding() {
        Log.i(TAG, "leaveSessionToLanding visible=${sessionVisible()}")
        if (!sessionVisible()) return
        binding.sessionHost.visibility = View.GONE
        ViewCompat.requestApplyInsets(binding.root)
        binding.bottomNav.selectedItemId = R.id.nav_vaults
    }

    fun refreshHostsList() {
        if (this::hostsFragment.isInitialized) hostsFragment.refresh()
    }

    fun applyHotkeysInConnections() {
        sessionFragment?.applyHotkeysVisibility()
    }

    private val askNotifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* denial is fine: sessions still run, the ongoing notification just stays hidden */ }

    // ------------------------------------------------------------------ Prompter

    override fun confirmHost(host: String, port: Int, fingerprint: String): Boolean {
        val latch = CountDownLatch(1)
        val answer = AtomicBoolean(false)
        mainHandler.post {
            try {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.confirm_title)
                    .setMessage("$host:$port\n\nSHA256 $fingerprint\n\nTrust this host key and continue?")
                    .setCancelable(false)
                    .setPositiveButton(R.string.trust) { _: android.content.DialogInterface, _: Int ->
                        answer.set(true); latch.countDown()
                    }
                    .setNegativeButton(R.string.reject) { _: android.content.DialogInterface, _: Int ->
                        answer.set(false); latch.countDown()
                    }
                    .show()
            } catch (e: Exception) {
                latch.countDown()
            }
        }
        latch.await(180, TimeUnit.SECONDS)
        return answer.get()
    }

    override fun askPassword(label: String): String? {
        val latch = CountDownLatch(1)
        val result = AtomicReference<String?>(null)
        mainHandler.post {
            try {
                val input = EditText(this)
                input.inputType = EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_VARIATION_PASSWORD
                input.hint = getString(R.string.password)
                val pad = (24 * resources.displayMetrics.density).toInt()
                val container = FrameLayout(this)
                container.setPadding(pad, pad / 2, pad, 0)
                container.addView(input)
                MaterialAlertDialogBuilder(this)
                    .setTitle("Password for $label")
                    .setView(container)
                    .setCancelable(false)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        result.set(input.text.toString()); latch.countDown()
                    }
                    .setNegativeButton(R.string.cancel) { _, _ ->
                        result.set(null); latch.countDown()
                    }
                    .show()
                input.requestFocus()
            } catch (e: Exception) {
                latch.countDown()
            }
        }
        latch.await(300, TimeUnit.SECONDS)
        return result.get()
    }

    private companion object {
        const val TAG = "TermSailUI"
    }
}