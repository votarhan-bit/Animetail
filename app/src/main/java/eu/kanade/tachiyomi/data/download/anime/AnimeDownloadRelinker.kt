package eu.kanade.tachiyomi.data.download.anime

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.math.abs

class AnimeDownloadRelinker(
    private val context: Context,
    private val provider: AnimeDownloadProvider = Injekt.get(),
    private val cache: AnimeDownloadCache = Injekt.get(),
    private val sourceManager: AnimeSourceManager = Injekt.get(),
) {

    data class MatchedItem(
        val sourceFile: UniFile,
        val episode: Episode,
        val alreadyDownloaded: Boolean,
    )

    data class ScanResult(
        val folderUri: Uri,
        val folderName: String,
        val matched: List<MatchedItem>,
        val unmatched: List<UniFile>,
        val isSameAnimeDir: Boolean,
    ) {
        val linkableCount: Int
            get() = matched.count { !it.alreadyDownloaded }

        val alreadyDownloadedCount: Int
            get() = matched.count { it.alreadyDownloaded }
    }

    data class RelinkReport(
        val linkedCount: Int,
        val skippedCount: Int,
        val failedCount: Int,
    )

    suspend fun scanFolder(
        folderUri: Uri,
        anime: Anime,
        episodes: List<Episode>,
    ): ScanResult = withContext(Dispatchers.IO) {
        val folder = UniFile.fromTreeUri(context, folderUri)
            ?: throw IllegalArgumentException("Der ausgewählte Ordner konnte nicht geöffnet werden.")

        val source = sourceManager.getOrStub(anime.source)
        val existingAnimeDir = provider.findAnimeDir(anime.title, source)
        val isSameAnimeDir = existingAnimeDir != null && isSameDirectory(folder, existingAnimeDir)

        val candidates = folder.listFiles().orEmpty()
            .filter { file ->
                val name = file.name.orEmpty()
                if (name.isBlank() || name.endsWith(AnimeDownloader.TMP_DIR_SUFFIX)) {
                    false
                } else if (file.isDirectory) {
                    containsVideoFile(file)
                } else {
                    isVideoFile(file)
                }
            }
            .sortedBy { it.name.orEmpty().lowercase() }

        val validNamesByEpisodeId = episodes.associate { ep ->
            ep.id to provider.getValidEpisodeDirNames(ep.name, ep.scanlator, ep.url).toSet()
        }

        val usedEpisodeIds = mutableSetOf<Long>()
        val matched = mutableListOf<MatchedItem>()
        val unmatched = mutableListOf<UniFile>()

        for (candidate in candidates) {
            val rawName = candidate.name.orEmpty()
            val baseName = if (candidate.isDirectory) rawName else candidate.nameWithoutExtension.orEmpty()

            // 1. Exakter Treffer über gültige Ordnernamen
            val exactDirMatch = episodes.firstOrNull { ep ->
                ep.id !in usedEpisodeIds && rawName in validNamesByEpisodeId[ep.id].orEmpty()
            }

            // 2. Namensvergleich ohne alten 6-stelligen URL-Hash (z. B. Specials/OVAs)
            val cleanedCandidateName = stripTrailingHash(baseName).lowercase()
            val cleanedNameMatch = exactDirMatch ?: episodes.firstOrNull { ep ->
                if (ep.id in usedEpisodeIds) return@firstOrNull false
                val expectedWithoutHash = provider.getEpisodeDirName(
                    episodeName = ep.name,
                    episodeScanlator = ep.scanlator,
                    episodeUrl = ep.url,
                    includeHash = false,
                ).lowercase()
                cleanedCandidateName == expectedWithoutHash ||
                    cleanedCandidateName == ep.name.trim().lowercase()
            }

            // 3. Fallback über extrahierte Episodennummer
            val episodeMatch = cleanedNameMatch ?: run {
                val extractedNumber = extractEpisodeNumber(baseName)
                if (extractedNumber != null) {
                    episodes.firstOrNull { ep ->
                        ep.id !in usedEpisodeIds &&
                            ep.episodeNumber.toDouble() >= 0.0 &&
                            abs(ep.episodeNumber.toDouble() - extractedNumber) < 0.001
                    }
                } else {
                    null
                }
            }

            if (episodeMatch != null) {
                usedEpisodeIds += episodeMatch.id
                val alreadyDownloaded = cache.isEpisodeDownloaded(
                    episodeName = episodeMatch.name,
                    episodeScanlator = episodeMatch.scanlator,
                    episodeUrl = episodeMatch.url,
                    animeTitle = anime.title,
                    sourceId = anime.source,
                    skipCache = true,
                )
                matched += MatchedItem(
                    sourceFile = candidate,
                    episode = episodeMatch,
                    alreadyDownloaded = alreadyDownloaded,
                )
            } else {
                unmatched += candidate
            }
        }

        ScanResult(
            folderUri = folderUri,
            folderName = folder.name ?: folderUri.lastPathSegment.orEmpty(),
            matched = matched.sortedBy { it.episode.episodeNumber },
            unmatched = unmatched,
            isSameAnimeDir = isSameAnimeDir,
        )
    }

    suspend fun applyRelink(
        scanResult: ScanResult,
        anime: Anime,
        moveFiles: Boolean = true,
    ): RelinkReport = withContext(Dispatchers.IO) {
        val source = sourceManager.getOrStub(anime.source)
        val targetAnimeDir = provider.getAnimeDir(anime.title, source)

        var linked = 0
        var skipped = 0
        var failed = 0

        for (item in scanResult.matched) {
            if (item.alreadyDownloaded) {
                skipped++
                continue
            }

            val episode = item.episode
            val targetDirName = provider.getEpisodeDirName(
                episodeName = episode.name,
                episodeScanlator = episode.scanlator,
                episodeUrl = episode.url,
            )

            val success = try {
                relinkSingleItem(
                    sourceFile = item.sourceFile,
                    targetAnimeDir = targetAnimeDir,
                    targetDirName = targetDirName,
                    isSameAnimeDir = scanResult.isSameAnimeDir,
                    moveFiles = moveFiles,
                )
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) {
                    "Fehler beim Zuordnen von '${item.sourceFile.name}' zu '${episode.name}'"
                }
                false
            }

            if (success) {
                cache.addEpisode(targetDirName, targetAnimeDir, anime)
                linked++
            } else {
                failed++
            }
        }

        if (linked > 0) {
            cache.invalidateCache()
        }

        RelinkReport(
            linkedCount = linked,
            skippedCount = skipped,
            failedCount = failed,
        )
    }

    private fun relinkSingleItem(
        sourceFile: UniFile,
        targetAnimeDir: UniFile,
        targetDirName: String,
        isSameAnimeDir: Boolean,
        moveFiles: Boolean,
    ): Boolean {
        val existingTarget = targetAnimeDir.findFile(targetDirName)
        if (existingTarget != null && existingTarget.isDirectory && containsVideoFile(existingTarget)) {
            return true
        }

        // Schnellpfad: gleicher Anime-Ordner + Episoden-Unterordner -> direkt umbenennen
        if (isSameAnimeDir && sourceFile.isDirectory && moveFiles) {
            val currentName = sourceFile.name.orEmpty()
            if (currentName == targetDirName) return true

            if (currentName.equals(targetDirName, ignoreCase = true)) {
                val tempName = targetDirName + AnimeDownloader.TMP_DIR_SUFFIX
                if (!sourceFile.renameTo(tempName)) return false
            }
            if (sourceFile.renameTo(targetDirName)) {
                return true
            }
        }

        // Standardpfad: Ziel-Episodenordner anlegen und Dateien kopieren
        val targetEpisodeDir = existingTarget?.takeIf { it.isDirectory }
            ?: targetAnimeDir.createDirectory(targetDirName)
            ?: return false

        val filesToCopy = if (sourceFile.isDirectory) {
            sourceFile.listFiles().orEmpty().filter { it.isFile && (isVideoFile(it) || isSubtitleFile(it)) }
        } else {
            listOf(sourceFile)
        }

        if (filesToCopy.isEmpty()) return false

        var copiedVideoCount = 0
        for (file in filesToCopy) {
            val fileName = file.name ?: continue
            val copied = copyUniFile(file, targetEpisodeDir, fileName)
            if (!copied) return false
            if (isVideoFile(file)) copiedVideoCount++
        }

        if (copiedVideoCount == 0) return false

        if (moveFiles) {
            sourceFile.delete()
        }

        return true
    }

    private fun copyUniFile(source: UniFile, targetDir: UniFile, targetFileName: String): Boolean {
        val targetFile = targetDir.findFile(targetFileName)?.takeIf { it.isFile }
            ?: targetDir.createFile(targetFileName)
            ?: return false

        if (source.uri == targetFile.uri) return true

        val sourceSize = source.length()
        context.contentResolver.openInputStream(source.uri)?.use { input ->
            context.contentResolver.openOutputStream(targetFile.uri, "wt")?.use { output ->
                input.copyTo(output, bufferSize = 256 * 1024)
            } ?: return false
        } ?: return false

        val copiedSize = targetFile.length()
        return copiedSize > 0L && (sourceSize <= 0L || copiedSize == sourceSize)
    }

    private fun isSameDirectory(dirA: UniFile, dirB: UniFile): Boolean {
        if (dirA.uri == dirB.uri) return true
        val pathA = dirA.filePath
        val pathB = dirB.filePath
        return !pathA.isNullOrBlank() && pathA == pathB
    }

    private fun containsVideoFile(dir: UniFile): Boolean {
        return dir.listFiles().orEmpty().any { it.isFile && isVideoFile(it) }
    }

    private fun isVideoFile(file: UniFile): Boolean {
        val mime = file.type.orEmpty()
        if ("video" in mime) return true
        val ext = file.extension.orEmpty().lowercase()
        return ext in VIDEO_EXTENSIONS
    }

    private fun isSubtitleFile(file: UniFile): Boolean {
        val ext = file.extension.orEmpty().lowercase()
        return ext in SUBTITLE_EXTENSIONS
    }

    private fun stripTrailingHash(name: String): String {
        return name.replace(TRAILING_HASH_REGEX, "").trim()
    }

    internal fun extractEpisodeNumber(rawName: String): Double? {
        val cleaned = stripTrailingHash(rawName)
            .replace(BRACKET_HASH_REGEX, " ")
            .replace(TECH_TAG_REGEX, " ")
            .trim()

        SEASON_EPISODE_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { return it }
        KEYWORD_EPISODE_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { return it }
        SEPARATOR_NUMBER_REGEX.find(cleaned)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { return it }

        val fallbackNumbers = STANDALONE_NUMBER_REGEX.findAll(cleaned)
            .mapNotNull { it.groupValues[1].toDoubleOrNull() }
            .filter { it !in 1950.0..2099.0 }
            .toList()

        return fallbackNumbers.lastOrNull()
    }

    companion object {
        private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "avi", "mov", "m4v", "ts")
        private val SUBTITLE_EXTENSIONS = setOf("srt", "ass", "ssa", "vtt", "sub")

        private val TRAILING_HASH_REGEX = Regex("_[0-9a-fA-F]{6}$")
        private val BRACKET_HASH_REGEX = Regex("\\[[0-9a-fA-F]{8}]")
        private val TECH_TAG_REGEX = Regex(
            "(?i)\\b(2160p|1080p|720p|576p|480p|360p|4k|x264|x265|h\\.?264|h\\.?265|hevc|av1|10bit|8bit|aac\\d?(?:\\.\\d)?|ddp?\\d\\.\\d|flac|bdrip|webrip|web-dl)\\b",
        )
        private val SEASON_EPISODE_REGEX = Regex("(?i)\\bS\\d{1,2}\\s*E(\\d{1,4}(?:\\.\\d+)?)\\b")
        private val KEYWORD_EPISODE_REGEX = Regex(
            "(?i)(?:^|[^a-zA-Z0-9])(?:episode|folge|ep\\.?|kapitel|ova|special|e)\\s*[#:\\-_.]?\\s*(\\d{1,4}(?:\\.\\d+)?)",
        )
        private val SEPARATOR_NUMBER_REGEX = Regex(
            "(?:^|[\\s\\-_])(\\d{1,4}(?:\\.\\d+)?)(?:\\s*v\\d+)?(?:\\s*[\\[\\(\\-]|\\s*$)",
        )
        private val STANDALONE_NUMBER_REGEX = Regex("\\b(\\d{1,4}(?:\\.\\d+)?)\\b")
    }
}
