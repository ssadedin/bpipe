/*
 * Copyright (c) 2011 MCRI, authors
 *
 * Permission is hereby granted, free of charge, to any person
 * obtaining a copy of this software and associated documentation
 * files (the "Software"), to deal in the Software without
 * restriction, including without limitation the rights to use,
 * copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the
 * Software is furnished to do so, subject to the following
 * conditions:
 *
 * The above copyright notice and this permission notice shall be
 * included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
 * EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES
 * OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT
 * HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY,
 * WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
 * FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR
 * THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package bpipe

import java.nio.channels.AsynchronousFileChannel
import java.nio.channels.CompletionHandler

import static java.nio.file.StandardOpenOption.*

import java.nio.ByteBuffer

import groovy.transform.CompileStatic
import groovy.util.logging.Log;

/**
 * A rather simplistic mechanism to allocate a unique job id for
 * each new 'job' that Bpipe runs.  The primary requirement
 * here is that each job gets an id that is unique even between
 * Bpipe runs. In this implementation the id is stored in a file
 * in the .bpipe folder and is updated each time a new job is allocated.
 * 
 * @author simon.sadedin@mcri.edu.au
 */
@Log
@CompileStatic
class CommandId {
    
    /**
     * Longest time to wait for the last id to be saved when Bpipe exits
     */
    private final static long MAX_FLUSH_WAIT_MS = 5000
    
    /**
     * File where the job id is stored
     */
    private final static File commandIdFile = new File(".bpipe/commandid") 
    
    private final static CommandId instance = new CommandId(commandIdFile)
    
    private final File file
    
    private int lastCommandId = -1 
    
    /**
     * Opened when the first id is saved
     */
    private AsynchronousFileChannel fileChannel
    
    /**
     * The newest id that is not saved yet, or null if there is none
     */
    private String unsavedId
    
    /**
     * True while an id is being written
     */
    private boolean writing = false
    
    CommandId(File file) {
        this.file = file
    }
    
    /**
     * Returns a newly allocated job id that will not be reused in this instance of Bpipe
     * @return
     */
    static String newId() {
        instance.allocate()
    }
    
    /**
     * Wait until the last id allocated is saved, so that the next run does not allocate it again
     */
    static void flush() {
        instance.waitUntilSaved()
    }
    
    synchronized String allocate() {
        
        if(lastCommandId < 0)
            lastCommandId = readLastId()
        
        ++lastCommandId
        
        final String id = String.valueOf(lastCommandId)
        unsavedId = id
        if(!writing)
            writeUnsavedId()
        return id
    }
    
    /**
     * @return  the last id allocated by an earlier run, or -1 if there is none
     */
    private int readLastId() {
        if(!file.exists())
            return -1

        String text = file.text.trim()
        if(text.isEmpty())
            return -1

        try {
            return Integer.parseInt(text)
        }
        catch(NumberFormatException e) {
            // Could do better than this: scan directory for old commands? This should
            // be a very rare condition however.
            log.warning("Failed to parse command id text: [$text]")
            return -1
        }
    }

    /**
     * Start saving the newest id, if it is not saved yet.
     * <p>
     * Ids are saved asynchronously, so that commands do not have to wait for slow file systems.
     * Only one is written at a time, because writes that overlap can complete in any order: if
     * an older id were saved last, the next run would allocate ids that are already used. Ids
     * allocated during a write are saved together when it completes, by writing the newest.
     */
    private synchronized void writeUnsavedId() {
        
        final String id = unsavedId
        unsavedId = null
        writing = id != null
        if(!writing) {
            this.notifyAll()
            return
        }
        
        try {
            if(fileChannel == null || !fileChannel.isOpen())
                fileChannel = AsynchronousFileChannel.open(file.toPath(), WRITE, CREATE)
            fileChannel.write(ByteBuffer.wrap(id.getBytes()), 0L, id, saveHandler)
        }
        catch(Exception e) {
            saveFailed(id, e)
        }
    }
    
    private final CompletionHandler<Integer,String> saveHandler = new CompletionHandler<Integer,String>() {
        @Override
        public void completed(Integer result, String id) {
            writeUnsavedId()
        }

        @Override
        public void failed(Throwable exc, String id) {
            saveFailed(id, exc)
        }
    }
    
    private synchronized void saveFailed(String id, Throwable exc) {
        log.warning "Failed to save command id $id ($exc)"
        try {
            fileChannel?.close() // reopened by the next write
        }
        catch(Exception e) {
            log.warning "Failed to close command id file: $e"
        }
        fileChannel = null
        writeUnsavedId()
    }
    
    synchronized void waitUntilSaved() {
        final long deadlineMs = System.currentTimeMillis() + MAX_FLUSH_WAIT_MS
        while(writing) {
            long remainingMs = deadlineMs - System.currentTimeMillis()
            if(remainingMs <= 0) {
                log.warning "Last command id was not saved within $MAX_FLUSH_WAIT_MS ms"
                return
            }
            this.wait(remainingMs)
        }
    }
}
