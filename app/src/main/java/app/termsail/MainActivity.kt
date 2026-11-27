package app.termsail

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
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

    fun selectConnectionsTab() {
        binding.bottomNav.selectedItemId = R.id.nav_connections
    }

    fun openHost(h: HostConfig) {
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
