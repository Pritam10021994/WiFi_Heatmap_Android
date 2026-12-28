package com.marquis.wifitest.protocol

import java.io.File

/**
 * Append-only copy of a long run on storage: one line per record, a one-character kind and then its JSON. If the phone
 * kills the app, the run is rebuilt from this file at the next start. A half-written last line is ignored.
 */
class RunJournal(private val file: File) {
    @Synchronized fun append(records: List<Pair<Char, String>>) {
        if (records.isEmpty()) return
        file.appendText(records.joinToString("") { "${it.first}${it.second}\n" })
    }
    @Synchronized fun delete() { file.delete() }

    companion object {
        const val NAME = "journal.txt"
        fun <T> read(file: File, kind: Char, decode: (String) -> T): List<T> =
            file.useLines { ls -> ls.filter { it.length > 1 && it[0] == kind }.mapNotNull { l -> runCatching { decode(l.substring(1)) }.getOrNull() }.toList() }
    }
}
