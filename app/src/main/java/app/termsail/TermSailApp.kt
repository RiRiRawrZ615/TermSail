package app.termsail

import android.app.Application

class TermSailApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        HostRepository.init(this)
        SnippetStore.init(this)
        KeychainStore.init(this)
        // Android already has a provider called "BC", so the bundled Bouncy Castle can never
        // register itself under that name. Keep SSHJ from pinning all of its crypto lookups to
        // it. See SshCrypto for the full reasoning.
        SshCrypto.install()
    }
}
