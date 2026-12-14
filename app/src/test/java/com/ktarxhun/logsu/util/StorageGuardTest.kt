package com.ktarxhun.logsu.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StorageGuardTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun allowsContinueWhenAllLimitsUnderThreshold() {
        val reason = StorageGuard.evaluateStop(
            freeBytes = 5_000_000_000L,
            sessionBytes = 100_000_000L,
            sessionDurationMs = 10L * 60L * 1000L
        )
        assertNull(reason)
    }

    @Test
    fun stopsWhenFreeSpaceLow() {
        val reason = StorageGuard.evaluateStop(
            freeBytes = 500_000_000L, // 0.5 GB < 1 GB
            sessionBytes = 10_000_000L,
            sessionDurationMs = 1_000L
        )
        assertNotNull(reason)
    }

    @Test
    fun stopsWhenSessionSizeExceedsCap() {
        val reason = StorageGuard.evaluateStop(
            freeBytes = 5_000_000_000L,
            sessionBytes = StorageGuard.MAX_SESSION_BYTES,
            sessionDurationMs = 1_000L
        )
        assertNotNull(reason)
    }

    @Test
    fun stopsWhenSessionTooLong() {
        val reason = StorageGuard.evaluateStop(
            freeBytes = 5_000_000_000L,
            sessionBytes = 10_000_000L,
            sessionDurationMs = StorageGuard.MAX_SESSION_DURATION_MS
        )
        assertNotNull(reason)
    }

    @Test
    fun calculatesBreakdownAcrossCallsGuestCacheAndDatabaseFiles() {
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val dbDir = tempFolder.newFolder("databases")

        val recordingsDir = File(filesDir, StorageGuard.CALLS_DIR_NAME).apply { mkdirs() }
        val nestedRecordingsDir = File(recordingsDir, "sub").apply { mkdirs() }
        File(recordingsDir, "call1.wav").writeBytes(ByteArray(1_200))
        File(nestedRecordingsDir, "call2.wav").writeBytes(ByteArray(300))

        val guestRecDir = File(filesDir, StorageGuard.GUEST_RECORDINGS_DIR_NAME).apply { mkdirs() }
        val guestPhotosDir = File(filesDir, StorageGuard.GUEST_PHOTOS_DIR_NAME).apply { mkdirs() }
        File(guestRecDir, "session1.mp4").writeBytes(ByteArray(2_500))
        File(guestPhotosDir, "photo1.jpg").writeBytes(ByteArray(800))

        File(filesDir, "other.txt").writeBytes(ByteArray(150))
        File(cacheDir, "tmp.bin").writeBytes(ByteArray(400))

        val dbFile = File(dbDir, StorageGuard.DATABASE_NAME)
        dbFile.writeBytes(ByteArray(1_000))
        File("${dbFile.path}-wal").writeBytes(ByteArray(500))
        File("${dbFile.path}-shm").writeBytes(ByteArray(100))

        val usage = StorageGuard.calculateStorageUsage(
            filesDir = filesDir,
            cacheDir = cacheDir,
            dbFile = dbFile
        )

        assertEquals(1_500L, usage.callsBytes)
        assertEquals(3_300L, usage.guestBytes)
        assertEquals(6_950L, usage.totalBytes)
        assertEquals(2_150L, usage.otherBytes)
        assertEquals(1_500L, StorageGuard.callRecordingsSizeBytes(filesDir))
        assertEquals(3_300L, StorageGuard.guestRecordsSizeBytes(filesDir))
    }

    @Test
    fun doesNotDoubleCountOverlappingCacheOrDatabaseInsideFilesDir() {
        val filesDir = tempFolder.newFolder("overlapping_files")
        val cacheDir = File(filesDir, "cache").apply { mkdirs() }
        val recordingsDir = File(filesDir, StorageGuard.CALLS_DIR_NAME).apply { mkdirs() }

        File(recordingsDir, "call.wav").writeBytes(ByteArray(1_000))
        File(cacheDir, "item.tmp").writeBytes(ByteArray(500))

        val dbFile = File(filesDir, StorageGuard.DATABASE_NAME)
        dbFile.writeBytes(ByteArray(700))
        File("${dbFile.path}-wal").writeBytes(ByteArray(300))

        val usage = StorageGuard.calculateStorageUsage(
            filesDir = filesDir,
            cacheDir = cacheDir,
            dbFile = dbFile
        )

        assertEquals(1_000L, usage.callsBytes)
        assertEquals(0L, usage.guestBytes)
        assertEquals(2_500L, usage.totalBytes)
    }

    @Test
    fun returnsZeroWhenDirectoriesAndDbMissing() {
        val missingRoot = File(tempFolder.root, "missing_root")
        val usage = StorageGuard.calculateStorageUsage(
            filesDir = File(missingRoot, "files"),
            cacheDir = File(missingRoot, "cache"),
            dbFile = File(missingRoot, StorageGuard.DATABASE_NAME)
        )

        assertEquals(0L, usage.callsBytes)
        assertEquals(0L, usage.guestBytes)
        assertEquals(0L, usage.totalBytes)
        assertEquals(0L, usage.otherBytes)
    }
}
