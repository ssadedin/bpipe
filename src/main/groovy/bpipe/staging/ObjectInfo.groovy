package bpipe.staging

import groovy.transform.CompileStatic
import groovy.transform.ToString

/**
 * What an {@link ObjectStore} knows about an object
 */
@CompileStatic
@ToString(includeNames=true)
class ObjectInfo {

    long size

    /**
     * User metadata set when the object was uploaded (keys in lower case)
     */
    Map<String,String> metadata = [:]
}
