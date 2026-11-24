package bpipe.staging

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

import bpipe.EventManager
import bpipe.PipelineEvent
import bpipe.PipelineEventListener

import groovy.transform.CompileStatic
import groovy.util.logging.Log

/**
 * Transfers between local storage and {@link ObjectStore}s for the whole Bpipe process.
 * <ul>
 *   <li><b>Uploads are deduplicated.</b> An object uploaded by Bpipe carries the size and
 *       modification time of the local file as user metadata; if they still match, the upload
 *       is skipped (including in later runs). Within a run, commands that share an input wait
 *       for a single upload, and an output that Bpipe downloaded is known to match its object,
 *       so it is not uploaded again when a later command takes it as input.
 *   <li><b>Downloads are atomic:</b> to a temporary file next to the destination, then moved.
 *   <li><b>Objects used by the run are recorded</b> and deleted when the pipeline finishes
 *       successfully. After a failure they are kept, so a retry can reuse them.
 * </ul>
 */
@Log
@CompileStatic
class ObjectStoreTransfers {

    static final String SIZE_METADATA = 'bpipe-size'

    static final String MTIME_METADATA = 'bpipe-mtime'

    /**
     * Uploads started or completed in this process, by store, key and local file version
     */
    private static final Map<String,FutureTask<Void>> uploads = new ConcurrentHashMap<String,FutureTask<Void>>()

    /**
     * Objects to delete when the pipeline succeeds: store id => keys
     */
    private static final Map<String,Set<String>> cleanupKeys = new LinkedHashMap<String,Set<String>>()

    private static final Map<String,ObjectStore> cleanupStores = new LinkedHashMap<String,ObjectStore>()

    private static PipelineEventListener finishListener = null

    /**
     * Upload a local file unless the object is already up to date, waiting for an upload
     * of the same file by another command if there is one.
     */
    static void upload(ObjectStore store, Path local, String key) {
        String version = versionKey(store, local, key)
        FutureTask<Void> task = new FutureTask<Void>({ -> transfer(store, local, key); return null } as Callable<Void>)
        FutureTask<Void> existing = uploads.putIfAbsent(version, task)
        if(existing == null) {
            task.run()
            existing = task
        }
        else {
            log.info "Upload of $local to $store.id/$key already started or done in this run"
        }

        try {
            existing.get()
        }
        catch(ExecutionException e) {
            uploads.remove(version, existing) // so that a later attempt tries again
            Throwable cause = e.cause ?: e
            if(cause instanceof Exception)
                throw (Exception)cause
            throw e
        }
    }

    private static void transfer(ObjectStore store, Path local, String key) {
        String size = String.valueOf(Files.size(local))
        String mtime = String.valueOf(Files.getLastModifiedTime(local).toMillis())

        ObjectInfo existing = store.stat(key)
        if(existing != null && existing.metadata[SIZE_METADATA] == size && existing.metadata[MTIME_METADATA] == mtime) {
            log.info "Object $store.id/$key is up to date with $local: not uploading"
            return
        }

        log.info "Uploading $local to $store.id/$key"
        Map<String,String> metadata = [:]
        metadata[SIZE_METADATA] = size
        metadata[MTIME_METADATA] = mtime
        store.upload(local, key, metadata)
    }

    /**
     * Download an object to the given path, creating its directory, and record that the
     * resulting file matches the object.
     */
    static void download(ObjectStore store, String key, Path local) {
        Files.createDirectories(local.toAbsolutePath().parent)
        Path partial = local.resolveSibling(local.fileName.toString() + '.bpipe-download')
        try {
            store.download(key, partial)
            Files.move(partial, local, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        finally {
            Files.deleteIfExists(partial)
        }

        FutureTask<Void> done = new FutureTask<Void>({ -> null } as Callable<Void>)
        done.run()
        uploads.put(versionKey(store, local, key), done)
    }

    private static String versionKey(ObjectStore store, Path local, String key) {
        return store.id + '\t' + key + '\t' + Files.size(local) + '\t' + Files.getLastModifiedTime(local).toMillis()
    }

    /**
     * Delete the object when the pipeline finishes successfully
     */
    static synchronized void deleteOnSuccess(ObjectStore store, String key) {
        if(finishListener == null) {
            finishListener = new PipelineEventListener() {
                void onEvent(PipelineEvent eventType, String desc, Map<String, Object> details) {
                    if(details?.result == true)
                        cleanup()
                    else
                        log.info "Pipeline did not succeed: keeping staged objects for reuse"
                }
            }
            EventManager.instance.addListener(PipelineEvent.FINISHED, finishListener)
        }

        if(!cleanupStores.containsKey(store.id)) {
            cleanupStores[store.id] = store
            cleanupKeys[store.id] = new LinkedHashSet<String>()
        }
        cleanupKeys[store.id].add(key)
    }

    /**
     * Delete the recorded objects. Failures are reported but do not fail the pipeline.
     *
     * @return the number of objects deleted
     */
    static synchronized int cleanup() {
        int count = 0
        cleanupStores.each { String id, ObjectStore store ->
            Set<String> keys = cleanupKeys[id]
            try {
                log.info "Deleting ${keys.size()} staged objects from $id"
                store.delete(keys)
                count += keys.size()
            }
            catch(Exception e) {
                log.warning "Failed to delete staged objects from $id: $e"
                System.err.println "WARNING: failed to delete ${keys.size()} staged objects from $id: " + e.message
            }
        }
        cleanupStores.clear()
        cleanupKeys.clear()
        uploads.clear()
        return count
    }

    /**
     * Forget all recorded transfers and objects (for tests)
     */
    static synchronized void reset() {
        uploads.clear()
        cleanupStores.clear()
        cleanupKeys.clear()
    }
}
