package com.example.data.knowledge

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.data.local.FileAttachmentProcessor
import com.example.data.local.KnowledgeChunkEntity
import com.example.data.local.KnowledgeDocumentEntity
import com.example.data.local.OmniDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.util.UUID

/** Outcome of a successful import, including any truthful caveat. */
data class KnowledgeImportResult(
    val document: KnowledgeDocumentEntity,
    val warning: String?
)

/**
 * The on-device Knowledge library: import (file or paste), chunk, store in
 * Room, and BM25-search. Everything is local — importing reads the picked
 * file through the existing FileAttachmentProcessor (10 MB cap, PDF/DOCX
 * text extraction) and nothing leaves the phone.
 *
 * Import failures are explicit Results, never silent: unsupported type,
 * binary content, a PDF with no readable text layer, or empty text all
 * refuse with a plain reason and store nothing.
 */
class KnowledgeRepository(
    private val context: Context,
    private val dao: OmniDao
) {
    val documentsFlow: Flow<List<KnowledgeDocumentEntity>> =
        dao.observeKnowledgeDocuments()

    fun observeChunks(documentId: String): Flow<List<KnowledgeChunkEntity>> =
        dao.observeKnowledgeChunks(documentId)

    suspend fun chunksForDocument(documentId: String): List<KnowledgeChunkEntity> =
        withContext(Dispatchers.IO) { dao.getKnowledgeChunksForDocumentOnce(documentId) }

    /**
     * Imports a picked file: txt/md/csv/json/code as text, PDF via the
     * existing best-effort text extraction (with a stored warning). Any
     * other type is refused before reading.
     */
    suspend fun importFromUri(uri: Uri): Result<KnowledgeImportResult> =
        withContext(Dispatchers.IO) {
            runCatching {
                val resolver = context.contentResolver
                var displayName = uri.lastPathSegment ?: "document"
                resolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null, null, null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0 && !cursor.isNull(idx)) {
                            displayName = cursor.getString(idx) ?: displayName
                        }
                    }
                }
                val mimeType = resolver.getType(uri).orEmpty()
                val kind = KnowledgeRag.classifyImport(displayName, mimeType)
                if (kind == KnowledgeImportKind.UNSUPPORTED) {
                    throw IllegalArgumentException(
                        "\"$displayName\" is not a supported Knowledge file. " +
                            "Import txt, md, csv, json, code files or a PDF with selectable text."
                    )
                }

                val attachment = FileAttachmentProcessor
                    .readDocumentAttachmentFromUri(context, uri, existingCount = 0)
                    .getOrElse { error ->
                        throw IllegalArgumentException(
                            error.message ?: "Could not read \"$displayName\"."
                        )
                    }
                val extracted = attachment.extractedText.orEmpty()

                val warnings = mutableListOf<String>()
                when (kind) {
                    KnowledgeImportKind.PDF -> {
                        if (KnowledgeRag.isPdfPlaceholderText(extracted)) {
                            throw IllegalArgumentException(
                                "No readable text could be extracted from \"$displayName\". " +
                                    "It may be a scanned PDF — Knowledge needs a PDF with selectable text, " +
                                    "so nothing was imported."
                            )
                        }
                        warnings.add(
                            "PDF text extraction is best-effort: layout, tables and scanned pages " +
                                "may be missing or garbled. Check the chunks below."
                        )
                    }
                    KnowledgeImportKind.TEXT -> {
                        if (KnowledgeRag.looksBinary(extracted)) {
                            throw IllegalArgumentException(
                                "\"$displayName\" does not look like plain text, so nothing was imported."
                            )
                        }
                    }
                    KnowledgeImportKind.UNSUPPORTED -> Unit // refused above
                }
                if (extracted.contains(FileAttachmentProcessor.MIDDLE_TRIMMED_MARKER)) {
                    warnings.add(
                        "The file was longer than ${FileAttachmentProcessor.MAX_EXTRACTED_CHARS} characters; " +
                            "the middle was trimmed before indexing."
                    )
                }

                importText(
                    title = displayName.substringBeforeLast('.', displayName)
                        .ifBlank { displayName },
                    sourceName = displayName,
                    mimeType = mimeType.ifBlank { attachment.mimeType },
                    sourceType = "FILE",
                    text = extracted,
                    warning = warnings.joinToString(" ").ifBlank { null }
                ).getOrThrow()
            }
        }

    /** Imports pasted text under a user-given title. */
    suspend fun importPaste(title: String, text: String): Result<KnowledgeImportResult> =
        withContext(Dispatchers.IO) {
            val cleanTitle = title.trim().ifBlank { "Pasted text" }
            importText(
                title = cleanTitle,
                sourceName = cleanTitle,
                mimeType = "text/plain",
                sourceType = "PASTE",
                text = text,
                warning = null
            )
        }

    private suspend fun importText(
        title: String,
        sourceName: String,
        mimeType: String,
        sourceType: String,
        text: String,
        warning: String?
    ): Result<KnowledgeImportResult> = runCatching {
        val chunks = KnowledgeRag.chunkText(text)
        if (chunks.isEmpty()) {
            throw IllegalArgumentException(
                "There was no readable text to index in \"$sourceName\", so nothing was imported."
            )
        }
        val now = System.currentTimeMillis()
        val document = KnowledgeDocumentEntity(
            id = UUID.randomUUID().toString(),
            title = title.trim().ifBlank { sourceName },
            sourceName = sourceName,
            mimeType = mimeType,
            sourceType = sourceType,
            charCount = text.trim().length,
            chunkCount = chunks.size,
            isActive = true,
            extractionWarning = warning,
            createdAt = now,
            updatedAt = now
        )
        dao.upsertKnowledgeDocument(document)
        try {
            dao.upsertKnowledgeChunks(
                chunks.mapIndexed { index, chunkText ->
                    KnowledgeChunkEntity(
                        id = UUID.randomUUID().toString(),
                        documentId = document.id,
                        chunkIndex = index,
                        text = chunkText,
                        charCount = chunkText.length,
                        createdAt = now
                    )
                }
            )
        } catch (error: Exception) {
            // Never leave a document row claiming chunks that do not exist.
            dao.deleteKnowledgeChunksForDocument(document.id)
            dao.deleteKnowledgeDocumentById(document.id)
            throw error
        }
        KnowledgeImportResult(document = document, warning = warning)
    }

    /** Pauses/resumes a document. Paused documents are skipped by search. */
    suspend fun setDocumentActive(documentId: String, isActive: Boolean) =
        withContext(Dispatchers.IO) {
            dao.setKnowledgeDocumentActive(
                id = documentId,
                isActive = isActive,
                updatedAt = System.currentTimeMillis()
            )
        }

    /** Deletes a document and all its chunks. */
    suspend fun deleteDocument(documentId: String) = withContext(Dispatchers.IO) {
        dao.deleteKnowledgeChunksForDocument(documentId)
        dao.deleteKnowledgeDocumentById(documentId)
    }

    /**
     * BM25 search over active documents only. Used by the live search
     * tester in the Knowledge card and by chat auto-injection, so what the
     * tester shows is exactly what a chat would receive.
     */
    suspend fun search(
        query: String,
        topK: Int = KnowledgeRag.DEFAULT_TOP_K
    ): List<KnowledgeSearchResult> = withContext(Dispatchers.IO) {
        val documents = dao.getKnowledgeDocumentsOnce()
        if (documents.none { it.isActive }) return@withContext emptyList()
        val byId = documents.associateBy { it.id }
        val inputs = dao.getAllKnowledgeChunksOnce().mapNotNull { chunk ->
            val document = byId[chunk.documentId] ?: return@mapNotNull null
            KnowledgeChunkInput(
                chunkId = chunk.id,
                documentId = document.id,
                documentTitle = document.title,
                chunkIndex = chunk.chunkIndex,
                text = chunk.text,
                isDocumentActive = document.isActive
            )
        }
        KnowledgeRag.search(query = query, chunks = inputs, topK = topK)
    }

    companion object {
        private const val PREFS_NAME = "aerodock_knowledge"
        private const val KEY_AUTO_INJECT = "auto_inject_enabled"

        /** Chat auto-injection switch, shared by the card and the chat chip. */
        fun isAutoInjectEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_INJECT, true)

        fun setAutoInjectEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_AUTO_INJECT, enabled).apply()
        }
    }
}
