package com.example.pc.update

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName

data class UpdateFlags(
    @SerializedName("ads_enabled") val adsEnabled: Boolean = false,
    @SerializedName("paywall_enabled") val paywallEnabled: Boolean = false,
    @SerializedName("kill_switch") val killSwitch: Boolean = false,
    @SerializedName("kill_message") val killMessage: String = ""
)

data class UpdateCheckResponse(
    @SerializedName("platform") val platform: String = "android",
    @SerializedName("latest_version") val latestVersion: String = "",
    @SerializedName("latest_code") val latestCode: Int = 0,
    @SerializedName("min_supported_version") val minSupportedVersion: String = "",
    @SerializedName("min_supported_code") val minSupportedCode: Int = 0,
    @SerializedName("force_update") val forceUpdate: Boolean = false,
    @SerializedName("update_available") val updateAvailable: Boolean = false,
    @SerializedName("download_url") val downloadUrl: String = "",
    @SerializedName("changelog") val changelog: String = "",
    @SerializedName("notice") val notice: String = "",
    @SerializedName("grace_days") val graceDays: Int = 7,
    @SerializedName("server_time") val serverTime: Long = 0L,
    @SerializedName("flags") val flags: UpdateFlags? = null
)

data class CachedUpdateState(
    val firstRunAt: Long,
    val lastVerifiedAt: Long,
    val graceDays: Int = 7,
    val minSupportedCode: Int = 0,
    val minSupportedVersion: String = "",
    val latestCode: Int = 0,
    val latestVersion: String = "",
    val downloadUrl: String = "",
    val changelog: String = "",
    val killSwitch: Boolean = false,
    val killMessage: String = ""
)

sealed class UpdateDecision {
    object UpToDate : UpdateDecision()
    data class SoftUpdate(
        val latestVersion: String,
        val changelog: String,
        val notice: String,
        val downloadUrl: String
    ) : UpdateDecision()

    data class ForceUpdate(
        val latestVersion: String,
        val minSupportedVersion: String,
        val changelog: String,
        val downloadUrl: String
    ) : UpdateDecision()

    data class KillSwitch(
        val message: String
    ) : UpdateDecision()

    data class OfflineGraceExpired(
        val graceDays: Int
    ) : UpdateDecision()
}

object UpdatePolicy {

    const val DEFAULT_GRACE_DAYS = 7
    const val SECONDS_PER_DAY = 86400L

    /**
     * Evaluate decision when online response was received (primary or fallback).
     */
    fun evaluateOnline(
        currentCode: Int,
        response: UpdateCheckResponse
    ): UpdateDecision {
        val flags = response.flags
        if (flags?.killSwitch == true) {
            return UpdateDecision.KillSwitch(flags.killMessage)
        }
        val minCode = response.minSupportedCode
        if (response.forceUpdate || (minCode > 0 && currentCode < minCode)) {
            return UpdateDecision.ForceUpdate(
                latestVersion = response.latestVersion.ifBlank { response.minSupportedVersion },
                minSupportedVersion = response.minSupportedVersion,
                changelog = response.changelog,
                downloadUrl = response.downloadUrl
            )
        }
        if ((response.latestCode > 0 && currentCode < response.latestCode) || response.updateAvailable) {
            return UpdateDecision.SoftUpdate(
                latestVersion = response.latestVersion,
                changelog = response.changelog,
                notice = response.notice,
                downloadUrl = response.downloadUrl
            )
        }
        return UpdateDecision.UpToDate
    }

    /**
     * Evaluate decision when network is unavailable (both primary & fallback failed).
     */
    fun evaluateOffline(
        currentCode: Int,
        nowSec: Long,
        cached: CachedUpdateState
    ): UpdateDecision {
        if (cached.killSwitch) {
            return UpdateDecision.KillSwitch(cached.killMessage)
        }
        if (cached.minSupportedCode > 0 && currentCode < cached.minSupportedCode) {
            return UpdateDecision.ForceUpdate(
                latestVersion = cached.latestVersion.ifBlank { cached.minSupportedVersion },
                minSupportedVersion = cached.minSupportedVersion,
                changelog = cached.changelog,
                downloadUrl = cached.downloadUrl
            )
        }
        val graceDays = if (cached.graceDays > 0) cached.graceDays else DEFAULT_GRACE_DAYS
        val anchor = maxOf(cached.lastVerifiedAt, cached.firstRunAt)
        val elapsed = nowSec - anchor
        if (anchor > 0L && elapsed > graceDays.toLong() * SECONDS_PER_DAY) {
            return UpdateDecision.OfflineGraceExpired(graceDays)
        }
        return UpdateDecision.UpToDate
    }

    /**
     * Parse fallback GitHub Pages JSON: {"android": {...}, "windows": {...}}
     */
    fun parseFallbackJson(rawJson: String, platform: String = "android", gson: Gson = Gson()): UpdateCheckResponse? {
        return try {
            val root = gson.fromJson(rawJson, JsonObject::class.java) ?: return null
            val platformObj = root.getAsJsonObject(platform) ?: return null
            gson.fromJson(platformObj, UpdateCheckResponse::class.java)
        } catch (_: Exception) {
            null
        }
    }
}
