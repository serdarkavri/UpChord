package com.music.bitchord.download

/**
 * What a finished download is converted to, if anything.
 *
 * [ORIGINAL] keeps whatever container the source served. The other two ask for
 * a transcode after the transfer — see [Transcoder].
 */
enum class DownloadFormat(
    /** File extension the converted download is filed under. */
    val extension: String,
    /** The MIME type a new MediaStore row is created with. */
    val mimeType: String,
) {
    ORIGINAL("", ""),
    M4A("m4a", "audio/mp4"),
    MP3("mp3", "audio/mpeg"),
    ;

    /** Whether asking for this format changes anything about the file. */
    val converts: Boolean get() = this != ORIGINAL
}
