package app.inkhome.integration.cloudsync

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import app.inkhome.HomeActivity
import app.inkhome.MainActivity

/**
 * Lightweight browser OAuth callback trampoline for `inkhome://oauth/yandex`
 * and `inkhome://oauth/google`. Hands the redirect URI to [CloudSyncSession],
 * clears sensitive intent data, and returns to the active InkHome host
 * ([HomeActivity] when InkHome is default HOME, or [MainActivity] in preview).
 */
class CloudAuthActivity : Activity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(app.inkhome.i18n.AppLanguageStore.apply(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(incoming: Intent?) {
        val rawUri = incoming?.dataString
        incoming?.data = null
        if (!rawUri.isNullOrBlank() && !rawUri.equals(LoopbackOAuthServer.RETURN_DEEP_LINK, ignoreCase = true)) {
            CloudSyncSession.get(this).handleOAuthCallback(rawUri)
        }
        val target = resolveReturnHost()
        val returnIntent = Intent(this, target)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching { startActivity(returnIntent) }
        finish()
    }

    private fun resolveReturnHost(): Class<out Activity> {
        lastHostClass?.let { return it }
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        @Suppress("DEPRECATION")
        val resolved = runCatching {
            packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull()
        return if (resolved?.activityInfo?.packageName == packageName) {
            HomeActivity::class.java
        } else {
            MainActivity::class.java
        }
    }

    companion object {
        @Volatile
        internal var lastHostClass: Class<out Activity>? = null
    }
}
