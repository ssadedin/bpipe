package bpipe.layers

import bpipe.Command

import groovy.transform.CompileStatic

/**
 * Work done in the Bpipe process around a command, as opposed to in the job shell
 * (see {@link ShellHook}). For work that cannot happen where the job runs, or should
 * not hold the compute resource while it happens: eg: uploading inputs to an object
 * store before a cloud instance exists.
 * <p>
 * Contract for hook authors:
 * <ul>
 *   <li><b>beforeStart</b> runs before the command is started, in registration order, after
 *       the command is prepared (and never in <code>bpipe test</code> mode). Throwing prevents
 *       the command from starting: the command fails with the exception's message.
 *   <li><b>afterComplete</b> runs when the executor reports that the command finished, in
 *       reverse registration order, after the command's resources are released. It receives
 *       the exit status so far and returns the exit status to report (return a non-zero
 *       value to fail the command, else return the value given). Throwing fails the command.
 *       It runs for every hook whose <code>beforeStart</code> was called, including one that
 *       threw, so partial work can be cleaned up.
 *   <li>Hooks are saved with the command, and <code>afterComplete</code> may run in a later
 *       Bpipe process that resumes the command. So hooks must be serializable, and keep any
 *       state needed by <code>afterComplete</code> in fields.
 *   <li><code>afterComplete</code> is not run if waiting for the command fails without an
 *       exit status (eg: Bpipe is shut down while the command is still running).
 * </ul>
 */
@CompileStatic
abstract class HostHook implements Serializable {

    public static final long serialVersionUID = 0L

    /**
     * @return  a short description of the contributor of the hook, for logs and error messages
     */
    abstract String getName()

    void beforeStart(Command command) {
    }

    int afterComplete(Command command, int exitCode) {
        return exitCode
    }
}
