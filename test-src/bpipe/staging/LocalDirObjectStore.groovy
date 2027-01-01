package bpipe.staging

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * An {@link ObjectStore} in a local directory, for tests. The URL of an object is its
 * path, so commands read it like a file, and the remote upload command is <code>cp</code>.
 * Metadata is kept in a properties file per object under <code>.meta</code>.
 */
class LocalDirObjectStore implements ObjectStore {

    File root

    /**
     * Counts and failure switches, for tests (shared, as hooks may be serialized copies)
     */
    static List<String> uploaded = Collections.synchronizedList([])
    static List<String> downloaded = Collections.synchronizedList([])
    static boolean failUploads = false
    static boolean failDownloads = false

    static void resetCounts() {
        uploaded.clear()
        downloaded.clear()
        failUploads = false
        failDownloads = false
    }

    String getId() {
        return "local:$root"
    }

    String toUrl(String key) {
        return new File(root, key).path
    }

    ObjectInfo stat(String key) {
        File f = new File(root, key)
        if(!f.exists())
            return null
        Properties props = new Properties()
        File meta = metaFile(key)
        if(meta.exists())
            meta.withInputStream { props.load(it) }
        return new ObjectInfo(size: f.length(), metadata: props.collectEntries { k, v -> [k, v] })
    }

    void upload(Path local, String key, Map<String,String> metadata) {
        if(failUploads)
            throw new IOException("Simulated upload failure for $key")
        uploaded << key
        File dest = new File(root, key)
        dest.parentFile.mkdirs()
        Thread.sleep(50) // widen the window for concurrent uploads of the same file
        Files.copy(local, dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        Properties props = new Properties()
        props.putAll(metadata)
        metaFile(key).parentFile.mkdirs()
        metaFile(key).withOutputStream { props.store(it, null) }
    }

    void download(String key, Path local) {
        if(failDownloads)
            throw new IOException("Simulated download failure for $key")
        downloaded << key
        Files.copy(new File(root, key).toPath(), local, StandardCopyOption.REPLACE_EXISTING)
    }

    void delete(Collection<String> keys) {
        for(String key in keys) {
            new File(root, key).delete()
            metaFile(key).delete()
        }
    }

    String remoteUploadCommand(String localPath, String key) {
        String dest = toUrl(key)
        return "mkdir -p ${StagingArea.shellQuote(new File(dest).parent)} && cp ${StagingArea.shellQuote(localPath)} ${StagingArea.shellQuote(dest)}"
    }

    /**
     * The tool commands need, settable so that tests can name a missing one
     */
    String remoteTool = 'cp'

    Map<String,String> getRemoteEnvironment() {
        return [TEST_STORE_ROOT: root.path]
    }

    private File metaFile(String key) {
        return new File(new File(root, '.meta'), key + '.properties')
    }
}

/**
 * An object store staging area backed by a {@link LocalDirObjectStore}
 */
class LocalDirStagingArea extends ObjectStoreStagingArea {
    void configure(Map areaConfig) {
        super.configure(areaConfig)
        store = new LocalDirObjectStore(root: new File(areaConfig.root.toString()))
    }
}
