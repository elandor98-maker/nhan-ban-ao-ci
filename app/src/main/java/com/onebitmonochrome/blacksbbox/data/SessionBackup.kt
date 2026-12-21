package com.onebitmonochrome.blacksbbox.data

import android.content.Context
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.env.BEnvironment
import top.niunaijun.blackbox.fake.device.DeviceSpoofManager
import top.niunaijun.blackbox.fake.device.DeviceSpoofProfile

/**
 * Nhan Ban Ao 1.13: per-instance session backup/restore.
 *
 * What is backed up: the instance's whole data (data + data_de +
 * external data) minus cache/code_cache/lib, plus its simulated
 * device identity (only when one was actually saved) and custom
 * name. Backups live ONLY in the host app's private files dir
 * (never exported), two generations per instance, written to a
 * temp file, fsynced and atomically renamed, with a sidecar
 * manifest (time, in-box versionCode, size, uncompressed size,
 * file count, SHA-256 of the zip).
 *
 * When: after auto-freeze stops the clone (files quiescent) if the
 * last backup is >24h old AND the data changed; mandatorily before
 * an in-box Facebook update; and on demand from the long-press menu.
 * A backup requested while the clone is running stops it first and
 * waits until it is really stopped; if it will not stop, the
 * backup is aborted rather than snapshotting live files.
 *
 * Safety rules (cross-review 1.13):
 * - Any per-file error, empty/tiny data set, low disk, failed
 *   rename or failed sidecar publish aborts the backup WITHOUT
 *   pruning, so a bad backup can never evict a good generation.
 * - Backup/restore hold a cross-process FileLock for the whole
 *   operation, on top of the in-process lock.
 * - Restore tries generations newest-first; each must pass its own
 *   sidecar SHA-256, manifest package/user/version checks, an
 *   uncompressed-size cap while extracting, and contain real data/
 *   files before anything is swapped.
 * - The swap is journaled (swap.journal, written before the first
 *   move, updated per root) and each moved-aside root gets a
 *   .complete marker. A failure mid-swap, or a process death
 *   mid-swap detected on the next backup/restore/latest call,
 *   rolls the original data and identity back instead of deleting
 *   anything blindly.
 *
 * Honest limit: this restores local session data only. If Facebook
 * revoked the session server-side (checkpoint/lock), no local
 * backup can bring it back.
 *
 * All entry points block: call from a background thread.
 * (latestBackup only stats files, plus a non-blocking attempt to
 * recover an interrupted swap if it can take the process lock.)
 */
object SessionBackup {
    private const val TAG = "SessionBackup"
    private const val BACKUP_DIR_NAME = "session-backups"
    private const val MANIFEST_ENTRY = "manifest.properties"
    private const val MAX_GENERATIONS = 2
    private const val AUTO_BACKUP_MIN_AGE_MS = 24L * 60 * 60 * 1000
    private const val MIN_DATA_BYTES = 1024L * 1024
    private const val ORPHAN_AGE_MS = 24L * 60 * 60 * 1000
    private const val STOP_TIMEOUT_MS = 15_000L
    private const val STOP_POLL_MS = 250L
    private const val LOCK_FILE_NAME = ".lock"
    private const val JOURNAL_NAME = "swap.journal"
    private const val ROLLBACK_NEW_NAME = "rollback-new"
    private const val ROLLBACK_NAME = "rollback"

    private val lock = Any()

    data class BackupInfo(
            val createdAtMs: Long,
            val versionCode: Int,
            val sizeBytes: Long,
            val zipFile: File,
            // The sidecar that belongs to THIS zip (never borrowed
            // from another generation), with its SHA-256 and the
            // uncompressed size recorded at backup time.
            val sidecarFile: File? = null,
            val sha256: String? = null,
            val uncompressedBytes: Long = 0L,
            val fileCount: Long = 0L,
            val dataFingerprint: String? = null
    )

    private data class ScanResult(
            val files: Long,
            val bytes: Long,
            val newestMs: Long,
            val dataFiles: Long,
            val errors: Long
    )

    private data class ZipResult(val files: Long, val bytes: Long, val errors: Long)

    private data class ExtractResult(
            val manifest: Properties,
            val files: Long,
            val bytes: Long
    )

    private fun roots(packageName: String, userId: Int): List<Pair<String, File>> =
            listOf(
                    "data" to BEnvironment.getDataDir(packageName, userId),
                    "data_de" to BEnvironment.getDeDataDir(packageName, userId),
                    "external" to BEnvironment.getExternalDataDir(packageName, userId)
            )

    private fun backupDir(context: Context, packageName: String, userId: Int): File {
        val safePkg = packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(File(context.filesDir, BACKUP_DIR_NAME), "${userId}_$safePkg")
    }

    /** Latest backup for this instance, or null. Cheap file stat only. */
    fun latestBackup(context: Context, packageName: String, userId: Int): BackupInfo? {
        return try {
            val dir = backupDir(context, packageName, userId)
            if (dir.isDirectory) {
                // Opportunistic recovery of an interrupted swap.
                // Non-blocking: if a backup/restore holds the process
                // lock (this process or another), skip silently.
                val processLock = tryAcquireProcessLock(dir)
                if (processLock != null) {
                    try {
                        recoverInterruptedSwap(dir, packageName, userId)
                    } catch (e: Exception) {
                        Log.w(TAG, "latestBackup recovery failed: ${e.message}")
                    } finally {
                        processLock.release()
                    }
                }
            }
            listGenerations(dir).firstOrNull()
        } catch (e: Exception) {
            Log.w(TAG, "latestBackup failed: ${e.message}")
            null
        }
    }

    fun latestBackupTimeMs(context: Context, packageName: String, userId: Int): Long =
            latestBackup(context, packageName, userId)?.createdAtMs ?: 0L

    /**
     * Back up every stopped instance that is due. Called by
     * AutoFreezeScheduler right after stopping clones.
     */
    fun backupStoppedInstances(context: Context, instances: List<Pair<String, Int>>) {
        for ((packageName, userId) in instances) {
            try {
                backupIfDue(context, packageName, userId)
            } catch (e: Exception) {
                Log.e(TAG, "Auto backup $packageName@$userId failed: ${e.message}")
            }
        }
    }

    /** Auto rule: last backup >24h old AND data changed since. */
    fun backupIfDue(context: Context, packageName: String, userId: Int): Boolean {
        return try {
            val latest = latestBackup(context, packageName, userId)
            if (latest != null &&
                            System.currentTimeMillis() - latest.createdAtMs <
                                    AUTO_BACKUP_MIN_AGE_MS
            ) {
                false
            } else {
                backup(context, packageName, userId, force = false)
            }
        } catch (e: Exception) {
            Log.e(TAG, "backupIfDue $packageName@$userId failed: ${e.message}")
            false
        }
    }

    /**
     * Create a backup now. With force=false, skips when the data
     * fingerprint is unchanged since the last backup.
     * Returns true when a new backup was written. Any failure
     * returns false and leaves existing generations untouched.
     */
    fun backup(
            context: Context,
            packageName: String,
            userId: Int,
            force: Boolean
    ): Boolean {
        synchronized(lock) {
            var processLock: ProcessLock? = null
            var tmpZip: File? = null
            var tmpSidecar: File? = null
            try {
                val dir = backupDir(context, packageName, userId)
                if (!dir.isDirectory && !dir.mkdirs()) {
                    Log.e(TAG, "Backup aborted, cannot create $dir")
                    return false
                }
                processLock = tryAcquireProcessLock(dir)
                if (processLock == null) {
                    Log.w(TAG, "Backup aborted, another process holds the lock: " +
                            "$packageName@$userId")
                    return false
                }
                if (!recoverInterruptedSwap(dir, packageName, userId)) {
                    Log.e(TAG, "Backup aborted, interrupted-swap recovery failed: " +
                            "$packageName@$userId")
                    return false
                }
                // Never snapshot a running clone: stop it and wait
                // until it is really stopped (no-op if already stopped).
                if (!stopAndWait(packageName, userId)) {
                    Log.e(TAG, "Backup aborted, instance would not stop: " +
                            "$packageName@$userId")
                    return false
                }
                val scan = scanRoots(packageName, userId, excludeTopLevelCache = true)
                if (scan.errors > 0) {
                    Log.e(TAG, "Backup aborted, ${scan.errors} unreadable dirs: " +
                            "$packageName@$userId")
                    return false
                }
                // An empty/tiny data set must never become a new
                // generation and push out a real backup.
                if (scan.files == 0L || scan.dataFiles == 0L ||
                                scan.bytes < MIN_DATA_BYTES) {
                    Log.e(TAG, "Backup refused, data too small: files=${scan.files} " +
                            "dataFiles=${scan.dataFiles} bytes=${scan.bytes} " +
                            "$packageName@$userId")
                    return false
                }
                val fingerprint = "${scan.files}:${scan.bytes}:${scan.newestMs}"
                if (!force) {
                    // listGenerations only returns sidecar+zip pairs,
                    // so a matching fingerprint also proves the zip
                    // of that generation still exists.
                    val latest = listGenerations(dir).firstOrNull()
                    if (latest != null && latest.dataFingerprint == fingerprint &&
                                    latest.zipFile.isFile) {
                        Log.d(TAG, "Backup skipped, data unchanged: $packageName@$userId")
                        return false
                    }
                }
                // The zip can approach the uncompressed size; require
                // room for that plus margin before starting.
                val available = availableBytes(dir)
                if (available >= 0 && available < scan.bytes + 32L * 1024 * 1024) {
                    Log.e(TAG, "Backup aborted, low disk: available=$available " +
                            "need~${scan.bytes} $packageName@$userId")
                    return false
                }
                val now = System.currentTimeMillis()
                val baseName = "backup-$now"
                val tmpZipFile = File(dir, "$baseName.zip.tmp")
                tmpZip = tmpZipFile
                val zipFile = File(dir, "$baseName.zip")
                val hasProfile = DeviceSpoofManager.hasSavedProfile(userId)
                val profile = if (hasProfile) DeviceSpoofManager.getProfile(userId) else null
                val versionCode = boxVersionCode(packageName, userId)
                var zipResult = ZipResult(0, 0, 0)
                val fos = FileOutputStream(tmpZipFile)
                try {
                    val zip = ZipOutputStream(fos)
                    val manifest = Properties()
                    manifest.setProperty("createdAtMs", now.toString())
                    manifest.setProperty("packageName", packageName)
                    manifest.setProperty("userId", userId.toString())
                    manifest.setProperty("versionCode", versionCode.toString())
                    manifest.setProperty("customName",
                            InstanceStore.getCustomName(packageName, userId) ?: "")
                    // Only record an identity that was actually saved;
                    // otherwise flag it so restore resets to defaults
                    // instead of inventing a profile from defaults.
                    manifest.setProperty("hasProfile", hasProfile.toString())
                    manifest.setProperty("manufacturer", profile?.manufacturer ?: "")
                    manifest.setProperty("brand", profile?.brand ?: "")
                    manifest.setProperty("model", profile?.model ?: "")
                    manifest.setProperty("device", profile?.device ?: "")
                    manifest.setProperty("product", profile?.product ?: "")
                    manifest.setProperty("fingerprint", profile?.fingerprint ?: "")
                    manifest.setProperty("serial", profile?.serial ?: "")
                    manifest.setProperty("androidId", profile?.androidId ?: "")
                    val manifestBytes = java.io.ByteArrayOutputStream().also {
                        manifest.store(it, "session backup")
                    }.toByteArray()
                    zip.putNextEntry(ZipEntry(MANIFEST_ENTRY))
                    zip.write(manifestBytes)
                    zip.closeEntry()
                    for ((rootName, root) in roots(packageName, userId)) {
                        if (root.isDirectory) {
                            val r = addTreeToZip(zip, root, rootName)
                            zipResult = ZipResult(
                                    zipResult.files + r.files,
                                    zipResult.bytes + r.bytes,
                                    zipResult.errors + r.errors)
                        }
                    }
                    zip.finish()
                    fos.fd.sync()
                    zip.close()
                } finally {
                    try {
                        fos.close()
                    } catch (ignored: Exception) {
                    }
                }
                // Any skipped file, or a file set that changed under
                // us, invalidates the whole backup. No publish, no prune.
                if (zipResult.errors > 0 || zipResult.files != scan.files ||
                                zipResult.bytes != scan.bytes) {
                    Log.e(TAG, "Backup aborted, incomplete snapshot: errors=" +
                            "${zipResult.errors} files=${zipResult.files}/${scan.files} " +
                            "bytes=${zipResult.bytes}/${scan.bytes} $packageName@$userId")
                    tmpZipFile.delete()
                    return false
                }
                if (tmpZipFile.length() == 0L) {
                    tmpZipFile.delete()
                    return false
                }
                // Atomic publish: temp file + rename in the same dir.
                if (!tmpZipFile.renameTo(zipFile)) {
                    tmpZipFile.delete()
                    Log.e(TAG, "Backup rename failed: $packageName@$userId")
                    return false
                }
                tmpZip = null
                fsyncDir(dir)
                val sidecar = Properties()
                sidecar.setProperty("createdAtMs", now.toString())
                sidecar.setProperty("packageName", packageName)
                sidecar.setProperty("userId", userId.toString())
                sidecar.setProperty("versionCode", versionCode.toString())
                sidecar.setProperty("sizeBytes", zipFile.length().toString())
                sidecar.setProperty("uncompressedBytes", zipResult.bytes.toString())
                sidecar.setProperty("fileCount", zipResult.files.toString())
                sidecar.setProperty("sha256", sha256(zipFile))
                sidecar.setProperty("dataFingerprint", fingerprint)
                val tmpSidecarFile = File(dir, "$baseName.properties.tmp")
                tmpSidecar = tmpSidecarFile
                FileOutputStream(tmpSidecarFile).use { out ->
                    sidecar.store(out, "session backup")
                    out.fd.sync()
                }
                if (!tmpSidecarFile.renameTo(File(dir, "$baseName.properties"))) {
                    // A zip without its sidecar is not a generation:
                    // remove it and keep the old generations.
                    Log.e(TAG, "Backup sidecar publish failed: $packageName@$userId")
                    tmpSidecarFile.delete()
                    zipFile.delete()
                    fsyncDir(dir)
                    return false
                }
                tmpSidecar = null
                fsyncDir(dir)
                pruneGenerations(dir)
                Log.i(TAG, "Session backup written: $packageName@$userId " +
                        "bytes=${zipFile.length()} files=${zipResult.files}")
                return true
            } catch (e: Exception) {
                Log.e(TAG, "Backup $packageName@$userId failed: ${e.message}")
                try {
                    tmpZip?.delete()
                } catch (ignored: Exception) {
                }
                try {
                    tmpSidecar?.delete()
                } catch (ignored: Exception) {
                }
                return false
            } finally {
                processLock?.release()
            }
        }
    }

    /**
     * Restore the newest usable backup, falling back to older
     * generations when a newer one fails verification. Stops the
     * instance, keeps current data as rollback, swaps the backup
     * in with its identity. Returns true on success; on any
     * failure the pre-restore data and identity are put back.
     */
    fun restoreLatest(context: Context, packageName: String, userId: Int): Boolean {
        synchronized(lock) {
            var processLock: ProcessLock? = null
            var staging: File? = null
            try {
                val dir = backupDir(context, packageName, userId)
                if (!dir.isDirectory) return false
                processLock = tryAcquireProcessLock(dir)
                if (processLock == null) {
                    Log.w(TAG, "Restore aborted, another process holds the lock: " +
                            "$packageName@$userId")
                    return false
                }
                if (!recoverInterruptedSwap(dir, packageName, userId)) {
                    Log.e(TAG, "Restore aborted, interrupted-swap recovery failed: " +
                            "$packageName@$userId")
                    return false
                }
                val generations = listGenerations(dir)
                if (generations.isEmpty()) return false
                val boxVersion = boxVersionCode(packageName, userId)
                val currentBytes = scanRoots(packageName, userId,
                        excludeTopLevelCache = false).bytes
                val stagingDir = File(dir, "staging-${System.currentTimeMillis()}-" +
                        "${System.nanoTime()}")
                staging = stagingDir
                // Pick the newest generation that passes every check
                // BEFORE touching live data.
                var chosen: BackupInfo? = null
                var chosenManifest: Properties? = null
                for (generation in generations) {
                    val expectedSha = generation.sha256
                    if (expectedSha.isNullOrEmpty() ||
                                    sha256(generation.zipFile) != expectedSha) {
                        Log.e(TAG, "Restore: SHA-256 mismatch, trying older " +
                                "generation ${generation.createdAtMs}")
                        continue
                    }
                    // Cap extraction at the recorded uncompressed
                    // size; legacy sidecars without it get a generous
                    // zip-bomb cap. Disk must hold staging plus a
                    // possible copy-fallback rollback of current data.
                    val cap = if (generation.uncompressedBytes > 0) {
                        generation.uncompressedBytes
                    } else {
                        maxOf(generation.sizeBytes * 20, 1024L * 1024 * 1024)
                    }
                    val available = availableBytes(dir)
                    val needed = if (generation.uncompressedBytes > 0) {
                        generation.uncompressedBytes + currentBytes
                    } else {
                        generation.sizeBytes * 2
                    }
                    if (available >= 0 && available < needed) {
                        Log.e(TAG, "Restore: low disk for generation " +
                                "${generation.createdAtMs}: available=$available " +
                                "need~$needed")
                        continue
                    }
                    deleteRecursively(stagingDir)
                    if (!stagingDir.mkdirs()) {
                        Log.e(TAG, "Restore aborted, cannot create staging")
                        return false
                    }
                    val extracted = extractZip(generation.zipFile, stagingDir, cap)
                    if (extracted == null) {
                        Log.e(TAG, "Restore: bad/oversized zip, trying older " +
                                "generation ${generation.createdAtMs}")
                        continue
                    }
                    if (generation.fileCount > 0 &&
                                    extracted.files != generation.fileCount) {
                        Log.e(TAG, "Restore: file count mismatch " +
                                "${extracted.files}/${generation.fileCount}, " +
                                "trying older generation")
                        continue
                    }
                    val manifest = extracted.manifest
                    if (!manifestMatchesTarget(manifest, packageName, userId,
                                    boxVersion)) {
                        continue
                    }
                    // Refuse a backup with no real data/ payload.
                    val stagedData = File(stagingDir, "data")
                    if (!stagedData.isDirectory || countFiles(stagedData) == 0L) {
                        Log.e(TAG, "Restore: generation ${generation.createdAtMs} " +
                                "has no data/ files, trying older generation")
                        continue
                    }
                    chosen = generation
                    chosenManifest = manifest
                    break
                }
                val generation = chosen ?: run {
                    Log.e(TAG, "Restore aborted, no usable generation: " +
                            "$packageName@$userId")
                    return false
                }
                val manifest = chosenManifest!!
                if (!stopAndWait(packageName, userId)) {
                    Log.e(TAG, "Restore aborted, instance would not stop: " +
                            "$packageName@$userId")
                    return false
                }
                val rollbackNew = File(dir, ROLLBACK_NEW_NAME)
                if (rollbackNew.exists()) {
                    // Recovery above should have consumed it; an
                    // unexpected leftover means state we do not
                    // understand. Fail closed, delete nothing.
                    Log.e(TAG, "Restore aborted, unexpected rollback-new present")
                    return false
                }
                // Journal BEFORE the first move, including the
                // pre-restore identity so recovery can undo a
                // half-applied identity change too.
                val prevHasProfile = DeviceSpoofManager.hasSavedProfile(userId)
                val prevProfile = if (prevHasProfile) {
                    DeviceSpoofManager.getProfile(userId)
                } else {
                    null
                }
                val prevCustomName = InstanceStore.getCustomName(packageName, userId)
                val rootStates = linkedMapOf<String, String>()
                for ((rootName, _) in roots(packageName, userId)) {
                    rootStates[rootName] = "pending"
                }
                if (!writeJournal(dir, packageName, userId, "swapping", rootStates,
                                prevHasProfile, prevProfile, prevCustomName)) {
                    Log.e(TAG, "Restore aborted, cannot write swap journal")
                    return false
                }
                try {
                    if (!rollbackNew.mkdirs()) {
                        throw IllegalStateException("cannot create rollback-new")
                    }
                    for ((rootName, root) in roots(packageName, userId)) {
                        val rollbackTarget = File(rollbackNew, rootName)
                        if (root.exists()) {
                            if (!moveTree(root, rollbackTarget)) {
                                throw IllegalStateException(
                                        "cannot move current $rootName aside")
                            }
                            if (!writeMarker(File(rollbackNew, "$rootName.complete"))) {
                                throw IllegalStateException(
                                        "cannot mark $rootName complete")
                            }
                        } else {
                            if (!writeMarker(File(rollbackNew, "$rootName.absent"))) {
                                throw IllegalStateException(
                                        "cannot mark $rootName absent")
                            }
                        }
                        rootStates[rootName] = "saved"
                        if (!writeJournal(dir, packageName, userId, "swapping",
                                        rootStates, prevHasProfile, prevProfile,
                                        prevCustomName)) {
                            throw IllegalStateException("journal update failed")
                        }
                        val stagedRoot = File(stagingDir, rootName)
                        root.parentFile?.mkdirs()
                        if (stagedRoot.exists()) {
                            if (!moveTree(stagedRoot, root)) {
                                throw IllegalStateException(
                                        "cannot move staged $rootName in")
                            }
                        } else if (!root.mkdirs() && !root.isDirectory) {
                            throw IllegalStateException("cannot create $rootName")
                        }
                        rootStates[rootName] = "swapped"
                        if (!writeJournal(dir, packageName, userId, "swapping",
                                        rootStates, prevHasProfile, prevProfile,
                                        prevCustomName)) {
                            throw IllegalStateException("journal update failed")
                        }
                    }
                    // Identity + custom name travel with the session.
                    // saveFullProfile/resetToDefaults discard their
                    // commit() result, so verify by reading back;
                    // any mismatch throws and rolls everything back.
                    applyManifestIdentity(manifest, packageName, userId)
                    if (!writeJournal(dir, packageName, userId, "swapped", rootStates,
                                    prevHasProfile, prevProfile, prevCustomName)) {
                        throw IllegalStateException("journal finalize failed")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Restore swap failed, rolling back: ${e.message}")
                    val rolledBack = recoverInterruptedSwap(dir, packageName, userId)
                    if (!rolledBack) {
                        Log.e(TAG, "Restore rollback incomplete; journal kept " +
                                "for next attempt: $packageName@$userId")
                    }
                    return false
                }
                // Swap + identity are done. Promote the rollback copy;
                // if that fails the journal (phase=swapped) stays and
                // the next entry point finishes the promotion.
                if (promoteRollback(dir)) {
                    File(dir, JOURNAL_NAME).delete()
                    fsyncDir(dir)
                } else {
                    Log.w(TAG, "Restore done but rollback promotion deferred: " +
                            "$packageName@$userId")
                }
                try {
                    BlackBoxCore.get().stopPackage(packageName, userId)
                } catch (e: Exception) {
                    Log.w(TAG, "Stop after restore failed: ${e.message}")
                }
                Log.i(TAG, "Session restored: $packageName@$userId " +
                        "from ${generation.createdAtMs}")
                return true
            } catch (e: Exception) {
                Log.e(TAG, "Restore $packageName@$userId failed: ${e.message}")
                return false
            } finally {
                staging?.let { deleteRecursively(it) }
                processLock?.release()
            }
        }
    }

    // ------------------------------------------------------------------
    // Generations

    /**
     * All complete generations (sidecar + zip pair), newest first.
     * Each BackupInfo carries its OWN sidecar's SHA-256 etc.
     */
    private fun listGenerations(dir: File): List<BackupInfo> {
        val sidecars = dir.listFiles { f ->
            f.isFile && f.name.startsWith("backup-") && f.name.endsWith(".properties")
        } ?: return emptyList()
        return sidecars.mapNotNull { sidecar ->
            try {
                val props = Properties()
                FileInputStream(sidecar).use { props.load(it) }
                val zip = File(dir, sidecar.name.removeSuffix(".properties") + ".zip")
                if (!zip.isFile) {
                    null
                } else {
                    BackupInfo(
                            createdAtMs = props.getProperty("createdAtMs")
                                    ?.toLongOrNull() ?: 0L,
                            versionCode = props.getProperty("versionCode")
                                    ?.toIntOrNull() ?: 0,
                            sizeBytes = zip.length(),
                            zipFile = zip,
                            sidecarFile = sidecar,
                            sha256 = props.getProperty("sha256"),
                            uncompressedBytes = props.getProperty("uncompressedBytes")
                                    ?.toLongOrNull() ?: 0L,
                            fileCount = props.getProperty("fileCount")
                                    ?.toLongOrNull() ?: 0L,
                            dataFingerprint = props.getProperty("dataFingerprint")
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unreadable sidecar ${sidecar.name}: ${e.message}")
                null
            }
        }.sortedWith(compareByDescending<BackupInfo> { it.createdAtMs }
                .thenByDescending { it.zipFile.name })
    }

    private fun pruneGenerations(dir: File) {
        try {
            val generations = listGenerations(dir)
            for (old in generations.drop(MAX_GENERATIONS)) {
                // Sidecar first: a zip without a sidecar is never
                // mistaken for a usable generation.
                old.sidecarFile?.delete()
                old.zipFile.delete()
            }
            // Orphans older than a day: zips/sidecars whose pair is
            // gone, and temp files from interrupted backups.
            val cutoff = System.currentTimeMillis() - ORPHAN_AGE_MS
            val paired = generations.flatMap {
                listOf(it.zipFile.name, it.sidecarFile?.name ?: "")
            }.toSet()
            dir.listFiles()?.forEach { f ->
                if (!f.isFile || f.lastModified() >= cutoff) return@forEach
                val orphan = when {
                    f.name.endsWith(".tmp") -> true
                    f.name.startsWith("backup-") && f.name.endsWith(".zip") ->
                        f.name !in paired
                    f.name.startsWith("backup-") && f.name.endsWith(".properties") ->
                        f.name !in paired
                    else -> false
                }
                if (orphan) f.delete()
            }
            fsyncDir(dir)
        } catch (e: Exception) {
            Log.w(TAG, "Prune failed: ${e.message}")
        }
    }

    // ------------------------------------------------------------------
    // Cross-process lock

    private class ProcessLock(
            private val raf: RandomAccessFile,
            private val fileLock: FileLock
    ) {
        fun release() {
            try {
                fileLock.release()
            } catch (ignored: Exception) {
            }
            try {
                raf.close()
            } catch (ignored: Exception) {
            }
        }
    }

    /**
     * Non-blocking FileLock on a lock file inside the backup dir.
     * Null means another process (or thread) is mid backup/restore,
     * or the lock file cannot be opened: callers fail closed.
     */
    private fun tryAcquireProcessLock(dir: File): ProcessLock? {
        return try {
            if (!dir.isDirectory) dir.mkdirs()
            val raf = RandomAccessFile(File(dir, LOCK_FILE_NAME), "rw")
            val fileLock = try {
                raf.channel.tryLock()
            } catch (e: OverlappingFileLockException) {
                null
            }
            if (fileLock == null) {
                raf.close()
                null
            } else {
                ProcessLock(raf, fileLock)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Process lock unavailable: ${e.message}")
            null
        }
    }

    // ------------------------------------------------------------------
    // Interrupted-swap recovery

    /**
     * Undo (or finish) a swap interrupted by failure or process
     * death. Must be called holding the process lock. Returns false
     * when recovery could not complete; journal/rollback-new are
     * kept so the next entry point retries. Never deletes a
     * rollback copy blindly.
     */
    private fun recoverInterruptedSwap(dir: File, packageName: String, userId: Int): Boolean {
        try {
            // Holding the process lock proves no live writer owns
            // these: temp files and staging dirs are orphans.
            dir.listFiles()?.forEach { f ->
                when {
                    f.isFile && f.name.endsWith(".tmp") -> f.delete()
                    f.isDirectory && f.name.startsWith("staging-") ->
                        deleteRecursively(f)
                }
            }
            // Copy-fallback leftovers next to the live roots.
            for ((_, root) in roots(packageName, userId)) {
                val parent = root.parentFile ?: continue
                val leftover = File(parent, root.name + ".tmp-move")
                if (leftover.exists()) deleteRecursively(leftover)
            }
            val journalFile = File(dir, JOURNAL_NAME)
            val rollbackNew = File(dir, ROLLBACK_NEW_NAME)
            if (!journalFile.isFile) {
                return recoverWithoutJournal(dir, packageName, userId, rollbackNew)
            }
            val journal = Properties()
            try {
                FileInputStream(journalFile).use { journal.load(it) }
            } catch (e: Exception) {
                Log.e(TAG, "Unreadable swap journal, treating as mid-swap: ${e.message}")
            }
            if (journal.getProperty("packageName")?.let { it != packageName } == true ||
                            journal.getProperty("userId")?.toIntOrNull()
                                    ?.let { it != userId } == true) {
                Log.w(TAG, "Swap journal target mismatch in $dir; recovering anyway")
            }
            if (journal.getProperty("phase") == "swapped") {
                // Data + identity already swapped in; only the
                // rollback promotion was interrupted.
                if (!promoteRollback(dir)) return false
                journalFile.delete()
                fsyncDir(dir)
                return true
            }
            // Mid-swap: put every original root back. Journal state
            // lags the real state by at most one transition, which
            // the per-root rules below account for.
            var ok = true
            for ((rootName, root) in roots(packageName, userId)) {
                val state = journal.getProperty("root.$rootName") ?: "pending"
                val saved = File(rollbackNew, rootName)
                val complete = File(rollbackNew, "$rootName.complete").isFile
                val absent = File(rollbackNew, "$rootName.absent").isFile
                when {
                    absent -> {
                        // Original did not exist; remove whatever
                        // staged data was moved in.
                        if (root.exists() && !deleteRecursively(root)) ok = false
                    }
                    saved.exists() && state == "pending" && root.exists() &&
                                    !isEmptyTree(root) -> {
                        // Copy-fallback duplicate: the live root is
                        // still the untouched original, the saved
                        // copy is redundant.
                        if (!deleteRecursively(saved)) ok = false
                    }
                    saved.exists() && (complete || !root.exists() ||
                                    isEmptyTree(root) || state != "pending") -> {
                        if (root.exists() && !deleteRecursively(root)) {
                            ok = false
                        } else if (!moveTree(saved, root)) {
                            Log.e(TAG, "Recovery: cannot move $rootName back")
                            ok = false
                        }
                    }
                    saved.exists() -> {
                        // Incomplete saved copy and a non-empty live
                        // root: deleting the root could destroy the
                        // only good copy. Refuse.
                        Log.e(TAG, "Recovery: $rootName saved copy incomplete, " +
                                "keeping live root")
                        ok = false
                    }
                    else -> {
                        // Nothing saved for this root: it was never
                        // moved aside (or already put back).
                    }
                }
            }
            // Undo a possibly half-applied identity change.
            if (journal.getProperty("prevHasProfile") != null) {
                if (!restoreJournalIdentity(journal, packageName, userId)) ok = false
            }
            if (!ok) return false
            deleteRecursively(rollbackNew)
            journalFile.delete()
            fsyncDir(dir)
            Log.i(TAG, "Interrupted swap rolled back: $packageName@$userId")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Swap recovery failed: ${e.message}")
            return false
        }
    }

    /**
     * No journal but a rollback-new exists (legacy build, or journal
     * lost). Only intervene when the live data root is missing/empty;
     * otherwise the live data is the newer state and rollback-new is
     * preserved as the rollback generation. Never delete it blindly.
     */
    private fun recoverWithoutJournal(
            dir: File,
            packageName: String,
            userId: Int,
            rollbackNew: File
    ): Boolean {
        if (!rollbackNew.isDirectory) return true
        val rootList = roots(packageName, userId)
        val hasSavedRoots = rootList.any { (rootName, _) ->
            File(rollbackNew, rootName).exists()
        }
        if (!hasSavedRoots) {
            // Only markers/leftovers: safe to clean.
            deleteRecursively(rollbackNew)
            return true
        }
        val dataRoot = rootList.first { it.first == "data" }.second
        val savedData = File(rollbackNew, "data")
        val dataBroken = !dataRoot.exists() || isEmptyTree(dataRoot)
        if (!dataBroken || !savedData.exists()) {
            // Live data looks intact: keep rollback-new as rollback.
            return promoteRollback(dir)
        }
        var ok = true
        for ((rootName, root) in rootList) {
            val saved = File(rollbackNew, rootName)
            if (!saved.exists()) continue
            if (rootName == "data" || !root.exists()) {
                if (root.exists() && !deleteRecursively(root)) {
                    ok = false
                } else if (!moveTree(saved, root)) {
                    Log.e(TAG, "Recovery(no journal): cannot move $rootName back")
                    ok = false
                }
            }
        }
        if (!ok) return false
        // Any roots still saved become the rollback generation.
        val stillSaved = rootList.any { (rootName, _) ->
            File(rollbackNew, rootName).exists()
        }
        return if (stillSaved) {
            promoteRollback(dir)
        } else {
            deleteRecursively(rollbackNew)
            true
        }
    }

    /** Move rollback-new to rollback, replacing the older rollback. */
    private fun promoteRollback(dir: File): Boolean {
        val rollbackNew = File(dir, ROLLBACK_NEW_NAME)
        if (!rollbackNew.exists()) return true
        val rollback = File(dir, ROLLBACK_NAME)
        if (rollback.exists() && !deleteRecursively(rollback)) {
            Log.e(TAG, "Cannot clear old rollback")
            return false
        }
        if (rollbackNew.renameTo(rollback)) {
            fsyncDir(dir)
            return true
        }
        if (moveTree(rollbackNew, rollback)) {
            fsyncDir(dir)
            return true
        }
        Log.e(TAG, "Rollback promotion failed")
        return false
    }

    private fun writeJournal(
            dir: File,
            packageName: String,
            userId: Int,
            phase: String,
            rootStates: Map<String, String>,
            prevHasProfile: Boolean,
            prevProfile: DeviceSpoofProfile?,
            prevCustomName: String?
    ): Boolean {
        return try {
            val journal = Properties()
            journal.setProperty("phase", phase)
            journal.setProperty("packageName", packageName)
            journal.setProperty("userId", userId.toString())
            journal.setProperty("createdAtMs", System.currentTimeMillis().toString())
            for ((rootName, state) in rootStates) {
                journal.setProperty("root.$rootName", state)
            }
            journal.setProperty("prevHasProfile", prevHasProfile.toString())
            journal.setProperty("prevManufacturer", prevProfile?.manufacturer ?: "")
            journal.setProperty("prevBrand", prevProfile?.brand ?: "")
            journal.setProperty("prevModel", prevProfile?.model ?: "")
            journal.setProperty("prevDevice", prevProfile?.device ?: "")
            journal.setProperty("prevProduct", prevProfile?.product ?: "")
            journal.setProperty("prevFingerprint", prevProfile?.fingerprint ?: "")
            journal.setProperty("prevSerial", prevProfile?.serial ?: "")
            journal.setProperty("prevAndroidId", prevProfile?.androidId ?: "")
            journal.setProperty("prevCustomName", prevCustomName ?: "")
            val tmp = File(dir, "$JOURNAL_NAME.tmp")
            FileOutputStream(tmp).use { out ->
                journal.store(out, "swap journal")
                out.fd.sync()
            }
            val target = File(dir, JOURNAL_NAME)
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return false
            }
            fsyncDir(dir)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Journal write failed: ${e.message}")
            false
        }
    }

    private fun restoreJournalIdentity(
            journal: Properties,
            packageName: String,
            userId: Int
    ): Boolean {
        return try {
            if (journal.getProperty("prevHasProfile") == "true") {
                DeviceSpoofManager.saveFullProfile(userId, DeviceSpoofProfile(
                        journal.getProperty("prevManufacturer"),
                        journal.getProperty("prevBrand"),
                        journal.getProperty("prevModel"),
                        journal.getProperty("prevDevice"),
                        journal.getProperty("prevProduct"),
                        journal.getProperty("prevFingerprint"),
                        journal.getProperty("prevSerial"),
                        journal.getProperty("prevAndroidId")
                ))
                val readBack = DeviceSpoofManager.getProfile(userId)
                if (readBack.manufacturer != journal.getProperty("prevManufacturer") ||
                                readBack.androidId !=
                                journal.getProperty("prevAndroidId")) {
                    Log.e(TAG, "Identity rollback verify failed")
                    return false
                }
            } else {
                DeviceSpoofManager.resetToDefaults(userId)
                if (DeviceSpoofManager.hasSavedProfile(userId)) {
                    Log.e(TAG, "Identity rollback to defaults verify failed")
                    return false
                }
            }
            val prevName = journal.getProperty("prevCustomName")
                    ?.takeIf { it.isNotEmpty() }
            InstanceStore.setCustomName(packageName, userId, prevName)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Identity rollback failed: ${e.message}")
            false
        }
    }

    private fun writeMarker(marker: File): Boolean {
        return try {
            FileOutputStream(marker).use { out ->
                out.write(System.currentTimeMillis().toString().toByteArray())
                out.fd.sync()
            }
            marker.parentFile?.let { fsyncDir(it) }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Marker write failed ${marker.name}: ${e.message}")
            false
        }
    }

    // ------------------------------------------------------------------
    // Identity / manifest validation

    private fun manifestMatchesTarget(
            manifest: Properties,
            packageName: String,
            userId: Int,
            boxVersion: Int
    ): Boolean {
        if (manifest.getProperty("packageName") != packageName) {
            Log.e(TAG, "Restore: manifest package mismatch " +
                    "${manifest.getProperty("packageName")} != $packageName")
            return false
        }
        if (manifest.getProperty("userId")?.toIntOrNull() != userId) {
            Log.e(TAG, "Restore: manifest userId mismatch " +
                    "${manifest.getProperty("userId")} != $userId")
            return false
        }
        val manifestVersion = manifest.getProperty("versionCode")?.toIntOrNull() ?: 0
        if (manifestVersion > 0 && boxVersion > 0 && manifestVersion > boxVersion) {
            // Data from a newer in-box app version than the one
            // installed: restoring it can corrupt the session.
            Log.e(TAG, "Restore: manifest versionCode $manifestVersion > " +
                    "in-box $boxVersion, refusing generation")
            return false
        }
        if (manifestVersion > 0 && boxVersion == 0) {
            Log.w(TAG, "Restore: in-box version unknown, version check skipped")
        }
        val hasProfile = manifestHasProfile(manifest)
        if (hasProfile &&
                        (manifest.getProperty("manufacturer").isNullOrEmpty() ||
                                manifest.getProperty("androidId").isNullOrEmpty())) {
            Log.e(TAG, "Restore: manifest claims a profile but fields are empty")
            return false
        }
        return true
    }

    private fun manifestHasProfile(manifest: Properties): Boolean {
        // Legacy manifests have no flag; they always recorded the
        // (possibly default-derived) profile fields.
        return manifest.getProperty("hasProfile")?.toBoolean()
                ?: !manifest.getProperty("manufacturer").isNullOrEmpty()
    }

    /** Apply manifest identity + custom name, verifying by read-back. */
    private fun applyManifestIdentity(
            manifest: Properties,
            packageName: String,
            userId: Int
    ) {
        if (manifestHasProfile(manifest)) {
            DeviceSpoofManager.saveFullProfile(userId, DeviceSpoofProfile(
                    manifest.getProperty("manufacturer"),
                    manifest.getProperty("brand"),
                    manifest.getProperty("model"),
                    manifest.getProperty("device"),
                    manifest.getProperty("product"),
                    manifest.getProperty("fingerprint"),
                    manifest.getProperty("serial"),
                    manifest.getProperty("androidId")
            ))
            val readBack = DeviceSpoofManager.getProfile(userId)
            val matches = listOf(
                    readBack.manufacturer to manifest.getProperty("manufacturer"),
                    readBack.brand to manifest.getProperty("brand"),
                    readBack.model to manifest.getProperty("model"),
                    readBack.device to manifest.getProperty("device"),
                    readBack.product to manifest.getProperty("product"),
                    readBack.fingerprint to manifest.getProperty("fingerprint"),
                    readBack.serial to manifest.getProperty("serial"),
                    readBack.androidId to manifest.getProperty("androidId")
            ).all { (actual, expected) -> expected.isNullOrEmpty() || actual == expected }
            if (!matches) {
                throw IllegalStateException("identity save verify failed")
            }
        } else {
            DeviceSpoofManager.resetToDefaults(userId)
            if (DeviceSpoofManager.hasSavedProfile(userId)) {
                throw IllegalStateException("identity reset verify failed")
            }
        }
        val expectedName = manifest.getProperty("customName")
                ?.trim()?.takeIf { it.isNotEmpty() }
        InstanceStore.setCustomName(packageName, userId, expectedName)
        if (InstanceStore.getCustomName(packageName, userId) != expectedName) {
            throw IllegalStateException("custom name save verify failed")
        }
    }

    // ------------------------------------------------------------------
    // Instance control

    /**
     * Stop the instance if running and poll until it reports
     * stopped. True when stopped (or already stopped).
     * Note: BlackBoxCore.isRunningApplication only inspects
     * activity tasks and fails open on internal errors; that is
     * the best signal available from this layer.
     */
    private fun stopAndWait(packageName: String, userId: Int): Boolean {
        if (!BlackBoxCore.isRunningApplication(packageName, userId)) return true
        try {
            BlackBoxCore.get().stopPackage(packageName, userId)
        } catch (e: Exception) {
            Log.w(TAG, "stopPackage failed: ${e.message}")
        }
        val deadline = System.currentTimeMillis() + STOP_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (!BlackBoxCore.isRunningApplication(packageName, userId)) return true
            try {
                Thread.sleep(STOP_POLL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return !BlackBoxCore.isRunningApplication(packageName, userId)
    }

    private fun boxVersionCode(packageName: String, userId: Int): Int {
        return try {
            BlackBoxCore.get().getInstalledPackages(0, userId)
                    .firstOrNull { it.packageName == packageName }
                    ?.versionCode ?: 0
        } catch (e: Exception) {
            0
        }
    }

    private fun availableBytes(dir: File): Long {
        return try {
            StatFs(dir.absolutePath).availableBytes
        } catch (e: Exception) {
            Log.w(TAG, "Disk check failed, continuing: ${e.message}")
            -1L
        }
    }

    // ------------------------------------------------------------------
    // Tree scanning / zip

    private fun isExcludedTopLevel(name: String): Boolean =
            name == "cache" || name == "code_cache" || name == "lib"

    private fun scanRoots(
            packageName: String,
            userId: Int,
            excludeTopLevelCache: Boolean
    ): ScanResult {
        var files = 0L
        var bytes = 0L
        var newest = 0L
        var dataFiles = 0L
        var errors = 0L
        for ((rootName, root) in roots(packageName, userId)) {
            if (!root.isDirectory) continue
            val stack = java.util.ArrayDeque<File>()
            stack.add(root)
            while (stack.isNotEmpty()) {
                val current = stack.removeLast()
                val children = current.listFiles()
                if (children == null) {
                    errors++
                    continue
                }
                for (child in children) {
                    if (excludeTopLevelCache && current == root &&
                                    isExcludedTopLevel(child.name)) continue
                    if (isSymlink(child)) continue
                    if (child.isDirectory) {
                        stack.add(child)
                    } else if (child.isFile) {
                        files++
                        if (rootName == "data") dataFiles++
                        bytes += child.length()
                        if (child.lastModified() > newest) newest = child.lastModified()
                    }
                    // Sockets/fifos etc. are not backup-able; ignored
                    // consistently here and in addTreeToZip.
                }
            }
        }
        return ScanResult(files, bytes, newest, dataFiles, errors)
    }

    private fun countFiles(root: File): Long {
        var count = 0L
        val stack = java.util.ArrayDeque<File>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (isSymlink(child)) continue
                if (child.isDirectory) stack.add(child)
                else if (child.isFile) count++
            }
        }
        return count
    }

    private fun isEmptyTree(root: File): Boolean =
            !root.exists() || countFiles(root) == 0L

    /**
     * Add a tree to the zip, counting every failure. The caller
     * aborts the whole backup when errors > 0: a partial snapshot
     * must never be published as a good generation.
     */
    private fun addTreeToZip(zip: ZipOutputStream, root: File, rootName: String): ZipResult {
        var files = 0L
        var bytes = 0L
        var errors = 0L
        val stack = java.util.ArrayDeque<Pair<File, String>>()
        stack.add(root to rootName)
        val buffer = ByteArray(64 * 1024)
        while (stack.isNotEmpty()) {
            val (current, entryPrefix) = stack.removeLast()
            try {
                zip.putNextEntry(ZipEntry("$entryPrefix/"))
                zip.closeEntry()
            } catch (e: Exception) {
                errors++
                Log.w(TAG, "Backup dir entry failed: ${e.message}")
                continue
            }
            val children = current.listFiles()
            if (children == null) {
                errors++
                Log.w(TAG, "Backup cannot list ${current.absolutePath}")
                continue
            }
            for (child in children) {
                if (current == root && isExcludedTopLevel(child.name)) continue
                if (isSymlink(child)) continue
                val entryName = "$entryPrefix/${child.name}"
                if (child.isDirectory) {
                    stack.add(child to entryName)
                } else if (child.isFile) {
                    try {
                        zip.putNextEntry(ZipEntry(entryName))
                        FileInputStream(child).use { input ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                zip.write(buffer, 0, read)
                                bytes += read
                            }
                        }
                        zip.closeEntry()
                        files++
                    } catch (e: Exception) {
                        errors++
                        Log.w(TAG, "Backup file failed ${child.name}: ${e.message}")
                        try {
                            zip.closeEntry()
                        } catch (ignored: Exception) {
                        }
                    }
                }
            }
        }
        return ZipResult(files, bytes, errors)
    }

    /**
     * Extract with zip-slip guard and a hard cap on extracted data
     * bytes; returns manifest + counts, or null on any problem.
     */
    private fun extractZip(zipFile: File, staging: File, maxDataBytes: Long): ExtractResult? {
        return try {
            var manifest: Properties? = null
            var files = 0L
            var bytes = 0L
            val stagingCanonical = staging.canonicalPath
            ZipInputStream(FileInputStream(zipFile)).use { zip ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    if (name == MANIFEST_ENTRY) {
                        val manifestBytes = java.io.ByteArrayOutputStream()
                        while (true) {
                            val read = zip.read(buffer)
                            if (read < 0) break
                            manifestBytes.write(buffer, 0, read)
                            if (manifestBytes.size() > 1024 * 1024) {
                                Log.e(TAG, "Restore aborted, manifest too large")
                                return null
                            }
                        }
                        manifest = Properties().also {
                            it.load(java.io.ByteArrayInputStream(
                                    manifestBytes.toByteArray()))
                        }
                        continue
                    }
                    val rootName = name.substringBefore('/')
                    if (rootName != "data" && rootName != "data_de" &&
                                    rootName != "external") {
                        Log.w(TAG, "Restore skipped unknown zip entry root")
                        continue
                    }
                    val target = File(staging, name)
                    if (!target.canonicalPath.startsWith(
                                    stagingCanonical + File.separator)) {
                        Log.e(TAG, "Restore aborted, zip-slip entry")
                        return null
                    }
                    if (entry.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { output ->
                            while (true) {
                                val read = zip.read(buffer)
                                if (read < 0) break
                                bytes += read
                                if (bytes > maxDataBytes) {
                                    Log.e(TAG, "Restore aborted, extracted bytes " +
                                            "exceed cap $maxDataBytes")
                                    return null
                                }
                                output.write(buffer, 0, read)
                            }
                            output.fd.sync()
                        }
                        files++
                    }
                }
            }
            val parsed = manifest ?: return null
            ExtractResult(parsed, files, bytes)
        } catch (e: Exception) {
            Log.e(TAG, "Extract failed: ${e.message}")
            null
        }
    }

    // ------------------------------------------------------------------
    // Tree moving

    private data class TreeStats(val files: Long, val bytes: Long, val dirs: Long)

    private fun treeStats(root: File): TreeStats {
        var files = 0L
        var bytes = 0L
        var dirs = 0L
        if (!root.exists()) return TreeStats(0, 0, 0)
        if (root.isFile) return TreeStats(1, root.length(), 0)
        val stack = java.util.ArrayDeque<File>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            dirs++
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (isSymlink(child)) continue
                if (child.isDirectory) {
                    stack.add(child)
                } else if (child.isFile) {
                    files++
                    bytes += child.length()
                }
            }
        }
        return TreeStats(files, bytes, dirs)
    }

    /**
     * Move a tree, verifying the result before the source is given
     * up. Rename when possible; otherwise copy to a sibling
     * "<name>.tmp-move", verify file/byte/dir counts against the
     * source, rename into place, and only then delete the source.
     * Target must not already exist.
     */
    private fun moveTree(source: File, target: File): Boolean {
        return try {
            if (!source.exists()) return false
            if (target.exists()) {
                Log.e(TAG, "moveTree target exists: ${target.absolutePath}")
                return false
            }
            target.parentFile?.mkdirs()
            val expected = treeStats(source)
            if (source.renameTo(target)) {
                val actual = treeStats(target)
                if (actual == expected) {
                    target.parentFile?.let { fsyncDir(it) }
                    return true
                }
                Log.e(TAG, "moveTree rename verify mismatch: $expected vs $actual")
                return false
            }
            val tmpTarget = File(target.parentFile, target.name + ".tmp-move")
            deleteRecursively(tmpTarget)
            copyTree(source, tmpTarget)
            val copied = treeStats(tmpTarget)
            if (copied != expected) {
                Log.e(TAG, "moveTree copy verify mismatch: $expected vs $copied")
                deleteRecursively(tmpTarget)
                return false
            }
            if (!tmpTarget.renameTo(target)) {
                Log.e(TAG, "moveTree copy rename failed: ${target.absolutePath}")
                deleteRecursively(tmpTarget)
                return false
            }
            target.parentFile?.let { fsyncDir(it) }
            // Source is deleted only now that the copy is verified
            // and in place.
            if (!deleteRecursively(source) || source.exists()) {
                Log.e(TAG, "moveTree source delete failed: ${source.absolutePath}")
                return false
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "moveTree failed: ${e.message}")
            try {
                val tmpTarget = File(target.parentFile, target.name + ".tmp-move")
                deleteRecursively(tmpTarget)
            } catch (ignored: Exception) {
            }
            false
        }
    }

    /** Copy a tree; throws on any file/dir failure. */
    private fun copyTree(source: File, target: File) {
        if (source.isDirectory) {
            if (!target.mkdirs() && !target.isDirectory) {
                throw IllegalStateException("cannot create ${target.absolutePath}")
            }
            val children = source.listFiles()
                    ?: throw IllegalStateException(
                            "cannot list ${source.absolutePath}")
            for (child in children) {
                if (!isSymlink(child)) copyTree(child, File(target, child.name))
            }
        } else if (source.isFile) {
            target.parentFile?.mkdirs()
            FileInputStream(source).use { input ->
                FileOutputStream(target).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            target.setLastModified(source.lastModified())
        }
    }

    private fun deleteRecursively(file: File): Boolean {
        return try {
            if (!file.exists()) return true
            var ok = true
            if (file.isDirectory && !isSymlink(file)) {
                file.listFiles()?.forEach {
                    if (!deleteRecursively(it)) ok = false
                }
            }
            if (!file.delete()) ok = false
            ok && !file.exists()
        } catch (e: Exception) {
            false
        }
    }

    private fun isSymlink(file: File): Boolean {
        if (!file.exists()) return false
        return try {
            OsConstants.S_ISLNK(Os.lstat(file.absolutePath).st_mode)
        } catch (e: Exception) {
            true
        }
    }

    private fun fsyncDir(dir: File) {
        try {
            val fd = Os.open(dir.absolutePath, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        } catch (e: Exception) {
            Log.w(TAG, "fsync dir failed ${dir.absolutePath}: ${e.message}")
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
