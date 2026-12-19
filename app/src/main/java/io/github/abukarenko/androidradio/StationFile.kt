package io.github.abukarenko.androidradio

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets

internal data class StationImport(val stations: List<Station>, val invalid: Int)
internal data class StationMerge(val additions: List<Station>, val duplicates: Int)
internal class ImportProblem(message: String) : Exception(message)

internal object StationFile {
    private const val maxBytes = 1024 * 1024
    private const val maxStations = 5000
    // STATIONS_FILE_MAGIC and v1 format in ESP_ZERO_RADIO_3/src/WiFiRadio.cpp.
    private val espMagic = byteArrayOf(0x32, 0x44, 0x53, 0x52)
    private val groupAttribute = Regex("""\bgroup-title="([^"]*)"""", RegexOption.IGNORE_CASE)

    fun read(input: InputStream): StationImport {
        val bytes = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val count = input.read(chunk)
            if (count < 0) break
            if (bytes.size() + count > maxBytes) throw ImportProblem("Файл больше 1 МБ.")
            bytes.write(chunk, 0, count)
        }
        val raw = bytes.toByteArray()
        if (raw.size >= espMagic.size && raw.copyOf(espMagic.size).contentEquals(espMagic)) {
            return parseEsp(raw)
        }
        val content = try {
            StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString()
        } catch (_: CharacterCodingException) {
            throw ImportProblem("Сохрани список в кодировке UTF-8 и попробуй снова.")
        }
        return parse(content)
    }

    fun parse(content: String): StationImport {
        val text = content.removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return StationImport(emptyList(), 0)
        val stations = mutableListOf<Station>()
        var invalid = 0
        fun add(name: String, address: String, group: String = "") {
            if (stations.size + invalid >= maxStations) throw ImportProblem("В одном файле можно импортировать до 5000 станций.")
            val uri = webUri(address)
            if (uri == null || address.length > 8192) {
                invalid++
                return
            }
            stations += Station.custom(name.trim().ifBlank { uri.host }.take(160), uri.toASCIIString(), group.take(100))
        }

        if (text.startsWith('{') || text.startsWith('[')) {
            try {
                val reader = JSONTokener(text)
                val items = when (val root = reader.nextValue()) {
                    is JSONArray -> root
                    is JSONObject -> root.getJSONArray("stations")
                    else -> throw JSONException("Not a station list")
                }
                if (reader.nextClean() != '\u0000') throw JSONException("Unexpected trailing text")
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i)
                    // The WebStream WPF playlist uses Name and StreamUrl (PascalCase).
                    add(item?.optString("name").orEmpty().ifBlank { item?.optString("Name").orEmpty() },
                        item?.optString("url").orEmpty().ifBlank { item?.optString("StreamUrl").orEmpty() },
                        item?.optString("group").orEmpty())
                }
            } catch (_: JSONException) {
                throw ImportProblem("Некорректный JSON. Нужен список объектов с полями name и url.")
            }
        } else {
            val lines = text.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
            if (lines.any { it.startsWith("#EXT-X-", true) }) {
                throw ImportProblem("Это HLS-поток, а не список станций. Добавь его URL через «+ Добавить».")
            }
            var name = ""
            var group = ""
            for (line in lines) {
                if (line.startsWith("#EXTINF:", true)) {
                    // The first comma outside quotes marks the start of the title.
                    var quoted = false
                    val split = line.indexOfFirst { ch ->
                        if (ch == '"') quoted = !quoted
                        ch == ',' && !quoted
                    }
                    val info = if (split >= 0) line.substring(0, split) else line
                    name = if (split >= 0) line.substring(split + 1) else ""
                    group = groupAttribute.find(info)?.groupValues?.get(1).orEmpty()
                } else if (!line.startsWith('#') && !line.startsWith(';')) {
                    val sep = line.indexOf('|')
                    if (sep >= 0 && !line.startsWith("http://", true) && !line.startsWith("https://", true)) {
                        add(line.substring(0, sep), line.substring(sep + 1))
                    } else {
                        add(name, line, group)
                    }
                    name = ""
                    group = ""
                }
            }
        }
        return StationImport(stations, invalid)
    }

    private fun parseEsp(raw: ByteArray): StationImport {
        val data = ByteBuffer.wrap(raw)
        data.position(espMagic.size)
        if (!data.hasRemaining() || data.get() != 1.toByte()) {
            throw ImportProblem("Неизвестная версия списка ESP Zero Radio.")
        }
        val stations = mutableListOf<Station>()
        var invalid = 0
        repeat(64) {
            if (data.remaining() < 2) throw ImportProblem("Файл stations.dat обрезан.")
            val urlLength = data.get().toInt() and 0xFF
            val nameLength = data.get().toInt() and 0xFF
            if (urlLength > 191 || nameLength > 48 || data.remaining() < urlLength + nameLength) {
                throw ImportProblem("Повреждённый список ESP Zero Radio.")
            }
            val address = ByteArray(urlLength).also { data.get(it) }.toString(Charsets.UTF_8)
            val name = ByteArray(nameLength).also { data.get(it) }.toString(Charsets.UTF_8)
            if (address.isNotBlank() || name.isNotBlank()) {
                val uri = webUri(address)
                if (uri == null) invalid++
                else stations += Station.custom(name.trim().ifBlank { uri.host }, uri.toASCIIString(), "")
            }
        }
        if (data.hasRemaining()) throw ImportProblem("Лишние данные в файле stations.dat.")
        return StationImport(stations, invalid)
    }

    fun merge(existing: List<Station>, incoming: List<Station>): StationMerge {
        val seen = existing.mapTo(HashSet()) { key(it.url) }
        val additions = incoming.filter { seen.add(key(it.url)) }
        return StationMerge(additions, incoming.size - additions.size)
    }

    internal fun key(url: String): String {
        val uri = webUri(url) ?: return url.trim()
        val scheme = uri.scheme.lowercase(java.util.Locale.ROOT)
        val host = uri.host.lowercase(java.util.Locale.ROOT)
        val path = uri.rawPath.orEmpty().ifBlank { "/" }
        val port = uri.port.takeUnless { it == -1 || (scheme == "http" && it == 80) || (scheme == "https" && it == 443) }
        val query = uri.rawQuery?.let { "?" + it }.orEmpty()
        return "$scheme://$host${port?.let { ":" + it }.orEmpty()}$path$query"
    }
}

