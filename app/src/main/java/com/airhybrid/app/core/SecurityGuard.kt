package com.airhybrid.app.core

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import com.airhybrid.app.BuildConfig
import java.security.MessageDigest

/**
 * Anti-Tamper package & APK signing certificate integrity guard.
 * Allows debug builds during local development and strictly enforces our official
 * release signing certificate SHA-256 on release APKs.
 */
object SecurityGuard {

    private const val EXPECTED_PACKAGE_NAME = "com.airhybrid.app"
    private const val RELEASE_CERT_SHA256 =
        "BF54CAEEF41D09F06D19C03A8A692273A4586E7C818C63F9506847C33CC1F34E"

    fun verifyAppIntegrity(context: Context): Boolean {
        if (context.packageName != EXPECTED_PACKAGE_NAME) return false
        if (BuildConfig.DEBUG) return true

        val isDebuggableFlag = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (isDebuggableFlag) return false

        return isOfficialReleaseSignature(context)
    }

    fun isOfficialReleaseSignature(context: Context): Boolean {
        val hashes = readSigningSha256Hexes(context)
        return hashes.any { it.equals(RELEASE_CERT_SHA256, ignoreCase = true) }
    }

    @Suppress("DEPRECATION")
    private fun readSigningSha256Hexes(context: Context): List<String> {
        return runCatching {
            val pm = context.packageManager
            val signatures: Array<Signature> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                val signingInfo = info.signingInfo ?: return emptyList()
                if (signingInfo.hasMultipleSigners()) {
                    signingInfo.apkContentsSigners
                } else {
                    signingInfo.signingCertificateHistory
                }
            } else {
                val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                info.signatures ?: emptyArray()
            }
            val md = MessageDigest.getInstance("SHA-256")
            signatures.map { sig ->
                md.digest(sig.toByteArray()).joinToString("") { "%02X".format(it) }
            }
        }.getOrDefault(emptyList())
    }
}
