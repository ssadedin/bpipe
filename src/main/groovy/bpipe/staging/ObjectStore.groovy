package bpipe.staging

import java.nio.file.Path

import groovy.transform.CompileStatic

/**
 * An object store (eg: an S3 bucket) used as a staging area, as seen from two places:
 * the Bpipe process, which uploads inputs and downloads outputs, and the job host,
 * where the command reads inputs by URL and a shell command uploads outputs.
 * <p>
 * Implementations are saved with commands, so they must be serializable and must not
 * hold credentials in non-transient fields.
 */
@CompileStatic
interface ObjectStore extends Serializable {

    /**
     * @return  identifies the store (eg: bucket and endpoint), for logs and to group
     *          objects for cleanup
     */
    String getId()

    /**
     * @return  the URL by which a command reads the object with the given key
     */
    String toUrl(String key)

    /**
     * @return  the size and user metadata of the object, or null if it does not exist
     */
    ObjectInfo stat(String key)

    void upload(Path local, String key, Map<String,String> metadata)

    /**
     * Download the object to the given path, replacing any file there
     */
    void download(String key, Path local)

    void delete(Collection<String> keys)

    /**
     * @return  POSIX shell, run on the job host, that uploads a local file to the given key
     *          and exits non-zero on failure
     */
    String remoteUploadCommand(String localPath, String key)

    /**
     * @return  name of the tool {@link #remoteUploadCommand} needs on the job host, or null
     */
    String getRemoteTool()

    /**
     * @return  environment variables for commands on the job host that access the store
     *          (eg: the region)
     */
    Map<String,String> getRemoteEnvironment()
}
