package app.pinky.companion

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log

/**
 * Keeps the phone-control prerequisites ready by default:
 *  - enables Pinky's accessibility service when WRITE_SECURE_SETTINGS is
 *    available (granted once over adb on devices that require it);
 *  - starts the accessibility service's on-phone mode and the Go core before
 *    voice/text commands are routed to it.
 */
object SystemSetup {
    private const val TAG = "PinkySetup"

    fun accessibilityComponent(context: Context): ComponentName =
        ComponentName(context.applicationContext, PinkyAccessibilityService::class.java)

    fun accessibilityEnabled(context: Context): Boolean {
        val cr = context.applicationContext.contentResolver
        val enabled = Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
        if (!enabled) return false
        val list = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val component = accessibilityComponent(context)
        val flat = component.flattenToString()
        val short = component.flattenToShortString()
        return list.split(':').any { it.equals(flat, true) || it.equals(short, true) }
    }

    /**
     * Enables the accessibility service directly when this app has
     * WRITE_SECURE_SETTINGS. Returns whether the service is enabled after
     * the attempt. Without that permission Android requires the user to
     * confirm it in system settings.
     */
    fun tryEnableAccessibility(context: Context): Boolean {
        if (accessibilityEnabled(context)) return true
        val app = context.applicationContext
        if (app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        return try {
            val cr = app.contentResolver
            val component = accessibilityComponent(app)
            val flat = component.flattenToString()
            val short = component.flattenToShortString()
            val current = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            val entries = current.split(':').filter { it.isNotBlank() }.toMutableList()
            if (entries.none { it.equals(flat, true) || it.equals(short, true) }) entries.add(flat)
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, entries.joinToString(":"))
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            Log.i(TAG, "accessibility service enabled directly")
            accessibilityEnabled(app)
        } catch (e: Exception) {
            Log.w(TAG, "could not enable accessibility directly", e)
            false
        }
    }

    /** Whether the core control socket answers right now. */
    fun coreReachable(): Boolean = try {
        CoreClient.call(CoreClient.cmd("state"))
        true
    } catch (_: Exception) {
        false
    }

    /**
     * Makes the control core reachable before a voice/text instruction is
     * sent. The core always lives in the accessibility service's process:
     * this process only enables the service and asks it (over the companion
     * socket) to turn on-phone mode on, which starts the core there. A core
     * started in this process would own no device driver and only steal the
     * control socket. Returns whether the core answers.
     */
    fun ensureCore(context: Context): Boolean {
        val app = context.applicationContext
        CoreClient.speak(app)
        tryEnableAccessibility(app)
        ensureDefaultModel(app)
        if (coreReachable()) return true
        // Ask the service process to start its core. The service binds its
        // companion socket when the accessibility service comes up; until
        // then setOnPhone throws, which we use as "still coming up".
        val deadline = System.currentTimeMillis() + 6000
        while (System.currentTimeMillis() < deadline) {
            try {
                val reply = CoreClient.setOnPhone(true)
                val coreError = reply.optString("core_error")
                if (coreError.isNotEmpty()) Log.w(TAG, "on-phone core start: $coreError")
            } catch (e: Exception) {
                Log.d(TAG, "accessibility companion socket unavailable yet: ${e.message}")
            }
            if (coreReachable()) return true
            Thread.sleep(400)
        }
        return false
    }

    /**
     * First-run fallback for 小乖's phone control: if the user has not
     * configured a model key yet, point the core at the same relay already
     * used by the voice/text endpoints. An existing user configuration is
     * never overwritten.
     */
    fun ensureDefaultModel(context: Context) {
        try {
            val settings = TaskSettings(context)
            val secrets = Secrets(context)
            if (secrets.has(settings.keyName()) || settings.keyOptional()) return
            if (settings.baseUrl().isNotEmpty() && settings.modelSet().isNotEmpty()) return
            settings.service = ModelServices.CUSTOM_OPENAI
            settings.setBaseUrl(ModelServices.CUSTOM_OPENAI, VoiceApi.BASE_URL)
            settings.setModel(ModelServices.CUSTOM_OPENAI, VoiceApi.CONTROL_MODEL)
            if (VoiceApi.KEY.isNotBlank()) {
                secrets.save(settings.keyName(), VoiceApi.KEY)
                Log.i(TAG, "seeded default phone-control model")
            } else {
                Log.i(TAG, "default phone-control model selected; API key must be configured")
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not seed default phone-control model", e)
        }
    }

    fun notificationsAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    fun installPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return context.packageManager.canRequestPackageInstalls()
    }

    fun openInstallPermission(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (_: Exception) {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun openNotificationSettings(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (_: Exception) {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
