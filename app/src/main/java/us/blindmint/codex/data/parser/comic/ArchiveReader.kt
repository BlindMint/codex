/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.parser.comic

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveException
import me.zhanghai.android.libarchive.ArchiveEntry
import us.blindmint.codex.data.parser.NaturalOrderComparator
import us.blindmint.codex.domain.file.CachedFile
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.Volatile
import kotlin.concurrent.read
import kotlin.concurrent.write
import javax.inject.Inject

class ArchiveReader @Inject constructor() {

    companion object {
        internal fun isImageFile(path: String): Boolean {
            val extension = path.substringAfterLast('.', "").lowercase()
            return extension in setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")
        }
    }

    enum class ArchiveFormat {
        ZIP, RAR, SEVEN_Z, UNKNOWN
    }

    fun getArchiveFormat(cachedFile: CachedFile): ArchiveFormat {
        return when (cachedFile.name.substringAfterLast('.').lowercase()) {
            "zip", "cbz" -> ArchiveFormat.ZIP
            "rar", "cbr" -> ArchiveFormat.RAR
            "7z", "cb7" -> ArchiveFormat.SEVEN_Z
            else -> ArchiveFormat.UNKNOWN
        }
    }

    fun openArchive(cachedFile: CachedFile): ArchiveHandle {
        val format = getArchiveFormat(cachedFile)
        return when (format) {
            ArchiveFormat.ZIP, ArchiveFormat.RAR, ArchiveFormat.SEVEN_Z -> LibArchiveHandle(cachedFile)
            ArchiveFormat.UNKNOWN -> throw IllegalArgumentException("Unsupported archive format for file: ${cachedFile.name}")
        }
    }

    private class LibArchiveInputStream(buffer: Long, size: Long) : InputStream() {
        private val lock = Any()

        @Volatile
        private var isClosed = false

        private val archive = Archive.readNew()

        init {
            try {
                Archive.setCharset(archive, Charsets.UTF_8.name().toByteArray())
                Archive.readSupportFilterAll(archive)
                Archive.readSupportFormatAll(archive)
                Archive.readOpenMemoryUnsafe(archive, buffer, size)
            } catch (e: Throwable) {
                close()
                throw e
            }
        }

        private val oneByteBuffer = ByteBuffer.allocateDirect(1)

        override fun read(): Int {
            oneByteBuffer.clear()
            Archive.readData(archive, oneByteBuffer)
            oneByteBuffer.flip()
            return if (oneByteBuffer.hasRemaining()) oneByteBuffer.get().toUByte().toInt() else -1
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val buffer = ByteBuffer.wrap(b, off, len).slice()
            Archive.readData(archive, buffer)
            buffer.flip()
            return if (buffer.hasRemaining()) buffer.remaining() else -1
        }

        override fun close() {
            synchronized(lock) {
                if (isClosed) return
                isClosed = true
            }
            Archive.readFree(archive)
        }

        fun getNextEntry(): LibArchiveEntryInfo? = Archive.readNextHeader(archive).takeUnless { it == 0L }?.let { entryPtr ->
            val name = ArchiveEntry.pathnameUtf8(entryPtr)
                ?: ArchiveEntry.pathname(entryPtr)?.decodeToString()
                ?: return null
            val isFile = ArchiveEntry.filetype(entryPtr) == ArchiveEntry.AE_IFREG
            LibArchiveEntryInfo(name, isFile)
        }
    }

    private data class LibArchiveEntryInfo(
        val name: String,
        val isFile: Boolean
    )

    private class LibArchiveHandle(private val cachedFile: CachedFile) : ArchiveHandle {
        private data class MappedArchive(
            val pfd: ParcelFileDescriptor?,
            val size: Long,
            val address: Long
        )

        private val rwLock = ReentrantReadWriteLock()
        private val size: Long
        private var address: Long = 0L
        private var pfd: ParcelFileDescriptor? = null

        private val _entries = mutableListOf<LibArchiveEntryImpl>()
        private val _allEntryPaths = mutableListOf<String>()

        init {
            val mapped = tryMmapDirect(cachedFile) ?: mmapCachedRawFile(cachedFile)
            pfd = mapped.pfd
            size = mapped.size
            address = mapped.address

            try {
                LibArchiveInputStream(address, size).use { archiveStream ->
                    while (true) {
                        val entryInfo = archiveStream.getNextEntry() ?: break
                        if (entryInfo.isFile) {
                            _allEntryPaths.add(entryInfo.name)
                            if (ArchiveReader.isImageFile(entryInfo.name)) {
                                _entries.add(LibArchiveEntryImpl(entryInfo.name))
                            }
                        }
                    }
                }

                _entries.sortWith(Comparator { a, b ->
                    NaturalOrderComparator.compare(a.getPath(), b.getPath())
                })
            } catch (e: Throwable) {
                close()
                throw e
            }
        }

        private fun tryMmapDirect(cachedFile: CachedFile): MappedArchive? {
            val directPfd = cachedFile.openFileDescriptor() ?: return null
            return try {
                val statSize = directPfd.statSize
                if (statSize <= 0L) {
                    directPfd.close()
                    return null
                }
                val mappedAddress = Os.mmap(
                    0,
                    statSize,
                    OsConstants.PROT_READ,
                    OsConstants.MAP_PRIVATE,
                    directPfd.fileDescriptor,
                    0
                )
                MappedArchive(pfd = directPfd, size = statSize, address = mappedAddress)
            } catch (e: Exception) {
                try {
                    directPfd.close()
                } catch (_: Exception) {
                }
                null
            }
        }

        private fun mmapCachedRawFile(cachedFile: CachedFile): MappedArchive {
            val file = cachedFile.rawFile
                ?: throw IllegalStateException("No raw file available for ${cachedFile.name}")
            val rawPfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            return try {
                val statSize = rawPfd.statSize
                if (statSize <= 0L) {
                    throw IllegalStateException("Empty archive file: ${cachedFile.name}")
                }
                val mappedAddress = Os.mmap(
                    0,
                    statSize,
                    OsConstants.PROT_READ,
                    OsConstants.MAP_PRIVATE,
                    rawPfd.fileDescriptor,
                    0
                )
                MappedArchive(pfd = rawPfd, size = statSize, address = mappedAddress)
            } catch (e: Throwable) {
                try {
                    rawPfd.close()
                } catch (_: Exception) {
                }
                throw e
            }
        }

        override val entries: List<ComicArchiveEntry>
            get() = _entries

        override val allEntryPaths: List<String>
            get() = _allEntryPaths

        override fun getInputStream(entry: ComicArchiveEntry): InputStream? {
            return getInputStream(entry.getPath())
        }

        override fun getInputStream(path: String): InputStream? = rwLock.read {
            if (address == 0L) return null
            LibArchiveInputStream(address, size).use { archive ->
                while (true) {
                    val entryInfo = archive.getNextEntry() ?: break
                    if (entryInfo.name == path) {
                        return archive.readBytes().inputStream()
                    }
                }
                null
            }
        }

        override fun getEntryCount(): Int = _entries.size

        override fun close() {
            rwLock.write {
                if (address != 0L) {
                    Os.munmap(address, size)
                    address = 0L
                }
                pfd?.let {
                    pfd = null
                    try {
                        it.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private class LibArchiveEntryImpl(val name: String) : ComicArchiveEntry {
        override fun getPath(): String = name
        override fun getSize(): Long = 0
        override fun isDirectory(): Boolean = false
        override fun getMtime(): Long = 0
    }

    interface ArchiveHandle : AutoCloseable {
        val entries: List<ComicArchiveEntry>
        val allEntryPaths: List<String>
        fun getInputStream(entry: ComicArchiveEntry): InputStream?
        fun getInputStream(path: String): InputStream?
        fun getEntryCount(): Int
    }
}
