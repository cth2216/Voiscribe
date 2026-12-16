package com.cth2216.voiscribe.storage

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

object AtomicFileWriter {
    fun writeText(file: File, content: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        try {
            Files.move(
                tmp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

class DictionaryStore(
    private val file: File,
    private val lock: ReentrantLock = StorageLock.lock,
) {

    private val strictJson = Json {
        prettyPrint = true
        ignoreUnknownKeys = false
        encodeDefaults = true
        explicitNulls = false
    }

    @Serializable
    private data class RawImportEntry(
        val id: String,
        val term: String,
        val aliases: List<String> = emptyList(),
        val category: String? = null,
        val note: String? = null,
        val updatedAt: String? = null,
        val deletedAt: String? = null,
    )

    @Serializable
    private data class RawImportDocument(
        val schemaVersion: Int,
        val updatedAt: String,
        val entries: List<RawImportEntry>,
    )

    fun loadDocument(): DictionaryDocument = lock.withLock {
        if (!file.exists()) {
            return@withLock DictionaryDocument(
                schemaVersion = DICTIONARY_SCHEMA_VERSION,
                updatedAt = nowRfc3339(),
                entries = emptyList(),
            )
        }
        val raw = runCatching { file.readText(Charsets.UTF_8) }
            .getOrElse { throw StorageCorruptException("사전 파일을 읽을 수 없습니다.", it) }
        return@withLock runCatching { strictJson.decodeFromString<DictionaryDocument>(raw) }
            .getOrElse { throw StorageCorruptException("사전 JSON이 손상되었습니다.", it) }
    }

    fun saveDocument(doc: DictionaryDocument) = lock.withLock {
        val text = strictJson.encodeToString(doc)
        AtomicFileWriter.writeText(file, text)
    }

    fun listActive(): List<DictionaryEntry> = lock.withLock {
        loadDocument().entries
            .filter { it.deletedAt == null }
            .sortedBy { it.term.lowercase() }
    }

    fun listAllWithTombstones(): List<DictionaryEntry> = lock.withLock {
        loadDocument().entries
    }

    fun upsertEntry(
        id: String? = null,
        term: String,
        aliases: List<String> = emptyList(),
        category: String? = null,
        note: String? = null,
    ): DictionaryEntry = lock.withLock {
        val now = nowRfc3339()
        val resolvedId = id?.trim()?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()
        val candidate = validateAndNormalizeEntry(
            DictionaryEntry(
                id = resolvedId,
                term = term,
                aliases = aliases,
                category = category,
                note = note,
                updatedAt = now,
                deletedAt = null,
            ),
        )

        val doc = loadDocument()
        val mutable = doc.entries.toMutableList()
        val existingIdx = mutable.indexOfFirst { it.id == resolvedId }
        if (existingIdx >= 0) {
            mutable[existingIdx] = candidate
        } else {
            mutable.add(candidate)
        }
        saveDocument(doc.copy(updatedAt = now, entries = mutable))
        candidate
    }

    /** Tombstone soft-delete so LWW sync propagates deletions across devices. */
    fun deleteEntry(id: String): Boolean = lock.withLock {
        val doc = loadDocument()
        val now = nowRfc3339()
        var found = false
        val updated = doc.entries.map { entry ->
            if (entry.id == id) {
                found = true
                entry.copy(updatedAt = now, deletedAt = now)
            } else {
                entry
            }
        }
        if (found) {
            saveDocument(doc.copy(updatedAt = now, entries = updated))
        }
        found
    }

    /**
     * LWW bi-directional merge by `id` using `max(updatedAt, deletedAt)`.
     * On exact timestamp tie, deletion (`deletedAt != null`) wins over active entry.
     */
    fun mergeEntries(incoming: List<DictionaryEntry>): DictionaryMergeReport = lock.withLock {
        val validated = incoming.map { validateAndNormalizeEntry(it) }
        val doc = loadDocument()
        val byId = doc.entries.associateBy { it.id }.toMutableMap()

        var inserted = 0
        var updated = 0
        var skipped = 0

        for (entry in validated) {
            val existing = byId[entry.id]
            if (existing == null) {
                byId[entry.id] = entry
                inserted++
            } else if (shouldReplaceLww(entry, existing)) {
                byId[entry.id] = entry
                updated++
            } else {
                skipped++
            }
        }

        val merged = byId.values.sortedBy { it.id }
        val totalActive = merged.count { it.deletedAt == null }
        saveDocument(doc.copy(updatedAt = nowRfc3339(), entries = merged))
        DictionaryMergeReport(
            inserted = inserted,
            updated = updated,
            skipped = skipped,
            totalActive = totalActive,
        )
    }

    fun exportV1Json(): String = lock.withLock {
        val active = listActive()
        val doc = DictionaryDocument(
            schemaVersion = DICTIONARY_SCHEMA_VERSION,
            updatedAt = nowRfc3339(),
            entries = active,
        )
        strictJson.encodeToString(doc)
    }

    fun importV1Json(jsonText: String, mode: DictionaryImportMode): DictionaryMergeReport = lock.withLock {
        if (jsonText.toByteArray(Charsets.UTF_8).size > MAX_DICTIONARY_JSON_BYTES) {
            throw StorageValidationException("사전 JSON 파일 크기가 2MiB 상한을 초과했습니다.")
        }
        val parsed = runCatching { strictJson.decodeFromString<RawImportDocument>(jsonText) }
            .getOrElse { throw StorageValidationException("사전 JSON 형식이 올바르지 않습니다.") }
        val fallbackUpdatedAt = parsed.updatedAt.trim().ifEmpty { nowRfc3339() }
        val converted = DictionaryDocument(
            schemaVersion = parsed.schemaVersion,
            updatedAt = fallbackUpdatedAt,
            entries = parsed.entries.map { raw ->
                DictionaryEntry(
                    id = raw.id,
                    term = raw.term,
                    aliases = raw.aliases,
                    category = raw.category,
                    note = raw.note,
                    updatedAt = raw.updatedAt?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackUpdatedAt,
                    deletedAt = raw.deletedAt,
                )
            },
        )
        val validated = validateDictionaryDocument(converted)

        when (mode) {
            DictionaryImportMode.MERGE -> mergeEntries(validated.entries)
            DictionaryImportMode.OVERWRITE -> {
                val current = loadDocument()
                val now = nowRfc3339()
                val incomingIds = validated.entries.map { it.id }.toSet()

                val nextEntries = mutableListOf<DictionaryEntry>()
                for (old in current.entries) {
                    if (old.id !in incomingIds) {
                        val tombstoned = if (old.deletedAt == null) {
                            old.copy(updatedAt = now, deletedAt = now)
                        } else {
                            old
                        }
                        nextEntries.add(tombstoned)
                    }
                }
                nextEntries.addAll(validated.entries)
                val totalActive = nextEntries.count { it.deletedAt == null }
                saveDocument(
                    DictionaryDocument(
                        schemaVersion = DICTIONARY_SCHEMA_VERSION,
                        updatedAt = now,
                        entries = nextEntries,
                    ),
                )
                DictionaryMergeReport(
                    inserted = validated.entries.size,
                    updated = 0,
                    skipped = 0,
                    totalActive = totalActive,
                )
            }
        }
    }

    fun sttCustomVocabulary(): List<String> =
        runCatching { buildSttCustomVocabulary(listAllWithTombstones()) }.getOrDefault(emptyList())

    fun polisherVocabulary(): List<String> =
        runCatching { buildPolisherVocabulary(listAllWithTombstones()) }.getOrDefault(emptyList())

    companion object {
        const val DICTIONARY_SCHEMA_VERSION = 1
        const val MAX_DICTIONARY_VOCAB_FOR_API = 1_000
        const val MAX_DICTIONARY_JSON_BYTES = 2 * 1024 * 1024
        const val MAX_TERM_LEN = 120
        const val MAX_CATEGORY_LEN = 64
        const val MAX_NOTE_LEN = 300

        val VALID_CATEGORIES = listOf("person", "school", "research", "app", "dev", "other")

        fun nowRfc3339(): String = Instant.now().toString()

        private fun parseRfc3339(ts: String): Instant =
            runCatching { OffsetDateTime.parse(ts.trim()).toInstant() }
                .getOrElse {
                    throw StorageValidationException("잘못된 ISO 8601 시각 형식입니다: $ts")
                }

        private fun sanitizeLine(s: String): String =
            s.replace('\r', ' ').replace('\n', ' ').trim()

        private fun effectiveLwwTimestamp(entry: DictionaryEntry): Instant? {
            val upd = runCatching { parseRfc3339(entry.updatedAt) }.getOrNull()
            val del = entry.deletedAt?.let { runCatching { parseRfc3339(it) }.getOrNull() }
            return when {
                upd != null && del != null -> if (upd >= del) upd else del
                upd != null -> upd
                del != null -> del
                else -> null
            }
        }

        fun shouldReplaceLww(incoming: DictionaryEntry, existing: DictionaryEntry): Boolean {
            val incTs = effectiveLwwTimestamp(incoming)
            val exTs = effectiveLwwTimestamp(existing)
            val cmp = if (incTs != null && exTs != null) {
                incTs.compareTo(exTs)
            } else {
                incoming.updatedAt.compareTo(existing.updatedAt)
            }
            return when {
                cmp > 0 -> true
                cmp < 0 -> false
                else -> incoming.deletedAt != null && existing.deletedAt == null
            }
        }

        fun validateAndNormalizeEntry(entry: DictionaryEntry): DictionaryEntry {
            val id = entry.id.trim()
            if (id.isEmpty()) {
                throw StorageValidationException("사전 항목 ID가 비어 있습니다.")
            }
            val term = sanitizeLine(entry.term)
            if (term.isEmpty() || term.length > MAX_TERM_LEN) {
                throw StorageValidationException("용어(term)는 1~${MAX_TERM_LEN}자여야 합니다.")
            }

            val seenAliases = linkedSetOf<String>()
            val aliases = mutableListOf<String>()
            for (rawAlias in entry.aliases) {
                val trimmed = sanitizeLine(rawAlias)
                if (trimmed.isEmpty()) continue
                if (trimmed.length > MAX_TERM_LEN) {
                    throw StorageValidationException("별칭(alias)은 최대 ${MAX_TERM_LEN}자까지 입력할 수 있습니다.")
                }
                if (seenAliases.add(trimmed)) {
                    aliases.add(trimmed)
                }
            }

            val category = entry.category?.trim()?.takeIf { it.isNotEmpty() }?.also {
                if (it.length > MAX_CATEGORY_LEN) {
                    throw StorageValidationException("분류(category)는 최대 ${MAX_CATEGORY_LEN}자까지 입력할 수 있습니다.")
                }
            }

            val note = entry.note?.let(::sanitizeLine)?.takeIf { it.isNotEmpty() }?.also {
                if (it.length > MAX_NOTE_LEN) {
                    throw StorageValidationException("메모(note)는 최대 ${MAX_NOTE_LEN}자까지 입력할 수 있습니다.")
                }
            }

            val updatedAt = entry.updatedAt.trim()
            parseRfc3339(updatedAt)

            val deletedAt = entry.deletedAt?.trim()?.takeIf { it.isNotEmpty() }?.also {
                parseRfc3339(it)
            }

            return DictionaryEntry(
                id = id,
                term = term,
                aliases = aliases,
                category = category,
                note = note,
                updatedAt = updatedAt,
                deletedAt = deletedAt,
            )
        }

        fun validateDictionaryDocument(doc: DictionaryDocument): DictionaryDocument {
            if (doc.schemaVersion != DICTIONARY_SCHEMA_VERSION) {
                throw StorageValidationException(
                    "지원하지 않는 사전 스키마 버전입니다: ${doc.schemaVersion} (기대값: $DICTIONARY_SCHEMA_VERSION)",
                )
            }
            parseRfc3339(doc.updatedAt)
            val entries = doc.entries.map { validateAndNormalizeEntry(it) }
            return DictionaryDocument(
                schemaVersion = DICTIONARY_SCHEMA_VERSION,
                updatedAt = doc.updatedAt.trim(),
                entries = entries,
            )
        }

        fun buildSttCustomVocabulary(entries: List<DictionaryEntry>): List<String> {
            val seen = linkedSetOf<String>()
            val out = mutableListOf<String>()
            for (entry in entries) {
                if (entry.deletedAt != null) continue
                val term = entry.term.trim()
                if (term.isEmpty()) continue
                if (seen.add(term)) {
                    out.add(term)
                    if (out.size >= MAX_DICTIONARY_VOCAB_FOR_API) break
                }
            }
            return out
        }

        fun buildPolisherVocabulary(entries: List<DictionaryEntry>): List<String> {
            val out = mutableListOf<String>()
            for (entry in entries) {
                if (entry.deletedAt != null) continue
                val term = sanitizeLine(entry.term)
                if (term.isEmpty()) continue
                val details = mutableListOf<String>()
                if (entry.aliases.isNotEmpty()) {
                    details.add("별칭: ${entry.aliases.joinToString("/")}")
                }
                entry.note?.let(::sanitizeLine)?.takeIf { it.isNotEmpty() }?.let {
                    details.add("메모: $it")
                }
                val formatted = if (details.isEmpty()) term else "$term (${details.joinToString(" | ")})"
                out.add(formatted)
                if (out.size >= MAX_DICTIONARY_VOCAB_FOR_API) break
            }
            return out
        }
    }
}
