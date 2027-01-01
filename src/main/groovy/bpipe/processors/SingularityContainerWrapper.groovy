/*
 * Copyright (c) 2012-2023 MCRI, authors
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
package bpipe.processors

import bpipe.*
import bpipe.layers.ContainerBoundary
import bpipe.storage.BindStorageLayer
import bpipe.storage.StorageLayer
import groovy.util.logging.Log

/**
 * Runs the INNER layer of commands in a singularity container.
 * <p>
 * The container is launched from the job shell (see {@link ContainerBoundary}). The run
 * directory, configured bind storage and any mounts requested by other processors (for
 * example a staging directory) are bound at the same path. <code>execOptions</code> are
 * inserted into the shell verbatim. The container shell always runs with <code>-e</code>.
 * 
 * @author simon.sadedin
 */
@Log
class SingularityContainerWrapper extends ContainerBoundary implements CommandProcessor {

    private String singularityCommand

    private String execOptions

    private List<String> baseMounts

    private File imagePath

    private String shell

    @Override
    public void transform(Command command, List<ResourceUnit> resources) {
        
        Map config = command.processedConfig.container
        
        baseMounts = [Runner.runDirectory]
        baseMounts.addAll(Config.listValue(config, 'storage').collect { name ->
            BindStorageLayer layer = (BindStorageLayer)StorageLayer.create(name)

            // Keep the plain form when the paths are the same, to preserve existing behaviour
            String target = layer.containerTarget
            target == layer.base ? layer.base : "$layer.base:$target".toString()
        })
        baseMounts = baseMounts.unique()
        
        imagePath = new File(config.image.toString())
        if(!imagePath.exists()) {
            def scriptDirImagePath = new File(Config.scriptDirectory, 'containers/' + config.image)
            if(scriptDirImagePath.exists()) {
                imagePath = scriptDirImagePath
            }
        }

        log.info "Resolved singularity image $config.image for command $command.id at $imagePath"

        singularityCommand = config.getOrDefault("singularityExecutable", "singularity")

        shell = config.getOrDefault('shell', '/bin/bash')

        execOptions = config.execOptions ?: ''

        passEnvironment = command.env || command.secrets

        command.layers.boundary = this
    }

    @Override
    String getName() {
        return 'singularity'
    }

    @Override
    String launchCommand(Collection<String> mounts) {
        List<String> words = [quote(singularityCommand), 'exec']
        if(execOptions)
            words << execOptions

        for(String path in (baseMounts + mounts.toList()).unique()) {
            words.addAll(['-B', quote(path)])
        }

        words.addAll(['--pwd', quote(Runner.runDirectory), quote(imagePath.path), quote(shell), '-e'])

        return words.join(' ')
    }
}
