package app.termsail

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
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
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (Build.VERSION.SDK_INT >= 35) {
            // Android 15 enforces edge-to-edge and ignores adjustResize, so pad the
            // content for system bars and the IME by hand. This reproduces the old
            // resize behaviour: the terminal shrinks above the keyboard instead of
            // being covered by it. Below 35 the manifest's adjustResize still applies.
            WindowCompat.setDecorFitsSystemWindows(window, false)
            ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
                val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                v.updatePadding(top = sys.top, bottom = maxOf(sys.bottom, ime.bottom))
                insets
            }
        }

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
            when (item.itemId) {
                R.id.nav_vaults -> show(hostsFragment)
                R.id.nav_connections -> show(connectionsFragment)
                R.id.nav_settings -> show(settingsFragment)
            }
            true
        }
    }

    private fun show(f: Fragment) {
        supportFragmentManager.beginTransaction()
            .hide(hostsFragment).hide(connectionsFragment).hide(settingsFragment)
            .show(f)
            .commit()
    }

    private val askNotifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* denial is fine: sessions still run, the ongoing notification just stays hidden */ }

    fun selectConnectionsTab() {
        binding.bottomNav.selectedItemId = R.id.nav_connections
    }

    fun openHost(h: HostConfig) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val s = SessionManager.openHost(h)
        selectConnectionsTab()
        mainHandler.post {
            if (this::connectionsFragment.isInitialized) connectionsFragment.selectSession(s.id)
        }
    }

    fun refreshHostsList() {
        if (this::hostsFragment.isInitialized) hostsFragment.refresh()
    }

    fun applyHotkeysInConnections() {
        if (this::connectionsFragment.isInitialized) connectionsFragment.applyHotkeysVisibility()
    }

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
}
