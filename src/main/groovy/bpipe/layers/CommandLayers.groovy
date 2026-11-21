package bpipe.layers

import groovy.transform.CompileStatic

/**
 * Collects the {@link ShellHook}s contributed to a command for each {@link CommandLayer},
 * and renders them around the command text.
 * <p>
 * Each layer that has hooks renders as a subshell:
 * <pre>
 * (
 * __bpipe_job_post() {
 *     __bpipe_rc=$1
 *     set +e
 *     &lt;post hooks, last registered first&gt;
 *     exit $__bpipe_rc
 * }
 * trap '__bpipe_job_post $?' EXIT
 * &lt;pre hooks, in registration order&gt;
 * &lt;inner layer or command&gt;
 * )
 * </pre>
 * The subshell keeps the trap and hook state contained, so an executor that writes the
 * exit status after the command (in the same shell) records it after the post hooks ran.
 * A layer without hooks renders as its inner part unchanged, so commands without hooks are
 * exactly as before.
 * <p>
 * If a {@link ContainerBoundary} is set, the rendered <code>INNER</code> layer is launched in
 * the container from the <code>JOB</code> layer. Without one, both layers run in the job shell.
 * <p>
 * {@link HostHook}s, which run in the Bpipe process rather than the job, are collected here
 * too, and run by {@link bpipe.executor.ThrottledDelegatingCommandExecutor}.
 */
@CompileStatic
class CommandLayers {

    private final Map<CommandLayer, List<ShellHook>> hooks = new EnumMap<CommandLayer, List<ShellHook>>(CommandLayer)

    private ContainerBoundary boundary

    private final Set<String> mounts = new LinkedHashSet<String>()

    /**
     * Created on first use: most commands have none
     */
    private HostHooks hostHooks

    ContainerBoundary getBoundary() {
        return boundary
    }

    /**
     * Run the INNER layer in a container. Only one boundary per command is supported.
     */
    void setBoundary(ContainerBoundary boundary) {
        if(this.boundary != null && boundary != null)
            throw new IllegalStateException("Command already runs in a $this.boundary.name container, cannot also run it in a $boundary.name container")
        this.boundary = boundary
    }

    /**
     * Request that a host path is available at the same path in the container, if the
     * command runs in one. The path must exist when the container is launched (a JOB
     * pre hook may create it).
     */
    void addMount(String path) {
        mounts.add(path)
    }

    Set<String> getMounts() {
        return Collections.unmodifiableSet(mounts)
    }

    void add(CommandLayer layer, ShellHook hook) {
        List<ShellHook> layerHooks = hooks[layer]
        if(layerHooks == null) {
            layerHooks = []
            hooks[layer] = layerHooks
        }
        layerHooks.add(hook)
    }

    List<ShellHook> getHooks(CommandLayer layer) {
        return Collections.unmodifiableList(hooks[layer] ?: (List<ShellHook>)[])
    }

    /**
     * Add a hook that runs in the Bpipe process before the command starts and after it
     * completes. Host hooks do not affect the rendered command.
     */
    void addHostHook(HostHook hook) {
        if(hostHooks == null)
            hostHooks = new HostHooks()
        hostHooks.add(hook)
    }

    /**
     * @return  the host hooks added to the command, or null if there are none
     */
    HostHooks getHostHooks() {
        return hostHooks
    }

    /**
     * @return  true if rendering would leave the command unchanged (host hooks are not
     *          rendered, so they do not count)
     */
    boolean isEmpty() {
        return boundary == null && hooks.values().every { it.isEmpty() }
    }

    /**
     * @param command   the command text, after all text transformations
     * @return  the text to execute, with the hooks of every layer around the command
     */
    String render(String command) {
        String result = renderLayer(CommandLayer.INNER, command)
        if(boundary != null)
            result = boundary.render(result, mounts)
        return renderLayer(CommandLayer.JOB, result)
    }

    private String renderLayer(CommandLayer layer, String inner) {

        List<ShellHook> layerHooks = hooks[layer]
        if(!layerHooks)
            return inner

        String postFunction = "__bpipe_${layer.name().toLowerCase()}_post"

        StringBuilder b = new StringBuilder()
        b.append('(\n')
        b.append("${postFunction}() {\n")
        b.append('    __bpipe_rc=$1\n')
        b.append('    set +e\n')
        for(ShellHook hook in layerHooks.reverse()) {
            if(hook.post)
                appendBlock(b, hook.post)
        }
        b.append('    exit $__bpipe_rc\n')
        b.append('}\n')
        b.append("trap '${postFunction} \$?' EXIT\n")
        for(ShellHook hook in layerHooks) {
            if(hook.pre)
                appendBlock(b, hook.pre)
        }
        appendBlock(b, inner)
        b.append(')\n')
        return b.toString()
    }

    /**
     * Append text verbatim (never re-indented, so heredocs inside hooks stay valid)
     */
    private static void appendBlock(StringBuilder b, String text) {
        b.append(text)
        if(!text.endsWith('\n'))
            b.append('\n')
    }
}
