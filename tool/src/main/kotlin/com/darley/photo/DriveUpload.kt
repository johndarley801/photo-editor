package com.darley.photo

import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.IOException

/**
 * Direct upload to the user's own Google Drive via Google's OAuth 2.0 device
 * authorization flow for limited-input devices.
 * (https://developers.google.com/identity/protocols/oauth2/limited-input-device)
 *
 * Scope is drive.file only: the app can see and create only files it created.
 * CLIENT_ID/CLIENT_SECRET identify the app to Google; for this client type they
 * are non-confidential by design (Google's doc: apps using this flow "cannot
 * keep secrets"). The user's refresh token is the real secret: it is stored
 * only in the tool's private files directory by PairingScreen, never logged,
 * never written to shared storage.
 *
 * JSON uses kotlinx-serialization (on the Light SDK's allowed-dependency list)
 * rather than android org.json so the identical code also runs in plain-JVM
 * unit tests against the unpinned, release-grade dependency classpath.
 */
object DriveUpload {

    const val CLIENT_ID = "700949402099-e0o18rm687s28nuhh4obus1oov16m2be.apps.googleusercontent.com"
    const val CLIENT_SECRET = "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"

    const val FOLDER_NAME = "Photo Editor"

    private const val SCOPE = "https://www.googleapis.com/auth/drive.file"
    // Endpoint URLs as vars so the photostudio-tests module can point them at a
    // local mock server. Production code never changes them.
    var deviceCodeUrl = "https://oauth2.googleapis.com/device/code"
    var tokenUrl = "https://oauth2.googleapis.com/token"
    var filesUrl = "https://www.googleapis.com/drive/v3/files"
    var uploadUrl =
        "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,name,size"
    private const val FOLDER_MIME = "application/vnd.google-apps.folder"

    val isConfigured: Boolean
        get() = CLIENT_ID != "PENDING-SETUP"

    class Pending : IOException("authorization_pending")

    class Tokens(val accessToken: String, val refreshToken: String?, val expiresInSec: Long)

    data class DeviceAuth(
        val deviceCode: String,
        val userCode: String,
        val verificationUrl: String,
        val intervalSec: Long,
        val expiresInSec: Long,
    )

    // --- Minimal JSON object helpers over the small, well-known Google replies. ---

    private fun parse(text: String, what: String, code: Int): JsonObject {
        val el = try {
            Json.parseToJsonElement(text)
        } catch (e: Exception) {
            throw IOException("Unexpected reply from $what ($code)")
        }
        return el as? JsonObject ?: throw IOException("Unexpected reply from $what ($code)")
    }

    private fun JsonObject.str(key: String, fallback: String = ""): String =
        runCatching { this[key]?.jsonPrimitive?.content }.getOrNull() ?: fallback

    private fun JsonObject.long(key: String, fallback: Long): Long =
        str(key).toLongOrNull() ?: fallback

    private fun JsonObject.req(key: String): String =
        str(key).ifEmpty { throw IOException("Reply missing $key") }

    private fun post(client: OkHttpClient, url: String, body: FormBody): JsonObject {
        client.newCall(Request.Builder().url(url).post(body).build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = parse(text, "Google", resp.code)
            if (!resp.isSuccessful) {
                val err = json.str("error")
                val desc = json.str("error_description")
                if (err == "authorization_pending") throw Pending()
                throw IOException(if (desc.isNotEmpty()) desc else "Google error $err (${resp.code})")
            }
            return json
        }
    }

    fun requestDeviceCode(client: OkHttpClient): DeviceAuth {
        val j = post(
            client, deviceCodeUrl,
            FormBody.Builder().add("client_id", CLIENT_ID).add("scope", SCOPE).build(),
        )
        return DeviceAuth(
            deviceCode = j.req("device_code"),
            userCode = j.req("user_code"),
            verificationUrl = j.str("verification_url", "https://www.google.com/device"),
            intervalSec = j.long("interval", 5),
            expiresInSec = j.long("expires_in", 1800),
        )
    }

    /** @throws Pending while the user has not finished the browser approval. */
    fun pollForToken(client: OkHttpClient, deviceCode: String): Tokens {
        val j = post(
            client, tokenUrl,
            FormBody.Builder()
                .add("client_id", CLIENT_ID)
                .add("client_secret", CLIENT_SECRET)
                .add("device_code", deviceCode)
                .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                .build(),
        )
        return Tokens(
            accessToken = j.req("access_token"),
            refreshToken = j.str("refresh_token").ifEmpty { null },
            expiresInSec = j.long("expires_in", 3600),
        )
    }

    fun refreshAccessToken(client: OkHttpClient, refreshToken: String): Tokens {
        val j = post(
            client, tokenUrl,
            FormBody.Builder()
                .add("client_id", CLIENT_ID)
                .add("client_secret", CLIENT_SECRET)
                .add("refresh_token", refreshToken)
                .add("grant_type", "refresh_token")
                .build(),
        )
        return Tokens(
            accessToken = j.req("access_token"),
            refreshToken = null,
            expiresInSec = j.long("expires_in", 3600),
        )
    }

    private fun get(client: OkHttpClient, accessToken: String, url: String): JsonObject {
        client.newCall(
            Request.Builder().url(url).header("Authorization", "Bearer $accessToken").build(),
        ).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Drive error ${resp.code}")
            return parse(text, "Drive", resp.code)
        }
    }

    /** Id of the app's upload folder, creating it on first use. drive.file scope
     *  means the search only ever sees files this app created. */
    fun findOrCreateFolder(client: OkHttpClient, accessToken: String): String {
        val q = java.net.URLEncoder.encode(
            "name='$FOLDER_NAME' and mimeType='$FOLDER_MIME' and trashed=false", "UTF-8",
        )
        val list = get(client, accessToken, "$filesUrl?q=$q&fields=files(id)")
        val files = list["files"] as? JsonArray
        if (files != null && files.isNotEmpty()) {
            return (files[0] as? JsonObject)?.req("id")
                ?: throw IOException("Unexpected reply from Drive")
        }
        val meta = buildJsonObject {
            put("name", FOLDER_NAME)
            put("mimeType", FOLDER_MIME)
        }.toString()
        client.newCall(
            Request.Builder()
                .url("$filesUrl?fields=id")
                .header("Authorization", "Bearer $accessToken")
                .post(meta.toRequestBody("application/json".toMediaType()))
                .build(),
        ).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Drive error ${resp.code} creating folder")
            return parse(text, "Drive", resp.code).req("id")
        }
    }

    /** Uploads one JPEG into the app's folder. Returns the new Drive file id. */
    fun uploadJpeg(
        client: OkHttpClient,
        accessToken: String,
        folderId: String,
        name: String,
        jpeg: ByteArray,
    ): String {
        val meta = buildJsonObject {
            put("name", name)
            putJsonArray("parents") { add(folderId) }
        }.toString()
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("metadata", null, meta.toRequestBody("application/json".toMediaType()))
            .addFormDataPart("file", name, jpeg.toRequestBody("image/jpeg".toMediaType()))
            .build()
        client.newCall(
            Request.Builder()
                .url(uploadUrl)
                .header("Authorization", "Bearer $accessToken")
                .post(body)
                .build(),
        ).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Upload failed (Drive error ${resp.code})")
            return parse(text, "Drive", resp.code).req("id")
        }
    }
}
