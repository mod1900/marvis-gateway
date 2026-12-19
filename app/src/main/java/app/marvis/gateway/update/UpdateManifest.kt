package app.marvis.gateway.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Base64

/**
 * 应用内更新使用的版本清单（放在公开仓库里的静态 JSON，不依赖后端）。
 *
 * 字段约定：
 * - versionCode：必须大于当前安装包的 versionCode 才提示更新；
 * - versionName：展示给用户的版本号；
 * - apkUrl / apkUrls：HTTPS 下载地址，按顺序回退；以 .b64 结尾的是 Base64 文本镜像；
 * - sha256：安装包 SHA-256（小写十六进制），下载后必须校验；
 * - sizeBytes：安装包原始字节数，用于进度和完整性预检；
 * - notes：更新说明。
 */
data class UpdateManifest(
    val versionCode: Int,
    val versionName: String,
    val apkUrls: List<String>,
    val sha256: String,
    val sizeBytes: Long,
    val notes: String,
)

object UpdateManifestParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val SHA256 = Regex("^[0-9a-f]{64}$")

    fun parse(raw: String): UpdateManifest? {
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val versionCode = root.int("versionCode") ?: return null
        val versionName = root.string("versionName").orEmpty()
        val single = root.string("apkUrl").orEmpty()
        val list = (root["apkUrls"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
            .orEmpty()
        val urls = (listOf(single) + list).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val sha256 = root.string("sha256").orEmpty().trim().lowercase()
        val sizeBytes = (root.long("sizeBytes") ?: 0L).coerceAtLeast(0L)
        val notes = root.string("notes").orEmpty()
        if (versionCode <= 0 || versionName.isEmpty() || urls.isEmpty()) return null
        if (urls.any { !it.startsWith("https://") }) return null
        if (!SHA256.matches(sha256)) return null
        return UpdateManifest(versionCode, versionName, urls, sha256, sizeBytes, notes)
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        when (val value = this[key]) {
            is JsonPrimitive -> value.intOrNull ?: value.contentOrNull?.toIntOrNull()
            else -> null
        }

    private fun JsonObject.long(key: String): Long? =
        when (val value = this[key]) {
            is JsonPrimitive -> value.longOrNull ?: value.contentOrNull?.toLongOrNull()
            else -> null
        }

    @Suppress("unused")
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
}

/** 更新清单所在地址，按顺序回退。 */
object UpdateConfig {
    val manifestUrls: List<String> = listOf(
        "https://raw.githubusercontent.com/mod1900/marvis-gateway-updates/main/update.json",
        "https://cdn.jsdelivr.net/gh/mod1900/marvis-gateway-updates@main/update.json",
        "https://fastly.jsdelivr.net/gh/mod1900/marvis-gateway-updates@main/update.json",
    )
}

/** 安装包镜像兼容：.b64 地址返回 Base64 文本，需要在本地解码回 APK 字节。 */
object UpdatePayload {
    fun isBase64Url(url: String): Boolean =
        url.substringBefore('?').substringBefore('#').lowercase().endsWith(".b64")

    fun decodeIfNeeded(raw: ByteArray): ByteArray {
        if (!looksLikeBase64Zip(raw)) return raw
        return try {
            Base64.getMimeDecoder().decode(String(raw, Charsets.US_ASCII))
        } catch (_: IllegalArgumentException) {
            raw
        }
    }

    /** APK 是 ZIP，开头字节为 "PK\u0003\u0004"，Base64 文本以 "UEsDB" 开头。 */
    private fun looksLikeBase64Zip(raw: ByteArray): Boolean {
        if (raw.size < 5) return false
        val prefix = "UEsDB"
        for (i in prefix.indices) {
            if (raw[i] != prefix[i].code.toByte()) return false
        }
        return true
    }

    fun expectedRawSize(url: String, sizeBytes: Long): Long {
        if (sizeBytes <= 0L) return 0L
        return if (isBase64Url(url)) sizeBytes / 3L * 4L + 64L else sizeBytes
    }
}