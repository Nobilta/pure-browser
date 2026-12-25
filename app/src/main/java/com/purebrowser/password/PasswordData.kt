package com.purebrowser.password

import java.net.URI
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

data class SavedPassword(
    val id: String = UUID.randomUUID().toString(),
    val origin: String,
    val username: String,
    val password: String,
)

data class PasswordData(
    val entries: List<SavedPassword> = emptyList(),
    val excludedOrigins: Set<String> = emptySet(),
    val enabled: Boolean = true,
)

internal fun allowsAutomaticPasswordFill(origin: String, mainFrame: Boolean, isolatedWorld: Boolean): Boolean =
    mainFrame && isolatedWorld && origin.startsWith("https://")

class DuplicatePasswordException : Exception("An account with this website and username already exists")

/** A manual manager save replaces only the same id and never another account with the same website and username. */
internal fun PasswordData.saveManualEntry(value: SavedPassword): PasswordData {
    if (entries.any { it.id != value.id && it.origin == value.origin && it.username == value.username })
        throw DuplicatePasswordException()
    val index = entries.indexOfFirst { it.id == value.id }
    return if (index < 0) copy(entries = entries + value)
        else copy(entries = entries.toMutableList().also { it[index] = value })
}

internal sealed interface LoginSuggestion {
    data object None : LoginSuggestion
    data object Ask : LoginSuggestion
    data class Fill(val entry: SavedPassword) : LoginSuggestion
}

internal fun loginSuggestion(entries: List<SavedPassword>, origin: String, username: String,
    allowAutomaticFill: Boolean): LoginSuggestion {
    val matches = entries.filter { it.origin == origin && (username.isEmpty() || it.username == username) }
    return when {
        matches.isEmpty() -> LoginSuggestion.None
        matches.size == 1 && allowAutomaticFill -> LoginSuggestion.Fill(matches.single())
        else -> LoginSuggestion.Ask
    }
}

object PasswordDataCodec {
    fun origin(url: String): String? = try {
        val uri = URI(url)
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        if (scheme !in setOf("http", "https") || host.isNullOrBlank() || uri.rawUserInfo != null || (uri.port != -1 && uri.port !in 1..65535)) null
        else {
            val port = uri.port.takeUnless { it == -1 || it == if (scheme == "https") 443 else 80 }
            "$scheme://$host${port?.let { ":$it" }.orEmpty()}"
        }
    } catch (_: java.net.URISyntaxException) { null }

    fun encode(data: PasswordData): JSONObject = JSONObject()
        .put("enabled", data.enabled)
        .put("excluded", JSONArray(data.excludedOrigins.toList()))
        .put("entries", JSONArray().apply { data.entries.forEach {
            put(JSONObject().put("id", it.id).put("origin", it.origin).put("username", it.username).put("password", it.password))
        } })

    fun decode(root: JSONObject): PasswordData {
        val rows = root.getJSONArray("entries")
        val excluded = root.getJSONArray("excluded")
        require(rows.length() <= 10_000 && excluded.length() <= 10_000)
        val ids = hashSetOf<String>()
        val entries = (0 until rows.length()).map { i ->
            val row = rows.getJSONObject(i)
            SavedPassword(row.getString("id"), row.getString("origin"), row.getString("username"), row.getString("password")).also {
                require(it.id.isNotBlank() && it.id.length <= 128 && ids.add(it.id))
                require(it.origin.length <= 2048 && origin(it.origin) == it.origin)
                require(it.username.length <= 1024 && it.password.length in 1..4096)
            }
        }
        val origins = (0 until excluded.length()).map { excluded.getString(it).also { value ->
            require(value.length <= 2048 && origin(value) == value)
        } }.toSet()
        return PasswordData(entries, origins, root.getBoolean("enabled"))
    }
}
