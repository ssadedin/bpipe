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
import groovy.util.logging.Log

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import java.util.concurrent.TimeUnit

/**
 * Support for the archived state of a Bpipe analysis.
 * <p>
 * An archived analysis stores the complete runtime state of the analysis
 * (the {@code .bpipe} directory plus {@code commandlog.txt}) in a single
 * fixed zip file: {@code .bpipe.zip} in the analysis directory.  The working
 * files are removed, so functional commands are blocked until the archive is
 * restored with {@code bpipe unarchive}.
 * <p>
 * Read-only commands use a lazily extracted copy of the archive in the system
 * temporary directory.  That gives them the same file layout they expect
 * without recreating or modifying anything in the analysis directory.
 */
@Log
@CompileStatic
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
     * Internal entry used to preserve sub-second modification times, which the
     * standard zip timestamp format cannot represent.
     */
    private static final String MANIFEST_ENTRY = ".bpipe_archive_manifest"

    /**
     * Lazily extracted read-only view of the archive for commands that need to
     * read files from it.  Only used in the current process.
     */
    private static File readOnlyRootDir = null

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
     * Resolve a path that may live inside the archived {@code .bpipe} state.
     * When archived, paths under {@code .bpipe} and {@code commandlog.txt} are
     * redirected to the read-only extracted view; all other paths (notably
     * pipeline output files) keep their normal location.
     */
    @CompileStatic
    static File resolve(String path) {
        if(!isArchived())
            return new File(path)

        String normalised = path.replace('\\', '/')
        if(normalised == ".bpipe" || normalised.startsWith(".bpipe/") ||
           normalised == "commandlog.txt") {
            return new File(readOnlyRoot(), path)
        }
        return new File(path)
    }

    /**
     * Return an extracted, read-only copy of the archived files, extracting the
     * archive on first use.  The returned root contains {@code .bpipe} and
     * {@code commandlog.txt} just as the original analysis directory did.
     */
    @CompileStatic
    static synchronized File readOnlyRoot() {
        if(readOnlyRootDir != null && readOnlyRootDir.exists())
            return readOnlyRootDir

        File tempDir = Files.createTempDirectory("bpipe-archive-").toFile()
        try {
            extract(archiveFile(), tempDir)
        }
        catch(Throwable t) {
            deleteRecursively(tempDir)
            throw t
        }

        readOnlyRootDir = tempDir
        Runtime.runtime.addShutdownHook(new Thread({
            deleteRecursively(tempDir)
        } as Runnable, "bpipe-archive-cleanup"))
        return tempDir
    }

    /**
     * Create an archive of the analysis in {@code sourceDir}.  All files and
     * directories under {@code .bpipe} are stored, along with
     * {@code commandlog.txt} if it exists.  Entry timestamps are preserved.
     *
     * @return the number of file entries archived
     */
    @CompileStatic
    static int createArchive(File sourceDir, File zipFile) {
        File bpipeDir = new File(sourceDir, ".bpipe")
        File commandLog = new File(sourceDir, "commandlog.txt")

        File parent = zipFile.absoluteFile.parentFile
        if(parent != null && !parent.exists())
            parent.mkdirs()

        File tmpZip = new File(zipFile.absolutePath + ".tmp." + System.nanoTime())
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
                                byte[] buffer = new byte[8192]
                                int n
                                while((n = ins.read(buffer)) > 0)
                                    zos.write(buffer, 0, n)
                            }
                            zos.closeEntry()
                            ++fileCount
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
                        byte[] buffer = new byte[8192]
                        int n
                        while((n = ins.read(buffer)) > 0)
                            zos.write(buffer, 0, n)
                    }
                    zos.closeEntry()
                    ++fileCount
                }

                ZipEntry manifest = new ZipEntry(MANIFEST_ENTRY)
                zos.putNextEntry(manifest)
                zos.write(manifestLines.join('\n').getBytes('UTF-8'))
                zos.closeEntry()
            }

            // Publish the archive atomically, replacing only if necessary.
            Files.move(tmpZip.toPath(), zipFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        finally {
            if(tmpZip.exists())
                tmpZip.delete()
        }
        return fileCount
    }

    @CompileStatic
    private static void setEntryTime(ZipEntry entry, File f) {
        long time = f.lastModified()
        entry.time = time
        entry.lastModifiedTime = FileTime.fromMillis(time)
    }

    /**
     * Extract a Bpipe archive into {@code targetDir}, preserving directory
     * structure and modification times.  Paths that would escape the target
     * directory are rejected.
     */
    @CompileStatic
    static void extract(File zipFile, File targetDir) {
        if(!zipFile.isFile())
            throw new IOException("Archive file not found: ${zipFile}")

        if(!targetDir.exists())
            targetDir.mkdirs()

        String targetRoot = targetDir.canonicalPath
        List<Map> dirTimes = []

        new ZipFile(zipFile).withCloseable { ZipFile zf ->
            Map<String,Long> manifestTimes = [:]
            ZipEntry manifestEntry = zf.getEntry(MANIFEST_ENTRY)
            if(manifestEntry != null) {
                zf.getInputStream(manifestEntry).withCloseable { ins ->
                    ins.getText('UTF-8').eachLine { String line ->
                        int tab = line.indexOf('\t')
                        if(tab > 0) {
                            String p = line.substring(0, tab)
                            String value = line.substring(tab + 1)
                            if(value.isLong())
                                manifestTimes[p] = value.toLong()
                        }
                    }
                }
            }

            Enumeration<? extends ZipEntry> entries = zf.entries()
            while(entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement()
                if(entry.name == MANIFEST_ENTRY)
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

                    zf.getInputStream(entry).withCloseable { ins ->
                        new FileOutputStream(outFile).withCloseable { outs ->
                            byte[] buffer = new byte[8192]
                            int n
                            while((n = ins.read(buffer)) > 0)
                                outs.write(buffer, 0, n)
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

    @CompileStatic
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
    @CompileStatic
    static void removeWorkingFiles(File dir) {
        deleteRecursively(new File(dir, ".bpipe"))
        File commandLog = new File(dir, "commandlog.txt")
        if(commandLog.exists())
            commandLog.delete()
    }
}
