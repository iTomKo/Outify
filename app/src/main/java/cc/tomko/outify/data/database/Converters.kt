package cc.tomko.outify.data.database

import androidx.room.TypeConverter
import cc.tomko.outify.core.model.PlaylistCapabilities
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class Converters {
    companion object {
        @JvmStatic
        val json = Json { ignoreUnknownKeys = true }
    }

    @TypeConverter
    fun playlistCapabilitiesToJson(capabilities: PlaylistCapabilities?): String? =
        capabilities?.let { json.encodeToString(it) }

    @TypeConverter
    fun jsonToPlaylistCapabilities(jsonString: String?): PlaylistCapabilities? =
        jsonString?.let { json.decodeFromString(it) }
}
