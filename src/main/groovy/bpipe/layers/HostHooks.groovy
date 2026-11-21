package bpipe.layers

import bpipe.Command
import bpipe.PipelineError

import groovy.transform.CompileStatic
import groovy.util.logging.Log

/**
 * The {@link HostHook}s of one command, and how far through them the command is.
 * <p>
 * Saved with the command, so that a Bpipe process that resumes the command runs the
 * <code>afterComplete</code> part of the hooks that were started by an earlier process.
 */
@Log
@CompileStatic
class HostHooks implements Serializable {

    public static final long serialVersionUID = 0L

    private final List<HostHook> hooks = new ArrayList<HostHook>()

    /**
     * Number of hooks whose beforeStart was called and whose afterComplete is yet to run
     */
    private int started = 0

    void add(HostHook hook) {
        hooks.add(hook)
    }

    List<HostHook> getHooks() {
        return Collections.unmodifiableList(hooks)
    }

    int getStarted() {
        return started
    }

    /**
     * Run the beforeStart part of each hook, in order.
     *
     * @throws PipelineError    if a hook fails, naming the hook. Hooks after it are not
     *                          started; the caller should then call {@link #afterComplete}.
     */
    void beforeStart(Command command) {
        for(HostHook hook in hooks.subList(started, hooks.size())) {
            ++started // before calling, so that a hook that fails part way is also completed
            log.info "Running host hook $hook.name before command $command.id starts"
            try {
                hook.beforeStart(command)
            }
            catch(Exception e) {
                log.severe "Host hook $hook.name failed before command $command.id started: $e"
                log.throwing(HostHooks.name, 'beforeStart', e)
                throw new PipelineError("Command $command.id could not be started because $hook.name failed: " + (e.message ?: e.toString()))
            }
        }
    }

    /**
     * Run the afterComplete part of every started hook, in reverse order. A hook that throws
     * fails the command (if it had not failed already) and does not prevent the others
     * from running. Hooks are only completed once.
     *
     * @param errorLog  where to report failing hooks, in addition to the Bpipe log
     *                  (System.err if null)
     * @return  the exit status to report for the command
     */
    int afterComplete(Command command, int exitCode, Appendable errorLog) {
        List<HostHook> toComplete = hooks.subList(0, started).reverse()
        started = 0
        for(HostHook hook in toComplete) {
            log.info "Running host hook $hook.name after command $command.id completed with exit code $exitCode"
            try {
                exitCode = hook.afterComplete(command, exitCode)
            }
            catch(Exception e) {
                log.severe "Host hook $hook.name failed after command $command.id: $e"
                log.throwing(HostHooks.name, 'afterComplete', e)
                String msg = "ERROR: $hook.name failed after command $command.id: " + (e.message ?: e.toString()) + '\n'
                if(errorLog != null)
                    errorLog.append(msg)
                else
                    System.err.print(msg)
                if(exitCode == 0)
                    exitCode = 1
            }
        }
        return exitCode
    }
}
