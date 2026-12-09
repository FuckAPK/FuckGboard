package org.lyaaz.fuckgboard.compiler

import android.database.sqlite.SQLiteDatabase
import java.io.Closeable
import java.io.File
import java.util.zip.CRC32
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import org.lyaaz.fuckgboard.store.BuildPolicy
import org.lyaaz.fuckgboard.store.BuiltSourceSummary
import org.lyaaz.fuckgboard.store.CalibrationSummary
import org.lyaaz.fuckgboard.store.FixedCostTier
import org.lyaaz.fuckgboard.store.SourceFormat
import org.lyaaz.fuckgboard.store.SourceProfileSummary
import org.lyaaz.fuckgboard.store.UnsupportedSyllableExample

data class CalibrationModel(
    val sourceName: String,
    val syllableBucket: Int, // 0 = all, 1..4 = min(syllables, 4)
    val intercept: Double,
    val slope: Double,
    val anchorCount: Int,
    val holdoutMae: Double?,
    val baselineMae: Double?,
) {
    fun predict(weight: Double): Int {
        val value = intercept + slope * ln(weight)
        return floor(value + 0.5).toInt().coerceIn(0, 510)
    }

    fun toSummary(): CalibrationSummary = CalibrationSummary(
        sourceName = sourceName,
        syllableBucket = syllableBucket,
        anchorCount = anchorCount,
        intercept = intercept,
        slope = slope,
        holdoutMae = holdoutMae,
        baselineMae = baselineMae,
    )
}

data class StagedRow(
    val word: String,
    val reading: String,
    val key: ByteArray,
    val weight: Double,
    val source: String,
    val sourcePriority: Int,
    val line: Int,
    val syllables: Int,
    val originalWordId: Int?,
    val originalTotal: Int?,
)

data class AdditionEntry(
    val word: String,
    val reading: String,
    val key: ByteArray,
    val cost: Int,
    val isNewWord: Boolean,
)

data class AnchorRow(
    val source: String,
    val word: String,
    val syllables: Int,
    val weight: Double,
    val originalTotal: Int,
)

data class ScoreRow(
    val word: String,
    val key: ByteArray,
    val source: String,
    val syllables: Int,
    val weight: Double,
    val originalTotal: Int?,
    val originalWordId: Int?,
)

/** Abstraction over SQLite (Android) and in-memory (JVM unit test) staging storage. */
interface EntryStagingStore : Closeable {
    fun upsertBatch(rows: List<StagedRow>)
    fun forEachAnchor(action: (AnchorRow) -> Unit)
    fun forEachEntry(action: (ScoreRow) -> Unit)
    fun updateScores(updates: List<ScoreUpdate>)
    fun selectAndBudget(maxNewWords: Int): Map<String, Int>
    fun collectSelectedAdditions(): List<AdditionEntry>
}

data class ScoreUpdate(
    val word: String,
    val key: ByteArray,
    val predictedCost: Int?,
    val reason: String,
)

/** Android built-in SQLite staging table, compatible with API 26+ (no SQLite 3.24+ UPSERT required). */
class AndroidSqliteStagingStore(private val dbFile: File) : EntryStagingStore {
    private val db: SQLiteDatabase

    init {
        dbFile.parentFile?.mkdirs()
        if (dbFile.exists()) dbFile.delete()
        db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        // PRAGMA journal_mode returns a result row on Android SQLite and must use rawQuery, not execSQL.
        db.rawQuery("PRAGMA journal_mode = OFF", null).use { it.moveToFirst() }
        db.execSQL("PRAGMA synchronous = OFF")
        db.execSQL("PRAGMA temp_store = MEMORY")
        db.execSQL(
            """
            CREATE TABLE entries(
                word TEXT NOT NULL,
                reading TEXT NOT NULL,
                key BLOB NOT NULL,
                weight REAL NOT NULL,
                source TEXT NOT NULL,
                source_priority INTEGER NOT NULL,
                line INTEGER NOT NULL,
                syllables INTEGER NOT NULL,
                original_word_id INTEGER,
                original_total INTEGER,
                predicted_cost INTEGER,
                selected INTEGER NOT NULL DEFAULT 0,
                reason TEXT,
                PRIMARY KEY(word, key)
            )
            """.trimIndent(),
        )
    }

    private val insertStmt = db.compileStatement(
        """
        INSERT OR IGNORE INTO entries(
            word, reading, key, weight, source, source_priority, line, syllables, original_word_id, original_total
        ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent(),
    )

    private val updateConflictStmt = db.compileStatement(
        """
        UPDATE entries
        SET reading = ?, weight = ?, source = ?, source_priority = ?, line = ?, syllables = ?
        WHERE word = ? AND key = ?
          AND (source_priority > ? OR (source_priority = ? AND weight < ?))
        """.trimIndent(),
    )

    private val updateScoreStmt = db.compileStatement(
        "UPDATE entries SET predicted_cost = ?, reason = ? WHERE word = ? AND key = ?",
    )

    override fun upsertBatch(rows: List<StagedRow>) {
        if (rows.isEmpty()) return
        db.beginTransaction()
        try {
            for (r in rows) {
                insertStmt.clearBindings()
                insertStmt.bindString(1, r.word)
                insertStmt.bindString(2, r.reading)
                insertStmt.bindBlob(3, r.key)
                insertStmt.bindDouble(4, r.weight)
                insertStmt.bindString(5, r.source)
                insertStmt.bindLong(6, r.sourcePriority.toLong())
                insertStmt.bindLong(7, r.line.toLong())
                insertStmt.bindLong(8, r.syllables.toLong())
                if (r.originalWordId != null) insertStmt.bindLong(9, r.originalWordId.toLong()) else insertStmt.bindNull(9)
                if (r.originalTotal != null) insertStmt.bindLong(10, r.originalTotal.toLong()) else insertStmt.bindNull(10)
                if (insertStmt.executeUpdateDelete() == 0) {
                    updateConflictStmt.clearBindings()
                    updateConflictStmt.bindString(1, r.reading)
                    updateConflictStmt.bindDouble(2, r.weight)
                    updateConflictStmt.bindString(3, r.source)
                    updateConflictStmt.bindLong(4, r.sourcePriority.toLong())
                    updateConflictStmt.bindLong(5, r.line.toLong())
                    updateConflictStmt.bindLong(6, r.syllables.toLong())
                    updateConflictStmt.bindString(7, r.word)
                    updateConflictStmt.bindBlob(8, r.key)
                    updateConflictStmt.bindLong(9, r.sourcePriority.toLong())
                    updateConflictStmt.bindLong(10, r.sourcePriority.toLong())
                    updateConflictStmt.bindDouble(11, r.weight)
                    updateConflictStmt.executeUpdateDelete()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun forEachAnchor(action: (AnchorRow) -> Unit) {
        var lastRowId = 0L
        val page = ArrayList<AnchorRow>(4096)
        while (true) {
            page.clear()
            db.rawQuery(
                "SELECT rowid, source, word, syllables, weight, original_total FROM entries " +
                    "WHERE rowid > ? AND original_total IS NOT NULL ORDER BY rowid LIMIT 4096",
                arrayOf(lastRowId.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    lastRowId = cursor.getLong(0)
                    page.add(
                        AnchorRow(
                            source = cursor.getString(1),
                            word = cursor.getString(2),
                            syllables = cursor.getInt(3),
                            weight = cursor.getDouble(4),
                            originalTotal = cursor.getInt(5),
                        )
                    )
                }
            }
            if (page.isEmpty()) break
            for (row in page) action(row)
        }
    }

    /** Paginates by rowid and closes each cursor before emitting rows so callers may safely update entries. */
    override fun forEachEntry(action: (ScoreRow) -> Unit) {
        var lastRowId = 0L
        val page = ArrayList<ScoreRow>(4096)
        while (true) {
            page.clear()
            db.rawQuery(
                "SELECT rowid, word, key, source, syllables, weight, original_total, original_word_id FROM entries " +
                    "WHERE rowid > ? ORDER BY rowid LIMIT 4096",
                arrayOf(lastRowId.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    lastRowId = cursor.getLong(0)
                    page.add(
                        ScoreRow(
                            word = cursor.getString(1),
                            key = cursor.getBlob(2),
                            source = cursor.getString(3),
                            syllables = cursor.getInt(4),
                            weight = cursor.getDouble(5),
                            originalTotal = if (cursor.isNull(6)) null else cursor.getInt(6),
                            originalWordId = if (cursor.isNull(7)) null else cursor.getInt(7),
                        )
                    )
                }
            }
            if (page.isEmpty()) break
            for (row in page) action(row)
        }
    }

    override fun updateScores(updates: List<ScoreUpdate>) {
        if (updates.isEmpty()) return
        db.beginTransaction()
        try {
            for (u in updates) {
                updateScoreStmt.clearBindings()
                if (u.predictedCost != null) updateScoreStmt.bindLong(1, u.predictedCost.toLong()) else updateScoreStmt.bindNull(1)
                updateScoreStmt.bindString(2, u.reason)
                updateScoreStmt.bindString(3, u.word)
                updateScoreStmt.bindBlob(4, u.key)
                updateScoreStmt.executeUpdateDelete()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun selectAndBudget(maxNewWords: Int): Map<String, Int> {
        db.beginTransaction()
        try {
            db.execSQL(
                "UPDATE entries SET selected = 1, reason = 'add_existing_word_reading' WHERE reason = 'candidate_existing_word_reading'",
            )
            when {
                maxNewWords < 0 -> {
                    db.execSQL(
                        "UPDATE entries SET selected = 1, reason = 'add_new_word' WHERE reason = 'candidate_new_word'",
                    )
                }
                maxNewWords > 0 -> {
                    val selectedWords = ArrayList<String>(minOf(maxNewWords, 65536))
                    val sql = "SELECT word FROM entries WHERE reason = 'candidate_new_word' " +
                        "GROUP BY word ORDER BY CASE WHEN length(word) = 1 THEN 0 ELSE 1 END, min(predicted_cost), word " +
                        "LIMIT $maxNewWords"
                    db.rawQuery(sql, null).use { cursor ->
                        while (cursor.moveToNext()) {
                            selectedWords.add(cursor.getString(0))
                        }
                    }
                    val selectWordStmt = db.compileStatement(
                        "UPDATE entries SET selected = 1, reason = 'add_new_word' WHERE word = ? AND reason = 'candidate_new_word'",
                    )
                    try {
                        for (word in selectedWords) {
                            selectWordStmt.bindString(1, word)
                            selectWordStmt.executeUpdateDelete()
                        }
                    } finally {
                        selectWordStmt.close()
                    }
                }
            }
            db.execSQL("UPDATE entries SET reason = 'skip_new_word_budget' WHERE reason = 'candidate_new_word'")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        val counts = LinkedHashMap<String, Int>()
        db.rawQuery("SELECT reason, count(*) FROM entries GROUP BY reason", null).use { cursor ->
            while (cursor.moveToNext()) {
                counts[cursor.getString(0) ?: "unknown"] = cursor.getInt(1)
            }
        }
        return counts
    }

    override fun collectSelectedAdditions(): List<AdditionEntry> {
        val list = ArrayList<AdditionEntry>()
        db.rawQuery(
            "SELECT word, reading, key, predicted_cost, reason FROM entries WHERE selected = 1 ORDER BY key, predicted_cost, word",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(
                    AdditionEntry(
                        word = cursor.getString(0),
                        reading = cursor.getString(1),
                        key = cursor.getBlob(2),
                        cost = cursor.getInt(3),
                        isNewWord = cursor.getString(4) == "add_new_word",
                    )
                )
            }
        }
        return list
    }

    override fun close() {
        runCatching { insertStmt.close() }
        runCatching { updateConflictStmt.close() }
        runCatching { updateScoreStmt.close() }
        runCatching { db.close() }
        dbFile.delete()
    }
}

/** Pure JVM in-memory staging store matching SQLite staging semantics for unit tests. */
class InMemoryStagingStore : EntryStagingStore {
    private data class PairId(val word: String, val key: ByteKey)
    private data class Record(
        val word: String,
        var reading: String,
        val key: ByteKey,
        var weight: Double,
        var source: String,
        var sourcePriority: Int,
        var line: Int,
        var syllables: Int,
        val originalWordId: Int?,
        val originalTotal: Int?,
        var predictedCost: Int? = null,
        var selected: Boolean = false,
        var reason: String? = null,
    )

    private val entries = LinkedHashMap<PairId, Record>()

    override fun upsertBatch(rows: List<StagedRow>) {
        for (r in rows) {
            val id = PairId(r.word, ByteKey(r.key))
            val existing = entries[id]
            if (existing == null) {
                entries[id] = Record(
                    r.word, r.reading, id.key, r.weight, r.source, r.sourcePriority,
                    r.line, r.syllables, r.originalWordId, r.originalTotal,
                )
            } else if (r.sourcePriority < existing.sourcePriority ||
                (r.sourcePriority == existing.sourcePriority && r.weight > existing.weight)
            ) {
                existing.reading = r.reading
                existing.weight = r.weight
                existing.source = r.source
                existing.sourcePriority = r.sourcePriority
                existing.line = r.line
                existing.syllables = r.syllables
            }
        }
    }

    override fun forEachAnchor(action: (AnchorRow) -> Unit) {
        for (rec in entries.values) {
            val total = rec.originalTotal ?: continue
            action(AnchorRow(rec.source, rec.word, rec.syllables, rec.weight, total))
        }
    }

    override fun forEachEntry(action: (ScoreRow) -> Unit) {
        for (rec in entries.values) {
            action(
                ScoreRow(
                    rec.word, rec.key.bytes, rec.source, rec.syllables, rec.weight,
                    rec.originalTotal, rec.originalWordId,
                )
            )
        }
    }

    override fun updateScores(updates: List<ScoreUpdate>) {
        for (u in updates) {
            val rec = entries[PairId(u.word, ByteKey(u.key))] ?: continue
            rec.predictedCost = u.predictedCost
            rec.reason = u.reason
        }
    }

    override fun selectAndBudget(maxNewWords: Int): Map<String, Int> {
        val wordMinCost = HashMap<String, Int>()
        for (rec in entries.values) {
            when (rec.reason) {
                "candidate_existing_word_reading" -> {
                    rec.selected = true
                    rec.reason = "add_existing_word_reading"
                }
                "candidate_new_word" -> {
                    val cost = rec.predictedCost ?: continue
                    val prev = wordMinCost[rec.word]
                    if (prev == null || cost < prev) wordMinCost[rec.word] = cost
                }
            }
        }
        val rankedWords = wordMinCost.entries.sortedWith(
            compareBy<Map.Entry<String, Int>> { if (it.key.codePointCount(0, it.key.length) == 1) 0 else 1 }
                .thenBy { it.value }
                .thenBy { it.key }
        ).map { it.key }
        val chosen = if (maxNewWords < 0) rankedWords.toHashSet() else rankedWords.take(maxNewWords).toHashSet()
        for (rec in entries.values) {
            if (rec.reason == "candidate_new_word") {
                if (rec.word in chosen) {
                    rec.selected = true
                    rec.reason = "add_new_word"
                } else {
                    rec.reason = "skip_new_word_budget"
                }
            }
        }
        val counts = LinkedHashMap<String, Int>()
        for (rec in entries.values) {
            val key = rec.reason ?: "unknown"
            counts[key] = (counts[key] ?: 0) + 1
        }
        return counts
    }

    override fun collectSelectedAdditions(): List<AdditionEntry> =
        entries.values
            .filter { it.selected }
            .sortedWith(
                compareBy<Record> { it.key }
                    .thenBy { it.predictedCost ?: Int.MAX_VALUE }
                    .thenBy { it.word }
            )
            .map { rec ->
                AdditionEntry(
                    word = rec.word,
                    reading = rec.reading,
                    key = rec.key.bytes,
                    cost = requireNotNull(rec.predictedCost),
                    isNewWord = rec.reason == "add_new_word",
                )
            }

    override fun close() {
        entries.clear()
    }
}

data class PipelineSourceInput(
    val id: String,
    val displayName: String,
    val sha256: String,
    val file: File,
    val profile: SourceProfileSummary,
    val format: SourceFormat = profile.format,
    val fixedCostTier: FixedCostTier? = null,
)

data class StagingOutcome(
    val sourceSummaries: List<BuiltSourceSummary>,
    val unsupportedSyllables: Int,
    val unsupportedExamples: List<UnsupportedSyllableExample>,
)

/** Scoring, log-linear calibration, and budget selection faithfully matching dictionary_pipeline.py. */
object DictionaryPipeline {
    const val MIN_ANCHORS = 64

    fun bucket(syllableLength: Int): Int = minOf(syllableLength, 4)

    fun splitTest(word: String): Boolean {
        val crc = CRC32()
        crc.update(word.toByteArray(Charsets.UTF_8))
        return (crc.value % 5L) == 0L
    }

    fun regress(
        sourceName: String,
        syllableBucket: Int,
        points: List<Pair<Double, Int>>,
    ): CalibrationModel {
        require(points.size >= MIN_ANCHORS) { "Too few calibration anchors" }
        var sumX = 0.0
        var sumY = 0.0
        for ((x, y) in points) {
            sumX += x
            sumY += y
        }
        val meanX = sumX / points.size
        val meanY = sumY / points.size
        var variance = 0.0
        var covariance = 0.0
        for ((x, y) in points) {
            val dx = x - meanX
            variance += dx * dx
            covariance += dx * (y - meanY)
        }
        require(variance > 0.0) { "Calibration weights are constant" }
        val slope = covariance / variance
        require(slope < 0.0) { "Weights have no negative relationship with Gboard cost" }
        return CalibrationModel(
            sourceName = sourceName,
            syllableBucket = syllableBucket,
            intercept = meanY - slope * meanX,
            slope = slope,
            anchorCount = points.size,
            holdoutMae = null,
            baselineMae = null,
        )
    }

    fun calibrate(
        store: EntryStagingStore,
        fixedCostSources: Set<String> = emptySet(),
    ): Map<Pair<String, Int>, CalibrationModel> {
        val pools = LinkedHashMap<Pair<String, Int>, MutableList<Triple<Double, Int, Boolean>>>()
        store.forEachAnchor { anchor ->
            if (anchor.source in fixedCostSources) return@forEachAnchor
            val point = Triple(ln(anchor.weight), anchor.originalTotal, splitTest(anchor.word))
            pools.getOrPut(anchor.source to 0) { ArrayList() }.add(point)
            pools.getOrPut(anchor.source to bucket(anchor.syllables)) { ArrayList() }.add(point)
        }
        val models = LinkedHashMap<Pair<String, Int>, CalibrationModel>()
        val sortedKeys = pools.keys.sortedWith(compareBy<Pair<String, Int>> { it.first }.thenBy { it.second })
        for ((source, lengthBucket) in sortedKeys) {
            val points = pools.getValue(source to lengthBucket)
            if (points.size < MIN_ANCHORS) continue
            val fitted = try {
                regress(source, lengthBucket, points.map { it.first to it.second })
            } catch (_: IllegalArgumentException) {
                continue
            }
            val train = points.filter { !it.third }.map { it.first to it.second }
            val test = points.filter { it.third }.map { it.first to it.second }
            val trained = try {
                regress(source, lengthBucket, train)
            } catch (_: IllegalArgumentException) {
                continue
            }
            var holdoutMae: Double? = null
            var baselineMae: Double? = null
            if (test.isNotEmpty()) {
                val sortedTrainY = train.map { it.second }.sorted()
                val mid = sortedTrainY.size / 2
                val median = if (sortedTrainY.size % 2 == 1) {
                    sortedTrainY[mid].toDouble()
                } else {
                    (sortedTrainY[mid - 1] + sortedTrainY[mid]) / 2.0
                }
                holdoutMae = test.sumOf { (x, y) -> abs(trained.predict(exp(x)) - y).toDouble() } / test.size
                baselineMae = test.sumOf { (_, y) -> abs(median - y) } / test.size
            }
            models[source to lengthBucket] = fitted.copy(holdoutMae = holdoutMae, baselineMae = baselineMae)
        }
        return models
    }

    fun stageInputs(
        store: EntryStagingStore,
        sources: List<PipelineSourceInput>,
        syllableMapping: Map<String, Int>,
        original: SystemDictionary,
        policy: BuildPolicy,
        checkCancelled: () -> Unit = {},
        onSourceProgress: (String) -> Unit = {},
    ): StagingOutcome {
        val candidateCache = object : LinkedHashMap<ByteKey, Map<Int, Int>>(4096, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ByteKey, Map<Int, Int>>): Boolean =
                size > 8192
        }

        fun originalCandidates(key: ByteKey): Map<Int, Int> {
            candidateCache[key]?.let { return it }
            val readId = original.indexOf(key.bytes)
            val result = if (readId < 0) {
                emptyMap()
            } else {
                val start = original.bounds[readId]
                val end = original.bounds[readId + 1]
                val map = HashMap<Int, Int>((end - start) * 2)
                for (edge in start until end) {
                    val wordId = original.links[edge]
                    val rank = original.wordRank[wordId]
                    val total = (original.properties5[rank * 5].toInt() and 0xFF) +
                        (original.edgeBytes[edge].toInt() and 0xFF)
                    map.putIfAbsent(wordId, total)
                }
                map
            }
            candidateCache[key] = result
            return result
        }

        val summaries = ArrayList<BuiltSourceSummary>()
        var unsupportedTotal = 0
        val unsupportedExamples = ArrayList<UnsupportedSyllableExample>()
        val batch = ArrayList<StagedRow>(8192)

        for ((priority, src) in sources.withIndex()) {
            checkCancelled()
            onSourceProgress(src.displayName)
            val isFixedCost = src.fixedCostTier != null
            if (src.profile.readingPresent == 0) {
                summaries.add(BuiltSourceSummary(src.displayName, src.sha256, 0, "NO_READING"))
                continue
            }
            if (!isFixedCost && src.profile.skipReason != null) {
                summaries.add(BuiltSourceSummary(src.displayName, src.sha256, 0, src.profile.skipReason.name))
                continue
            }
            var eligibleRows = 0
            var processed = 0
            SourceAdapters.forEachEntry(src.file, src.format) { entry ->
                if (++processed and 4095 == 0) checkCancelled()
                val weight: Double = if (isFixedCost) {
                    // Fixed-priority sources include entries regardless of missing/constant weights.
                    entry.weight?.takeIf { it.isFinite() && it > 0 } ?: 1.0
                } else {
                    if (entry.weightStatus != WeightStatus.VALID) return@forEachEntry
                    val w = entry.weight ?: return@forEachEntry
                    if (w < policy.minWeight) return@forEachEntry
                    w
                }
                val reading = entry.reading ?: return@forEachEntry
                if (reading.isEmpty()) return@forEachEntry

                var missing: MutableList<String>? = null
                for (part in reading) {
                    if (part !in syllableMapping) {
                        if (missing == null) missing = ArrayList()
                        missing.add(part)
                    }
                }
                if (missing != null) {
                    unsupportedTotal++
                    if (unsupportedExamples.size < 10) {
                        unsupportedExamples.add(
                            UnsupportedSyllableExample(src.displayName, entry.line, entry.text, missing)
                        )
                    }
                    return@forEachEntry
                }

                if (hasControlOrPrivateChar(entry.text)) return@forEachEntry

                val wordBytes = entry.text.toByteArray(Charsets.UTF_8)
                val keyBytes = SyllableMapper.normalizeReading(reading, syllableMapping)
                val wordIdRaw = original.indexOf(wordBytes)
                val wordId = if (wordIdRaw >= 0) wordIdRaw else null
                if (wordId != null && original.wordRank[wordId] < 0) {
                    return@forEachEntry
                }
                val originalTotal = if (wordId != null) originalCandidates(ByteKey(keyBytes))[wordId] else null
                batch.add(
                    StagedRow(
                        word = entry.text,
                        reading = reading.joinToString(" "),
                        key = keyBytes,
                        weight = weight,
                        source = src.displayName,
                        sourcePriority = priority,
                        line = entry.line,
                        syllables = reading.size,
                        originalWordId = wordId,
                        originalTotal = originalTotal,
                    )
                )
                eligibleRows++
                if (batch.size >= 8192) {
                    store.upsertBatch(batch)
                    batch.clear()
                }
            }
            if (batch.isNotEmpty()) {
                store.upsertBatch(batch)
                batch.clear()
            }
            summaries.add(BuiltSourceSummary(src.displayName, src.sha256, eligibleRows, null))
        }

        return StagingOutcome(summaries, unsupportedTotal, unsupportedExamples)
    }

    fun scoreAndSelect(
        store: EntryStagingStore,
        models: Map<Pair<String, Int>, CalibrationModel>,
        maxNewWords: Int,
        fixedCostBySource: Map<String, Int> = emptyMap(),
        checkCancelled: () -> Unit = {},
    ): Map<String, Int> {
        val updates = ArrayList<ScoreUpdate>(8192)
        store.forEachEntry { row ->
            val fixedCost = fixedCostBySource[row.source]
            val predictedCost = when {
                fixedCost != null -> fixedCost
                else -> {
                    val model = models[row.source to bucket(row.syllables)] ?: models[row.source to 0]
                    model?.predict(row.weight)
                }
            }
            val update = if (predictedCost == null) {
                ScoreUpdate(row.word, row.key, null, "no_calibration")
            } else {
                val reason = when {
                    row.originalTotal != null -> "already_present"
                    row.originalWordId != null -> "candidate_existing_word_reading"
                    else -> "candidate_new_word"
                }
                ScoreUpdate(row.word, row.key, predictedCost, reason)
            }
            updates.add(update)
            if (updates.size >= 8192) {
                checkCancelled()
                store.updateScores(updates)
                updates.clear()
            }
        }
        if (updates.isNotEmpty()) {
            store.updateScores(updates)
            updates.clear()
        }
        checkCancelled()
        return store.selectAndBudget(maxNewWords)
    }

    private fun hasControlOrPrivateChar(text: String): Boolean {
        for (ch in text) {
            val code = ch.code
            if (code < 32 || code in 0xE000..0xF8FF) return true
        }
        return false
    }
}
