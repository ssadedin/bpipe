package bpipe.staging

import java.nio.file.Path
import java.nio.file.Paths

import bpipe.Command
import bpipe.executor.CommandExecutor
import bpipe.layers.CommandLayer
import bpipe.layers.CommandLayers
import bpipe.layers.HostHook
import bpipe.layers.ShellHook

import groovy.transform.CompileStatic
import groovy.util.logging.Log

/**
 * A staging area in an {@link ObjectStore}, for commands whose tools read inputs directly
 * from the store by URL (eg: <code>s3://</code>).
 * <ul>
 *   <li><b>Inputs</b> are uploaded by Bpipe before the command starts (a {@link HostHook}),
 *       so no compute time is spent on the upload, and the command reads them by URL.
 *   <li><b>Outputs</b> are written to a local directory on the job host, because many tools
 *       that read from object stores cannot write to them. A {@link CommandLayer#JOB} post
 *       hook uploads them after the command succeeds and before the job ends, then Bpipe
 *       downloads them to their canonical locations (another host hook), after the
 *       command's resources are released.
 * </ul>
 * Object keys mirror the canonical absolute path under a prefix:
 * <code>&lt;prefix&gt;/&lt;canonical absolute path&gt;</code>, so the same file always maps to
 * the same object, across commands and runs, which makes upload deduplication work
 * (see {@link ObjectStoreTransfers}).
 */
@Log
@CompileStatic
abstract class ObjectStoreStagingArea extends StagingArea {

    public static final long serialVersionUID = 0L

    ObjectStore store

    /**
     * Key prefix for staged objects (no leading or trailing '/')
     */
    String prefix = 'bpipe'

    /**
     * Directory on the job host that outputs are written to before they are uploaded
     */
    String path = '/tmp'

    /**
     * Whether to delete the objects used by a run when the pipeline succeeds
     */
    boolean cleanup = true

    void setPrefix(String prefix) {
        this.@prefix = prefix.replaceAll('^/+', '').replaceAll('/+$', '')
    }

    /**
     * Apply the settings shared by object store areas. Subclasses create the store.
     */
    @Override
    void configure(Map areaConfig) {
        if(areaConfig.containsKey('prefix'))
            setPrefix(String.valueOf(areaConfig.prefix))
        if(areaConfig.containsKey('path'))
            this.path = String.valueOf(areaConfig.path)
        if(areaConfig.containsKey('cleanup'))
            this.cleanup = (boolean)areaConfig.cleanup
    }

    /**
     * Turns off the <code>transfer</code> option of cloud executors, which copies files directly
     * between Bpipe and the instance. It would send inputs the command reads from the store, and
     * fail fetching outputs, as they are not at their canonical paths on the instance.
     */
    @Override
    void prepare(Command command, CommandExecutor executor) {
        Map config = command.processedConfig
        if(config.getOrDefault('transfer', false)) {
            log.info "Turning off the transfer option for command $command.id because it is staged in $name"
            config.transfer = false
        }
    }

    /**
     * Called in the Bpipe process before the files of a command are transferred
     */
    protected void beforeTransfer(Command command) {
    }

    String keyFor(Path canonical) {
        assert canonical.isAbsolute()
        String relative = canonical.normalize().toString().replaceAll('^/+', '')
        return prefix ? prefix + '/' + relative : relative
    }

    @Override
    String stageDir(String pipelineId, String commandId) {
        String user = System.getProperty('user.name')
        return Paths.get(path, "bpipe-$user-$pipelineId-$commandId".toString()).toString()
    }

    @Override
    String stagedInputPath(String stageDir, Path canonical) {
        return store.toUrl(keyFor(canonical))
    }

    @Override
    String stagedOutputPath(String stageDir, Path canonical) {
        return stageDir + canonical.normalize().toString()
    }

    @Override
    void addHooks(StagingPlan plan, CommandLayers layers) {
        if(plan.isEmpty())
            return

        String env = exports()
        layers.add(CommandLayer.JOB, new ShellHook(name: "staging:$name", pre: env + checkTool(plan) + createOutputDirs(plan), post: uploadOutputs(plan)))

        // Tools read inputs from the store, possibly in a container, which does not
        // inherit the job shell's environment
        if(env)
            layers.add(CommandLayer.INNER, new ShellHook(name: "staging:$name", pre: env))

        if(plan.outputs)
            layers.addMount(plan.stageDir)

        layers.addHostHook(new TransferHook(area: this, plan: plan))
    }

    private String exports() {
        StringBuilder b = new StringBuilder()
        store.remoteEnvironment.each { String key, String value ->
            b.append("export $key=${shellQuote(value)}\n")
        }
        return b.toString()
    }

    /**
     * Fail before running the command, rather than when its outputs can't be uploaded
     */
    private String checkTool(StagingPlan plan) {
        String tool = store.remoteTool
        if(!plan.outputs || !tool)
            return ''
        String message = "Bpipe staging: the '$tool' command was not found on the job host: it is needed to upload outputs to $store.id"
        return "command -v ${shellQuote(tool)} > /dev/null || { echo ${shellQuote(message)} >&2; exit 1; }\n"
    }

    private String createOutputDirs(StagingPlan plan) {
        if(!plan.outputs)
            return ''
        List<String> dirs = [plan.stageDir] + plan.outputs.values().collect { Paths.get(it).parent.toString() }
        return "mkdir -p ${dirs.unique().collect { shellQuote(it) }.join(' ')} || " +
            "{ echo ${shellQuote('Bpipe staging: failed to create output directory ' + plan.stageDir)} >&2; exit 1; }\n"
    }

    /**
     * Uploads outputs that exist if the command succeeded, and always removes the stage
     * directory. Finishing the upload before the job ends lets the job's resources (eg: a
     * cloud instance) be released before Bpipe downloads the outputs.
     */
    private String uploadOutputs(StagingPlan plan) {
        StringBuilder b = new StringBuilder()
        if(plan.outputs) {
            b.append('if [ "$__bpipe_rc" -eq 0 ]; then\n')
            plan.outputs.each { String canonical, String staged ->
                String upload = store.remoteUploadCommand(staged, keyFor(Paths.get(canonical)))
                b.append("    if [ -e ${shellQuote(staged)} ]; then ")
                 .append("$upload || ")
                 .append("{ echo ${shellQuote('Bpipe staging: failed to upload output ' + canonical + ' to ' + store.id)} >&2; __bpipe_rc=1; }; fi\n")
            }
            b.append('fi\n')
        }
        b.append("rm -rf ${shellQuote(plan.stageDir)}\n")
        return b.toString()
    }

    /**
     * Uploads inputs before the command starts and downloads outputs after it succeeds
     */
    @Log
    static class TransferHook extends HostHook {

        public static final long serialVersionUID = 0L

        ObjectStoreStagingArea area

        StagingPlan plan

        @Override
        String getName() {
            return "staging area $area.name"
        }

        /**
         * Also removes objects left at the outputs' keys (eg: by a failed run), so that only
         * outputs uploaded by this command are downloaded.
         */
        @Override
        void beforeStart(Command command) {
            area.beforeTransfer(command)

            if(plan.outputs)
                area.store.delete(plan.outputs.keySet().collect { String canonical -> area.keyFor(Paths.get(canonical)) })

            for(String canonical in plan.inputs.keySet()) {
                String key = area.keyFor(Paths.get(canonical))
                ObjectStoreTransfers.upload(area.store, Paths.get(canonical), key)
                if(area.cleanup)
                    ObjectStoreTransfers.deleteOnSuccess(area.store, key)
            }
        }

        /**
         * Outputs the command did not create are skipped, as with directory staging: Bpipe's
         * own output checks report them.
         */
        @Override
        int afterComplete(Command command, int exitCode) {
            if(exitCode != 0)
                return exitCode

            for(String canonical in plan.outputs.keySet()) {
                String key = area.keyFor(Paths.get(canonical))
                if(area.store.stat(key) == null) {
                    log.info "Output $canonical of command $command.id was not uploaded to $area.store.id/$key: skipping"
                    continue
                }
                if(area.cleanup)
                    ObjectStoreTransfers.deleteOnSuccess(area.store, key)
                ObjectStoreTransfers.download(area.store, key, Paths.get(canonical))
            }
            return exitCode
        }
    }
}
