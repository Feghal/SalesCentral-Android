package com.salescentral.sdk

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.google.android.play.core.integrity.model.IntegrityErrorCode

/**
 * Whether the apps Play Integrity runs through — the Play Store and Google
 * Play services — are on this phone (1.9.1).
 *
 * On a phone without them (a Huawei without Google services, a China-market
 * phone) Play Integrity does not say so: it answers `INTERNAL_ERROR` (-100) or
 * never answers (0), Google's "try again" codes, and a server can only ask
 * such a phone to retry — forever. [PlayIntegrityAttestService] asks this
 * first and reports what is missing with Google's own codes for it, which a
 * server that admits phones Play Integrity cannot vouch for lets in.
 *
 * Never guesses "missing": a lookup that cannot answer counts as present, so
 * Play is asked as before. A wrong "missing" would start a phone that has
 * Google Play as an unverified user, without its signup credits.
 */
internal fun interface GooglePlayPresence {

    /**
     * `PLAY_STORE_NOT_FOUND` (-2) when the Play Store is not installed or is
     * disabled, else `PLAY_SERVICES_NOT_FOUND` (-6) when Play services is
     * not, else null.
     */
    fun missingCode(): Int?

    companion object {
        const val PLAY_STORE = "com.android.vending"
        const val PLAY_SERVICES = "com.google.android.gms"

        /**
         * Over [installedAndEnabled]: true when the package is installed and
         * enabled, false when it is not installed or is disabled, null when
         * the lookup could not tell.
         */
        fun fromLookup(installedAndEnabled: (String) -> Boolean?): GooglePlayPresence = GooglePlayPresence {
            when {
                installedAndEnabled(PLAY_STORE) == false -> IntegrityErrorCode.PLAY_STORE_NOT_FOUND
                installedAndEnabled(PLAY_SERVICES) == false -> IntegrityErrorCode.PLAY_SERVICES_NOT_FOUND
                else -> null
            }
        }

        /**
         * The phone's package manager. Both packages are declared in the
         * SDK's manifest `<queries>`: Android 11+ hides any other app from a
         * lookup that does not, and every phone would look like it had no
         * Play Store.
         */
        fun of(context: Context): GooglePlayPresence {
            val packageManager = context.applicationContext.packageManager
            return fromLookup { pkg ->
                try {
                    val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        packageManager.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
                    } else {
                        @Suppress("DEPRECATION")
                        packageManager.getApplicationInfo(pkg, 0)
                    }
                    info.enabled
                } catch (_: PackageManager.NameNotFoundException) {
                    false
                } catch (_: Exception) {
                    null
                }
            }
        }
    }
}
