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

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.ObjectInputStream
import java.io.Reader

/**
 * A read-only view of a file in a Bpipe analysis.
 * <p>
 * For a normal (non-archived) analysis this is backed directly by a
 * {@link File}.  For an archived analysis it is backed by an entry in the
 * analysis archive zip file, without extracting anything to disk.
 * <p>
 * The class deliberately mirrors the small subset of {@code File} behaviour
 * used by Bpipe's read-only commands (existence, timestamps, listing, and
 * streaming input), so those commands can operate identically in both states.
 */
class BpipeResource {

    /**
     * The real file, when this resource is backed by the local filesystem.
     */
    private File realFile

    /**
     * Normalized relative path (eg: {@code .bpipe/history}).
     */
    final String path

    /**
     * Actual zip entry key, which may differ from path for derived entries
     * such as cached log tails.
     */
    private final String archiveEntry

    private final boolean archived

    /**
     * Create a resource backed by a real file.
     */
    BpipeResource(File file) {
        this.realFile = file
        this.path = file.path
        this.archiveEntry = null
        this.archived = false
    }

    /**
     * Create a resource backed by an archive entry.
     */
    BpipeResource(String path) {
        this(path, path)
    }

    /**
     * Create a resource whose display path differs from its archive entry key.
     */
    BpipeResource(String path, String archiveEntry) {
        this.path = path
        this.archiveEntry = archiveEntry
        this.archived = true
        this.realFile = null
    }

    private String getArchiveKey() {
        return archiveEntry != null ? archiveEntry : path
    }

    /**
     * Return the real file backing this resource, or {@code null} when it is
     * inside an archive.
     */
    File getRealFileOrNull() {
        return archived ? null : realFile
    }

    boolean isArchivedResource() {
        return archived
    }

    boolean exists() {
        if(!archived)
            return realFile.exists()
        return BpipeArchive.resourceExists(getArchiveKey())
    }

    boolean isFile() {
        if(!archived)
            return realFile.isFile()
        return BpipeArchive.resourceExists(getArchiveKey()) && !BpipeArchive.resourceIsDirectory(getArchiveKey())
    }

    boolean isDirectory() {
        if(!archived)
            return realFile.isDirectory()
        return BpipeArchive.resourceExists(getArchiveKey()) && BpipeArchive.resourceIsDirectory(getArchiveKey())
    }

    long lastModified() {
        if(!archived)
            return realFile.lastModified()
        return BpipeArchive.resourceLastModified(getArchiveKey())
    }

    long length() {
        if(!archived)
            return realFile.length()
        return BpipeArchive.resourceLength(getArchiveKey())
    }

    String getName() {
        int slash = path.lastIndexOf('/')
        return slash >= 0 ? path.substring(slash + 1) : path
    }

    List<BpipeResource> listFiles() {
        if(!archived) {
            File[] files = realFile.listFiles()
            return files == null ? [] : files.collect { File f -> new BpipeResource(f) }
        }
        return BpipeArchive.listResources(getArchiveKey())
    }

    InputStream newInputStream() {
        if(!archived)
            return new FileInputStream(realFile)
        return BpipeArchive.openResourceStream(getArchiveKey())
    }

    Reader newReader(String charset = "UTF-8") {
        return new InputStreamReader(newInputStream(), charset)
    }

    byte[] getBytes() {
        ByteArrayOutputStream out = new ByteArrayOutputStream()
        newInputStream().withCloseable { InputStream ins ->
            byte[] buffer = new byte[8192]
            int n
            while((n = ins.read(buffer)) > 0)
                out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    String getText() {
        return new String(getBytes(), "UTF-8")
    }

    List<String> readLines() {
        return getText().readLines()
    }

    void eachLine(Closure c) {
        newReader().withCloseable { Reader r ->
            r.eachLine { String line -> c.call(line) }
        }
    }

    ObjectInputStream newObjectInputStream() {
        return new ObjectInputStream(newInputStream())
    }

    def withInputStream(Closure c) {
        newInputStream().withCloseable { InputStream ins -> c.call(ins) }
    }

    def withReader(Closure c) {
        newReader().withCloseable { Reader r -> c.call(r) }
    }

    def withObjectInputStream(Closure c) {
        newObjectInputStream().withCloseable { ObjectInputStream ois -> c.call(ois) }
    }

    String toString() {
        return path
    }
}
