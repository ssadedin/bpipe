package bpipe.staging

import java.nio.file.Path

import bpipe.Command
import bpipe.executor.CommandExecutor
import bpipe.layers.CommandLayers

import groovy.transform.CompileStatic

/**
 * An alternative location that a command's files are moved to for the duration of
 * the command, configured in the <code>stagingAreas</code> block of <code>bpipe.config</code>
 * and selected per command with the <code>staging</code> attribute.
 * <p>
 * Implementations define how canonical paths map into the area and the shell that moves
 * files in and out around the command. Areas where some of the transfer must happen in
 * the Bpipe process rather than the job (eg: object stores) also add a
 * {@link bpipe.layers.HostHook}.
 *
 * @see StagingAreas
 * @see bpipe.processors.StagingProcessor
 */
@CompileStatic
abstract class StagingArea implements Serializable {

    public static final long serialVersionUID = 0L

    /**
     * File extensions staged alongside a referenced input when a file with that
     * extension exists next to it (see {@link Companions})
     */
    static final List<String> DEFAULT_COMPANIONS = ['.bai', '.crai', '.csi', '.tbi', '.fai', '.dict', '.gzi', '.idx']

    /**
     * Name of the area in the configuration
     */
    String name

    List<String> companions = DEFAULT_COMPANIONS

    /**
     * Apply the type-specific settings from the area's configuration entry
     *
     * @throws bpipe.PipelineError if the configuration is invalid
     */
    abstract void configure(Map areaConfig)

    /**
     * Check that the command can be staged in this area by the given executor, and adapt the
     * command's configuration if needed. Called before the command is staged.
     *
     * @throws bpipe.PipelineError if the command cannot work as configured
     */
    void prepare(Command command, CommandExecutor executor) {
    }

    /**
     * @return  the directory holding everything staged for the given command
     */
    abstract String stageDir(String pipelineId, String commandId)

    /**
     * @return  the path the command should use for the given canonical input
     */
    abstract String stagedInputPath(String stageDir, Path canonical)

    /**
     * @return  the path the command should write the given canonical output to
     */
    abstract String stagedOutputPath(String stageDir, Path canonical)

    /**
     * Add the hooks that move the planned files into the area before the command
     * and out of it afterwards: shell hooks for the job, and host hooks for work in the
     * Bpipe process, if the area needs any.
     */
    abstract void addHooks(StagingPlan plan, CommandLayers layers)

    /**
     * Quote a value for safe use as a single word in a bash command
     */
    static String shellQuote(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'"
    }
}
