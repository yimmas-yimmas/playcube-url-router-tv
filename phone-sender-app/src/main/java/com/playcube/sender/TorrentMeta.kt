package com.playcube.sender

import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Convert a shared local .torrent file to a magnet URI without transferring
 * the .torrent file or involving the phone in the torrent download.
 */
object TorrentMeta {
    fun toMagnet(data: ByteArray): String {
        require(data.size in 8..2_000_000) { "Torrent file must be 8 bytes–2 MB." }
        require(data[0] == 'd'.code.toByte()) { "Invalid bencoded torrent." }
        var pos = 1
        var infoStart = -1
        var infoEnd = -1
        var announce: String? = null
        while (pos < data.size && data[pos] != 'e'.code.toByte()) {
            val (key, next) = readString(data,pos)
            pos = next
            val start = pos
            pos = skip(data,pos,0)
            if (key == "info") { infoStart = start; infoEnd = pos }
            if (key == "announce") {
                try { announce = readString(data,start).first } catch (_: Exception) { }
            }
        }
        require(infoStart >= 0 && infoEnd > infoStart) { "Torrent info dictionary missing." }
        val hash = MessageDigest.getInstance("SHA-1").digest(data.copyOfRange(infoStart,infoEnd))
            .joinToString("") { "%02x".format(it) }
        val tracker = announce?.takeIf { it.startsWith("http://") || it.startsWith("https://") || it.startsWith("udp://") }
        return "magnet:?xt=urn:btih:" + hash +
            (tracker?.let { "&tr=" + URLEncoder.encode(it,"UTF-8") } ?: "")
    }

    private fun readString(data: ByteArray, offset: Int): Pair<String,Int> {
        var pos = offset
        var length = 0
        while (pos < data.size && data[pos] in '0'.code.toByte()..'9'.code.toByte()) {
            length = length * 10 + (data[pos] - '0'.code.toByte())
            require(length in 0..2_000_000) { "Invalid bencoded string length." }
            pos++
        }
        require(pos < data.size && data[pos] == ':'.code.toByte()) { "Invalid bencoded string." }
        pos++
        require(pos + length <= data.size) { "Truncated torrent." }
        return String(data,pos,length,Charsets.UTF_8) to (pos+length)
    }

    private fun skip(data: ByteArray, offset: Int, depth: Int): Int {
        require(offset < data.size && depth < 40) { "Invalid torrent structure." }
        var pos = offset
        when (data[pos].toInt().toChar()) {
            'i' -> {
                pos++
                while (pos < data.size && data[pos] != 'e'.code.toByte()) pos++
                require(pos < data.size) { "Unterminated number." }
                return pos+1
            }
            'l','d' -> {
                pos++
                while (pos < data.size && data[pos] != 'e'.code.toByte()) {
                    pos = skip(data,pos,depth+1)
                }
                require(pos < data.size) { "Unterminated list/dictionary." }
                return pos+1
            }
            else -> return readString(data,pos).second
        }
    }
}
