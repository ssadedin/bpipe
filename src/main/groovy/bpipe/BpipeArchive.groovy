/*
 * Copyright (c) Murdoch Childrens Research Institute and Contributers
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * Redistributions of source code must retain the above copyright notice, this
 * list of conditions and the following disclaimer.
 *
 * Redistributions in binary form must reproduce the above copyright notice,
 * this list of conditions and the following disclaimer in the documentation
 * and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
 * ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
 * (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
 * LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
 * ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 * SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package bpipe

import groovy.transform.CompileStatic
import groovy.transform.TypeCheckingMode
import groovy.util.logging.Log

import java.io.BufferedReader
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Support for the archived state of a Bpipe analysis.
 * <p>
 * An archived analysis stores the complete runtime state of the analysis
 * (the {@code .bpipe} directory plus {@code commandlog.txt}) in a single
 * fixed zip file: {@code .bpipe.zip} in the analysis directory.  The working
 * files are removed, so functional commands are blocked until the archive is
 * restored with {@code bpipe unarchive}.
 * <p>
 * Read-only commands read directly from the zip archive via
 * {@link BpipeResource}; nothing is extracted to disk.
 * <p>
 * When a SQLite output metadata database ({@code .bpipe/outputs/outputs.db})
 * is present it is prepended to the zip file.  SQLite tolerates trailing data
 * after the database while ZIP tolerates data before the archive (provided the
 * central directory offsets are adjusted accordingly).  The resulting file is
 * simultaneously a valid read-only SQLite database and a valid zip archive,
 * so queries can open the archive database directly without extracting it.
 */
@Log
@CompileStatic(TypeCheckingMode.SKIP)
class BpipeArchive {

    /**
     * Fixed name and location of the archive: in the analysis directory itself.
     */
    public static final String ARCHIVE_FILE_NAME = ".bpipe.zip"

    /**
     * Message returned when a modifying command is run against an archived analysis.
     */
    public static final String ARCHIVED_MESSAGE =
        "This bpipe analysis is archived: run 'bpipe unarchive' to restore the files first"

    /**
     * Internal entry used to preserve sub-second modification times (which the
     * standard zip timestamp format cannot represent) and the prefix length of
     * the prepended SQLite database.
     */
    private static final String MANIFEST_ENTRY = ".bpipe_archive_manifest"

    /**
     * Manifest key storing the byte length of a prepended SQLite database.
     */
    private static final String DB_PREFIX_KEY = "@dbPrefixLength"

    private static final String SQLITE_DB_ENTRY = ".bpipe/outputs/outputs.db"

    /**
     * Prefix for internal cached tail entries.  These entries are hidden from
     * normal resource listings and are not restored by unarchive.
     */
    public static final String TAIL_ENTRY_PREFIX = ".bpipe_tails/"

    /**
     * Maximum number of lines stored in a cached log tail.
     */
    public static final int TAIL_MAX_LINES = 5000

    /**
     * Logs larger than this size get a cached tail entry in the archive.
     */
    public static final long TAIL_THRESHOLD_BYTES = 2L * 1024L * 1024L

    // Cached read-only view of the currently archived analysis
    private static ZipFile openZipFile
    private static String openZipPath
    private static Map<String,ZipEntry> zipEntries = [:]
    private static Map<String,ZipEntry> tailEntries = [:]
    private static Map<String,Long> manifestTimes = [:]
    private static Set<String> allPaths = []
    private static Set<String> filePaths = []
    private static Map<String,List<String>> childPaths = [:]
    private static long dbPrefixLength = 0L
    private static boolean indexBuilt = false

    @CompileStatic
    static File archiveFile(File dir = new File(".")) {
        return new File(dir, ARCHIVE_FILE_NAME)
    }

    /**
     * An analysis is archived when its archive file exists and the working
     * {@code .bpipe} directory is not present.
     */
    @CompileStatic
    static boolean isArchived(File dir = new File(".")) {
        return archiveFile(dir).isFile() && !new File(dir, ".bpipe").exists()
    }

    /**
     * Return a read-only resource for the given path.  If the analysis is
     * active this is a normal file-backed resource; if archived it reads
     * directly from the zip.
     */
    static BpipeResource resource(String path) {
        if(!isArchived())
            return new BpipeResource(new File(path))
        ensureArchiveOpen()
        return new BpipeResource(normalize(path))
    }

    private static String normalize(String path) {
        String p = path.replace('\\', '/')
        while(p.startsWith('./'))
            p = p.substring(2)
        while(p.startsWith('/'))
            p = p.substring(1)
        while(p.endsWith('/') && p.length() > 1)
            p = p.substring(0, p.length() - 1)
        return p
    }

    private static void ensureArchiveOpen() {
        if(indexBuilt)
            return
        synchronized(BpipeArchive) {
            if(indexBuilt)
                return

            File archive = archiveFile()
            openZipPath = archive.absolutePath
            openZipFile = new ZipFile(archive)
            zipEntries = [:]
            tailEntries = [:]
            manifestTimes = [:]
            allPaths = new HashSet<String>()
            filePaths = new HashSet<String>()
            childPaths = [:]
            dbPrefixLength = 0L

            ZipEntry manifestEntry = openZipFile.getEntry(MANIFEST_ENTRY)
            if(manifestEntry != null) {
                openZipFile.getInputStream(manifestEntry).withCloseable { InputStream ins ->
                    new BufferedReader(new InputStreamReader(ins, "UTF-8")).eachLine { String line ->
                        int tab = line.indexOf('\t')
                        if(tab > 0) {
                            String key = line.substring(0, tab)
                            String value = line.substring(tab + 1)
                            if(!value.isLong())
                                return
                            if(key == DB_PREFIX_KEY)
                                dbPrefixLength = value.toLong()
                            else
                                manifestTimes[key] = value.toLong()
                        }
                    }
                }
            }

            Enumeration<? extends ZipEntry> en = openZipFile.entries()
            while(en.hasMoreElements()) {
                ZipEntry entry = en.nextElement()
                if(entry.name == MANIFEST_ENTRY)
                    continue
                String name = normalize(entry.name)
                if(!name)
                    continue
                if(name.startsWith(TAIL_ENTRY_PREFIX)) {
                    tailEntries[name] = entry
                    continue
                }
                boolean isDir = entry.isDirectory() || entry.name.endsWith('/')
                zipEntries[name] = entry
                addPath(name, isDir)
            }

            // The SQLite database may be stored as a prefix of the archive
            // rather than as a zip entry.
            if(dbPrefixLength > 0 && !filePaths.contains(SQLITE_DB_ENTRY))
                addPath(SQLITE_DB_ENTRY, false)

            // Build direct children index for directory listings
            allPaths.each { String p ->
                int idx = p.lastIndexOf('/')
                if(idx > 0) {
                    String parent = p.substring(0, idx)
                    if(!childPaths.containsKey(parent))
                        childPaths[parent] = []
                    childPaths[parent] << p
                }
            }
            childPaths.each { k, v -> v.sort() }

            indexBuilt = true
            Runtime.runtime.addShutdownHook(new Thread({
                closeArchive()
            } as Runnable, "bpipe-archive-close"))
        }
    }

    private static void addPath(String path, boolean isDir) {
        String p = path
        while(p) {
            allPaths.add(p)
            if(p == path) {
                if(!isDir)
                    filePaths.add(p)
            }
            int idx = p.lastIndexOf('/')
            if(idx <= 0)
                break
            p = p.substring(0, idx)
        }
    }

    private static synchronized void closeArchive() {
        if(openZipFile != null) {
            try {
                openZipFile.close()
            }
            catch(Exception e) {
                // ignore
            }
            openZipFile = null
        }
        if(openZipPath != null) {
            openZipPath = null
            indexBuilt = false
        }
    }

    // ===== Read-only resource access =====

    static boolean resourceExists(String path) {
        ensureArchiveOpen()
        String p = normalize(path)
        return allPaths.contains(p) || tailEntries.containsKey(p)
    }

    static boolean resourceIsDirectory(String path) {
        ensureArchiveOpen()
        String p = normalize(path)
        return allPaths.contains(p) && !filePaths.contains(p)
    }

    static long resourceLastModified(String path) {
        ensureArchiveOpen()
        String p = normalize(path)
        Long exact = manifestTimes[p]
        if(exact != null)
            return (long)(exact / 1000000L)
        ZipEntry entry = zipEntries[p] ?: tailEntries[p]
        if(entry != null) {
            FileTime t = entry.lastModifiedTime
            return t != null ? t.toMillis() : entry.time
        }
        return 0L
    }

    static long resourceLength(String path) {
        ensureArchiveOpen()
        String p = normalize(path)
        if(p == SQLITE_DB_ENTRY && dbPrefixLength > 0)
            return dbPrefixLength
        ZipEntry entry = zipEntries[p] ?: tailEntries[p]
        return entry != null ? entry.size : 0L
    }

    static List<BpipeResource> listResources(String dirPath) {
        ensureArchiveOpen()
        String p = normalize(dirPath)
        List<String> children = childPaths[p]
        if(!children)
            return []
        return children.collect { String child -> new BpipeResource(child) }
    }

    static InputStream openResourceStream(String path) {
        ensureArchiveOpen()
        String p = normalize(path)
        if(p == SQLITE_DB_ENTRY && dbPrefixLength > 0 && !zipEntries.containsKey(p))
            return openPrefixStream(dbPrefixLength)
        ZipEntry entry = zipEntries[p] ?: tailEntries[p]
        if(entry == null)
            throw new FileNotFoundException("No such archive entry: " + path)
        return openZipFile.getInputStream(entry)
    }

    private static InputStream openPrefixStream(long length) {
        return new BoundedInputStream(new FileInputStream(archiveFile()), length)
    }

    /**
     * Return a resource for the cached tail of the given log, if the archive
     * contains one (only logs larger than {@link #TAIL_THRESHOLD_BYTES} do).
     */
    static BpipeResource logTailResource(String logPath) {
        if(!isArchived())
            return null
        ensureArchiveOpen()
        String p = normalize(logPath)
        String tailPath = normalize(TAIL_ENTRY_PREFIX + p)
        if(!tailEntries.containsKey(tailPath))
            return null
        return new BpipeResource(p, tailPath)
    }

    /**
     * Return true if the archive contains a SQLite output metadata database.
     */
    static boolean hasSqliteDatabase() {
        if(!isArchived())
            return false
        ensureArchiveOpen()
        return dbPrefixLength > 0 || zipEntries.containsKey(SQLITE_DB_ENTRY)
    }

    /**
     * Return a filesystem path that SQLite can open read-only for the archived
     * output metadata database.  For the normal polyglot archive this is the
     * archive file itself (the database is its prefix).  For legacy archives
     * where outputs.db is only a zip entry, just that single file is copied to
     * a temporary file.
     */
    static File sqliteDatabaseFileForRead() {
        ensureArchiveOpen()
        if(dbPrefixLength > 0)
            return archiveFile()

        ZipEntry entry = zipEntries[SQLITE_DB_ENTRY]
        if(entry == null)
            return null

        File tmp = File.createTempFile("bpipe-archive-db-", ".db")
        tmp.deleteOnExit()
        openZipFile.getInputStream(entry).withCloseable { InputStream ins ->
            new FileOutputStream(tmp).withCloseable { FileOutputStream outs ->
                copyStream(ins, outs, -1L)
            }
        }
        return tmp
    }

    // ===== Archive creation =====

    /**
     * Create an archive of the analysis in {@code sourceDir}.  All files and
     * directories under {@code .bpipe} are stored, along with
     * {@code commandlog.txt} if it exists.  Entry timestamps are preserved.
     * <p>
     * If a SQLite output metadata database exists it is prepended to the zip
     * file and excluded from the zip entries (its metadata and exact timestamp
     * are preserved in the manifest and it is restored by {@link #extract}).
     *
     * @return the number of file entries archived
     */
    static int createArchive(File sourceDir, File zipFile) {
        File bpipeDir = new File(sourceDir, ".bpipe")
        File commandLog = new File(sourceDir, "commandlog.txt")
        File dbFile = new File(sourceDir, SQLITE_DB_ENTRY)

        boolean prefixDb = isSqliteDatabaseFile(dbFile) &&
            zipPrefixSafe(bpipeDir, commandLog, dbFile)
        long prefixLength = prefixDb ? dbFile.length() : 0L

        File parent = zipFile.absoluteFile.parentFile
        if(parent != null && !parent.exists())
            parent.mkdirs()

        File tmpZip = new File(zipFile.absolutePath + ".tmp." + System.nanoTime())
        File combinedTmp = null
        int fileCount = 0
        List<String> manifestLines = []
        try {
            new ZipOutputStream(new FileOutputStream(tmpZip)).withCloseable { ZipOutputStream zos ->
                Path basePath = sourceDir.toPath()

                if(bpipeDir.exists()) {
                    bpipeDir.eachFileRecurse { File f ->
                        String zipPath = basePath.relativize(f.toPath()).toString().replace('\\', '/')
                        String entryPath = f.isDirectory() && !zipPath.endsWith('/') ? zipPath + '/' : zipPath
                        manifestLines << (zipPath + '\t' + Files.getLastModifiedTime(f.toPath()).to(TimeUnit.NANOSECONDS))

                        if(prefixDb && f.isFile() && f.canonicalFile == dbFile.canonicalFile) {
                            ++fileCount
                            return
                        }

                        if(f.isDirectory()) {
                            ZipEntry entry = new ZipEntry(entryPath)
                            setEntryTime(entry, f)
                            zos.putNextEntry(entry)
                            zos.closeEntry()
                        }
                        else {
                            ZipEntry entry = new ZipEntry(entryPath)
                            setEntryTime(entry, f)
                            zos.putNextEntry(entry)
                            new FileInputStream(f).withCloseable { ins ->
                                copyStream(ins, zos, -1L)
                            }
                            zos.closeEntry()
                            ++fileCount

                            if(zipPath.startsWith('.bpipe/logs/') && zipPath.endsWith('.log') &&
                               f.length() > TAIL_THRESHOLD_BYTES) {
                                byte[] tailBytes = readTailBytes(f, TAIL_MAX_LINES)
                                ZipEntry tailEntry = new ZipEntry(TAIL_ENTRY_PREFIX + zipPath)
                                setEntryTime(tailEntry, f)
                                zos.putNextEntry(tailEntry)
                                zos.write(tailBytes)
                                zos.closeEntry()
                            }
                        }
                    }
                }

                if(commandLog.exists()) {
                    String zipPath = basePath.relativize(commandLog.toPath()).toString().replace('\\', '/')
                    manifestLines << (zipPath + '\t' + Files.getLastModifiedTime(commandLog.toPath()).to(TimeUnit.NANOSECONDS))
                    ZipEntry entry = new ZipEntry(zipPath)
                    setEntryTime(entry, commandLog)
                    zos.putNextEntry(entry)
                    new FileInputStream(commandLog).withCloseable { ins ->
                        copyStream(ins, zos, -1L)
                    }
                    zos.closeEntry()
                    ++fileCount
                }

                if(prefixLength > 0)
                    manifestLines << (DB_PREFIX_KEY + '\t' + prefixLength)

                ZipEntry manifest = new ZipEntry(MANIFEST_ENTRY)
                zos.putNextEntry(manifest)
                zos.write(manifestLines.join('\n').getBytes('UTF-8'))
                zos.closeEntry()
            }

            if(prefixLength > 0) {
                adjustZipOffsets(tmpZip, prefixLength)
                combinedTmp = new File(zipFile.absolutePath + ".combined." + System.nanoTime())
                new FileOutputStream(combinedTmp).withCloseable { FileOutputStream outs ->
                    new FileInputStream(dbFile).withCloseable { ins ->
                        copyStream(ins, outs, -1L)
                    }
                    new FileInputStream(tmpZip).withCloseable { ins ->
                        copyStream(ins, outs, -1L)
                    }
                }
                moveArchiveIntoPlace(combinedTmp, zipFile)
                combinedTmp = null
            }
            else {
                moveArchiveIntoPlace(tmpZip, zipFile)
            }
        }
        finally {
            if(tmpZip.exists())
                tmpZip.delete()
            if(combinedTmp != null && combinedTmp.exists())
                combinedTmp.delete()
        }
        return fileCount
    }

    /**
     * Publish a fully written temporary archive at its final path, replacing
     * any previous archive only after the new file is complete.
     */
    private static void moveArchiveIntoPlace(File tempFile, File finalFile) {
        try {
            Files.move(tempFile.toPath(), finalFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        catch(AtomicMoveNotSupportedException e) {
            Files.move(tempFile.toPath(), finalFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private static boolean zipPrefixSafe(File bpipeDir, File commandLog, File dbFile) {
        int count = commandLog.exists() ? 1 : 0
        long total = commandLog.exists() ? commandLog.length() : 0L
        if(bpipeDir.exists()) {
            bpipeDir.eachFileRecurse { File f ->
                if(f.isFile()) {
                    ++count
                    total += f.length()
                }
            }
        }
        // SQLite is excluded from the zip entries when prepended
        if(dbFile.exists())
            total -= dbFile.length()
        return count < 65000 && total < 0xFFFFFFFFL
    }

    private static boolean isSqliteDatabaseFile(File f) {
        if(!f.isFile() || f.length() < 16)
            return false
        byte[] magic = "SQLite format 3\0".getBytes("US-ASCII")
        byte[] actual = new byte[16]
        new FileInputStream(f).withCloseable { ins ->
            int off = 0
            while(off < 16) {
                int n = ins.read(actual, off, 16 - off)
                if(n < 0)
                    return false
                off += n
            }
        }
        return Arrays.equals(magic, actual)
    }

    /**
     * Read the last {@code maxLines} lines of a file, returning the raw bytes
     * from the start of that line range to the end of the file.
     */
    private static byte[] readTailBytes(File f, int maxLines) {
        new RandomAccessFile(f, "r").withCloseable { RandomAccessFile raf ->
            long len = raf.length()
            if(len == 0)
                return new byte[0]

            long scanEnd = len
            raf.seek(len - 1)
            if(raf.read() == (int)'\n')
                scanEnd = len - 1

            long start = 0L
            int linesFound = 0
            boolean done = false
            byte[] buf = new byte[8192]
            long chunkEnd = scanEnd
            while(chunkEnd > 0 && !done) {
                int chunkSize = (int)Math.min((long)buf.length, chunkEnd)
                long chunkStart = chunkEnd - chunkSize
                raf.seek(chunkStart)
                raf.readFully(buf, 0, chunkSize)
                for(int i = chunkSize - 1; i >= 0; --i) {
                    if(buf[i] == (byte)'\n') {
                        ++linesFound
                        if(linesFound == maxLines) {
                            start = chunkStart + i + 1
                            done = true
                            break
                        }
                    }
                }
                chunkEnd = chunkStart
            }

            long tailLen = len - start
            if(tailLen > Integer.MAX_VALUE)
                throw new IOException("Log tail is too large to archive: ${f}")
            byte[] result = new byte[(int)tailLen]
            raf.seek(start)
            raf.readFully(result)
            return result
        }
    }

    private static void setEntryTime(ZipEntry entry, File f) {
        long time = f.lastModified()
        entry.time = time
        entry.lastModifiedTime = FileTime.fromMillis(time)
    }

    private static void copyStream(InputStream ins, OutputStream outs, long limit) {
        byte[] buffer = new byte[8192]
        long remaining = limit
        while(limit < 0 || remaining > 0) {
            int toRead = limit < 0 ? buffer.length : (int)Math.min(buffer.length, remaining)
            int n = ins.read(buffer, 0, toRead)
            if(n < 0)
                break
            outs.write(buffer, 0, n)
            if(limit >= 0)
                remaining -= n
        }
    }

    /**
     * Add {@code delta} to every local-header and central-directory offset in
     * {@code zipFile}, so that the zip starts at byte {@code delta} of a larger
     * file (used when prepending the SQLite database).
     */
    private static void adjustZipOffsets(File zipFile, long delta) {
        new RandomAccessFile(zipFile, "rw").withCloseable { RandomAccessFile raf ->
            long len = raf.length()
            int scanLen = (int)Math.min(len, 65557L)
            byte[] tail = new byte[scanLen]
            raf.seek(len - scanLen)
            raf.readFully(tail)

            int eocd = -1
            for(int i = scanLen - 22; i >= 0; --i) {
                if(u16(tail, i) == 0x4B50 && u16(tail, i + 2) == 0x0605) {
                    int commentLen = u16(tail, i + 20)
                    if(i + 22 + commentLen == scanLen) {
                        eocd = i
                        break
                    }
                }
            }
            if(eocd < 0)
                throw new IllegalStateException("Could not locate zip end-of-central-directory in ${zipFile}")

            int totalEntries = u16(tail, eocd + 10)
            long cdOffset = u32(tail, eocd + 16)
            if(totalEntries == 0xFFFF || cdOffset == 0xFFFFFFFFL)
                throw new IllegalStateException("ZIP64 archives are not supported for SQLite prefix embedding")

            long cdPos = cdOffset
            for(int i = 0; i < totalEntries; ++i) {
                raf.seek(cdPos)
                byte[] hdr = new byte[46]
                raf.readFully(hdr)
                if(u32(hdr, 0) != 0x02014b50L)
                    throw new IllegalStateException("Invalid central directory header at offset ${cdPos}")

                int nameLen = u16(hdr, 28)
                int extraLen = u16(hdr, 30)
                int commentLen = u16(hdr, 32)
                long localOffset = u32(hdr, 42)
                if(localOffset == 0xFFFFFFFFL)
                    throw new IllegalStateException("ZIP64 local header offset is not supported for SQLite prefix embedding")

                raf.seek(cdPos + 42)
                writeU32LE(raf, localOffset + delta)
                cdPos += 46 + nameLen + extraLen + commentLen
            }

            long eocdPos = len - scanLen + eocd
            raf.seek(eocdPos + 16)
            writeU32LE(raf, cdOffset + delta)
        }
    }

    private static int u16(byte[] buf, int offset) {
        return (buf[offset] & 0xFF) | ((buf[offset + 1] & 0xFF) << 8)
    }

    private static long u32(byte[] buf, int offset) {
        return ((long)(buf[offset] & 0xFF)) |
               ((long)(buf[offset + 1] & 0xFF) << 8) |
               ((long)(buf[offset + 2] & 0xFF) << 16) |
               ((long)(buf[offset + 3] & 0xFF) << 24)
    }

    private static void writeU32LE(RandomAccessFile raf, long value) {
        raf.write((int)(value & 0xFF))
        raf.write((int)((value >> 8) & 0xFF))
        raf.write((int)((value >> 16) & 0xFF))
        raf.write((int)((value >> 24) & 0xFF))
    }

    /**
     * Extract a Bpipe archive into {@code targetDir}, preserving directory
     * structure and modification times.  Paths that would escape the target
     * directory are rejected.
     */
    static void extract(File zipFile, File targetDir) {
        if(!zipFile.isFile())
            throw new IOException("Archive file not found: ${zipFile}")

        if(!targetDir.exists())
            targetDir.mkdirs()

        String targetRoot = targetDir.canonicalPath
        List<Map> dirTimes = []
        Map<String,Long> times = [:]
        long prefixLength = 0L

        new ZipFile(zipFile).withCloseable { ZipFile zf ->
            Map<String,Long> manifestTimes = [:]
            ZipEntry manifestEntry = zf.getEntry(MANIFEST_ENTRY)
            if(manifestEntry != null) {
                zf.getInputStream(manifestEntry).withCloseable { InputStream ins ->
                    new BufferedReader(new InputStreamReader(ins, "UTF-8")).eachLine { String line ->
                        int tab = line.indexOf('\t')
                        if(tab > 0) {
                            String p = line.substring(0, tab)
                            String value = line.substring(tab + 1)
                            if(value.isLong()) {
                                if(p == DB_PREFIX_KEY)
                                    prefixLength = value.toLong()
                                else
                                    manifestTimes[p] = value.toLong()
                            }
                        }
                    }
                }
            }
            times = manifestTimes

            Enumeration<? extends ZipEntry> entries = zf.entries()
            while(entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement()
                if(entry.name == MANIFEST_ENTRY || entry.name.startsWith(TAIL_ENTRY_PREFIX))
                    continue
                String name = entry.name.replace('\\', '/')
                File outFile = new File(targetDir, name)

                String canonicalOut = outFile.canonicalPath
                if(canonicalOut != targetRoot && !canonicalOut.startsWith(targetRoot + File.separator)) {
                    throw new IOException("Archive entry escapes target directory: ${entry.name}")
                }

                String timeKey = name.endsWith('/') ? name.substring(0, name.length() - 1) : name
                Long manifestTime = manifestTimes[timeKey]
                long time = manifestTime != null ? manifestTime :
                    (entry.lastModifiedTime != null ? entry.lastModifiedTime.toMillis() * 1000000L : entry.time * 1000000L)
                boolean exactNanos = manifestTime != null

                if(entry.isDirectory() || name.endsWith('/')) {
                    outFile.mkdirs()
                    if(time > 0)
                        dirTimes << [file: outFile, time: time, exact: exactNanos]
                }
                else {
                    File parent = outFile.parentFile
                    if(parent != null && !parent.exists())
                        parent.mkdirs()

                    zf.getInputStream(entry).withCloseable { InputStream ins ->
                        new FileOutputStream(outFile).withCloseable { FileOutputStream outs ->
                            copyStream(ins, outs, -1L)
                        }
                    }
                    if(time > 0) {
                        if(exactNanos) {
                            Files.setLastModifiedTime(outFile.toPath(), FileTime.from(time, TimeUnit.NANOSECONDS))
                        }
                        else {
                            long millis = (long)(time / 1000000L)
                            outFile.setLastModified(millis)
                        }
                    }
                }
            }
        }

        // Restore the prepended SQLite database, if this is a polyglot archive.
        if(prefixLength > 0) {
            File dbOut = new File(targetDir, SQLITE_DB_ENTRY)
            if(dbOut.parentFile != null && !dbOut.parentFile.exists())
                dbOut.parentFile.mkdirs()
            new FileInputStream(zipFile).withCloseable { InputStream ins ->
                new FileOutputStream(dbOut).withCloseable { FileOutputStream outs ->
                    copyStream(ins, outs, prefixLength)
                }
            }
            Long dbTime = times[SQLITE_DB_ENTRY]
            if(dbTime != null)
                Files.setLastModifiedTime(dbOut.toPath(), FileTime.from(dbTime, TimeUnit.NANOSECONDS))
        }

        // Set directory times after writing their children, deepest first.
        dirTimes.sort { Map a, Map b -> ((File)b.file).path.length() <=> ((File)a.file).path.length() }
        dirTimes.each { Map d ->
            long time = (long)d.time
            if(d.exact) {
                Files.setLastModifiedTime(((File)d.file).toPath(), FileTime.from(time, TimeUnit.NANOSECONDS))
            }
            else {
                long millis = (long)(time / 1000000L)
                ((File)d.file).setLastModified(millis)
            }
        }
    }

    static void deleteRecursively(File f) {
        if(f == null || !f.exists())
            return
        if(f.isDirectory()) {
            File[] children = f.listFiles()
            if(children != null) {
                for(File child in children)
                    deleteRecursively(child)
            }
        }
        f.delete()
    }

    /**
     * Remove the working files that are represented by the archive.
     */
    static void removeWorkingFiles(File dir) {
        deleteRecursively(new File(dir, ".bpipe"))
        File commandLog = new File(dir, "commandlog.txt")
        if(commandLog.exists())
            commandLog.delete()
    }

    private static class BoundedInputStream extends FilterInputStream {
        private long remaining

        BoundedInputStream(InputStream in, long limit) {
            super(in)
            this.remaining = limit
        }

        @Override
        int read() throws IOException {
            if(remaining <= 0)
                return -1
            int b = super.read()
            if(b >= 0)
                --remaining
            return b
        }

        @Override
        int read(byte[] b, int off, int len) throws IOException {
            if(remaining <= 0)
                return -1
            int n = super.read(b, off, (int)Math.min(len, remaining))
            if(n > 0)
                remaining -= n
            return n
        }
    }
}
