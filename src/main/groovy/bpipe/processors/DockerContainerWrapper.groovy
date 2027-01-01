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
import bpipe.executor.CommandExecutor
import bpipe.layers.ContainerBoundary
import bpipe.storage.BindStorageLayer
import bpipe.storage.StorageLayer
import groovy.util.logging.Log

/**
 * Runs the INNER layer of commands in a docker container.
 * <p>
 * The container is launched from the job shell (see {@link ContainerBoundary}). The run
 * directory, configured bind storage and any mounts requested by other processors (for
 * example a staging directory) are mounted at the same path.
 * <p>
 * Options and the container command configured by the user are inserted into the shell
 * verbatim (so they may contain several words); generated values are quoted. The container
 * shell gets <code>-e</code> when the job shell runs with errexit.
 * <p>
 * By default the container is started with <code>--init</code>: without it the container
 * shell runs as PID 1, which ignores SIGTERM, so stopping the job would leave the command
 * running. Set <code>init = false</code> in the container config to disable this.
 * 
 * @author simon.sadedin
 */
@Log
class DockerContainerWrapper extends ContainerBoundary implements CommandProcessor {
    
    CommandExecutor commandExecutor

    /**
     * Words of the launch command before the mounts, as shell text
     */
    private List<String> optionWords

    /**
     * Words of the launch command after the mounts, as shell text
     */
    private List<String> imageWords

    private List<String> baseMounts
    
    DockerContainerWrapper(CommandExecutor commandExecutor) {
        this.commandExecutor = commandExecutor
    }

    @Override
    public void transform(Command command, List<ResourceUnit> resources) {
        
        Map config = command.processedConfig.container
        
        String shell = config.getOrDefault('shell', '/bin/bash')
        
        baseMounts = ["$Runner.runDirectory:$Runner.runDirectory".toString()]
        baseMounts.addAll(Config.listValue(config, 'storage').collect { name ->
            BindStorageLayer layer = (BindStorageLayer)StorageLayer.create(name)
            "$layer.base:$layer.containerTarget".toString()
        })
        baseMounts = baseMounts.unique()

        List<String> dockerCommand = [config.getOrDefault('command', [shell])].flatten()*.toString()

        List<String> dockerRunOptions = Config.listValue(config, 'options') ?: ['--rm']

        String entryPoint = config.getOrDefault('entryPoint', null)
        
        optionWords = ['docker', 'run', '-i']

        if(config.getOrDefault('init', true) != false && !dockerRunOptions.contains('--init'))
            optionWords << '--init'
        
        if(config.containsKey('platform')) {
            optionWords.addAll(['--platform', quote(config.platform)])
        }

        if(config.containsKey('inherit_user') && config.inherit_user == true) {
            Map userInfo = Utils.getUserInfo()
            log.info("Using uid: $userInfo for docker command")
            String userAttribute = "$userInfo.uid"
            if(userInfo.gid) {
                userAttribute += ":$userInfo.gid"
            }
            optionWords.addAll(['--user', quote(userAttribute)])
        }

        optionWords.addAll(dockerRunOptions*.toString())

        if(entryPoint != "default") {
            optionWords.addAll(['--entrypoint', quote(entryPoint ?: '/usr/bin/env')])
        }

        optionWords.addAll(['-w', quote(Runner.runDirectory)])

        imageWords = [quote(config.image)] + dockerCommand + ['$' + ERREXIT_VAR]

        passEnvironment = command.env || command.secrets

        command.layers.boundary = this
        
        log.info "Command $command.id will run in docker image $config.image"
    }

    @Override
    String getName() {
        return 'docker'
    }

    @Override
    String launchCommand(Collection<String> mounts) {
        List<String> volumes = (baseMounts + mounts.collect { "$it:$it".toString() }).unique().collect { String volume ->
            ['-v', quote(volume)]
        }.flatten()*.toString()

        return ERREXIT_DETECT + (optionWords + volumes + imageWords).join(' ')
    }
}
