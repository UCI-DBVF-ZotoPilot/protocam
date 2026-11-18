package com.sam6fa50.protocam

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** `ProtoCam_<time>[_<tag>].<extension>` names shared by photos and takes. */
internal object MediaNames {
    private val FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS")

    fun fileName(tag: String, extension: String): String {
        val suffix = if (tag.isEmpty()) "" else "_$tag"
        return "ProtoCam_${LocalDateTime.now().format(FILE_TIME)}$suffix.$extension"
    }
}
